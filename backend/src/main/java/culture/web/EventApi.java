package culture.web;

import java.time.Clock;
import java.time.DayOfWeek;
import java.time.Instant;
import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.time.temporal.TemporalAdjusters;
import java.util.LinkedHashMap;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/v1")
public class EventApi {
    public static final Set<String> CATEGORIES = Set.of("exhibition", "film", "concert", "music",
        "theatre", "musical", "dance", "other");
    public static final Set<String> DISTRICTS = Set.of("종로구", "중구", "용산구", "성동구", "광진구", "동대문구",
        "중랑구", "성북구", "강북구", "도봉구", "노원구", "은평구", "서대문구", "마포구", "양천구",
        "강서구", "구로구", "금천구", "영등포구", "동작구", "관악구", "서초구", "강남구", "송파구", "강동구");

    private final JdbcTemplate db;
    private final Clock clock;
    private final CollectionBudget budget;

    @Autowired
    public EventApi(JdbcTemplate db, Clock clock, CollectionBudget budget) {
        this.db = db;
        this.clock = clock;
        this.budget = budget;
    }

    EventApi(JdbcTemplate db, Clock clock) {
        this(db, clock, CollectionBudget.defaults());
    }

    record Period(LocalDate from, LocalDate to) {
        Period intersect(LocalDate first, LocalDate last) {
            return new Period(first.isAfter(from) ? first : from, last.isBefore(to) ? last : to);
        }
        boolean empty() { return to.isBefore(from); }
    }

    record SourceStatus(String status, Instant lastSuccessAt, String coverage, LocalDate coverageFrom,
                        LocalDate coverageTo) {}
    record Event(String source, String id, String title, String category, String district, String venue,
                 LocalDate startDate, LocalDate endDate, String scheduleText, String sourceUrl, boolean listed) {}
    record EventLink(String name, String url) {}
    record EventView(String source, String id, String title, String category, String region, String district,
                     String venue, LocalDate startDate, LocalDate endDate, String scheduleText,
                     List<Schedule.Day> occurrenceDays, String occurrenceStatus, String sourceUrl,
                     List<EventLink> bookingLinks, boolean listed) {}
    record Lookup(String url) {}
    record Match(String source, String id, String title) {}

    @GetMapping("/events")
    Object list(@RequestParam(required = false) String from, @RequestParam(required = false) String to,
                @RequestParam(required = false) String district, @RequestParam(required = false) String category) {
        Period period = range(from, to, true);
        if ((district != null && !DISTRICTS.contains(district)) || (category != null && !CATEGORIES.contains(category))) {
            throw new IllegalArgumentException("선택한 검색 조건이 올바르지 않습니다.");
        }
        Map<String, SourceStatus> sources = new LinkedHashMap<>();
        for (String source : List.of("seoul", "kopis")) sources.put(source, status(source, period));
        var candidates = db.query("""
            SELECT e.*, l.name AS link_name, l.url AS link_url
            FROM culture_event e LEFT JOIN event_link l USING (source, source_id)
            WHERE e.listed AND e.start_date <= ? AND e.end_date >= ?
            ORDER BY e.start_date, e.title, e.source, e.source_id, l.url
            """, rows -> {
            var grouped = new LinkedHashMap<Event, List<EventLink>>();
            while (rows.next()) {
                var event = read(rows);
                if ((district != null && !district.equals(event.district()))
                    || (category != null && !category.equals(event.category()))) continue;
                var links = grouped.computeIfAbsent(event, key -> new ArrayList<>());
                String url = rows.getString("link_url");
                if (url != null) links.add(new EventLink(rows.getString("link_name"), url));
            }
            return grouped;
        }, period.to(), period.from());
        var events = candidates.entrySet().stream()
            .map(entry -> view(entry.getKey(), period, sources.get(entry.getKey().source()), entry.getValue()))
            .filter(event -> !event.occurrenceDays().isEmpty()).toList();
        return Map.of("today", today(), "events", events, "sources", sources);
    }

    @GetMapping("/events/{source}/{id}")
    ResponseEntity<?> detail(@PathVariable String source, @PathVariable String id,
                             @RequestParam(required = false) String from, @RequestParam(required = false) String to) {
        Period period = range(from, to, false);
        var records = db.query("SELECT * FROM culture_event WHERE source = ? AND source_id = ?",
            (row, index) -> read(row), source, id);
        if (records.isEmpty()) return ResponseEntity.notFound().build();
        var status = status(source, period);
        var links = db.query("SELECT name, url FROM event_link WHERE source = ? AND source_id = ? ORDER BY url",
            (row, index) -> new EventLink(row.getString(1), row.getString(2)), source, id);
        return ResponseEntity.ok(Map.of("event", view(records.getFirst(), period, status, links), "sourceStatus", status));
    }

