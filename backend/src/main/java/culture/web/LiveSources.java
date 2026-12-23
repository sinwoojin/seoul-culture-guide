package culture.web;

import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.LocalDate;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executors;
import javax.net.ssl.HttpsURLConnection;

final class LiveSources {
    private static final List<String> SEOUL_HTTPS = List.of("https://openapi.seoul.go.kr",
        "https://openapi.seoul.go.kr:443", "https://openapi.seoul.go.kr:8443", "https://openapi.seoul.go.kr:8088");
    static final String KOPIS = "https://kopis.or.kr/openApi/restful/pblprfr";

    interface Fetch {
        String get(String path, SyncRun.Deadline deadline) throws Exception;
    }

    static SyncRun.Collect configured(String source, Map<String, String> env, Clock clock) {
        String prefix = source.equals("seoul") ? "SEOUL" : "KOPIS";
        if (!flag(env, prefix + "_SYNC_ENABLED")) return null;
        String key = env.getOrDefault(prefix + "_API_KEY", "").strip();
        if (key.isEmpty()) throw new IllegalArgumentException("API 키 누락");
        String encoded = URLEncoder.encode(key, StandardCharsets.UTF_8);
        if (source.equals("seoul")) {
            String base = env.getOrDefault("SEOUL_API_BASE_URL", "");
            if (!SEOUL_HTTPS.contains(base)) {
                throw new IllegalArgumentException("서울시 API 전송 설정 확인 필요");
            }
            return deadline -> seoul(http(base + "/" + encoded + "/json/culturalEventInfo/"), deadline);
        }
        return deadline -> {
            LocalDate from = LocalDate.now(clock);
            var client = http(KOPIS);
            return kopis((path, limit) -> {
                int query = path.indexOf('?');
                return client.get(path.substring(0, query) + "?service=" + encoded
                    + (query + 1 == path.length() ? "" : "&" + path.substring(query + 1)), limit);
            }, from, from.plusDays(13), deadline);
        };
    }

    private static boolean flag(Map<String, String> env, String name) {
        return switch (env.getOrDefault(name, "false")) {
            case "true" -> true;
            case "false" -> false;
            default -> throw new IllegalArgumentException("수집 플래그 형식 오류");
        };
    }

    static SyncRun.Batch seoul(Fetch fetch, SyncRun.Deadline deadline) throws Exception {
        int total = -1;
        var result = new ArrayList<FixtureInput.Row>();
        var ids = new HashSet<String>();
        for (int first = 1; total < 0 || first <= total; first += 1000) {
            int last = total < 0 ? 1000 : Math.min(first + 999, total);
            var page = FixtureInput.seoul(fetch.get(first + "/" + last + "/", deadline));
            if (total < 0) total = page.total();
            int expected = Math.max(0, Math.min(last, total) - first + 1);
            if (page.total() != total || page.received() != expected) {
                throw new IllegalArgumentException("서울시 페이지 건수 불일치");
            }
            for (var row : page.rows()) {
                if (!ids.add(row.event().id())) throw new IllegalArgumentException("서울시 행사 ID 중복");
                result.add(row);
            }
        }
        return new SyncRun.Batch(null, null, List.copyOf(result));
    }

