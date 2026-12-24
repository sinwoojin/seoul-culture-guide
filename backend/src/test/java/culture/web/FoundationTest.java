package culture.web;

import java.time.LocalDate;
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
