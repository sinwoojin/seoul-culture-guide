package culture.web;

import java.sql.DriverManager;
import java.time.Clock;
import java.util.List;
import java.util.Properties;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

@Component
final class LiveSync {
    private static final Logger log = LoggerFactory.getLogger(LiveSync.class);
    private static final List<String> SOURCES = List.of("seoul", "kopis");
    private final Clock clock;
    private final JdbcTemplate jdbc;
    private final SyncRun runner;
    private final CollectionBudget budget;

    @Autowired
    LiveSync(Clock clock, JdbcTemplate jdbc, @Value("${spring.datasource.url}") String url,
             @Value("${spring.datasource.username}") String username,
             @Value("${spring.datasource.password}") String password, CollectionBudget budget) {
        this(clock, jdbc, direct(url, username, password), budget);
    }

    private LiveSync(Clock clock, JdbcTemplate jdbc, SyncRun.Connect connect, CollectionBudget budget) {
        this.clock = clock;
        this.jdbc = jdbc;
        this.runner = new SyncRun(connect, clock);
        this.budget = budget;
    }

    static SyncRun.Connect direct(String url, String username, String password) {
        if (!url.matches("jdbc:postgresql://(?:\\[[0-9A-Fa-f:]+\\]|[A-Za-z0-9_.-]+)(?::[0-9]+)?/[^?,#;]+(?:\\?[^#]*)?")) {
            throw new IllegalArgumentException("수집용 DB에는 단일 PostgreSQL 호스트가 필요합니다.");
        }
        return deadline -> {
            long seconds = Math.min(5, deadline.millis() / 1000);
            if (seconds == 0) throw new java.util.concurrent.TimeoutException();
            var options = new Properties();
            options.setProperty("user", username);
            options.setProperty("password", password);
            // pgJDBC gives URL options priority. Put enforced settings ahead of existing options.
            String separator = url.contains("?") ? "&" : "";
            String[] parts = url.split("\\?", 2);
            String suffix = parts.length == 1 ? "" : separator + java.util.Arrays.stream(parts[1].split("&"))
                .filter(option -> !option.matches("(?i)^(loginTimeout|connectTimeout|cancelSignalTimeout|socketTimeout|user|password)=.*"))
                .collect(java.util.stream.Collectors.joining("&"));
            return DriverManager.getConnection(parts[0] + "?loginTimeout=" + seconds + "&connectTimeout=" + seconds
                + "&cancelSignalTimeout=1&socketTimeout=5" + suffix, options);
        };
    }

    @EventListener(ApplicationReadyEvent.class)
    void startup() {
        SOURCES.forEach(source -> Thread.startVirtualThread(() -> sync(source, true)));
    }

    @Scheduled(cron = "0 0 4 * * *", zone = "Asia/Seoul")
    void scheduled() {
        SOURCES.forEach(source -> Thread.startVirtualThread(() -> sync(source, false)));
    }

    private void sync(String source, boolean onlyMissing) {
        try {
            var collect = LiveSources.configured(source, System.getenv(), clock);
            if (collect == null) return;
            if (onlyMissing && Boolean.TRUE.equals(jdbc.queryForObject(
                "SELECT EXISTS (SELECT 1 FROM source_snapshot WHERE source = ?)", Boolean.class, source))) return;
            collect(source, runner, collect, budget);
        } catch (Exception error) {
            log.warn("문화행사 수집 시작 실패 source={} type={}", source, error.getClass().getSimpleName());
        }
    }

    static SyncRun.Result collect(String source, SyncRun runner, SyncRun.Collect collect) {
        return collect(source, runner, collect, CollectionBudget.defaults());
    }

    static SyncRun.Result collect(String source, SyncRun runner, SyncRun.Collect collect, CollectionBudget budget) {
        var result = runner.run(source, budget.duration(), collect);
        log.info("문화행사 수집 source={} attempt={} status={} rows={} reason={}", source,
            result.attempt(), result.status(), result.rows(), result.reason());
        return result;
    }
}
