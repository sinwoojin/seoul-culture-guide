package culture.web;

import java.time.LocalDate;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import static org.junit.jupiter.api.Assertions.*;

class FoundationTest {
    @Test
    void schedulesDistinguishWednesdayAndWeekend() {
        var seoul = FixtureInput.seoul(LocalFixtureApplication.SEOUL_BODY).rows().getLast().event();
        var saturday = LocalDate.parse("2026-12-26");
        var wednesday = LocalDate.parse("2026-12-23");
        assertTrue(Schedule.days(seoul.scheduleText(), saturday, saturday.plusDays(1)).isEmpty());
        assertEquals(List.of("19:30"), Schedule.days(seoul.scheduleText(), wednesday, wednesday).getFirst().times());
        assertEquals(List.of("18:30"), Schedule.days("수요일(18:30)", wednesday, wednesday).getFirst().times());
    }

    @Test
    void commaSeparatedShowtimesPreserveDayBoundaries() {
        var wednesday = LocalDate.parse("2026-12-23");
        var saturday = LocalDate.parse("2026-12-26");
        assertEquals(List.of("14:00", "19:30"),
            Schedule.days("수요일 14:00, 19:30", wednesday, wednesday).getFirst().times());
        assertEquals(List.of("14:00", "19:30"),
            Schedule.days("수요일(14:00, 19:30)", wednesday, wednesday).getFirst().times());
        var weekend = Schedule.days("토요일 19:00, 일요일 14:00, 19:00", saturday, saturday.plusDays(1));
        assertEquals(List.of("19:00"), weekend.getFirst().times());
        assertEquals(List.of("14:00", "19:00"), weekend.getLast().times());
        var closure = Schedule.days("수요일 14:00, 19:30, 목요일 휴관", wednesday, wednesday.plusDays(1));
        assertEquals(1, closure.size());
        assertEquals(List.of("14:00", "19:30"), closure.getFirst().times());
    }

    @Test
    void blocksInjectedDatabaseSettings() {
        for (String key : List.of("SPRING_APPLICATION_JSON", "SPRING_CONFIG_IMPORT", "JDBC_DATABASE_URL")) {
            assertThrows(IllegalArgumentException.class,
                () -> LocalFixtureApplication.guard(Map.of(key, "sentinel"), Set.of(), new String[0]));
        }
        assertThrows(IllegalArgumentException.class,
            () -> LocalFixtureApplication.guard(Map.of(), Set.of("spring.datasource.url"), new String[0]));
        assertThrows(IllegalArgumentException.class,
            () -> LocalFixtureApplication.guard(Map.of(), Set.of(), new String[]{"--spring.flyway.url=sentinel"}));
        assertDoesNotThrow(() -> LocalFixtureApplication.guard(Map.of(), Set.of(), new String[0]));
    }

    @Test
    void genreAndLinkNormalizationAreExact() {
        assertEquals("music", FixtureInput.category("kopis", "서양음악(클래식)"));
        assertEquals("music", FixtureInput.category("kopis", "한국음악(국악)"));
        assertEquals("dance", FixtureInput.category("kopis", "무용(서양/한국무용)"));
        assertEquals("other", FixtureInput.category("kopis", "서양음악"));
        assertEquals(LinkKey.parse("https://nol.yanolja.com/ticket/products/24018594", true),
            LinkKey.parse("http://ticket.interpark.com/Ticket/Goods/GoodsInfo.asp?GoodsCode=24018594", false));
    }

    @Test
    void unicodeLinkKeysMatchAsciiAndStillRejectAmbiguousAuthorities() {
        String unicode = "www.예매테스트.invalid";
        String ascii = java.net.IDN.toASCII(unicode);
        assertEquals(LinkKey.parse("https://" + ascii + "/test", true),
            LinkKey.parse("https://" + unicode + "/test", true));
        assertThrows(IllegalArgumentException.class, () -> LinkKey.parse("https://user@" + unicode + "/test", true));
        assertThrows(IllegalArgumentException.class, () -> LinkKey.parse("https://" + unicode + ":99999/test", true));
        assertThrows(IllegalArgumentException.class, () -> LinkKey.parse("http://" + unicode + "/test", true));
    }

    @Test
    void singleDateBareTimeDoesNotImplyRecurringSchedule() {
        var saturday = LocalDate.parse("2026-12-26");
        assertEquals(List.of("15:30"), Schedule.eventDays("15:30", saturday, saturday, saturday, saturday).getFirst().times());
        assertEquals("checkOfficial", Schedule.eventDays("15:30", saturday, saturday.plusDays(1), saturday, saturday).getFirst().status());
        assertEquals("checkOfficial", Schedule.eventDays("12:00~19:00", saturday, saturday, saturday, saturday).getFirst().status());
    }

