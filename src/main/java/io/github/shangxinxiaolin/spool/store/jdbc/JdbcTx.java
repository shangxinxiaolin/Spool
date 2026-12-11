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
 * <p>A backend supplies how its dialect begins, commits and rolls back a transaction.
 */
public abstract class JdbcTx implements AutoCloseable {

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

    /** Executes an insert, update or delete and returns the affected row count. */
    public final int update(String sql, Object... args) {
        ensureOpen();
        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            bind(statement, args);
            return statement.executeUpdate();
        } catch (SQLException e) {
            throw new StoreException("update failed: " + sql, e);
        }
    }

    /** Executes a query, or an insert and update that returns rows. */
    public final <T> List<T> query(String sql, RowMapper<T> mapper, Object... args) {
        ensureOpen();
        try (PreparedStatement statement = connection.prepareStatement(sql)) {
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
        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.executeUpdate();
        } catch (SQLException e) {
            throw new StoreException("statement failed: " + sql, e);
        }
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
