/**
 * The gauntlet: one barrier per behaviour the runtime promises, and a build counts as qualified
 * only when every barrier passes, on SQLite and on PostgreSQL alike.
 *
 * <p>A barrier is a test tagged {@code gauntlet}. Some live here, for behaviour that had no
 * assertion before: a worker process killed mid-step, a model call that is rate limited, a slow
 * model call, a suspended run holding no thread. Others are existing scenarios that already
 * assert a promise, tagged where they are. Run them alone with {@code mvn test -Dgroups=gauntlet};
 * {@code mvn test} always includes them.
 *
 * <p>Every barrier also checks the invariant the design rests on: folding a run's events gives
 * exactly its recorded steps.
 */
package io.github.shangxinxiaolin.spool.gauntlet;
