package culture.web;

import java.sql.Connection;
import java.sql.SQLException;
import java.time.Instant;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;

final class SnapshotWriter {
    void store(Connection connection, String source, UUID attemptId, Instant now, LocalDate from, LocalDate to,
               boolean stale, List<FixtureInput.Row> rows) throws SQLException {
        try (var hide = connection.prepareStatement("UPDATE culture_event SET listed = false WHERE source = ?")) {
            hide.setString(1, source);
            hide.executeUpdate();
        }
        try (var event = connection.prepareStatement("""
            INSERT INTO culture_event VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, true)
            ON CONFLICT (source, source_id) DO UPDATE SET
                title=excluded.title, category=excluded.category, district=excluded.district, venue=excluded.venue,
                start_date=excluded.start_date, end_date=excluded.end_date, schedule_text=excluded.schedule_text,
                source_url=excluded.source_url, listed=true
            """);
             var deleteLinks = connection.prepareStatement("DELETE FROM event_link WHERE source = ? AND source_id = ?");
             var link = connection.prepareStatement("""
                 INSERT INTO event_link VALUES (?, ?, ?, ?, ?) ON CONFLICT DO NOTHING
                 """)) {
            for (FixtureInput.Row row : rows) {
                var e = row.event();
                event.setString(1, source);
                event.setString(2, e.id());
                event.setString(3, e.title());
                event.setString(4, e.category());
                event.setString(5, e.district());
                event.setString(6, e.venue());
                event.setObject(7, e.startDate());
                event.setObject(8, e.endDate());
                event.setString(9, e.scheduleText());
                event.setString(10, e.sourceUrl());
                event.executeUpdate();

                deleteLinks.setString(1, source);
                deleteLinks.setString(2, e.id());
                deleteLinks.executeUpdate();
                if (e.sourceUrl() != null) insertLink(link, source, e.id(), e.sourceUrl(), "공식 안내");
                for (var booking : row.links()) insertLink(link, source, e.id(), booking.url(), booking.name());
            }
        }
        var timestamp = OffsetDateTime.ofInstant(now, ZoneOffset.UTC);
        try (var state = connection.prepareStatement("""
            INSERT INTO source_snapshot VALUES (?, ?, ?, ?, ?)
            ON CONFLICT (source) DO UPDATE SET last_success_at=excluded.last_success_at,
                coverage_from=excluded.coverage_from, coverage_to=excluded.coverage_to, stale=excluded.stale
            """);
             var receipt = connection.prepareStatement("INSERT INTO sync_commit_receipt VALUES (?, ?, ?)")) {
            state.setString(1, source);
            state.setObject(2, timestamp);
            state.setObject(3, from);
            state.setObject(4, to);
            state.setBoolean(5, stale);
            state.executeUpdate();
            receipt.setString(1, source);
            receipt.setObject(2, attemptId);
            receipt.setObject(3, timestamp);
            receipt.executeUpdate();
        }
    }

    boolean hasReceipt(Connection connection, String source, UUID attemptId) throws SQLException {
        try (var query = connection.prepareStatement("""
            SELECT 1 FROM sync_commit_receipt WHERE source = ? AND attempt_id = ?
            """)) {
            query.setString(1, source);
            query.setObject(2, attemptId);
            try (var result = query.executeQuery()) {
                return result.next();
            }
        }
    }

    private static void insertLink(java.sql.PreparedStatement statement, String source, String id,
                                   String url, String name) throws SQLException {
        statement.setString(1, source);
        statement.setString(2, id);
        statement.setString(3, url);
        statement.setString(4, name);
        statement.setString(5, LinkKey.parse(url, false));
        statement.executeUpdate();
    }
}
