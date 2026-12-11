package io.github.shangxinxiaolin.spool.store.postgres;

import io.github.shangxinxiaolin.spool.store.jdbc.Migrations;

import java.util.List;

/** The packaged PostgreSQL scripts and the digest pinned to each. */
public final class PostgresMigrations {

    /**
     * The scripts, in version order and in the same versions as the SQLite scripts, so that one
     * schema version means the same thing on both backends.
     */
    public static final Migrations MIGRATIONS = new Migrations(
            "/io/github/shangxinxiaolin/spool/store/postgres/migrations/", List.of(
            new Migrations.Script(1, "001_init.sql",
                    "bd6ca5d9a83bbc4734f471a94a2fa0f3a6b474fe433dde6deb0b2f22132625e2"),
            new Migrations.Script(2, "002_projection_columns.sql",
                    "7d98b97be179757296a956b5310ed9d0add62099b58ded52e7801bee212161c9"),
            new Migrations.Script(3, "003_run_budgets.sql",
                    "3b94918fda056ee4df3ba465f49312da49614fd3a1864ada050d9adaed335ba3")));

    private PostgresMigrations() {
    }
}
