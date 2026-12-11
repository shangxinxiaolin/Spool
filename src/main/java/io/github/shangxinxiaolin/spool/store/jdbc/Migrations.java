package io.github.shangxinxiaolin.spool.store.jdbc;

import io.github.shangxinxiaolin.spool.journal.codec.Codec;
import io.github.shangxinxiaolin.spool.store.error.StoreException;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

/**
 * Forward-only schema migrations, shared by every backend. Each backend names its own scripts and
 * pins the SHA-256 of each. A script runs once, inside one write transaction together with its
 * bookkeeping row, so a second process that raced the first finds the version already applied and
 * returns. Scripts never change: every one is pinned by the SHA-256 of its content, checked
 * against the packaged file before it runs and against what the database recorded.
 *
 * <p>The digest is taken over the script with line endings normalized to LF, so that a checkout
 * on one operating system packages the same migration as a checkout on another.
 */
public final class Migrations {

    /** The first script that records its own checksum; it is also the one that adds the column. */
    private static final int FIRST_CHECKSUMMED = 2;

    /** One packaged script: its version, its file name and the pinned digest of its content. */
    public record Script(int version, String file, String sha256) {
    }

    private final String directory;
    private final List<Script> scripts;
    private final int latest;

    /**
     * The scripts of one backend, in the resource {@code directory} that ends with a slash. The
     * version of the last script is the schema version this build carries.
     */
    public Migrations(String directory, List<Script> scripts) {
        if (scripts.isEmpty()) {
            throw new IllegalArgumentException("a backend needs at least one migration script");
        }
        List<Script> ordered = new ArrayList<>(scripts);
        ordered.sort(Comparator.comparingInt(Script::version));
        for (int i = 1; i < ordered.size(); i++) {
            if (ordered.get(i).version() <= ordered.get(i - 1).version()) {
                throw new IllegalArgumentException("migration versions must increase: " + scripts);
            }
        }
        this.directory = directory.endsWith("/") ? directory : directory + "/";
        this.scripts = List.copyOf(ordered);
        this.latest = ordered.getLast().version();
    }

    /** The schema version this build carries; a worker refuses to start on a database that is newer. */
    public int latest() {
        return latest;
    }

    /** The scripts the backend carries, in version order. */
    public List<Script> scripts() {
        return scripts;
    }

    /** Applies every script that is not applied yet. A no-op on an up-to-date database. */
    void apply(Session session) {
        session.inWrite(tx -> {
            tx.lockSchema();
            int applied = version(tx);
            if (applied > latest) {
                throw new StoreException("database schema version " + applied
                        + " is newer than the latest known version " + latest);
            }
            for (Script script : scripts) {
                String sql = read(script);
                if (script.version() <= applied) {
                    if (applied >= FIRST_CHECKSUMMED) {
                        verifyRecorded(tx, script, sql);
                    }
                    continue;
                }
                ScriptRunner.run(tx, sql);
                record(tx, script, sql);
            }
            return null;
        });
    }

    /** Highest applied version, {@code 0} on an empty database. */
    int version(Session session) {
        return session.inRead(Migrations::version);
    }

    private static int version(JdbcTx tx) {
        return tx.tableExists("schema_migrations")
                ? Math.toIntExact(tx.scalar("SELECT COALESCE(MAX(version), 0) FROM schema_migrations"))
                : 0;
    }

    private static void record(JdbcTx tx, Script script, String sql) {
        if (script.version() < FIRST_CHECKSUMMED) {
            tx.update("INSERT INTO schema_migrations (version, name, applied_at) VALUES (?, ?, ?)",
                    script.version(), script.file(), tx.dbNowMillis());
            return;
        }
        tx.update("INSERT INTO schema_migrations (version, name, applied_at, checksum) VALUES (?, ?, ?, ?)",
                script.version(), script.file(), tx.dbNowMillis(), checksum(sql));
    }

    /** Refuses a database that was migrated from a script other than the one this build carries. */
    private static void verifyRecorded(JdbcTx tx, Script script, String sql) {
        String recorded = tx.queryOne("SELECT checksum FROM schema_migrations WHERE version = ?",
                rs -> rs.getString(1), script.version());
        if (recorded != null && !recorded.equals(checksum(sql))) {
            throw new StoreException("migration " + script.version() + " was applied from a different script: "
                    + "the database recorded " + recorded + ", this build carries " + checksum(sql));
        }
    }

    /** Reads a packaged script and refuses it when its content no longer matches the pinned digest. */
    private String read(Script script) {
        String sql;
        try (InputStream in = Migrations.class.getResourceAsStream(directory + script.file())) {
            if (in == null) {
                throw new StoreException("missing migration resource " + script.file());
            }
            sql = new String(in.readAllBytes(), StandardCharsets.UTF_8).replace("\r\n", "\n");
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
