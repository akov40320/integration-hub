package local.hub;

import java.time.LocalDate;
import java.util.Map;
import java.util.Set;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.annotation.Isolation;
import java.util.UUID;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpSession;
import org.springframework.context.annotation.Profile;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

@RestController
@Profile("hub")
@RequestMapping("/api")
class Api {
    record User(String id, String name, boolean operator) {}
    private static final Map<String, User> USERS = Map.of(
            "anna",new User("anna","Анна Волкова",false),
            "ivan",new User("ivan","Иван Орлов",false),
            "operator",new User("operator","Олег Соколов",true));
    private final Tasks tasks;
    private final JdbcTemplate db;

    Api(Tasks tasks, JdbcTemplate db) {
        this.tasks = tasks;
        this.db = db;
    }

    @PostMapping(value="/demo/{id}", headers="X-Hub=1")
    User login(@PathVariable String id, HttpServletRequest request) {
        if (!USERS.containsKey(id)) throw new ResponseStatusException(HttpStatus.BAD_REQUEST);
        var previous = request.getSession(false);
        if (previous!=null) previous.invalidate();
        request.getSession().setAttribute("account",id);
        return USERS.get(id);
    }

    // A profile switch in another tab must not silently change the author of an open form.
    @ModelAttribute
    void verifyViewer(@RequestHeader(value="X-Viewer",required=false) String viewer,
                      HttpServletRequest request) {
        if (viewer==null) return;
        var session=request.getSession(false);
        if (session==null || !viewer.equals(session.getAttribute("account")))
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED);
    }

    @GetMapping("/me")
    User current(HttpSession session) {
        var id = session.getAttribute("account");
        if (id==null) throw new ResponseStatusException(HttpStatus.UNAUTHORIZED);
        return USERS.get(id);
    }

    @PostMapping(value="/tasks", headers="X-Hub=1")
    Object create(HttpSession session, @RequestHeader("Idempotency-Key") UUID key,
                  @RequestHeader(value="X-Correction-Of",required=false) UUID correctionOf,
                  @RequestBody Peer.Request body) {
        var user = current(session);
        if (user.operator()) throw new ResponseStatusException(HttpStatus.FORBIDDEN);
        return Map.of("id",tasks.create(user.id(),key,body,correctionOf));
    }

    @GetMapping("/submissions/{key}")
    Object submission(HttpSession session, @PathVariable UUID key) {
        User user = current(session);
        if (user.operator()) throw new ResponseStatusException(HttpStatus.FORBIDDEN);
        return db.queryForList("select id from tasks where owner_id=? and request_key=?",user.id(),key)
                .stream().findFirst().orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND));
    }

    @GetMapping("/tasks")
    Object list(HttpSession session) {
        var user = current(session);
        return db.queryForList("""
                select id,title,status,created_at,document_number,issued_at from tasks
                where owner_id=? or ? order by created_at desc limit 100
                """,user.id(),user.operator());
    }

    @GetMapping("/register")
    @Transactional(readOnly=true,isolation=Isolation.REPEATABLE_READ)
    public Object register(HttpSession session, @RequestParam String scope,
                    @RequestParam(defaultValue="") String q, @RequestParam(defaultValue="1") int page,
                    @RequestParam(required=false) LocalDate from, @RequestParam(required=false) LocalDate to) {
        User user = current(session);
        boolean report = scope.equals("report");
        boolean queue = scope.equals("active") || scope.equals("deferred");
        if (queue && !user.operator()) throw new ResponseStatusException(HttpStatus.FORBIDDEN);
        if (!Set.of("all","active","deferred","report").contains(scope) || page<1 || q.length()>200 ||
                (report && (from==null || to==null || from.isAfter(to)))) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST);
        }
        var params = new java.util.ArrayList<Object>();
        String where = " from task_overview where true";
        if (!user.operator()) {
            where+=" and owner_id=?";
            params.add(user.id());
        }
        if (queue) {
            where+=" and problem is not null and deferred=?";
            params.add(scope.equals("deferred"));
        }
        if (report) {
            where+=" and status='ISSUED' and (issued_at at time zone 'UTC')::date between ? and ?";
            params.add(from);
            params.add(to);
        }
        int total = db.queryForObject("select count(*)"+where,Integer.class,params.toArray());
        if (!q.isBlank()) {
            where+=" and strpos(lower(title||' '||coalesce(document_number::text,'')||' '||id::text),lower(?))>0";
            params.add(q.strip());
        }
        int matches = q.isBlank() ? total : db.queryForObject("select count(*)"+where,Integer.class,params.toArray());
        int actual = Math.min(page,Math.max(1,(matches+19)/20));
        String sort = report ? "issued_at desc" : queue ?
                (scope.equals("active") ? "created_at" : "deferred_until") : "created_at desc";
        params.add((actual-1)*20);
        var rows = db.queryForList("""
                select id,title,status,created_at,document_number,issued_at,discrepancy,
                    exists(select 1 from tasks child where child.correction_of=task_overview.id) corrected,
                """ + (user.operator() ? "problem,deferred,deferred_until" : "rejection") + where
                + " order by "+sort+",id limit 20 offset ?",params.toArray());
        var counts = user.operator() ? db.queryForMap("""
                select count(*) filter(where not deferred) active,count(*) filter(where deferred) deferred
                from task_overview where problem is not null
                """) : Map.of();
        return Map.of("rows",rows,"total",total,"matches",matches,"page",actual,"counts",counts,
                "generated",java.time.Instant.now());
    }

    @GetMapping("/tasks/{id}")
    @Transactional(readOnly=true,isolation=Isolation.REPEATABLE_READ)
    public Object detail(HttpSession session, @PathVariable UUID id) {
        var user = current(session);
        String fields = user.operator()
                ? "failures,discrepancy,next_at,revision,problem,deferred,deferred_until,defer_reason,null::text as content"
                : "content,discrepancy,failures,next_at";
        var rows = db.queryForList("""
                select id,title,status,created_at,document_number,issued_at,rejection,correction_of,
                """+fields+" from task_overview where id=? and (owner_id=? or ?)",id,user.id(),user.operator());
        if (rows.isEmpty()) throw new ResponseStatusException(HttpStatus.NOT_FOUND);
        var task = rows.get(0);
        String columns = user.operator() ? ",actor,correlation_id,external_version,note,deadline,source"
                + ",prior_status,prior_number,prior_issued_at,incoming_status,incoming_number,incoming_issued_at,incoming_event" : "";
        task.put("events",db.queryForList("select kind,at"+columns+" from history where task_id=? order by id",id));
        task.put("corrections",db.queryForList("""
                select id,title,status,document_number from tasks where correction_of=? order by created_at desc
                """,id));
        return task;
    }

    @PostMapping(value="/tasks/{id}/retry", headers="X-Hub=1")
    Object retry(HttpSession session, @PathVariable UUID id) {
        User user = current(session);
        if (!user.operator()) throw new ResponseStatusException(HttpStatus.FORBIDDEN);
        return Map.of("outcome", tasks.expedite(id,user.id()));
    }

    record Deferral(int minutes, String reason, Long revision) {}

    @PostMapping(value="/tasks/{id}/defer",headers="X-Hub=1")
    Object defer(HttpSession session,@PathVariable UUID id,@RequestBody Deferral request) {
        User user=current(session);
        if (!user.operator()) throw new ResponseStatusException(HttpStatus.FORBIDDEN);
        tasks.defer(id,request.minutes(),request.reason(),request.revision(),user.id());
        return Map.of("outcome","DEFERRED");
    }

    @GetMapping("/report")
    Object report(HttpSession session, @RequestParam LocalDate from, @RequestParam LocalDate to) {
        var user = current(session);
        if (from.isAfter(to)) throw new ResponseStatusException(HttpStatus.BAD_REQUEST);
        return db.queryForList("""
                select id,title,document_number,issued_at from tasks
                where status='ISSUED' and (owner_id=? or ?)
                and (issued_at at time zone 'UTC')::date between ? and ?
                order by issued_at desc
                """,user.id(),user.operator(),from,to);
    }
}
