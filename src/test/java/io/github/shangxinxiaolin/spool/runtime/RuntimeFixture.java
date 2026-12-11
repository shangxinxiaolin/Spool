package io.github.shangxinxiaolin.spool.runtime;

import io.github.shangxinxiaolin.spool.api.Runtime;
import io.github.shangxinxiaolin.spool.api.config.Options;
import io.github.shangxinxiaolin.spool.api.config.RunOptions;
import io.github.shangxinxiaolin.spool.api.config.WorkerOptions;
import io.github.shangxinxiaolin.spool.api.control.Worker;
import io.github.shangxinxiaolin.spool.journal.event.Event;
import io.github.shangxinxiaolin.spool.journal.projection.Journal;
import io.github.shangxinxiaolin.spool.store.Store;
import io.github.shangxinxiaolin.spool.store.model.Run;
import io.github.shangxinxiaolin.spool.store.model.RunStatus;
import io.github.shangxinxiaolin.spool.store.postgres.PostgresTestDatabase;
import io.github.shangxinxiaolin.spool.store.sqlite.SqliteStore;

import java.time.Duration;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * A runtime over one database with polling fast enough for a test. The worker runs on a
 * platform thread, as an embedding application would run it, and is drained when the fixture closes.
 *
 * <p>The database is SQLite, at the given path. With {@code -Dspool.test.store=postgres} it is
 * PostgreSQL instead, one schema standing for each path, so that the same scenarios run against
 * the other backend and have to hold there as well.
 */
public final class RuntimeFixture implements AutoCloseable {

    private static final Duration AWAIT = Duration.ofSeconds(20);
    private static final boolean POSTGRES = "postgres".equals(System.getProperty("spool.test.store"));

    public final Store store;
    public final Runtime runtime;
    private Worker worker;
    private Thread workerThread;

    private RuntimeFixture(Store store, Runtime runtime) {
        this.store = store;
        this.runtime = runtime;
    }

    /** A runtime over a migrated database at {@code path}; {@code ":memory:"} for a private one. */
    public static RuntimeFixture open(String path) {
        return open(migrated(path));
    }

    /** A runtime over an already migrated database, with the options of the caller's choosing. */
    public static RuntimeFixture open(String path, Options options) {
        return new RuntimeFixture(options.store(), Runtime.create(options));
    }

    /** A runtime over an already migrated database, with polling fast enough for a test. */
    public static RuntimeFixture open(Store store) {
        return new RuntimeFixture(store, Runtime.create(fastOptions(store).build()));
    }

    /** Options over an already migrated store, with polling fast enough for a test. */
    public static Options.Builder fastOptions(Store store) {
        return Options.builder(store)
                .pollInterval(Duration.ofMillis(20))
                .timerPollInterval(Duration.ofMillis(40))
                .interruptGrace(Duration.ofMillis(500));
    }

    /**
     * A migrated database at {@code path}; {@code ":memory:"} for a private one. Two calls with
     * the same path give the same database. Which backend it is follows the class comment.
     */
    public static Store migrated(String path) {
        if (POSTGRES) {
            return PostgresTestDatabase.postgres(path);
        }
        SqliteStore store = SqliteStore.open(path);
        store.migrate();
        return store;
    }

    /** Starts a worker of this runtime on a platform thread. Registration must be complete by now. */
    public RuntimeFixture startWorker(int concurrency) {
        worker = runtime.newWorker(WorkerOptions.builder().concurrency(concurrency).build());
        workerThread = Thread.ofPlatform().name("fixture-worker").daemon(true).start(worker::run);
        return this;
    }

    public RuntimeFixture startWorker() {
        return startWorker(4);
    }

    public String start(String agentType, String input) {
        return runtime.start(RunOptions.of(agentType, input)).id();
    }

    public String start(RunOptions options) {
        return runtime.start(options).id();
    }

    /** Waits until the run ends and returns it. */
    public Run await(String runId) throws Exception {
        return runtime.client().await(runId, AWAIT);
    }

    /** Waits until the run reaches the given status; returns at once if the run ended first. */
    public Run awaitStatus(String runId, RunStatus status) throws InterruptedException {
        long until = System.nanoTime() + AWAIT.toNanos();
        while (System.nanoTime() < until) {
            Run run = runtime.client().get(runId);
            if (run.status() == status || run.status().isTerminal()) {
                return run;
            }
            Thread.sleep(10);
        }
        throw new AssertionError("run " + runId + " never reached " + status);
    }

    public List<Event> events(String runId) {
        return runtime.client().events(runId, 0, 100_000);
    }

    /** The invariant the whole design rests on: the projection is what folding the events gives. */
    public void assertConsistent(String runId) {
        assertEquals(Journal.fold(events(runId)), store.loadJournal(runId).steps(),
                "fold(events) must equal the projection of run " + runId);
    }

    /** Drains the worker and closes the runtime; a test thread that is interrupted meanwhile keeps its status. */
    @Override
    public void close() {
        runtime.close();
        if (workerThread != null) {
            try {
                workerThread.join(AWAIT.toMillis());
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
    }
}
