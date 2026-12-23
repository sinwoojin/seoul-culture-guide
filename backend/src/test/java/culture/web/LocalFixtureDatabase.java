package culture.web;

import io.zonky.test.db.postgres.embedded.EmbeddedPostgres;
import javax.sql.DataSource;
import org.flywaydb.core.Flyway;
import java.io.IOException;
import java.sql.SQLException;

final class LocalFixtureDatabase implements AutoCloseable {
    private final EmbeddedPostgres instance;
    private final DataSource dataSource;

    private LocalFixtureDatabase(EmbeddedPostgres instance, DataSource dataSource) {
        this.instance = instance;
        this.dataSource = dataSource;
    }

    static LocalFixtureDatabase open() throws IOException, SQLException {
        EmbeddedPostgres postgres = EmbeddedPostgres.builder().setPort(0).start();
        try {
            try (var connection = postgres.getPostgresDatabase().getConnection();
                 var statement = connection.createStatement()) {
                statement.execute("CREATE DATABASE culture_fixture");
            }
            DataSource owned = postgres.getDatabase("postgres", "culture_fixture");
            Flyway.configure().dataSource(owned).load().migrate();
            return new LocalFixtureDatabase(postgres, owned);
        } catch (RuntimeException | SQLException failure) {
            try {
                postgres.close();
            } catch (IOException cleanup) {
                failure.addSuppressed(cleanup);
            }
            throw failure;
        }
    }

    DataSource dataSource() { return dataSource; }
    int port() { return instance.getPort(); }

    @Override
    public void close() throws IOException {
        instance.close();
    }
}