    @PostMapping("/event-link-lookup")
    Object lookup(@RequestBody Lookup body) {
        String key = LinkKey.parse(body.url(), true);
        var matches = db.query("""
            SELECT DISTINCT e.source, e.source_id, e.title
            FROM culture_event e JOIN event_link l USING (source, source_id)
            WHERE l.lookup_key = ? ORDER BY e.source, e.source_id
            """, (row, index) -> new Match(row.getString(1), row.getString(2), row.getString(3)), key);
        return Map.of("matches", matches);
    }

    @ExceptionHandler(ExpiredDate.class)
    ResponseEntity<?> expired() {
        return ResponseEntity.badRequest().body(Map.of("code", "DATE_OUT_OF_RANGE", "today", today()));
    }

    @ExceptionHandler({IllegalArgumentException.class, DateTimeParseException.class})
    ResponseEntity<?> badInput() {
        return ResponseEntity.badRequest().body(Map.of("code", "INVALID_REQUEST", "today", today()));
    }

    private EventView view(Event event, Period period, SourceStatus status, List<EventLink> links) {
        Period relevant = period.intersect(event.startDate(), event.endDate());
        Period available = relevant;
        if (status.coverageFrom() != null) available = available.intersect(status.coverageFrom(), status.coverageTo());
        var days = status.coverage().equals("none") || available.empty()
            ? List.<Schedule.Day>of() : Schedule.eventDays(event.scheduleText(), event.startDate(), event.endDate(), available.from(), available.to());
        boolean incomplete = !relevant.empty() && (status.coverage().equals("none")
            || available.empty() || !available.equals(relevant));
        String occurrence = status.coverage().equals("none") || (days.isEmpty() && incomplete)
            ? "notCollected" : days.isEmpty() ? "notScheduled"
            : days.stream().anyMatch(day -> day.status().equals("confirmed")) ? "confirmed" : "checkOfficial";
        return new EventView(event.source(), event.id(), event.title(), event.category(), "Seoul", event.district(),
            event.venue(), event.startDate(), event.endDate(), event.scheduleText(), days, occurrence,
            event.sourceUrl(), links, event.listed());
    }

    private SourceStatus status(String source, Period period) {
        var records = db.query("SELECT * FROM source_snapshot WHERE source = ?", (row, index) -> {
            var first = row.getObject("coverage_from", LocalDate.class);
            var last = row.getObject("coverage_to", LocalDate.class);
            String coverage = "complete";
            if (first != null) {
                if (period.intersect(first, last).empty()) coverage = "none";
                else if (period.from().isBefore(first) || period.to().isAfter(last)) coverage = "partial";
            }
            var lastSuccess = row.getTimestamp("last_success_at").toInstant();
            return new SourceStatus(row.getBoolean("stale") || pastCollectionWindow(lastSuccess) ? "stale" : "ready",
                lastSuccess, coverage, first, last);
        }, source);
        return records.isEmpty() ? new SourceStatus("unavailable", null, "none", null, null) : records.getFirst();
    }

    // Daily sync starts at 04:00 Seoul time and uses the configured collection budget.
    // Keep the last successful snapshot, but don't present a missed window as fresh.
    private boolean pastCollectionWindow(Instant lastSuccess) {
        var cutoff = clock.instant().atZone(CultureApplication.SEOUL).minus(budget.duration());
        var expected = cutoff.toLocalDate().atTime(4, 0).atZone(CultureApplication.SEOUL);
        if (cutoff.isBefore(expected)) expected = expected.minusDays(1);
        return lastSuccess.isBefore(expected.toInstant());
    }

    private Period range(String left, String right, boolean defaultWeekend) {
        LocalDate today = today();
        if (left == null && right == null) {
            if (!defaultWeekend || today.getDayOfWeek() == DayOfWeek.SUNDAY) return new Period(today, today);
            var saturday = today.with(TemporalAdjusters.nextOrSame(DayOfWeek.SATURDAY));
            return new Period(saturday, saturday.plusDays(1));
        }
        if (left == null || right == null) throw new IllegalArgumentException();
        LocalDate from = LocalDate.parse(left);
        LocalDate to = LocalDate.parse(right);
        if (to.isBefore(from)) throw new IllegalArgumentException();
        if (to.isBefore(today) || to.isAfter(today.plusDays(13)) || (defaultWeekend && from.isBefore(today))) throw new ExpiredDate();
        // Dated event links retain remaining days when opened during their original range.
        if (from.isBefore(today)) from = today;
        return new Period(from, to);
    }

    private LocalDate today() { return LocalDate.now(clock.withZone(CultureApplication.SEOUL)); }

    private static Event read(java.sql.ResultSet row) throws java.sql.SQLException {
        return new Event(row.getString("source"), row.getString("source_id"), row.getString("title"),
            row.getString("category"), row.getString("district"), row.getString("venue"),
            row.getObject("start_date", LocalDate.class), row.getObject("end_date", LocalDate.class),
            row.getString("schedule_text"), row.getString("source_url"), row.getBoolean("listed"));
    }

    static final class ExpiredDate extends RuntimeException {}
}
