package culture.web;

import java.time.Clock;
import java.time.Duration;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.jdbc.core.JdbcTemplate;
import static org.junit.jupiter.api.Assertions.*;

class LiveSyncTest {
    static final Clock CLOCK = Clock.fixed(LocalFixtureApplication.TODAY, CultureApplication.SEOUL);

    @Test
    void ownerTimesOutDiscardsLateDataAndReleasesPhysicalLock() throws Exception {
        try (var database = LocalFixtureDatabase.open()) {
            LocalFixtureApplication.seed(database);
            var jdbc = new JdbcTemplate(database.dataSource());
            var before = jdbc.queryForList("SELECT * FROM source_snapshot WHERE source='seoul'");
            var baseline = jdbc.queryForList("SELECT * FROM culture_event WHERE source='seoul' ORDER BY source_id");
            var entered = new CountDownLatch(1);
            var finished = new CountDownLatch(1);
            var allowLate = new CountDownLatch(1);
            var runner = new SyncRun(deadline -> database.dataSource().getConnection(), CLOCK);
            var executor = java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor();
            try {
                var attempt = executor.submit(() -> runner.run("seoul", Duration.ofSeconds(2), deadline -> {
                    entered.countDown();
                    try { allowLate.await(); } catch (InterruptedException ignored) { allowLate.await(); }
                    finished.countDown();
                    return new SyncRun.Batch(null, null, List.of(changed("늦은 결과")));
                }));
                assertTrue(entered.await(5, TimeUnit.SECONDS));
                var contender = runner.run("seoul", Duration.ofSeconds(5), deadline -> fail("잠금 경합에서 HTTP 호출"));
                assertEquals(SyncRun.Status.BUSY, contender.status());
                var result = attempt.get(5, TimeUnit.SECONDS);
                assertEquals(SyncRun.Status.TIMED_OUT, result.status());
                assertEquals(1, finished.getCount());
                try (var connection = database.dataSource().getConnection()) {
                    assertTrue(SyncRun.advisory(connection, SyncRun.lockId("seoul"), true));
                }
                allowLate.countDown();
                assertTrue(finished.await(3, TimeUnit.SECONDS));
                assertEquals(before, jdbc.queryForList("SELECT * FROM source_snapshot WHERE source='seoul'"));
                assertEquals(baseline, jdbc.queryForList("SELECT * FROM culture_event WHERE source='seoul' ORDER BY source_id"));
                assertEquals(0, receiptCount(jdbc, result));
            } finally {
                allowLate.countDown();
                executor.shutdownNow();
            }
        }
    }

    @ParameterizedTest
    @EnumSource(CommitWire.Fault.class)
    void wireFaultsResolveExactAttemptAndNeverResendCommit(CommitWire.Fault fault) throws Exception {
        try (var database = LocalFixtureDatabase.open();
             var wire = new CommitWire(database.port(), fault)) {
            LocalFixtureApplication.seed(database);
            var jdbc = new JdbcTemplate(database.dataSource());
            var opens = new AtomicInteger();
            var normal = new SyncRun(deadline -> database.dataSource().getConnection(), CLOCK);
            var sync = new SyncRun(deadline -> {
                if (opens.getAndIncrement() == 0) return wire.connect();
                // Force the next successful transaction to finish before the old receipt lookup.
                var next = normal.run("seoul", Duration.ofSeconds(4),
                    time -> new SyncRun.Batch(null, null, List.of(changed("후속 실행"))));
                assertEquals(SyncRun.Status.COMMITTED, next.status());
                return database.dataSource().getConnection();
            }, CLOCK);
            var result = assertTimeout(Duration.ofSeconds(16), () -> sync.run("seoul", Duration.ofSeconds(9),
                d -> new SyncRun.Batch(null, null, List.of(changed("응답 유실 실행")))));
            assertEquals(1, wire.commits(), result.toString());
            assertEquals(fault == CommitWire.Fault.BEFORE ? SyncRun.Status.UNKNOWN : SyncRun.Status.COMMITTED, result.status());
            assertEquals(fault == CommitWire.Fault.BEFORE ? 0 : 1, receiptCount(jdbc, result));
            assertEquals(fault == CommitWire.Fault.UNLOCK ? 1 : 2, opens.get());
            assertEquals(fault == CommitWire.Fault.UNLOCK ? "응답 유실 실행" : "후속 실행",
                jdbc.queryForObject("SELECT title FROM culture_event WHERE source='seoul' AND source_id='900001'", String.class));
            try (var connection = database.dataSource().getConnection()) {
                assertTrue(SyncRun.advisory(connection, SyncRun.lockId("seoul"), true));
            }
        }
    }

