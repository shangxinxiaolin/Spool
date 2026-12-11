package io.github.shangxinxiaolin.spool.store.jdbc;

import java.sql.Connection;
import java.time.Instant;

/**
 * How a backend runs work on its database: one write transaction, one consistent read, or one
 * statement outside any transaction. Whichever it is, the work runs to its end on the calling
 * thread before the call returns, and a transaction is committed or rolled back exactly once,
 * whatever the work does.
 *
 * <p>The backend decides where the work runs. SQLite holds one connection behind one lock and
 * serializes everything on it; PostgreSQL hands each unit of work a connection from a pool.
 *
 * <p>A backend may run a unit of work again when the database has thrown away its transaction
 * outright, as PostgreSQL does to one side of a deadlock. Work must therefore act only through
 * the {@link JdbcTx} it is given, never through a side effect of its own.
 */
public interface Session extends AutoCloseable {

    /**
     * Runs {@code work} in one write transaction and commits. An exception from {@code work} rolls
     * everything back and propagates; so does a failed commit.
     */
    <T> T inWrite(Work<T> work);

    /** Runs {@code work} in one read transaction, so its reads share a snapshot. */
    <T> T inRead(Work<T> work);

    /**
     * Runs {@code work} on a connection outside any transaction. For single statements only: two
     * such calls are not in the same snapshot.
     */
    <T> T autoCommit(Auto<T> work);

    /** The database clock, read outside any transaction. */
    Instant now();

    @Override
    void close();

    /** One unit of work inside a transaction. */
    @FunctionalInterface
    interface Work<T> {

        T run(JdbcTx tx);
    }

    /** One statement outside a transaction, on a connection in auto-commit mode. */
    @FunctionalInterface
    interface Auto<T> {

        T run(Connection connection);
    }
}
