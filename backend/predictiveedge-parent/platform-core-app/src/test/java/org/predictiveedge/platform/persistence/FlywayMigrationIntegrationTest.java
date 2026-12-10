package org.predictiveedge.platform.persistence;

import static org.assertj.core.api.Assertions.assertThat;

import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/** Applies every migration to an empty PostgreSQL database, so a broken migration fails the build. */
class FlywayMigrationIntegrationTest {
    private static final int EXPECTED_MIGRATIONS = 23;
    private static final int MARKET_INTELLIGENCE_TABLES = 44;

    private static TemporaryPostgresDatabase database;

    @BeforeAll
    static void startDatabase() throws Exception {
        database = TemporaryPostgresDatabase.create();
    }

    @AfterAll
    static void stopDatabase() throws Exception {
        if (database != null) database.close();
    }

    @Test
    void appliesEveryMigrationToAnEmptyDatabase() throws Exception {
        var flyway = Flyway.configure()
                .dataSource(database.url(), database.user(), database.password())
                .locations("classpath:db/migration")
                .load();

        var result = flyway.migrate();

        assertThat(result.success).isTrue();
        assertThat(result.migrationsExecuted).isEqualTo(EXPECTED_MIGRATIONS);
        assertThat(countTables("market_intelligence")).isEqualTo(MARKET_INTELLIGENCE_TABLES);
    }

    private static int countTables(String schema) throws Exception {
        try (var connection = DriverManager.getConnection(
                        database.url(), database.user(), database.password());
                Statement statement = connection.createStatement();
                ResultSet result = statement.executeQuery(
                        "select count(*) from information_schema.tables where table_schema = '" + schema + "'")) {
            result.next();
            return result.getInt(1);
        }
    }
}
