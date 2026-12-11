package io.github.shangxinxiaolin.spool.store.postgres;

import io.github.shangxinxiaolin.spool.store.jdbc.Migrations;
import io.github.shangxinxiaolin.spool.store.sqlite.SqliteMigrations;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * One schema version has to mean the same thing on both backends, so a worker built for one can
 * tell whether a database of the other is at its version. That holds only while the two carry the
 * same script versions; a script added to one dialect alone would break it.
 */
class PairedMigrationsTest {

    @Test
    void bothBackendsCarryTheSameScriptVersionsAndNames() {
        assertEquals(names(SqliteMigrations.MIGRATIONS), names(PostgresMigrations.MIGRATIONS),
                "a migration was added to one dialect alone");
        assertEquals(SqliteMigrations.MIGRATIONS.latest(), PostgresMigrations.MIGRATIONS.latest());
    }

    private static List<String> names(Migrations migrations) {
        return migrations.scripts().stream().map(script -> script.version() + " " + script.file()).toList();
    }
}
