package org.predictiveedge.platform.persistence;

import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.UUID;
import org.testcontainers.DockerClientFactory;
import org.testcontainers.containers.PostgreSQLContainer;

/**
 * An empty PostgreSQL database for one test class. When {@code PREDICTIVEEDGE_TEST_JDBC_URL},
 * {@code PREDICTIVEEDGE_TEST_JDBC_USER} and {@code PREDICTIVEEDGE_TEST_JDBC_PASSWORD} are set, it is created on that
 * server without Docker and dropped on close, so the database named in the URL is not changed. The user needs
 * permission to create databases. Otherwise it is a PostgreSQL 16 container.
 */
public final class TemporaryPostgresDatabase implements AutoCloseable {
    private final String url;
    private final String user;
    private final String password;
    private final AutoCloseable cleanup;

    private TemporaryPostgresDatabase(String url, String user, String password, AutoCloseable cleanup) {
        this.url = url;
        this.user = user;
        this.password = password;
        this.cleanup = cleanup;
    }

    /** Skips the calling test when there is neither a configured server nor Docker, as in the image build. */
    public static TemporaryPostgresDatabase create() throws SQLException {
        String serverUrl = System.getenv("PREDICTIVEEDGE_TEST_JDBC_URL");
        if (serverUrl != null && !serverUrl.isBlank())
            return onServer(serverUrl, System.getenv("PREDICTIVEEDGE_TEST_JDBC_USER"),
                    System.getenv("PREDICTIVEEDGE_TEST_JDBC_PASSWORD"));
        assumeTrue(DockerClientFactory.instance().isDockerAvailable(),
                "Set PREDICTIVEEDGE_TEST_JDBC_URL or start Docker to run this test");
        var container = new PostgreSQLContainer<>("postgres:16-alpine");
        container.start();
        return new TemporaryPostgresDatabase(container.getJdbcUrl(), container.getUsername(),
                container.getPassword(), container);
    }

    private static TemporaryPostgresDatabase onServer(String serverUrl, String user, String password)
            throws SQLException {
        String name = "pe_test_" + UUID.randomUUID().toString().replace("-", "");
        String url = serverUrl.replaceFirst("^(jdbc:postgresql://[^/]+/)[^?]*", "$1" + name);
        if (!url.contains("/" + name))
            throw new IllegalArgumentException(
                    "PREDICTIVEEDGE_TEST_JDBC_URL must look like jdbc:postgresql://host:port/database");
        execute(serverUrl, user, password, "create database " + name);
        return new TemporaryPostgresDatabase(url, user, password,
                () -> execute(serverUrl, user, password, "drop database " + name + " with (force)"));
    }

    private static void execute(String url, String user, String password, String sql) throws SQLException {
        try (var connection = DriverManager.getConnection(url, user, password);
                var statement = connection.createStatement()) {
            statement.execute(sql);
        }
    }

    public String url() { return url; }

    public String user() { return user; }

    public String password() { return password; }

    @Override
    public void close() throws Exception { cleanup.close(); }
}
