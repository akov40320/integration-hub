package local.hub;

import java.time.Instant;
import java.util.UUID;
import java.util.concurrent.*;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.PostgreSQLContainer;

import static org.junit.jupiter.api.Assertions.*;

@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class RecoveryTest {
    private final PostgreSQLContainer<?> pg = new PostgreSQLContainer<>("postgres:16-alpine");
    private JdbcTemplate db;
    private TransactionTemplate tx;
    private Tasks tasks;
    private UUID id;
    private Peer.Result issued;

    @BeforeAll
    void start() {
        pg.start();
        var ds = new DriverManagerDataSource(pg.getJdbcUrl(),pg.getUsername(),pg.getPassword());
        Flyway.configure().dataSource(ds).locations("classpath:migrations/hub").load().migrate();
        db = new JdbcTemplate(ds);
        tx = new TransactionTemplate(new DataSourceTransactionManager(ds));
        tasks = new Tasks(db);
    }

    @AfterAll
    void stop() { pg.close(); }

    @BeforeEach
    void setup() {
        db.execute("truncate tasks cascade");
        id = tx.execute(s -> tasks.create("anna",UUID.randomUUID(),new Peer.Request("Акт","Текст")));
        issued = new Peer.Result(id,2,1001L,Instant.parse("2026-01-02T03:04:05.123456Z"),UUID.randomUUID());
    }

    private Tasks.Work take() { return tx.execute(s -> tasks.take()); }

    private void callback(Peer.Result result) {
        tx.executeWithoutResult(s -> tasks.apply(result,"CALLBACK",result.eventId()));
    }

    private void assertOne() {
        assertEquals(1,db.queryForObject("""
                select count(*) from tasks where status='ISSUED' and document_number=1001
                and next_action is null and active_attempt is null and failures=0 and not discrepancy
                """,Integer.class));
        assertEquals(1,db.queryForObject("select count(*) from received_results",Integer.class));
    }

    @Test
    void restartBeforeFirstSendPreservesWorkAndHistory() {
        tasks = new Tasks(db);
        Tasks.Work work = take();
        assertEquals(id,work.id());
        assertEquals("SEND",work.action());
        assertEquals("Текст",work.body().content());
        assertEquals(2,db.queryForObject("select count(*) from history where task_id=?",Integer.class,id));
    }

    @Test
    void activeCheckCannotUndoEarlyCallbackOrClaimAnotherWorkersSuccess() {
        var send = take();
        callback(issued);
        tx.executeWithoutResult(s -> tasks.failed(send,"UNCONFIRMED"));
        assertOne();
        UUID other = tx.execute(s -> tasks.create("ivan",UUID.randomUUID(),new Peer.Request("Акт","Другой")));
        callback(new Peer.Result(other,2,1002L,issued.issuedAt(),issued.eventId()));
        assertTrue(db.queryForObject("""
                select discrepancy and document_number is null and next_action='CHECK'
                from tasks where id=?
                """, Boolean.class,other));
        assertEquals(1,db.queryForObject("select count(*) from received_results",Integer.class));
    }

    @Test
    void expiredLeaseFencesLateSuccessAndLateFailure() {
        var first = take();
        assertEquals("SEND",first.action());
        assertNull(take());
        assertEquals("BUSY",tx.execute(s -> tasks.expedite(id,"operator")));
        db.update("update tasks set locked_until=now()-interval '1 second'");
        var second = take();
        assertEquals("CHECK",second.action());
        assertNotEquals(first.attempt(),second.attempt());
        tx.executeWithoutResult(s -> tasks.apply(issued,"SEND",first.attempt()));
        tx.executeWithoutResult(s -> tasks.failed(first,"UNCONFIRMED"));
        assertEquals(second.attempt(),db.queryForObject("select active_attempt from tasks",UUID.class));
        assertEquals(0,db.queryForObject("select count(*) from received_results",Integer.class));
        tx.executeWithoutResult(s -> tasks.apply(issued,"CHECK",second.attempt()));
        assertOne();
    }

    @Test
    void callbackAndCheckCommitOnceInBothOrders() {
        for (boolean first : new boolean[]{true,false}) {
            if (!first) setup();
            tx.executeWithoutResult(s -> tasks.expedite(id,"operator"));
            var work = take();
            if (first) callback(issued);
            tx.executeWithoutResult(s -> tasks.apply(issued,"CHECK",work.attempt()));
            callback(issued);
            callback(new Peer.Result(id,1,null,null,UUID.randomUUID()));
            tx.executeWithoutResult(s -> tasks.failed(work,"ABSENT"));
            assertEquals("FINISHED",tx.execute(s -> tasks.expedite(id,"operator")));
            assertNull(take());
            assertOne();
        }
    }

    @RepeatedTest(5)
    void concurrentOperatorAndSchedulerShareOneCheck() throws Exception {
        var first = take();
        tx.executeWithoutResult(s -> tasks.failed(first,"UNCONFIRMED"));
        assertNull(take());
        db.update("update tasks set next_at=now()");
        var acquired = new java.util.concurrent.atomic.AtomicReference<Tasks.Work>();
        race(() -> tx.executeWithoutResult(s -> tasks.expedite(id,"operator")),() -> acquired.set(take()));
        // SKIP LOCKED may defer the first poll while the manual transaction owns the row.
        var only = acquired.get()==null ? take() : acquired.get();
        assertNotNull(only);
        assertEquals("CHECK",only.action());
        assertNull(take());
        UUID token = db.queryForObject("select active_attempt from tasks",UUID.class);
        assertEquals(only.attempt(),token);
        assertEquals(1,db.queryForObject("select count(*) from history where kind='CHECK'",Integer.class));
        race(() -> callback(issued),() -> tx.executeWithoutResult(s -> tasks.apply(issued,"CHECK",token)));
        assertOne();
    }

    private void race(Runnable a, Runnable b) throws Exception {
        var gate = new CyclicBarrier(2);
        var pool = Executors.newFixedThreadPool(2);
        try {
            var futures = java.util.stream.Stream.of(a,b).map(job -> pool.submit(() -> {
                gate.await(5,TimeUnit.SECONDS);
                job.run();
                return true;
            })).toList();
            for (var future : futures) future.get(10,TimeUnit.SECONDS);
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void conflictRequiresAuthoritativeReadWithoutSecondIssue() {
        callback(issued);
        callback(new Peer.Result(id,2,1002L,issued.issuedAt(),issued.eventId()));
        callback(issued);
        assertEquals(1001L,db.queryForObject("select document_number from tasks",Long.class));
        var check = take();
        assertEquals("CHECK",check.action());
        tx.executeWithoutResult(s -> tasks.apply(issued,"CHECK",check.attempt()));
        assertOne();
    }

    @Test
    void onlyVerifiedAbsenceBeforeAcceptanceEnablesResend() {
        var send = take();
        tx.executeWithoutResult(s -> tasks.failed(send,"UNCONFIRMED"));
        assertTrue(db.queryForObject("select next_at>now() and failures=1 from tasks",Boolean.class));
        tx.executeWithoutResult(s -> tasks.expedite(id,"operator"));
        var lookup = take();
        tx.executeWithoutResult(s -> tasks.failed(lookup,"ABSENT"));
        var retry = take();
        assertEquals(send.id(),retry.id());
        assertEquals("SEND",retry.action());
        tx.executeWithoutResult(s -> tasks.apply(new Peer.Result(id,1,null,null,null),"SEND",retry.attempt()));
        tx.executeWithoutResult(s -> tasks.expedite(id,"operator"));
        var next = take();
        tx.executeWithoutResult(s -> tasks.failed(next,"ABSENT"));
        assertTrue(db.queryForObject("select discrepancy and next_action='CHECK' from tasks",Boolean.class));
    }

    @Test
    void retryDelayIsBoundedEvenAfterLongOutage() {
        int previous = 0;
        for (int step : new int[]{0,1,2,3,4,5,6,500}) {
            int delay = Retry.delay(step);
            assertTrue(delay >= previous && delay<=300);
            previous = delay;
        }
    }
}
