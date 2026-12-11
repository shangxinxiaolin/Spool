package io.github.shangxinxiaolin.spool.store.sqlite;

import io.github.shangxinxiaolin.spool.store.jdbc.JdbcStore;

/**
 * SQLite backend for one database file. A single connection behind a single lock is the whole
 * concurrency model, matching SQLite's single writer. Timestamps are UTC epoch milliseconds.
 *
 * <p>Every method runs on the caller's thread and completes before returning. Callers must not run
 * it on a virtual thread: the driver holds the carrier thread for the whole call.
 */
public final class SqliteStore extends JdbcStore {

    private SqliteStore(SqliteSession session) {
        super(session, SqliteMigrations.MIGRATIONS, 1);
    }

    /**
     * Opens or creates the database at {@code path}, a SQLite file name; {@code ":memory:"} opens a
     * private in-memory database. The caller still has to {@link #migrate()}.
     */
    public static SqliteStore open(String path) {
        return new SqliteStore(SqliteSession.open(path));
    }
}
