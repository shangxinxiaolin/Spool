package io.github.shangxinxiaolin.spool.store.postgres;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import org.junit.jupiter.api.Assumptions;
import org.testcontainers.DockerClientFactory;
import org.testcontainers.postgresql.PostgreSQLContainer;

import io.github.shangxinxiaolin.spool.store.Store;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.HexFormat;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ThreadLocalRandom;

/**
 * The PostgreSQL the store tests run against. In order of preference: the database named by
 * {@code SPOOL_TEST_POSTGRES_URL}, {@code SPOOL_TEST_POSTGRES_USER} and
 * {@code SPOOL_TEST_POSTGRES_PASSWORD}; a container Testcontainers starts, when Docker is there;
 * none. With none, the PostgreSQL tests are skipped locally and fail under CI, where
 * {@code CI} is set, or when {@code -Dspool.test.postgres.required=true}.
 *
 * <p>Every store this opens gets a schema of its own in that database, so tests neither see nor
 * disturb each other. A schema is either new, for a test that wants an empty database, or named,
 * for tests that mean to share one. They are all dropped when the test JVM exits.
 */
public final class PostgresTestDatabase {

    private static final String IMAGE = "postgres:16";
    private static final Set<String> SCHEMAS = ConcurrentHashMap.newKeySet();
    private static PostgresTestDatabase instance;
    private static boolean resolved;

    private final String url;
    private final String user;
    private final String password;

    private PostgresTestDatabase(String url, String user, String password) {
        this.url = url;
        this.user = user;
        this.password = password;
    }

    /**
     * The database every test of the calling class uses. Aborts the class when there is none and
     * nobody insists; fails it when CI insists.
     */
    public static PostgresTestDatabase require() {
        PostgresTestDatabase database = get();
        if (database == null) {
            String advice = "PostgreSQL tests need Docker, for Testcontainers, or SPOOL_TEST_POSTGRES_URL,"
                    + " SPOOL_TEST_POSTGRES_USER and SPOOL_TEST_POSTGRES_PASSWORD naming a database"
                    + " they may create schemas in";
            if (Boolean.getBoolean("spool.test.postgres.required") || System.getenv("CI") != null) {
                throw new IllegalStateException(advice);
            }
            Assumptions.abort(advice + ". Without one, this test is skipped.");
        }
        return database;
    }

    /** The database, or {@code null} when there is none and nobody insists. */
    public static synchronized PostgresTestDatabase get() {
        if (!resolved) {
            resolved = true;
            String url = System.getenv("SPOOL_TEST_POSTGRES_URL");
            if (url != null && !url.isBlank()) {
                instance = new PostgresTestDatabase(url.trim(),
                        orElse(System.getenv("SPOOL_TEST_POSTGRES_USER"), "postgres"),
                        orElse(System.getenv("SPOOL_TEST_POSTGRES_PASSWORD"), ""));
            } else if (DockerClientFactory.instance().isDockerAvailable()) {
                PostgreSQLContainer container = new PostgreSQLContainer(IMAGE);
                container.start();
                instance = new PostgresTestDatabase(container.getJdbcUrl(), container.getUsername(),
                        container.getPassword());
            }
        }
        return instance;
    }

    /**
     * A migrated database for a runtime test fixture: a new schema for {@code ":memory:"}, and
     * otherwise the schema that {@code name} stands for, so that two fixtures opened with the
     * same name share a database. Aborts the test when there is no PostgreSQL and nobody insists,
     * and fails it when CI insists.
     */
    public static Store postgres(String name) {
        PostgresTestDatabase database = require();
        Store store = ":memory:".equals(name) ? database.open(4) : database.named(name, 4);
        store.migrate();
        return store;
    }

    /** A store over a new, empty schema, already migrated to the version this build carries. */
    public PostgresStore migrated() {
        PostgresStore store = open(4);
        store.migrate();
        return store;
    }

    /** Where the database is, for a worker process that has to reach it on its own. */
    public String jdbcUrl() {
        return url;
    }

    public String user() {
        return user;
    }

    public String password() {
        return password;
    }

    /** A store over a new, empty schema, with a pool of {@code connections} connections. */
    public PostgresStore open(int connections) {
        return open(connections, null);
    }

    /**
     * {@link #open(int)}, with {@code initSql} run on every connection of the pool. Tests of
     * contention use it to shorten the server's deadlock timeout.
     */
    public PostgresStore open(int connections, String initSql) {
        String schema = "t" + Long.toUnsignedString(ThreadLocalRandom.current().nextLong(1L << 52), 16);
        run("CREATE SCHEMA " + schema);
        return in(schema, connections, initSql);
    }

    /**
     * A store over the schema that {@code name} stands for, created on first use and kept after
     * that: stores opened under one name share a database, in and across tests.
     */
    public PostgresStore named(String name, int connections) {
        String schema = "n" + HexFormat.of().formatHex(digest(name), 0, 8);
        run("CREATE SCHEMA IF NOT EXISTS " + schema);
        return in(schema, connections, null);
    }

    private PostgresStore in(String schema, int connections, String initSql) {
        SCHEMAS.add(schema);
        HikariConfig config = new HikariConfig();
        config.setJdbcUrl(url + (url.contains("?") ? "&" : "?") + "currentSchema=" + schema);
        config.setUsername(user);
        config.setPassword(password);
        config.setMaximumPoolSize(connections);
        config.setConnectionInitSql(initSql);
        config.setPoolName("spool-test-" + schema);
        return PostgresStore.open(config);
    }

    private static byte[] digest(String text) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private void run(String sql) {
        try {
            // each test execution loads the driver afresh, and DriverManager only hands a driver
            // to callers whose class loader can see it
            Class.forName("org.postgresql.Driver");
            try (Connection connection = DriverManager.getConnection(url, user, password);
                 Statement statement = connection.createStatement()) {
                statement.execute(sql);
            }
        } catch (SQLException | ClassNotFoundException e) {
            throw new IllegalStateException("could not prepare the test database: " + sql, e);
        }
    }

    private static String orElse(String value, String fallback) {
        return value == null || value.isBlank() ? fallback : value;
    }

    static {
        // a test that failed half way still leaves no schema behind
        Runtime.getRuntime().addShutdownHook(new Thread(PostgresTestDatabase::dropSchemas, "spool-test-cleanup"));
    }

    private static void dropSchemas() {
        PostgresTestDatabase database = instance;
        if (database == null) {
            return;
        }
        for (String schema : SCHEMAS) {
            try {
                database.run("DROP SCHEMA IF EXISTS " + schema + " CASCADE");
            } catch (RuntimeException e) {
                // the container is gone already, and with it the schemas
            }
        }
    }
}
