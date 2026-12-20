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
        return create(owner,key,body,null);
    }

    @Transactional
    public UUID create(String owner, UUID key, Peer.Request body, UUID correctionOf) {
        if (correctionOf!=null && !Boolean.TRUE.equals(db.queryForObject("""
                select exists(select 1 from tasks where id=? and owner_id=? and status='REJECTED')
                """,Boolean.class,correctionOf,owner))) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND);
        }
        if (body.title() == null || body.title().isBlank() || body.title().length()>120 ||
                body.content() == null || body.content().isBlank() || body.content().length()>4000) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST);
        }
        UUID id = UUID.randomUUID();
        int inserted = db.update("""
                insert into tasks(id,owner_id,request_key,title,content,correction_of) values(?,?,?,?,?,?)
                on conflict do nothing
                """, id, owner, key, body.title(), body.content(),correctionOf);
        if (inserted == 1) {
            audit(id,"CREATED",key,owner,null);
            if (correctionOf!=null) audit(correctionOf,"CORRECTED",id,owner,null);
            return id;
        }
        return db.query("""
                select id from tasks where owner_id=? and request_key=? and title=? and content=? and correction_of is not distinct from ?::uuid
                """, (rs, i) -> rs.getObject(1,UUID.class), owner,key,body.title(),body.content(),correctionOf)
                .stream().findFirst().orElseThrow(() -> new ResponseStatusException(HttpStatus.CONFLICT));
    }

    record Work(UUID id, String action, UUID attempt, Peer.Request body) {}

    private record State(long version, Long number, Instant issued, UUID attempt,
                         boolean busy, int failures, boolean discrepancy, boolean rejected, boolean unreadable) {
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
                    rs.getBoolean("busy"),rs.getInt("failures"),rs.getBoolean("discrepancy"),
                    "REJECTED".equals(rs.getString("status")),rs.getBoolean("unreadable"));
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
        UUID token = db.queryForObject("select coalesce(manual_attempt,gen_random_uuid()) from tasks where id=?",UUID.class,id);
        Work work = db.queryForObject("""
                select next_action,title,content from tasks where id=?
                """, (rs,i) -> new Work(id,rs.getString(1),token,
                        new Peer.Request(rs.getString(2),rs.getString(3))),id);
        // Any interruption after commit must resume with GET, never a blind PUT.
        db.update("""
                update tasks set manual_attempt=null, active_attempt=?, locked_until=clock_timestamp()+interval '10 seconds',
                    next_action='CHECK' where id=?
                """,token,id);
        audit(id,work.action(),token,"system",null);
        return work;
    }

    @Transactional
    public String expedite(UUID id, String operator) {
        State state = lock(id);
        String outcome;
        UUID correlation = state.attempt();
        if (state.busy()) {
            outcome = "BUSY";
        } else if ((state.version()==2 || state.rejected()) && !state.discrepancy() && !state.unreadable()) {
            outcome = state.rejected() ? "REJECTED" : "ISSUED";
        } else {
            correlation = db.queryForObject("""
                    update tasks set next_action='CHECK',next_at=now(),
                        manual_attempt=coalesce(manual_attempt,gen_random_uuid())
                    where id=? returning manual_attempt
                    """,UUID.class,id);
            outcome = "QUEUED";
        }
        audit(id,"MANUAL_"+outcome,correlation,operator,null);
        return outcome;
    }

    @Transactional
    public void defer(UUID id, int minutes, String reason, Long revision, String operator) {
        if (!java.util.Set.of(5,15,30,60).contains(minutes) || reason==null || reason.isBlank()
                || reason.length()>500 || revision==null) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST);
        }
        lock(id);
        var deadlines = db.queryForList("""
                update tasks t set deferred_until=clock_timestamp()+?*interval '1 minute',
                    defer_reason=?,revision=t.revision+1
                from task_overview q where q.id=t.id and t.id=? and t.revision=?
                    and q.problem is not null and not q.deferred
                returning t.deferred_until
                """,Timestamp.class,minutes,reason.strip(),id,revision);
        if (deadlines.isEmpty()) throw new ResponseStatusException(HttpStatus.CONFLICT);
        db.update("""
                insert into history(task_id,kind,actor,note,deadline) values (?,'DEFERRED',?,?,?)
                """,id,operator,reason.strip(),deadlines.get(0));
    }

    @Transactional
    public void rejected(Work work) {
        var state=lock(work.id());
        if (!state.owns(work.attempt())) {
            audit(work.id(),"REJECTION_LATE",work.attempt(),"system",null);
            return;
        }
        if (state.version()>0 && !state.rejected()) {
            postpone(work.id(),state,true);
            evidence(work.id(),"CONFLICT",work.attempt(),work.action(),null,"REJECTED");
            return;
        }
        db.update("""
                update tasks set status='REJECTED',rejection=?,external_version=2,
                    active_attempt=null,locked_until=null,manual_attempt=null,next_action=null,next_at=null,failures=0,
                    discrepancy=false,unreadable=false,deferred_until=null,defer_reason=null,revision=revision+1
                where id=?
                ""","Замените пометку [УТОЧНИТЬ] в тексте документа и отправьте исправление.",work.id());
        audit(work.id(),"REJECTED",work.attempt(),"system",2L);
    }

    @Transactional
    public void invalid(UUID id, byte[] raw, Work work) {
        if (id==null) {
            db.update("insert into unreadable_messages(raw_body) values (?)",raw);
            return;
        }
        var state=lock(id);
        db.update("insert into unreadable_messages(task_id,raw_body) values (?,?)",id,raw);
        if (work!=null && !state.owns(work.attempt())) {
            audit(id,"INVALID_LATE",work.attempt(),"system",null);
            return;
        }
        flagInvalid(id,work!=null,!state.busy() || work!=null);
        audit(id,"INVALID_RESULT",work==null ? null : work.attempt(),"system",null);
    }

    private void flagInvalid(UUID id, boolean response, boolean release) {
        db.update("""
                update tasks set unreadable=true,deferred_until=null,defer_reason=null,revision=revision+1,
                    next_action='CHECK',
                    next_at=least(case when ? then null else next_at end, now()+interval '10 seconds'),
                    active_attempt=case when ? then null else active_attempt end,
                    locked_until=case when ? then null else locked_until end where id=?
                """,response,release,release,id);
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
                evidence(id,source+"_STALE",correlation,source,result,"ACCEPTED");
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
            flagInvalid(id,!callback,!callback || !state.busy());
            return;
        }

        boolean matches = state.version()<2 || (result.number().equals(state.number())
                && result.issuedAt().equals(state.issued()));
        if (!matches || !register(result)) {
            evidence(id,"CONFLICT",correlation,source,result,"ISSUED");
            if (callback) {
                // A notification cannot erase the last confirmed result or steal a worker's lease.
                db.update("""
                        update tasks set discrepancy=true,deferred_until=null,defer_reason=null,
                        revision=revision+1,next_action='CHECK',
                        next_at=coalesce(next_at,now()) where id=?
                        """,id);
            } else {
                postpone(id,state,true);
            }
            return;
        }

        if (state.version()<2 || ((state.discrepancy() || state.unreadable()) && source.equals("CHECK"))) {
            evidence(id,state.version()<2 ? source+"_APPLIED" : "RECONCILED",correlation,source,result,"ISSUED");
            db.update("""
                    update tasks set status='ISSUED',document_number=?,issued_at=?,external_version=2,
                    active_attempt=null,locked_until=null,manual_attempt=null,next_action=null,next_at=null,
                    failures=0,discrepancy=false,unreadable=false,deferred_until=null,defer_reason=null,
                    revision=revision+1 where id=?
                    """, result.number(),Timestamp.from(result.issuedAt()),id);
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
        if (absent && state.version()==0 && !state.discrepancy() && !state.unreadable()) {
            db.update("""
                    update tasks set next_action='SEND',next_at=now(),active_attempt=null,
                        locked_until=null where id=?
                    """,id);
        } else {
            postpone(id,state,absent || reason.equals("CONFLICT"));
        }
        if (reason.equals("CONFLICT") || absent) {
            evidence(id,reason,work.attempt(),work.action(),null,reason);
        } else {
            audit(id,reason,work.attempt(),"system",null);
        }
    }

    private void postpone(UUID id, State state, boolean conflict) {
        db.update("""
                update tasks set active_attempt=null,locked_until=null,failures=failures+1,
                    deferred_until=case when ? then null else deferred_until end,
                    defer_reason=case when ? then null else defer_reason end,
                    revision=revision+case when ? then 1 else 0 end,
                    discrepancy=discrepancy or ?,next_action='CHECK',
                    next_at=clock_timestamp()+? * interval '1 second' where id=?
                """,conflict,conflict,conflict,conflict,Retry.delay(state.failures()),id);
    }

    // Capture both sides before changing the confirmed outcome. No document text in history.
    private void evidence(UUID id, String kind, UUID correlation, String source,
                          Peer.Result result, String incoming) {
        db.update("""
                insert into history(task_id,kind,actor,correlation_id,external_version,source,
                    prior_status,prior_number,prior_issued_at,incoming_status,incoming_number,
                    incoming_issued_at,incoming_event)
                select id,?,'system',?,?,?,status,document_number,issued_at,?,?,?,?
                from tasks where id=?
                """,kind,correlation,result==null ? null : result.version(),source,incoming,
                result==null ? null : result.number(),
                result==null || result.issuedAt()==null ? null : Timestamp.from(result.issuedAt()),
                result==null ? null : result.eventId(),id);
    }

    private void audit(UUID id, String kind, UUID correlation, String actor, Long version) {
        db.update("""
                insert into history(task_id,kind,correlation_id,actor,external_version) values(?,?,?,?,?)
                """,id,kind,correlation,actor,version);
    }
}
