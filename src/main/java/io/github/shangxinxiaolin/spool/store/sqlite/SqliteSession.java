package io.github.shangxinxiaolin.spool.store.sqlite;

import io.github.shangxinxiaolin.spool.store.error.StoreException;
import io.github.shangxinxiaolin.spool.store.jdbc.AutoCommit;
import io.github.shangxinxiaolin.spool.store.jdbc.Session;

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
public final class SqliteSession implements Session {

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

    /** The database clock, read outside any transaction. Auto-commit stays on for the read. */
    @Override
    public Instant now() {
        return AutoCommit.instant(connection, SqliteTx.CLOCK);
    }

    @Override
    public synchronized <T> T inWrite(Work<T> work) {
        try (SqliteTx tx = SqliteTx.beginImmediate(connection)) {
            T result = work.run(tx);
            tx.commit();
            return result;
        }
    }

    @Override
    public synchronized <T> T inRead(Work<T> work) {
        try (SqliteTx tx = SqliteTx.beginRead(connection)) {
            T result = work.run(tx);
            tx.commit();
            return result;
        }
    }

    /** Auto-commit stays on, and the lock is held for the one statement, so it sees the latest data. */
    @Override
    public synchronized <T> T autoCommit(Auto<T> work) {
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
}
