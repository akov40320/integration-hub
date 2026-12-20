package local.hub;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.UUID;
import org.springframework.context.annotation.Profile;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

@Service
@Profile("hub")
class Tasks {
    private final JdbcTemplate db;

    Tasks(JdbcTemplate db) {
        this.db = db;
    }

    @Transactional
    public UUID create(String owner, UUID key, Peer.Request body) {
        if (body.title() == null || body.title().isBlank() || body.title().length()>120 ||
                body.content() == null || body.content().isBlank() || body.content().length()>4000) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST);
        }
        UUID id = UUID.randomUUID();
        int inserted = db.update("""
                insert into tasks(id,owner_id,request_key,title,content) values(?,?,?,?,?)
                on conflict(owner_id,request_key) do nothing
                """, id, owner, key, body.title(), body.content());
        if (inserted == 1) {
            audit(id,"CREATED",key,owner,null);
            return id;
        }
        return db.query("""
                select id from tasks where owner_id=? and request_key=? and title=? and content=?
                """, (rs, i) -> rs.getObject(1,UUID.class), owner,key,body.title(),body.content())
                .stream().findFirst().orElseThrow(() -> new ResponseStatusException(HttpStatus.CONFLICT));
    }

    record Work(UUID id, String action, UUID attempt, Peer.Request body) {}

    private record State(long version, Long number, Instant issued, UUID attempt,
                         boolean busy, int failures, boolean discrepancy) {
        boolean owns(UUID token) {
            return busy && attempt.equals(token);
        }
    }

    private State lock(UUID id) {
        return db.query("""
                select *, locked_until > clock_timestamp() busy from tasks where id=? for update
                """, (rs, i) -> {
            Timestamp issued = rs.getTimestamp("issued_at");
            return new State(rs.getLong("external_version"), rs.getObject("document_number",Long.class),
                    issued == null ? null : issued.toInstant(), rs.getObject("active_attempt",UUID.class),
                    rs.getBoolean("busy"),rs.getInt("failures"),rs.getBoolean("discrepancy"));
        }, id).stream().findFirst().orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND));
    }

    @Transactional
    public Work take() {
        var ids = db.queryForList("""
                select id from tasks where next_action is not null and next_at<=now()
                and (locked_until is null or locked_until<=now())
                order by next_at,id limit 1 for update skip locked
                """,UUID.class);
        if (ids.isEmpty()) return null;
        UUID id = ids.get(0);
        State state = lock(id);
        if (state.attempt()!=null) audit(id,"EXPIRED",state.attempt(),"system",null);
        UUID token = UUID.randomUUID();
        Work work = db.queryForObject("""
                select next_action,title,content from tasks where id=?
                """, (rs,i) -> new Work(id,rs.getString(1),token,
                        new Peer.Request(rs.getString(2),rs.getString(3))),id);
        // Any interruption after commit must resume with GET, never a blind PUT.
        db.update("""
                update tasks set active_attempt=?, locked_until=clock_timestamp()+interval '10 seconds',
                    next_action='CHECK' where id=?
                """,token,id);
        audit(id,work.action(),token,"system",null);
        return work;
    }

    @Transactional
    public String expedite(UUID id, String operator) {
        State state = lock(id);
        String outcome;
        if (state.busy()) {
            outcome = "BUSY";
        } else if (state.version()==2 && !state.discrepancy()) {
            outcome = "FINISHED";
        } else {
            db.update("update tasks set next_action='CHECK',next_at=now() where id=?",id);
            outcome = "QUEUED";
        }
        audit(id,"MANUAL_"+outcome,state.attempt(),operator,null);
        return outcome;
    }

    @Transactional
    public void apply(Peer.Result result, String source, UUID correlation) {
        UUID id = result.operationId();
        State state = lock(id);
        boolean callback = source.equals("CALLBACK");
        long version = result.version();
        if (!callback && !state.owns(correlation)) {
            audit(id,source+"_LATE",correlation,"system",version);
            return;
        }

        if (version==1 && result.number()==null && result.issuedAt()==null) {
            if (state.version()==2) {
                if (!callback) postpone(id,state,true);
                audit(id,source+"_STALE",correlation,source,version);
                return;
            }
            if (!callback || state.version()==0) {
                db.update("""
                        update tasks set status='ACCEPTED',external_version=1,failures=0,
                            active_attempt=null,locked_until=null,next_action='CHECK',
                            next_at=now()+interval '10 seconds' where id=?
                        """,id);
            }
            audit(id,source+(state.version()==0 ? "_APPLIED" : "_IGNORED"),correlation,source,version);
            return;
        }
        if (version!=2 || result.number()==null || result.number()<1 ||
                result.issuedAt()==null || result.eventId()==null) {
            audit(id,"INVALID_RESULT",correlation,source,version);
            if (!callback) postpone(id,state,false);
            else if (state.version()<2 && !state.busy())
                db.update("update tasks set next_action='CHECK', next_at=now() where id=?",id);
            return;
        }

        boolean matches = state.version()<2 || (result.number().equals(state.number())
                && result.issuedAt().equals(state.issued()));
        if (!matches || !register(result)) {
            audit(id,"CONFLICT",correlation,source,version);
            if (callback) {
                // A notification cannot erase the last confirmed result or steal a worker's lease.
                db.update("""
                        update tasks set discrepancy=true,next_action='CHECK',
                        next_at=coalesce(next_at,now()) where id=?
                        """,id);
            } else {
                postpone(id,state,true);
            }
            return;
        }

        if (state.version()<2 || (state.discrepancy() && source.equals("CHECK"))) {
            db.update("""
                    update tasks set status='ISSUED',document_number=?,issued_at=?,external_version=2,
                    active_attempt=null,locked_until=null,next_action=null,next_at=null,
                    failures=0,discrepancy=false where id=?
                    """, result.number(),Timestamp.from(result.issuedAt()),id);
            audit(id,state.version()<2 ? source+"_APPLIED" : "RECONCILED",correlation,source,version);
        } else {
            audit(id,source+"_IGNORED",correlation,source,version);
        }
    }

    private boolean register(Peer.Result r) {
        var time = Timestamp.from(r.issuedAt());
        int inserted = db.update("""
                insert into received_results(event_id,task_id,number,issued_at)
                values(?,?,?,?) on conflict do nothing
                """,r.eventId(),r.operationId(),r.number(),time);
        return inserted==1 || Boolean.TRUE.equals(db.queryForObject("""
                select exists(select 1 from received_results
                    where event_id=? and task_id=? and number=? and issued_at=?)
                """,Boolean.class,r.eventId(),r.operationId(),r.number(),time));
    }

    @Transactional
    public void failed(Work work, String reason) {
        UUID id = work.id();
        State state = lock(id);
        if (!state.owns(work.attempt())) {
            audit(id,"FAILURE_LATE",work.attempt(),"system",null);
            return;
        }
        boolean absent = reason.equals("ABSENT") && work.action().equals("CHECK");
        if (absent && state.version()==0 && !state.discrepancy()) {
            db.update("""
                    update tasks set next_action='SEND',next_at=now(),active_attempt=null,
                        locked_until=null where id=?
                    """,id);
        } else {
            postpone(id,state,absent || reason.equals("CONFLICT"));
        }
        audit(id,reason,work.attempt(),"system",null);
    }

    private void postpone(UUID id, State state, boolean conflict) {
        db.update("""
                update tasks set active_attempt=null,locked_until=null,failures=failures+1,
                    discrepancy=discrepancy or ?,next_action='CHECK',
                    next_at=clock_timestamp()+? * interval '1 second' where id=?
                """,conflict,Retry.delay(state.failures()),id);
    }

    private void audit(UUID id, String kind, UUID correlation, String actor, Long version) {
        db.update("""
                insert into history(task_id,kind,correlation_id,actor,external_version) values(?,?,?,?,?)
                """,id,kind,correlation,actor,version);
    }
}
