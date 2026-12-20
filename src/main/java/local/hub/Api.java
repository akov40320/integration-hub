package local.hub;

import java.time.LocalDate;
import java.util.Map;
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

    @GetMapping("/me")
    User current(HttpSession session) {
        var id = session.getAttribute("account");
        if (id==null) throw new ResponseStatusException(HttpStatus.UNAUTHORIZED);
        return USERS.get(id);
    }

    @PostMapping(value="/tasks", headers="X-Hub=1")
    Object create(HttpSession session, @RequestHeader("Idempotency-Key") UUID key,
                  @RequestBody Peer.Request body) {
        var user = current(session);
        if (user.operator()) throw new ResponseStatusException(HttpStatus.FORBIDDEN);
        return Map.of("id",tasks.create(user.id(),key,body));
    }

    @GetMapping("/tasks")
    Object list(HttpSession session) {
        var user = current(session);
        return db.queryForList("""
                select id,title,status,created_at,document_number,issued_at from tasks
                where owner_id=? or ? order by created_at desc limit 100
                """,user.id(),user.operator());
    }

    @GetMapping("/tasks/{id}")
    Object detail(HttpSession session, @PathVariable UUID id) {
        var user = current(session);
        var rows = db.queryForList("""
                select id,title,status,created_at,document_number,issued_at,failures,discrepancy,next_at,
                       case when owner_id=? then content end as content
                from tasks where id=? and (owner_id=? or ?)
                """,user.id(),id,user.id(),user.operator());
        if (rows.isEmpty()) throw new ResponseStatusException(HttpStatus.NOT_FOUND);
        var task = rows.get(0);
        task.put("events",db.queryForList("""
                select kind,at,actor,correlation_id,external_version from history where task_id=? order by id
                """,id));
        return task;
    }

    @PostMapping(value="/tasks/{id}/retry", headers="X-Hub=1")
    Object retry(HttpSession session, @PathVariable UUID id) {
        User user = current(session);
        if (!user.operator()) throw new ResponseStatusException(HttpStatus.FORBIDDEN);
        return Map.of("outcome", tasks.expedite(id,user.id()));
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
