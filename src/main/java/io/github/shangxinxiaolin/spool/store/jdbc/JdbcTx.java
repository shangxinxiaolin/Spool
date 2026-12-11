package io.github.shangxinxiaolin.spool.store.jdbc;

import io.github.shangxinxiaolin.spool.store.error.StoreException;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

/**
 * One open transaction on a JDBC connection, with the statement helpers the store backends need.
 * A transaction is either {@linkplain #commit() committed} or rolled back exactly once: an explicit
 * {@link #rollback()}, or the {@link #close()} of a transaction that was never committed. After
 * either, every helper throws {@link IllegalStateException}, so a stale handle cannot write.
 *
 * <p>A backend supplies how its dialect begins, commits and rolls back a transaction, what its
 * clock and its row lock look like, and how a JSON parameter and a schema lookup are written.
 */
public abstract class JdbcTx implements AutoCloseable {

    /** Where a statement takes a JSON parameter; {@link #jsonParameter()} says how it is written. */
    private static final String JSON = "{json}";

    private final Connection connection;
    private boolean finished;

    protected JdbcTx(Connection connection) {
        this.connection = connection;
    }

    protected final Connection connection() {
        return connection;
    }

    /** Whether this transaction has been committed or rolled back. */
    public final boolean isFinished() {
        return finished;
    }

    /** Commits. If the commit itself fails the transaction stays open for {@link #close()} to roll back. */
    public final void commit() {
        ensureOpen();
        try {
            doCommit();
            finished = true;
        } catch (SQLException e) {
            throw new StoreException("commit", e);
        }
    }

    /** Rolls back unless the transaction already ended. Rolling back twice is a no-op. */
    public final void rollback() {
        if (finished) {
            return;
        }
        try {
            doRollback();
        } catch (SQLException e) {
            throw new StoreException("rollback", e);
        } finally {
            finished = true;
        }
    }

    @Override
    public final void close() {
        rollback();
    }

    protected abstract void doCommit() throws SQLException;

    protected abstract void doRollback() throws SQLException;

    protected final void ensureOpen() {
        if (finished) {
            throw new IllegalStateException("transaction already finished");
        }
    }

    /**
     * The database clock, read once and then cached, so every comparison and timestamp written in
     * this transaction uses the same instant. It is read after the transaction's locks were taken:
     * a lease compared against a clock from before a wait for a lock would be admitted on a time
     * that has already passed.
     */
    public abstract Instant dbNow();

    /** Epoch milliseconds of {@link #dbNow()}, for binding to a statement. */
    public final long dbNowMillis() {
        return dbNow().toEpochMilli();
    }

    /**
     * Suffix that makes a SELECT lock every row it returns for the rest of the transaction,
     * waiting for a row that another transaction holds. Empty where the database is already
     * locked as a whole.
     */
    protected abstract String lockSuffix();

    /**
     * Suffix that makes a SELECT lock every row it returns and leave out the rows that another
     * transaction holds. A claimer uses it to take what is free instead of queueing behind
     * another claimer.
     */
    public abstract String skipLockedSuffix();

    /** How the dialect writes a JSON parameter in place of {@code {json}}. */
    protected abstract String jsonParameter();

    /** Whether a table of that name exists in the schema this connection uses. */
    public abstract boolean tableExists(String table);

    /**
     * Keeps concurrent schema migrations out until this transaction ends. A no-op where the
     * transaction already holds the only write lock there is.
     */
    public abstract void lockSchema();

    /**
     * Runs a SELECT that locks every row it returns, waiting for a row that another transaction
     * holds.
     */
    public final <T> List<T> lock(String sql, RowMapper<T> mapper, Object... args) {
        List<T> rows = query(sql + lockSuffix(), mapper, args);
        // the statement may have waited: a clock read before that wait belongs to an earlier time
        lockTaken();
        return rows;
    }

    /** {@link #lock}, returning the first row or {@code null} when there is none. */
    public final <T> T lockOne(String sql, RowMapper<T> mapper, Object... args) {
        List<T> rows = lock(sql, mapper, args);
        return rows.isEmpty() ? null : rows.get(0);
    }

    /** Called after a statement that may have waited for a lock. A backend that locks rows drops its clock here. */
    protected void lockTaken() {
    }

    /** Executes an insert, update or delete and returns the affected row count. */
    public final int update(String sql, Object... args) {
        ensureOpen();
        try (PreparedStatement statement = connection.prepareStatement(sql(sql))) {
            bind(statement, args);
            return statement.executeUpdate();
        } catch (SQLException e) {
            throw new StoreException("update failed: " + sql, e);
        }
    }

    /** Executes a query, or an insert and update that returns rows. */
    public final <T> List<T> query(String sql, RowMapper<T> mapper, Object... args) {
        ensureOpen();
        try (PreparedStatement statement = connection.prepareStatement(sql(sql))) {
            bind(statement, args);
            try (ResultSet rows = statement.executeQuery()) {
                List<T> result = new ArrayList<>();
                while (rows.next()) {
                    result.add(mapper.map(rows));
                }
                return result;
            }
        } catch (SQLException e) {
            throw new StoreException("query failed: " + sql, e);
        }
    }

    /** The first row of a query, or {@code null} when there is none. */
    public final <T> T queryOne(String sql, RowMapper<T> mapper, Object... args) {
        List<T> rows = query(sql, mapper, args);
        return rows.isEmpty() ? null : rows.get(0);
    }

    /** Reads a single integer column; {@code 0} when the query returns no row. */
    public final long scalar(String sql, Object... args) {
        Long value = queryOne(sql, rs -> rs.getLong(1), args);
        return value == null ? 0L : value;
    }

    /** Executes a statement that returns no rows. */
    public final void execute(String sql) {
        ensureOpen();
        try (PreparedStatement statement = connection.prepareStatement(sql(sql))) {
            statement.executeUpdate();
        } catch (SQLException e) {
            throw new StoreException("statement failed: " + sql, e);
        }
    }

    /** The statement with every JSON parameter written the way this dialect binds one. */
    private String sql(String statement) {
        return statement.indexOf(JSON) < 0 ? statement : statement.replace(JSON, jsonParameter());
    }

    /**
     * Binds arguments by type: {@code String}, {@code Integer}, {@code Long}, {@code Boolean},
     * {@code Instant} (as epoch milliseconds) and {@code null}. Enums are refused on purpose: callers
     * pass the wire value, because one dialect stores a name and the other a code.
     */
    protected static void bind(PreparedStatement statement, Object... args) throws SQLException {
        for (int i = 0; i < args.length; i++) {
            int index = i + 1;
            switch (args[i]) {
                case null -> statement.setObject(index, null);
                case String value -> statement.setString(index, value);
                case Integer value -> statement.setInt(index, value);
                case Long value -> statement.setLong(index, value);
                case Boolean value -> statement.setBoolean(index, value);
                case Instant value -> statement.setLong(index, value.toEpochMilli());
                default -> throw new IllegalArgumentException(
                        "cannot bind " + args[i].getClass().getName());
            }
        }
    }
}
