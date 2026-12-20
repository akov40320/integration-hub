package local.hub;

import java.time.Instant;
import java.util.UUID;
import java.util.concurrent.*;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;
import org.testcontainers.containers.PostgreSQLContainer;
import static org.junit.jupiter.api.Assertions.*;

class TasksTest {
    @Test
    void concurrentCreationAndEarlyCallback() throws Exception {
        try (var pg = new PostgreSQLContainer<>("postgres:16-alpine")) {
            pg.start();
            var ds = new DriverManagerDataSource(pg.getJdbcUrl(),pg.getUsername(),pg.getPassword());
            Flyway.configure().dataSource(ds).locations("classpath:migrations/hub").load().migrate();
            var db = new JdbcTemplate(ds);
            var tx = new TransactionTemplate(new DataSourceTransactionManager(ds));
            var tasks = new Tasks(db);
            var key = UUID.randomUUID();
            var content = new Peer.Request("Запрос","Проверка");
            var gate = new CyclicBarrier(2);
            Callable<UUID> submit = () -> {
                gate.await(5,TimeUnit.SECONDS);
                return tx.execute(s -> tasks.create("anna", key,content));
            };
            var pool = Executors.newFixedThreadPool(2);
            UUID id;
            try {
                var a = pool.submit(submit);
                var b = pool.submit(submit);
                id = a.get(10,TimeUnit.SECONDS);
                assertEquals(id,b.get(10,TimeUnit.SECONDS));
            } finally {
                pool.shutdownNow();
            }
            assertThrows(ResponseStatusException.class, () -> tx.execute(s ->
                    tasks.create("anna",key,new Peer.Request("Другое","Проверка"))));
            assertNotEquals(id,tx.execute(s -> tasks.create("anna",UUID.randomUUID(),content)));
            var done = new Peer.Result(id,2,1001L,Instant.parse("2026-01-02T03:04:05Z"),UUID.randomUUID());
            tx.executeWithoutResult(s -> tasks.apply(done,"CALLBACK",done.eventId()));
            tx.executeWithoutResult(s -> tasks.apply(done,"CALLBACK",done.eventId()));
            tx.executeWithoutResult(s -> tasks.apply(new Peer.Result(id,1,null,null,null),"SEND",key));
            assertEquals(1,db.queryForObject("""
                    select count(*) from tasks where status='ISSUED' and document_number=1001
                    and next_action is null and next_at is null
                    """,Integer.class));
        }
    }
}
