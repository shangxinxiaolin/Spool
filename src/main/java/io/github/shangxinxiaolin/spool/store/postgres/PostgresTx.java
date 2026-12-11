package io.github.shangxinxiaolin.spool.store.postgres;

import io.github.shangxinxiaolin.spool.store.jdbc.JdbcTx;

import java.sql.Connection;
import java.sql.SQLException;
import java.time.Instant;

/**
 * An open PostgreSQL transaction, begun and ended through the JDBC transaction API, which is how
 * a pooled connection is meant to be managed. The isolation level is the default {@code READ
 * COMMITTED}: correctness rests on row locks and conditional updates, not on a snapshot.
 *
 * <p>Rows are locked with {@code SELECT ... FOR UPDATE}. Such a statement waits for a lock, and a
 * clock read before that wait is earlier than the time the transaction must compare against once
 * it holds the lock, so every lock drops the clock read so far and the next {@link #dbNow()}
 * reads it again (design rule F5).
 */
final class PostgresTx extends JdbcTx {

    /** PostgreSQL's clock: UTC epoch milliseconds, truncated, as a {@code bigint}. */
    static final String CLOCK = "SELECT TRUNC(EXTRACT(EPOCH FROM clock_timestamp()) * 1000)::BIGINT";

    /**
     * The advisory lock that serializes schema migrations of one database. The number is arbitrary
     * but fixed; it is the bytes of "SPOOLMIG".
     */
    static final long SCHEMA_LOCK = 0x53504F4F4C4D4947L;

    private Instant now;

    PostgresTx(Connection connection) {
        super(connection);
    }

    /** The database clock, read once after the latest lock this transaction waited for. */
    @Override
    public Instant dbNow() {
        if (now == null) {
            now = Instant.ofEpochMilli(scalar(CLOCK));
        }
        return now;
    }

    @Override
    protected void lockTaken() {
        now = null;
    }

    @Override
    protected String lockSuffix() {
        return " FOR UPDATE";
    }

    @Override
    public String skipLockedSuffix() {
        return " FOR UPDATE SKIP LOCKED";
    }

    /**
     * The JSON columns are of type {@code json}, which takes no {@code varchar} parameter
     * directly; the cast tells the server to read the parameter as JSON.
     */
    @Override
    protected String jsonParameter() {
        return "?::json";
    }

    @Override
    public boolean tableExists(String table) {
        return Boolean.TRUE.equals(queryOne("SELECT to_regclass(?) IS NOT NULL", rs -> rs.getBoolean(1), table));
    }

    /** An advisory lock held by this transaction alone: it is released with the commit or the rollback. */
    @Override
    public void lockSchema() {
        query("SELECT pg_advisory_xact_lock(?)", rs -> null, SCHEMA_LOCK);
    }

    @Override
    protected void doCommit() throws SQLException {
        connection().commit();
    }

    @Override
    protected void doRollback() throws SQLException {
        connection().rollback();
    }
}
