package local.hub;

import java.util.UUID;
import org.springframework.context.annotation.Profile;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.client.RestClientException;
import org.springframework.web.server.ResponseStatusException;

@RestController
@Profile("issuer")
class Issuer {
    private final JdbcTemplate db;
    private final Peer peer;
    private final Issuance issuance;

    Issuer(JdbcTemplate db, Peer peer, Issuance issuance) {
        this.issuance = issuance;
        this.db = db;
        this.peer = peer;
    }

    @PutMapping("/operations/{id}")
    public Peer.Result accept(@PathVariable UUID id, @RequestBody Peer.Request body,
                              @RequestHeader("Authorization") String auth) throws InterruptedException {
        peer.authorize(auth);
        if (issuance.accept(id,body)) {
            // Simulate a lost response after commit. The client's read timeout is 4 s.
            Thread.sleep(5500);
        }
        return state(id);
    }

    @GetMapping("/operations/{id}")
    Peer.Result lookup(@PathVariable UUID id, @RequestHeader("Authorization") String auth) {
        peer.authorize(auth);
        if (issuance.mode().offline()) throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE);
        return state(id);
    }

    private Peer.Result state(UUID id) {
        return db.query("""
                select o.id,o.rejected,d.number,d.issued_at,n.event_id from operations o
                left join documents d on d.operation_id=o.id
                left join notifications n on n.operation_id=o.id where o.id=?
                """, (rs, i) -> {
            if (rs.getBoolean("rejected")) throw new ResponseStatusException(HttpStatus.UNPROCESSABLE_ENTITY);
            var date = rs.getTimestamp("issued_at");
            return new Peer.Result(id, date == null ? 1 : 2, rs.getObject("number", Long.class),
                    date == null ? null : date.toInstant(), rs.getObject("event_id", UUID.class));
        }, id).stream().findFirst().orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND));
    }

    // Local demo evidence contains no author or document content.
    @GetMapping("/registry")
    Object registry(@RequestParam(required=false) UUID id) {
        return db.queryForList("""
                select o.id, o.rejected, o.accepted_at, d.number, d.issued_at, n.delivered_at,n.deliveries,n.next_at,
                    (select count(*) from execution_log e where e.operation_id=o.id) executions
                from operations o left join documents d on d.operation_id=o.id
                left join notifications n on n.operation_id=o.id
                where (?::uuid is null or o.id=?) order by o.accepted_at desc limit 100
                """, id, id);
    }

    @PutMapping("/demo/simulation")
    Issuance.Simulation configure(@RequestHeader("Authorization") String auth,
                                  @RequestBody Issuance.Simulation config) {
        peer.authorize(auth);
        if (config.delaySeconds()<0 || config.delaySeconds()>3600)
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST);
        db.update("update simulation set offline=?,lose_next_reply=?,delay_seconds=?,broken_notification=?",
                config.offline(),config.loseNextReply(),config.delaySeconds(),config.brokenNotification());
        return issuance.mode();
    }

    @PostMapping("/demo/replay/{id}")
    void replay(@PathVariable UUID id, @RequestParam(defaultValue="false") boolean stale,
                @RequestParam(defaultValue="false") boolean broken,
                @RequestHeader("Authorization") String auth) {
        peer.authorize(auth);
        var result = state(id);
        if (result.number()==null || issuance.mode().offline())
            throw new ResponseStatusException(HttpStatus.CONFLICT);
        if (broken) { malformed(id); return; }
        notifyHub(stale ? new Peer.Result(id,1,null,null,UUID.randomUUID()) : result);
    }

    private void malformed(UUID id) {
        peer.http.post().uri("/internal/results").header("X-Operation-Id",id.toString())
                .contentType(org.springframework.http.MediaType.APPLICATION_JSON)
                .body("{invalid").retrieve().toBodilessEntity();
    }

    private void notifyHub(Peer.Result result) {
        peer.http.post().uri("/internal/results").body(result).retrieve().toBodilessEntity();
    }

    @Scheduled(fixedDelay = 300)
    public void deliver() {
        if (issuance.mode().offline()) return;
        for (int i=0; i<10; i++) {
            var pending = issuance.take();
            if (pending==null) return;
            try {
                if (Boolean.TRUE.equals(db.queryForObject(
                        "select broken_notification from operations where id=?",Boolean.class,pending.id()))) {
                    malformed(pending.id());
                } else {
                    notifyHub(state(pending.id()));
                }
                issuance.finish(pending,true);
            } catch (RestClientException unavailable) {
                issuance.finish(pending,false);
            }
        }
    }
}
