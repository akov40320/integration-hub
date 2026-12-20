package local.hub;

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
            recordEvent(id,"CREATED",key);
            return id;
        }
        return db.query("""
                select id from tasks where owner_id=? and request_key=? and title=? and content=?
                """, (rs, i) -> rs.getObject(1,UUID.class), owner,key,body.title(),body.content())
                .stream().findFirst().orElseThrow(() -> new ResponseStatusException(HttpStatus.CONFLICT));
    }

    record Work(UUID id, String action, UUID attempt, Peer.Request body) {}

    @Transactional
    public Work take() {
        var result = db.query("""
                select id,next_action,title,content from tasks where next_at<=now() and next_action is not null
                order by next_at limit 1 for update skip locked
                """, (rs,i) -> new Work(rs.getObject(1,UUID.class), rs.getString(2),
                        UUID.randomUUID(),new Peer.Request(rs.getString(3),rs.getString(4))));
        if (result.isEmpty()) return null;
        var work = result.get(0);
        // Persist the recovery path before any network call, including the first PUT.
        db.update("update tasks set next_action='CHECK',next_at=now()+interval '10 seconds' where id=?", work.id());
        recordEvent(work.id(),work.action(),work.attempt());
        return work;
    }

    @Transactional
    public void apply(Peer.Result result, String source, UUID correlation) {
        UUID id = result.operationId();
        var rows = db.queryForList("select external_version,document_number,issued_at from tasks where id=? for update",id);
        if (rows.isEmpty()) throw new ResponseStatusException(HttpStatus.NOT_FOUND);
        var row = rows.get(0);
        long version = (Long) row.get("external_version");
        if (result.version()==2 && result.number()!=null && result.issuedAt()!=null && result.eventId()!=null) {
            if (version==2 && (!result.number().equals(row.get("document_number")) ||
                    !result.issuedAt().equals(((java.sql.Timestamp)row.get("issued_at")).toInstant()))) {
                recordEvent(id,"CONFLICT",correlation);
                return;
            }
            if (version<2) db.update("""
                    update tasks set status='ISSUED', document_number=?,issued_at=?,external_version=2,
                    next_action=null,next_at=null where id=?
                    """, result.number(),java.sql.Timestamp.from(result.issuedAt()),id);
        } else if (result.version()==1 && result.number()==null && result.issuedAt()==null) {
            if (version<2) db.update("""
                    update tasks set status='ACCEPTED',external_version=1,next_at=now()+interval '10 seconds'
                    where id=?
                    """,id);
        } else {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST);
        }
        recordEvent(id,source+(version>=result.version() ? "_IGNORED" : "_APPLIED"),correlation);
    }

    @Transactional
    public void failed(Work work, boolean missing) {
        if (missing) db.update("""
                update tasks set next_action='SEND', next_at=now() where id=? and status='QUEUED'
                """,work.id());
        recordEvent(work.id(),missing ? "ABSENT" : "UNCONFIRMED",work.attempt());
    }

    private void recordEvent(UUID id, String kind, UUID correlation) {
        db.update("insert into history(task_id,kind,correlation_id) values(?,?,?)",id,kind,correlation);
    }
}
