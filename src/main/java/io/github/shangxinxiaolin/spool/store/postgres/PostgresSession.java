package io.github.shangxinxiaolin.spool.store.postgres;

import com.zaxxer.hikari.HikariDataSource;
import io.github.shangxinxiaolin.spool.store.error.StoreException;
import io.github.shangxinxiaolin.spool.store.jdbc.AutoCommit;
import io.github.shangxinxiaolin.spool.store.jdbc.JdbcTx;
import io.github.shangxinxiaolin.spool.store.jdbc.Session;

import java.sql.Connection;
import java.sql.SQLException;
import java.time.Instant;
import java.util.concurrent.ThreadLocalRandom;

/**
 * A HikariCP pool and the way work runs on it. Each unit of work borrows a connection, runs to its
 * end, and hands the connection back; nothing is held between calls, so any number of threads may
 * call the store at once, each on a platform thread.
 *
 * <p>Read transactions run {@code REPEATABLE READ READ ONLY}, so that the several statements of
 * one read share a snapshot, as they do on a database with a single connection. Write transactions
 * stay on the default {@code READ COMMITTED}.
 *
 * <p>A write transaction that the database throws away outright is started again, up to a few
 * times. PostgreSQL does that to one side of a deadlock, and to a transaction it decides it must
 * not serialize; the work of a store transaction acts only through its {@link JdbcTx}, so running
 * it again on a fresh transaction writes what the first attempt would have. Without the retry,
 * a run whose ending transaction lost a deadlock would stay {@code RUNNING} until its lease
 * expired, and be replayed a lease period later for nothing.
 */
public final class PostgresSession implements Session {

    /** How many times a thrown-away write transaction is started again at most. */
    private static final int ATTEMPTS = 4;

    private final HikariDataSource pool;

    PostgresSession(HikariDataSource pool) {
        this.pool = pool;
    }

    @Override
    public <T> T inWrite(Work<T> work) {
        for (int attempt = 1; ; attempt++) {
            try {
                return run(false, work);
            } catch (StoreException e) {
                if (attempt >= ATTEMPTS || !thrownAway(e)) {
                    throw e;
                }
                pause(attempt);
            }
        }
    }

    @Override
    public <T> T inRead(Work<T> work) {
        return run(true, work);
    }

    @Override
    public <T> T autoCommit(Auto<T> work) {
        Connection connection = borrow();
        try {
            return work.run(connection);
        } finally {
            giveBack(connection);
        }
    }

    @Override
    public Instant now() {
        return autoCommit(connection -> AutoCommit.instant(connection, PostgresTx.CLOCK));
    }

    @Override
    public void close() {
        pool.close();
    }

    private <T> T run(boolean snapshot, Work<T> work) {
        Connection connection = borrow();
        try {
            connection.setAutoCommit(false);
            try (PostgresTx tx = new PostgresTx(connection)) {
                if (snapshot) {
                    tx.execute("SET TRANSACTION ISOLATION LEVEL REPEATABLE READ READ ONLY");
                }
                T result = work.run(tx);
                tx.commit();
                return result;
            }
        } catch (SQLException e) {
            throw new StoreException("postgres transaction", e);
        } finally {
            giveBack(connection);
        }
    }

    private Connection borrow() {
        try {
            return pool.getConnection();
        } catch (SQLException e) {
            throw new StoreException("borrow a postgres connection", e);
        }
    }

    private void giveBack(Connection connection) {
        try {
            connection.close();
        } catch (SQLException e) {
            // the transaction is over either way; the pool logs a connection it could not take back
        }
    }

    /**
     * Whether the server threw the transaction away rather than refusing one statement of it:
     * a deadlock (SQLSTATE class {@code 40P01}) or a failure to serialize ({@code 40001}), both of
     * SQLSTATE class {@code 40}. Any other failure is the caller's to see.
     */
    private static boolean thrownAway(StoreException failure) {
        for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
            if (cause instanceof SQLException sql && sql.getSQLState() != null
                    && sql.getSQLState().startsWith("40")) {
                return true;
            }
        }
        return false;
    }

    private static void pause(int attempt) {
        try {
            Thread.sleep((long) attempt * 20 + ThreadLocalRandom.current().nextLong(20));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
