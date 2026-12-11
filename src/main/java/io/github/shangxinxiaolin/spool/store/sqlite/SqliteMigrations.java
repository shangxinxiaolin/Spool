package io.github.shangxinxiaolin.spool.store.sqlite;

import io.github.shangxinxiaolin.spool.journal.codec.Codec;
import io.github.shangxinxiaolin.spool.store.error.StoreException;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.util.List;

/**
 * Forward-only schema migrations for SQLite. Each script runs once, inside one write transaction
 * together with its bookkeeping row, so a second process that raced the first finds the version
 * already applied and returns. Scripts never change: every one is pinned by the SHA-256 of its
 * content, checked against the packaged file before it runs and against what the database recorded.
 */
final class SqliteMigrations {

    /** Version of the newest script; a worker refuses to start on a database that is newer. */
    static final int LATEST = 3;

    /** The first script that records its own checksum; it is also the one that adds the column. */
    private static final int FIRST_CHECKSUMMED = 2;

    private static final String DIRECTORY = "/io/github/shangxinxiaolin/spool/store/sqlite/migrations/";

    private record Script(int version, String file, String sha256) {
    }

    private static final List<Script> SCRIPTS = List.of(
            new Script(1, "001_init.sql",
                    "a7955dd6b4c0b003f5e1573b35f628390e1b625f0c9d1c6e4b81b7a4259cecbe"),
            new Script(2, "002_projection_columns.sql",
                    "8671a78a8b877aa4584832f742faae5911127197e3c0e0d34eb7537288716276"),
            new Script(3, "003_run_budgets.sql",
                    "9abae33f50b696fbf2f78453d4953018d0d0429dc60fb4db5d8d8b6664ecb169"));

    private SqliteMigrations() {
    }

    /** Applies every script that is not applied yet. A no-op on an up-to-date database. */
    static void apply(SqliteSession session) {
        session.inWrite(tx -> {
            int applied = version(tx);
            if (applied > LATEST) {
                throw new StoreException("database schema version " + applied
                        + " is newer than the latest known version " + LATEST);
            }
            for (Script script : SCRIPTS) {
                String sql = read(script);
                if (script.version() <= applied) {
                    if (applied >= FIRST_CHECKSUMMED) {
                        verifyRecorded(tx, script, sql);
                    }
                    continue;
                }
                SqliteScript.run(tx, sql);
                record(tx, script, sql);
            }
            return null;
        });
    }

    /** Highest applied version, {@code 0} on an empty database. */
    static int version(SqliteSession session) {
        return session.inRead(SqliteMigrations::version);
    }

    private static int version(SqliteTx tx) {
        long tables = tx.scalar(
                "SELECT COUNT(*) FROM sqlite_master WHERE type = 'table' AND name = 'schema_migrations'");
        return tables == 0 ? 0 : Math.toIntExact(
                tx.scalar("SELECT COALESCE(MAX(version), 0) FROM schema_migrations"));
    }

    private static void record(SqliteTx tx, Script script, String sql) {
        if (script.version() < FIRST_CHECKSUMMED) {
            tx.update("INSERT INTO schema_migrations (version, name, applied_at) VALUES (?, ?, ?)",
                    script.version(), script.file(), tx.dbNowMillis());
            return;
        }
        tx.update("INSERT INTO schema_migrations (version, name, applied_at, checksum) VALUES (?, ?, ?, ?)",
                script.version(), script.file(), tx.dbNowMillis(), checksum(sql));
    }

    /** Refuses a database that was migrated from a script other than the one this build carries. */
    private static void verifyRecorded(SqliteTx tx, Script script, String sql) {
        String recorded = tx.queryOne("SELECT checksum FROM schema_migrations WHERE version = ?",
                rs -> rs.getString(1), script.version());
        if (recorded != null && !recorded.equals(checksum(sql))) {
            throw new StoreException("migration " + script.version() + " was applied from a different script: "
                    + "the database recorded " + recorded + ", this build carries " + checksum(sql));
        }
    }

    /** Reads a packaged script and refuses it when its content no longer matches the pinned digest. */
    private static String read(Script script) {
        String sql;
        try (InputStream in = SqliteMigrations.class.getResourceAsStream(DIRECTORY + script.file())) {
            if (in == null) {
                throw new StoreException("missing migration resource " + script.file());
            }
            sql = new String(in.readAllBytes(), StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new UncheckedIOException("read migration " + script.file(), e);
        }
        if (!checksum(sql).equals(script.sha256())) {
            throw new StoreException("packaged migration " + script.file() + " does not match its checksum");
        }
        return sql;
    }

    private static String checksum(String sql) {
        return Codec.sha256Hex(sql.getBytes(StandardCharsets.UTF_8));
    }
}
