package io.github.shangxinxiaolin.spool.store.jdbc;

import io.github.shangxinxiaolin.spool.store.error.StoreException;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

/**
 * Statement helpers that run outside a transaction, on a connection in auto-commit mode. For single
 * statements only: two such calls are not in the same snapshot. Anything that must read consistently
 * or write opens a transaction instead.
 */
public final class AutoCommit {

    private AutoCommit() {
    }

    /** The first row of a query, or {@code null} when there is none. */
    public static <T> T queryOne(Connection connection, String sql, RowMapper<T> mapper, Object... args) {
        List<T> rows = query(connection, sql, mapper, args);
        return rows.isEmpty() ? null : rows.get(0);
    }

    /** All rows of a query. */
    public static <T> List<T> query(Connection connection, String sql, RowMapper<T> mapper, Object... args) {
        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            JdbcTx.bind(statement, args);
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

    /** Executes a statement that returns no rows, such as a {@code PRAGMA}. */
    public static void execute(Connection connection, String sql) {
        try (Statement statement = connection.createStatement()) {
            statement.executeUpdate(sql);
        } catch (SQLException e) {
            throw new StoreException("statement failed: " + sql, e);
        }
    }

    /** Reads the database clock once, outside any transaction. */
    public static Instant instant(Connection connection, String sql) {
        try (Statement statement = connection.createStatement();
             ResultSet rows = statement.executeQuery(sql)) {
            rows.next();
            return Instant.ofEpochMilli(rows.getLong(1));
        } catch (SQLException e) {
            throw new StoreException("reading the database clock failed", e);
        }
    }
}
