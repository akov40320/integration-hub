package local.hub;

import java.util.UUID;
import org.springframework.context.annotation.Profile;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.client.RestClientException;
import org.springframework.web.server.ResponseStatusException;

@RestController
@Profile("issuer")
class Issuer {
    private final JdbcTemplate db;
    private final Peer peer;

    Issuer(JdbcTemplate db, Peer peer) {
        this.db = db;
        this.peer = peer;
    }

    @PutMapping("/operations/{id}")
    @Transactional
    public Peer.Result accept(@PathVariable UUID id, @RequestBody Peer.Request body,
                              @RequestHeader("Authorization") String auth) {
        peer.authorize(auth);
        int inserted = db.update("""
                insert into operations(id,title,content) values (?,?,?) on conflict(id) do nothing
                """, id, body.title(), body.content());
        if (inserted == 0 && !Boolean.TRUE.equals(db.queryForObject("""
                select title=? and content=? from operations where id=?
                """, Boolean.class, body.title(), body.content(), id))) {
            throw new ResponseStatusException(HttpStatus.CONFLICT);
        }
        return state(id);
    }

    @GetMapping("/operations/{id}")
    Peer.Result lookup(@PathVariable UUID id, @RequestHeader("Authorization") String auth) {
        peer.authorize(auth);
        return state(id);
    }

    private Peer.Result state(UUID id) {
        return db.query("""
                select o.id,d.number,d.issued_at,n.event_id from operations o
                left join documents d on d.operation_id=o.id
                left join notifications n on n.operation_id=o.id where o.id=?
                """, (rs, i) -> {
            var date = rs.getTimestamp("issued_at");
            return new Peer.Result(id, date == null ? 1 : 2, rs.getObject("number", Long.class),
                    date == null ? null : date.toInstant(), rs.getObject("event_id", UUID.class));
        }, id).stream().findFirst().orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND));
    }

    // Local demo evidence contains no author or document content.
    @GetMapping("/registry")
    Object registry(@RequestParam(required=false) UUID id) {
        return db.queryForList("""
                select o.id, o.accepted_at, d.number, d.issued_at, n.delivered_at,
                    (select count(*) from execution_log e where e.operation_id=o.id) executions
                from operations o left join documents d on d.operation_id=o.id
                left join notifications n on n.operation_id=o.id
                where (?::uuid is null or o.id=?) order by o.accepted_at desc limit 100
                """, id, id);
    }

    @Scheduled(fixedDelay = 300)
    @Transactional
    public void issue() {
        var ids = db.queryForList("""
                select id from operations o where accepted_at <= now() - interval '3 seconds'
                and not exists(select 1 from documents d where d.operation_id=o.id)
                order by accepted_at limit 20 for update skip locked
                """, UUID.class);
        for (var id : ids) {
            db.update("insert into documents(operation_id) values (?)", id);
            db.update("insert into execution_log(operation_id) values (?)", id);
            db.update("insert into notifications(event_id,operation_id) values (?,?)", UUID.randomUUID(),id);
        }
    }

    @Scheduled(fixedDelay = 300)
    public void deliver() {
        var ids = db.queryForList("""
                select operation_id from notifications where next_at <= now() and delivered_at is null
                order by next_at limit 10
                """, UUID.class);
        for (var id : ids) {
            try {
                peer.http.post().uri("/internal/results").body(state(id)).retrieve().toBodilessEntity();
                db.update("update notifications set delivered_at=now(),next_at=null where operation_id=?", id);
            } catch (RestClientException unavailable) {
                db.update("update notifications set next_at=now()+interval '5 seconds' where operation_id=?", id);
            }
        }
    }
}
