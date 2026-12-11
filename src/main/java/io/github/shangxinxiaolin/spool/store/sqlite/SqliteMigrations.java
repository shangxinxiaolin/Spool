package io.github.shangxinxiaolin.spool.store.sqlite;

import io.github.shangxinxiaolin.spool.store.jdbc.Migrations;

import java.util.List;

/** The packaged SQLite scripts and the digest pinned to each. */
public final class SqliteMigrations {

    /** The scripts, in version order; the last one's version is the schema version of this build. */
    public static final Migrations MIGRATIONS = new Migrations(
            "/io/github/shangxinxiaolin/spool/store/sqlite/migrations/", List.of(
            new Migrations.Script(1, "001_init.sql",
                    "a7955dd6b4c0b003f5e1573b35f628390e1b625f0c9d1c6e4b81b7a4259cecbe"),
            new Migrations.Script(2, "002_projection_columns.sql",
                    "8671a78a8b877aa4584832f742faae5911127197e3c0e0d34eb7537288716276"),
            new Migrations.Script(3, "003_run_budgets.sql",
                    "9abae33f50b696fbf2f78453d4953018d0d0429dc60fb4db5d8d8b6664ecb169")));

    private SqliteMigrations() {
    }
}
