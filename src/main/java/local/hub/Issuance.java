package local.hub;

import java.util.UUID;
import org.springframework.context.annotation.Profile;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

@Service
@Profile("issuer")
class Issuance {
    record Simulation(boolean offline, boolean loseNextReply, int delaySeconds, boolean brokenNotification) {}
    record Delivery(UUID id, UUID token, int failures) {}

    private final JdbcTemplate db;

    Issuance(JdbcTemplate db) {
        this.db = db;
    }

    Simulation mode() {
        return db.queryForObject("select * from simulation", (rs,i) ->
                new Simulation(rs.getBoolean("offline"),rs.getBoolean("lose_next_reply"),
                        rs.getInt("delay_seconds"),rs.getBoolean("broken_notification")));
    }

    @Transactional
    public boolean accept(UUID id, Peer.Request body) {
        var config = mode();
        if (config.offline()) throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE);
        int inserted = db.update("""
                insert into operations(id,title,content,delay_seconds,rejected,broken_notification) values (?,?,?,?,?,?)
                on conflict(id) do nothing
                """, id,body.title(),body.content(),config.delaySeconds(),
                body.content().contains("[УТОЧНИТЬ]"), config.brokenNotification());
        if (inserted==0) {
            if (!Boolean.TRUE.equals(db.queryForObject("""
                    select title=? and content=? from operations where id=?
                    """,Boolean.class,body.title(),body.content(),id))) {
                throw new ResponseStatusException(HttpStatus.CONFLICT);
            }
            return false;
        }
        if (body.content().contains("[УТОЧНИТЬ]")) return false;
        // Only a new operation consumes the one-shot fault. Commit before withholding the response.
        if (config.loseNextReply() && db.update("""
                update simulation set lose_next_reply=false where lose_next_reply
                """)==1) {
            issueOnce(id);
            return true;
        }
        return false;
    }

    @Scheduled(fixedDelay = 300)
    @Transactional
    public void issue() {
        if (mode().offline()) return;
        var ids = db.queryForList("""
                select id from operations o where not rejected and accepted_at <= now() - interval '3 seconds'
                and not exists(select 1 from documents d where d.operation_id=o.id)
                order by accepted_at limit 20 for update skip locked
                """, UUID.class);
        ids.forEach(this::issueOnce);
    }

    private void issueOnce(UUID id) {
        if (db.update("""
                insert into documents(operation_id) values (?) on conflict(operation_id) do nothing
                """,id)==0) return;
        db.update("insert into execution_log(operation_id) values (?)",id);
        db.update("""
                insert into notifications(event_id,operation_id,next_at)
                select ?,id,clock_timestamp()+delay_seconds*interval '1 second' from operations where id=?
                """,UUID.randomUUID(),id);
    }

    @Transactional
    public Delivery take() {
        var pending = db.query("""
                select operation_id,failures from notifications where next_at<=now() and delivered_at is null
                order by next_at limit 1 for update skip locked
                """,(rs,i) -> new Delivery(rs.getObject(1,UUID.class),UUID.randomUUID(),rs.getInt(2)));
        if (pending.isEmpty()) return null;
        Delivery item = pending.get(0);
        db.update("""
                update notifications set next_at=now()+interval '10 seconds', delivery_token=?,
                    deliveries=deliveries+1 where operation_id=?
                """,item.token(),item.id());
        return item;
    }

    void finish(Delivery item, boolean success) {
        if (success) {
            db.update("""
                    update notifications set next_at=null,delivered_at=now(),delivery_token=null
                    where operation_id=? and delivery_token=?
                    """,item.id(),item.token());
        } else {
            db.update("""
                    update notifications set next_at=now()+? * interval '1 second',
                        failures=failures+1,delivery_token=null where operation_id=? and delivery_token=?
                    """,Retry.delay(item.failures()),item.id(),item.token());
        }
    }
}
