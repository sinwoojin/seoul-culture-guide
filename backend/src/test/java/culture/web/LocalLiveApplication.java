package culture.web;

import java.time.Clock;
import java.util.List;

public class LocalLiveApplication {
    public static void main(String[] args) throws Exception {
        var env = System.getenv();
        LocalFixtureApplication.guardDatabase(env, System.getProperties().stringPropertyNames(), args);
        var clock = Clock.system(CultureApplication.SEOUL);
        try (var database = LocalFixtureDatabase.open()) {
            var runner = new SyncRun(deadline -> database.dataSource().getConnection(), clock);
            var workers = List.of("seoul", "kopis").stream().map(source -> Thread.startVirtualThread(() -> {
                try {
                    var collect = LiveSources.configured(source, env, clock);
                    if (collect != null) LiveSync.collect(source, runner, collect);
                } catch (IllegalArgumentException error) {
                    System.err.println(source + ": 실연동 설정 오류");
                }
            })).toList();
            for (var worker : workers) worker.join();
            LocalFixtureApplication.serve(database, clock);
            // The Spring context owns the instance from here.
            new java.util.concurrent.CountDownLatch(1).await();
        }
    }
}