    @Test
    void expiryDuringWriteRollsBackAndUnlocks() throws Exception {
        try (var database = LocalFixtureDatabase.open()) {
            LocalFixtureApplication.seed(database);
            var jdbc = new JdbcTemplate(database.dataSource());
            var before = jdbc.queryForList("SELECT * FROM source_snapshot WHERE source='seoul'");
            jdbc.execute("""
                CREATE FUNCTION delay_snapshot() RETURNS trigger LANGUAGE plpgsql AS $$
                BEGIN PERFORM pg_sleep(6); RETURN NEW; END $$;
                CREATE TRIGGER delay_snapshot BEFORE INSERT OR UPDATE ON source_snapshot
                    FOR EACH ROW EXECUTE FUNCTION delay_snapshot()
                """);
            var runner = new SyncRun(deadline -> database.dataSource().getConnection(), CLOCK);
            var result = assertTimeout(Duration.ofSeconds(8), () -> runner.run("seoul", Duration.ofSeconds(2),
                deadline -> new SyncRun.Batch(null, null, List.of(changed("트랜잭션 지연")))));
            assertEquals(SyncRun.Status.TIMED_OUT, result.status());
            assertEquals(before, jdbc.queryForList("SELECT * FROM source_snapshot WHERE source='seoul'"));
            assertEquals("샘플 주말 전시", jdbc.queryForObject(
                "SELECT title FROM culture_event WHERE source='seoul' AND source_id='900001'", String.class));
            assertEquals(0, receiptCount(jdbc, result));
            try (var connection = database.dataSource().getConnection()) {
                assertTrue(SyncRun.advisory(connection, SyncRun.lockId("seoul"), true));
            }
        }
    }

    @Test
    void upstreamPagesValidateAndShortKopisPageMustEndWithEmptyEnvelope() throws Exception {
        var deadline = new SyncRun.Deadline(Duration.ofSeconds(5));
        assertEquals(2, LiveSources.seoul((path, time) -> {
            assertEquals("1/1000/", path);
            return LocalFixtureApplication.SEOUL_BODY;
        }, deadline).rows().size());
        var from = LocalDate.parse("2026-12-26");
        var to = from.plusDays(1);
        String first = "<dbs>" + LocalFixtureApplication.KOPIS_FIRST + "</dbs>";
        var calls = new AtomicInteger();
        var result = LiveSources.kopis((path, time) -> {
            calls.incrementAndGet();
            if (path.endsWith("&cpage=2")) return "<dbs/>";
            return first;
        }, from, to, deadline);
        assertEquals(3, calls.get());
        assertEquals(1, result.rows().size());
        assertThrows(IllegalArgumentException.class,
            () -> LiveSources.kopis((path, time) -> first, from, to, deadline));
        assertThrows(IllegalArgumentException.class, () -> LiveSources.configured("seoul", Map.of(
            "SEOUL_SYNC_ENABLED", "true", "SEOUL_API_KEY", "placeholder",
            "SEOUL_API_BASE_URL", "http://openapi.seoul.go.kr:8088"), CLOCK));
    }

    private static FixtureInput.Row changed(String title) {
        var row = FixtureInput.seoul(LocalFixtureApplication.SEOUL_BODY).rows().getFirst();
        var old = row.event();
        return new FixtureInput.Row(new EventApi.Event(old.source(), old.id(), title, old.category(), old.district(),
            old.venue(), old.startDate(), old.endDate(), old.scheduleText(), old.sourceUrl(), true), row.links());
    }

    private static Integer receiptCount(JdbcTemplate jdbc, SyncRun.Result result) {
        return jdbc.queryForObject("SELECT count(*) FROM sync_commit_receipt WHERE source='seoul' AND attempt_id=?",
            Integer.class, result.attempt());
    }
}
