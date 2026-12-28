package culture.web;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.core.env.MapPropertySource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.context.support.StandardServletEnvironment;

@Configuration(proxyBeanMethods = false)
@EnableAutoConfiguration
@Import({EventApi.class, CollectionBudget.class})
public class LocalFixtureApplication {
    static final Instant TODAY = Instant.parse("2026-12-22T03:00:00Z");
    static final String SEOUL_BODY = """
        {"culturalEventInfo":{"list_total_count":2,"RESULT":{"CODE":"INFO-000","MESSAGE":"fixture"},"row":[
        {"TITLE":"샘플 주말 전시","CODENAME":"전시/미술","GUNAME":"마포구","PLACE":"가상 전시관",
        "STRTDATE":"2026-12-26 00:00:00.0","END_DATE":"2026-12-27 00:00:00.0",
        "PRO_TIME":"토요일 ~ 일요일(16:00)","HMPG_ADDR":"https://culture.seoul.go.kr/culture/culture/cultureEvent/view.do?cultcode=900001"},
        {"TITLE":"샘플 수요공연","CODENAME":"국악","GUNAME":"종로구","PLACE":"가상 공연장",
        "STRTDATE":"2026-12-22 00:00:00.0","END_DATE":"2026-12-30 00:00:00.0",
        "PRO_TIME":"매주 수요일 18:30 ~ 20:35 (18:30 식사 / 19:30 공연)","HMPG_ADDR":"https://culture.seoul.go.kr/culture/culture/cultureEvent/view.do?cultcode=900002"}]}}
        """;
    static final String KOPIS_FIRST = kopis("PF900001", "샘플 주말 콘서트", "대중음악",
        "2026.12.26", "2026.12.27", "토요일 ~ 일요일(16:00)");
    static final String KOPIS_SECOND = kopis("PF900002", "샘플 수요음악회", "한국음악(국악)",
        "2026.12.22", "2026.12.30", "수요일(18:30)");

    public static void main(String[] args) throws Exception {
        guard(System.getenv(), System.getProperties().stringPropertyNames(), args);
        var database = LocalFixtureDatabase.open();
        try {
            seed(database);
            serve(database, Clock.fixed(TODAY, CultureApplication.SEOUL));
        } catch (Exception failure) {
            database.close();
            throw failure;
        }
    }

    static void serve(LocalFixtureDatabase database, Clock clock) {
            var application = new SpringApplication(LocalFixtureApplication.class);
            var environment = new StandardServletEnvironment();
            environment.getPropertySources().remove("systemProperties");
            environment.getPropertySources().remove("systemEnvironment");
            environment.getPropertySources().addFirst(new MapPropertySource("fixture-owned", Map.of(
                "spring.config.location", "classpath:/culture-fixture.properties",
                "spring.flyway.enabled", "false", "spring.sql.init.mode", "never",
                "server.address", "127.0.0.1", "server.port", "8080")));
            application.setEnvironment(environment);
            application.setAddCommandLineProperties(false);
            application.addInitializers(context -> {
                var factory = context.getBeanFactory();
                factory.registerSingleton("dataSource", database.dataSource());
                factory.registerSingleton("jdbcTemplate", new JdbcTemplate(database.dataSource()));
                factory.registerSingleton("applicationClock", clock);
                context.addApplicationListener(event -> {
                    if (event instanceof org.springframework.context.event.ContextClosedEvent) {
                        try {
                            database.close();
                        } catch (java.io.IOException error) {
                            throw new IllegalStateException("테스트 DB 종료 실패", error);
                        }
                    }
                });
            });
            application.run();
    }

    static void guard(Map<String, String> environment, Set<String> properties, String[] args) {
        guardDatabase(environment, properties, args);
        for (String flag : List.of("SEOUL_SYNC_ENABLED", "KOPIS_SYNC_ENABLED")) {
            if (!"false".equals(environment.getOrDefault(flag, "false"))) {
                throw new IllegalArgumentException("합성 실행에서는 실제 API 수집을 사용할 수 없습니다.");
            }
        }
    }

    static void guardDatabase(Map<String, String> environment, Set<String> properties, String[] args) {
        boolean forbidden = environment.keySet().stream().anyMatch(LocalFixtureApplication::injected)
            || properties.stream().anyMatch(LocalFixtureApplication::injected);
        if (forbidden || args.length != 0) {
            throw new IllegalArgumentException("합성 실행에서는 외부 설정이나 실행 인자를 허용하지 않습니다.");
        }
    }

    private static boolean injected(String name) {
        String key = name.toLowerCase(Locale.ROOT).replaceAll("[._-]", "");
        return key.startsWith("springdatasource") || key.startsWith("springflyway")
            || key.startsWith("springconfig") || key.startsWith("springprofiles")
            || Set.of("springapplicationjson", "databaseurl", "jdbcdatabaseurl", "pghost", "pgport").contains(key);
    }

    static void seed(LocalFixtureDatabase database) throws Exception {
        var seoul = FixtureInput.seoul(SEOUL_BODY);
        if (seoul.total() != seoul.rows().size()) throw new IllegalArgumentException("합성 목록 건수 불일치");
        var list = FixtureInput.kopisList("<dbs>" + KOPIS_FIRST + KOPIS_SECOND + "</dbs>");
        if (!FixtureInput.kopisList("<dbs/>").isEmpty()) throw new IllegalArgumentException("페이지 종료 오류");
        var kopis = List.of(FixtureInput.kopisDetail(list.getFirst(), "<dbs>" + KOPIS_FIRST + "</dbs>"),
            FixtureInput.kopisDetail(list.getLast(), "<dbs>" + KOPIS_SECOND + "</dbs>"));
        store(database, "seoul", null, null, seoul.rows());
        store(database, "kopis", LocalDate.parse("2026-12-22"), LocalDate.parse("2027-01-04"), kopis);
    }

    private static void store(LocalFixtureDatabase database, String source, LocalDate from, LocalDate to,
                              List<FixtureInput.Row> input) throws Exception {
        var ids = new HashSet<String>();
        if (input.stream().anyMatch(row -> !ids.add(row.event().id()))) {
            throw new IllegalArgumentException("중복 행사 ID");
        }
        try (var connection = database.dataSource().getConnection()) {
            connection.setAutoCommit(false);
            try {
                new SnapshotWriter().store(connection, source, UUID.randomUUID(), TODAY, from, to, true, input);
                connection.commit();
            } catch (Exception failure) {
                connection.rollback();
                throw failure;
            }
        }
    }

    private static String kopis(String id, String title, String genre, String from, String to, String schedule) {
        return """
            <db><mt20id>%s</mt20id><prfnm>%s</prfnm><genrenm>%s</genrenm><area>서울특별시</area>
            <fcltynm>가상 공연장</fcltynm><prfpdfrom>%s</prfpdfrom><prfpdto>%s</prfpdto>
            <dtguidance>%s</dtguidance></db>
            """.formatted(id, title, genre, from, to, schedule);
    }
}
