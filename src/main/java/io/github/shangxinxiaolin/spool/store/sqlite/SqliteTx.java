package io.github.shangxinxiaolin.spool.store.sqlite;

import io.github.shangxinxiaolin.spool.store.error.StoreException;
import io.github.shangxinxiaolin.spool.store.jdbc.JdbcTx;

import java.sql.Connection;
import java.sql.SQLException;
import java.time.Instant;

/**
 * An open SQLite transaction. The connection stays in auto-commit mode; the transaction is opened
 * and closed with SQL statements, because the Xerial driver rejects {@code commit()} and
 * {@code rollback()} on an auto-commit connection and its {@code setAutoCommit(false)} begins a
 * DEFERRED transaction.
 *
 * <p>Write transactions are always {@code BEGIN IMMEDIATE}: the database write lock is taken before
 * the first statement, so a later read-then-write never fails while upgrading its lock.
 */
public final class SqliteTx extends JdbcTx {

    /** SQLite's clock: UTC epoch milliseconds with sub-millisecond precision, as an integer. */
    public static final String CLOCK = "SELECT CAST(unixepoch('subsec') * 1000 AS INTEGER)";

    private Instant now;

    private SqliteTx(Connection connection) {
        super(connection);
    }

    /** Opens a write transaction and takes the database write lock. */
    public static SqliteTx beginImmediate(Connection connection) {
        begin(connection, "BEGIN IMMEDIATE");
        return new SqliteTx(connection);
    }

    /** Opens a read transaction: several reads then see the same snapshot without blocking writers. */
    public static SqliteTx beginRead(Connection connection) {
        begin(connection, "BEGIN");
        return new SqliteTx(connection);
    }

    private static void begin(Connection connection, String statement) {
        try (var sql = connection.createStatement()) {
            sql.executeUpdate(statement);
        } catch (SQLException e) {
            throw new StoreException(statement, e);
        }
    }

    /**
     * The database clock read after the transaction began. Read once and then cached, so every
     * comparison and timestamp written in this transaction uses the same instant.
     */
    public Instant dbNow() {
        if (now == null) {
            now = Instant.ofEpochMilli(scalar(CLOCK));
        }
        return now;
    }

    /** Epoch milliseconds of {@link #dbNow()}, for binding to a statement. */
    public long dbNowMillis() {
        return dbNow().toEpochMilli();
    }

    @Override
    protected void doCommit() throws SQLException {
        try (var sql = connection().createStatement()) {
            sql.executeUpdate("COMMIT");
        }
    }

    @Override
    protected void doRollback() throws SQLException {
        try (var sql = connection().createStatement()) {
            sql.executeUpdate("ROLLBACK");
        }
    }
}