    @Test
    void expiredLinkAndCoverageDistinguishUnknownFromNoOccurrence() throws Exception {
        try (var database = LocalFixtureDatabase.open()) {
            var jdbc = new JdbcTemplate(database.dataSource());
            var sat = LocalDate.parse("2026-12-26");
            var sun = sat.plusDays(1);
            var row = new FixtureInput.Row(new EventApi.Event("kopis", "PF123", "가상 공연", "concert",
                null, "공연장", sun, sun, "일요일(15:00)", null, true), List.of());
            try (var c = database.dataSource().getConnection()) {
                c.setAutoCommit(false);
                new SnapshotWriter().store(c, "kopis", UUID.randomUUID(), LocalFixtureApplication.TODAY, sat, sat, false, List.of(row));
                c.commit();
            }
            var api = new EventApi(jdbc, Clock.fixed(sat.atStartOfDay(CultureApplication.SEOUL).toInstant(), CultureApplication.SEOUL));
            var partial = (EventApi.EventView) ((Map<?, ?>)api.detail("kopis", "PF123", sat.toString(), sun.toString()).getBody()).get("event");
            assertEquals("notCollected", partial.occurrenceStatus());
            jdbc.update("UPDATE source_snapshot SET coverage_to=? WHERE source='kopis'", sun);
            var sunday = new EventApi(jdbc, Clock.fixed(sun.atStartOfDay(CultureApplication.SEOUL).toInstant(), CultureApplication.SEOUL));
            var remaining = (EventApi.EventView)((Map<?, ?>)sunday.detail("kopis", "PF123", sat.toString(), sun.toString()).getBody()).get("event");
            assertEquals("confirmed", remaining.occurrenceStatus());
            assertEquals(List.of("15:00"), remaining.occurrenceDays().getFirst().times());
            assertThrows(EventApi.ExpiredDate.class, () -> sunday.list(sat.toString(), sun.toString(), null, null));
        }
    }

    @Test
    void snapshotFreshnessUsesSeoulDailyDeadline() throws Exception {
        try (var database = LocalFixtureDatabase.open()) {
            LocalFixtureApplication.seed(database);
            var jdbc = new JdbcTemplate(database.dataSource());
            jdbc.update("UPDATE source_snapshot SET stale=false WHERE source='seoul'");
            for (String at : List.of("2026-12-22T19:19:59Z", "2026-12-22T19:20:00Z")) {
                var api = new EventApi(jdbc, Clock.fixed(Instant.parse(at), CultureApplication.SEOUL));
                var sources = (Map<?, ?>)((Map<?, ?>)api.list(null,null,null,null)).get("sources");
                assertEquals(at.endsWith("59Z") ? "ready" : "stale", ((EventApi.SourceStatus)sources.get("seoul")).status());
            }
        }
    }

    @Test
    void collectionBudgetReadsSpringConfiguration() {
        try (var context = new org.springframework.context.annotation.AnnotationConfigApplicationContext()) {
            context.getEnvironment().getPropertySources().addFirst(new org.springframework.core.env.MapPropertySource(
                "test-budget", Map.of("culture.sync.collection-budget-minutes", "35")));
            context.register(CollectionBudget.class);
            context.refresh();
            assertEquals(java.time.Duration.ofMinutes(35), context.getBean(CollectionBudget.class).duration());
        }
    }

    @Test
    void configuredCollectionBudgetChangesFreshnessBoundary() throws Exception {
        try (var database = LocalFixtureDatabase.open()) {
            LocalFixtureApplication.seed(database);
            var jdbc = new JdbcTemplate(database.dataSource());
            jdbc.update("UPDATE source_snapshot SET stale=false WHERE source='seoul'");
            var budget = new CollectionBudget(35);
            for (String at : List.of("2026-12-22T19:34:59Z", "2026-12-22T19:35:00Z")) {
                var api = new EventApi(jdbc, Clock.fixed(Instant.parse(at), CultureApplication.SEOUL), budget);
                var sources = (Map<?, ?>)((Map<?, ?>)api.list(null, null, null, null)).get("sources");
                assertEquals(at.endsWith("59Z") ? "ready" : "stale", ((EventApi.SourceStatus)sources.get("seoul")).status());
            }
            assertThrows(IllegalArgumentException.class, () -> new CollectionBudget(0));
            assertThrows(IllegalArgumentException.class, () -> new CollectionBudget(1440));
        }
    }

    @Test
    void collectionBudgetCrossingMidnightHonorsPreviousDeadline() throws Exception {
        try (var database = LocalFixtureDatabase.open()) {
            LocalFixtureApplication.seed(database);
            var jdbc = new JdbcTemplate(database.dataSource());
            jdbc.update("UPDATE source_snapshot SET stale=false, last_success_at=? WHERE source='seoul'",
                java.sql.Timestamp.from(Instant.parse("2026-12-26T20:00:00Z")));
            for (long minutes : List.of(1201L, 1380L, 1439L)) {
                var budget = new CollectionBudget(minutes);
                var deadline = Instant.parse("2026-12-27T19:00:00Z").plus(budget.duration());
                for (Instant at : List.of(deadline.minusSeconds(1), deadline)) {
                    var api = new EventApi(jdbc, Clock.fixed(at, CultureApplication.SEOUL), budget);
                    var sources = (Map<?, ?>)((Map<?, ?>)api.list(null, null, null, null)).get("sources");
                    assertEquals(at.isBefore(deadline) ? "ready" : "stale",
                        ((EventApi.SourceStatus)sources.get("seoul")).status(), "budget=" + minutes + ", at=" + at);
                }
            }
        }
    }

    @Test
    void repeatSeedAndReceiptsStayIndependentOfNextSnapshot() throws Exception {
        try (var database = LocalFixtureDatabase.open()) {
            LocalFixtureApplication.seed(database);
            LocalFixtureApplication.seed(database);
            var jdbc = new JdbcTemplate(database.dataSource());
            assertEquals(4, jdbc.queryForObject("SELECT count(*) FROM culture_event", Integer.class));
            var receipts = jdbc.query("SELECT attempt_id FROM sync_commit_receipt WHERE source='seoul'",
                (row, index) -> row.getObject(1, UUID.class));
            assertEquals(2, receipts.size());
            try (var connection = database.dataSource().getConnection()) {
                var writer = new SnapshotWriter();
                assertTrue(writer.hasReceipt(connection, "seoul", receipts.getFirst()));
                assertFalse(writer.hasReceipt(connection, "seoul", UUID.randomUUID()));
            }
        }
    }
}