    static SyncRun.Batch kopis(Fetch fetch, LocalDate from, LocalDate to, SyncRun.Deadline deadline) throws Exception {
        var date = DateTimeFormatter.BASIC_ISO_DATE;
        String filter = "?stdate=" + from.format(date) + "&eddate=" + to.format(date) + "&rows=100&signgucode=11";
        var list = new ArrayList<FixtureInput.KopisRow>();
        var ids = new HashSet<String>();
        boolean shortPage = false;
        for (int page = 1; ; page++) {
            var rows = FixtureInput.kopisList(fetch.get(filter + "&cpage=" + page, deadline));
            if (rows.isEmpty()) break;
            if (shortPage || rows.size() > 100) throw new IllegalArgumentException("KOPIS 페이지 종료 불일치");
            shortPage = rows.size() < 100;
            for (var row : rows) {
                if (!ids.add(row.id())) throw new IllegalArgumentException("KOPIS 행사 ID 중복");
                if ("서울특별시".equals(row.area())) list.add(row);
            }
        }
        var detailPool = Executors.newFixedThreadPool(2, Thread.ofVirtual().factory());
        try {
            var futures = list.stream().map(row -> detailPool.submit(() -> {
                try {
                    return FixtureInput.kopisDetail(row, fetch.get("/" + row.id() + "?", deadline));
                } catch (IllegalStateException requestFailure) {
                    throw new IllegalStateException("KOPIS 상세 " + row.id() + " " + requestFailure.getMessage());
                }
            })).toList();
            var result = new ArrayList<FixtureInput.Row>();
            for (var future : futures) result.add(future.get(deadline.millis(), java.util.concurrent.TimeUnit.MILLISECONDS));
            return new SyncRun.Batch(from, to, List.copyOf(result));
        } finally {
            detailPool.shutdownNow();
        }
    }

    private static Fetch http(String base) {
        var nextDetail = new java.util.concurrent.atomic.AtomicLong(System.nanoTime());
        return (path, deadline) -> {
            URI uri = URI.create(base + path);
            boolean kopisDetail = base.equals(KOPIS) && path.startsWith("/PF");
            for (int attempt = 0; ; attempt++) {
                if (kopisDetail) paceDetails(nextDetail, deadline);
                long delay = attempt == 0 ? 1000 : 3000;
                var connection = (HttpsURLConnection) uri.toURL().openConnection();
                try {
                    connection.setInstanceFollowRedirects(false);
                    connection.setConnectTimeout((int) Math.min(deadline.millis(), 5000));
                    connection.setReadTimeout((int) Math.min(deadline.millis(), 15000));
                    connection.setRequestProperty("Connection", "close");
                    int status = connection.getResponseCode();
                    if (status == 200) {
                        try (var response = connection.getInputStream()) {
                            return new String(response.readAllBytes(), StandardCharsets.UTF_8);
                        }
                    }
                    // KOPIS has returned a transient 400 for valid detail URLs during a burst.
                    boolean retryable = status == 429 || status >= 500 && status <= 599
                        || kopisDetail && status == 400;
                    if (attempt == 2 || !retryable) {
                        throw new IllegalStateException("외부 API HTTP " + status);
                    }
                    if (status == 429) delay = Math.max(delay, retryAfter(connection.getHeaderField("Retry-After")));
                } catch (SocketTimeoutException timeout) {
                    if (attempt == 2) throw new IOException("외부 API 요청 시간 초과");
                } catch (IOException error) {
                    throw new IllegalStateException("외부 API 연결 실패 (" + error.getClass().getSimpleName() + ")");
                } finally {
                    connection.disconnect();
                }
                if (delay >= deadline.millis()) throw new java.util.concurrent.TimeoutException();
                Thread.sleep(delay);
            }
        };
    }

    private static void paceDetails(java.util.concurrent.atomic.AtomicLong next, SyncRun.Deadline deadline)
        throws InterruptedException, java.util.concurrent.TimeoutException {
        long now = System.nanoTime();
        long slot = next.getAndUpdate(previous -> Math.max(previous, now) + 180_000_000);
        long wait = Math.max(0, slot - now);
        if (wait >= java.util.concurrent.TimeUnit.MILLISECONDS.toNanos(deadline.millis())) {
            throw new java.util.concurrent.TimeoutException();
        }
        java.util.concurrent.TimeUnit.NANOSECONDS.sleep(wait);
    }

    private static long retryAfter(String value) {
        if (value == null) return 0;
        try {
            return Math.multiplyExact(Long.parseLong(value), 1000);
        } catch (ArithmeticException ignored) {
            return Long.MAX_VALUE;
        } catch (NumberFormatException ignored) {
            try {
                return Duration.between(ZonedDateTime.now(),
                    ZonedDateTime.parse(value, DateTimeFormatter.RFC_1123_DATE_TIME)).toMillis();
            } catch (java.time.format.DateTimeParseException invalid) {
                return 0;
            }
        }
    }
}
