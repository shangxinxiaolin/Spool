package io.github.shangxinxiaolin.spool.store.jdbc;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.util.function.Function;

/**
 * Column readers shared by the store backends. Nullable columns keep {@code null}; an instant is an
 * integer epoch-millisecond column.
 */
public final class Rows {

    private Rows() {
    }

    public static String text(ResultSet rs, String column) throws SQLException {
        return rs.getString(column);
    }

    public static int number(ResultSet rs, String column) throws SQLException {
        return rs.getInt(column);
    }

    public static long bigNumber(ResultSet rs, String column) throws SQLException {
        return rs.getLong(column);
    }

    /** A flag column: an integer 0 or 1 on one dialect, a boolean on the other. */
    public static boolean flag(ResultSet rs, String column) throws SQLException {
        return rs.getBoolean(column);
    }

    public static Instant instant(ResultSet rs, String column) throws SQLException {
        long value = rs.getLong(column);
        return rs.wasNull() ? null : Instant.ofEpochMilli(value);
    }

    /** A nullable integer column. */
    public static Integer integer(ResultSet rs, String column) throws SQLException {
        int value = rs.getInt(column);
        return rs.wasNull() ? null : value;
    }

    /** A nullable long column. */
    public static Long longNumber(ResultSet rs, String column) throws SQLException {
        long value = rs.getLong(column);
        return rs.wasNull() ? null : value;
    }

    /** Reads a wire value and converts it, failing with the column name when the value is unknown. */
    public static <E extends Enum<E>> E wire(ResultSet rs, String column, Function<String, E> fromWire)
            throws SQLException {
        String value = rs.getString(column);
        if (value == null) {
            return null;
        }
        try {
            return fromWire.apply(value);
        } catch (IllegalArgumentException e) {
            throw new SQLException("unknown value '" + value + "' in column " + column, e);
        }
    }
}
