package io.github.shangxinxiaolin.spool.store.sqlite;

import io.github.shangxinxiaolin.spool.store.error.StoreException;
import io.github.shangxinxiaolin.spool.store.jdbc.AutoCommit;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.time.Instant;

/**
 * The single connection of a {@link SqliteStore} and the way work runs on it. SQLite allows one
 * writer at a time; one connection serialized behind one lock is the whole concurrency model. Every
 * method holds the lock until its transaction has ended, so callers that ignore the threading rule
 * cannot interleave two transactions on the connection.
 *
 * <p>Callers run on a platform thread (the store executor); none of this is virtual-thread aware.
 */
public final class SqliteSession implements AutoCloseable {

    private static final String PRAGMAS = """
            PRAGMA busy_timeout = 5000;
            PRAGMA foreign_keys = ON;
            PRAGMA journal_mode = WAL;
            PRAGMA synchronous = NORMAL;
            """;

    private final Connection connection;

    private SqliteSession(Connection connection) {
        this.connection = connection;
    }

    /**
     * Opens or creates the database at {@code path}, a SQLite file name; {@code ":memory:"} opens a
     * private in-memory database. The caller still has to migrate.
     */
    public static SqliteSession open(String path) {
        try {
            Connection connection = DriverManager.getConnection("jdbc:sqlite:" + path);
            try (var sql = connection.createStatement()) {
                sql.executeUpdate(PRAGMAS);
            } catch (SQLException e) {
                try {
                    connection.close();
                } catch (SQLException closeFailure) {
                    e.addSuppressed(closeFailure);
                }
                throw e;
            }
            return new SqliteSession(connection);
        } catch (SQLException e) {
            throw new StoreException("open sqlite " + path, e);
        }
    }

    /** The connection, for {@link AutoCommit} helpers. Auto-commit stays on. */
    public Connection connection() {
        return connection;
    }

    /** The database clock, read outside any transaction. */
    public Instant now() {
        return AutoCommit.instant(connection, SqliteTx.CLOCK);
    }

    /**
     * Runs {@code work} in one write transaction and commits. A exception from {@code work} rolls
     * everything back and propagates; so does a failed commit.
     */
    public synchronized <T> T inWrite(SqliteWork<T> work) {
        try (SqliteTx tx = SqliteTx.beginImmediate(connection)) {
            T result = work.run(tx);
            tx.commit();
            return result;
        }
    }

    /** Runs {@code work} in one read transaction, so its reads share a snapshot. */
    public synchronized <T> T inRead(SqliteWork<T> work) {
        try (SqliteTx tx = SqliteTx.beginRead(connection)) {
            T result = work.run(tx);
            tx.commit();
            return result;
        }
    }

    /** Runs {@code work} on the connection in auto-commit mode. For single-statement reads only. */
    public synchronized <T> T autoCommit(SqliteAuto<T> work) {
        return work.run(connection);
    }

    @Override
    public synchronized void close() {
        try {
            connection.close();
        } catch (SQLException e) {
            throw new StoreException("close sqlite", e);
        }
    }

    /** One unit of work inside a transaction. */
    @FunctionalInterface
    public interface SqliteWork<T> {

        T run(SqliteTx tx);
    }

    /** One auto-commit statement on the connection. */
    @FunctionalInterface
    public interface SqliteAuto<T> {

        T run(Connection connection);
    }
}
