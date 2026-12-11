package io.github.shangxinxiaolin.spool.runtime;

import io.github.shangxinxiaolin.spool.api.config.RegisterOptions;
import io.github.shangxinxiaolin.spool.journal.event.EventType;
import io.github.shangxinxiaolin.spool.store.model.ClaimQuery;
import io.github.shangxinxiaolin.spool.store.model.Run;
import io.github.shangxinxiaolin.spool.store.model.RunStatus;
import io.github.shangxinxiaolin.spool.store.postgres.PostgresTestDatabase;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * Two runtimes, each with its own pool of connections, over one PostgreSQL database: what a
 * service running in several JVMs looks like. The scenarios a single runtime already covers
 * elsewhere run over PostgreSQL too, through {@code -Dspool.test.store=postgres}.
 */
class PostgresRuntimeTest {

    @BeforeAll
    static void database() {
        PostgresTestDatabase.require();
    }

    @Test
    void aRunWhoseWorkerVanishedIsTakenOverByAnotherRuntime() throws Exception {
        AtomicInteger ran = new AtomicInteger();
        String id;
        try (RuntimeFixture first = RuntimeFixture.open(PostgresTestDatabase.postgres("takeover"))) {
            first.runtime.register("agent", (ctx, input) -> "1", RegisterOptions.of("1.0.0"));
            id = first.start("agent", "null");
            // a worker in some other process that claimed the run and then died: no heartbeat, no event after the claim
            first.store.claimNext(new ClaimQuery("default", "ghost", Duration.ofMillis(300), 1, false,
                    List.of(new ClaimQuery.Version("agent", "1.0.0"))));
        }
        try (RuntimeFixture second = RuntimeFixture.open(PostgresTestDatabase.postgres("takeover"))) {
            second.runtime.register("agent", (ctx, input) -> {
                ran.incrementAndGet();
                return "1";
            }, RegisterOptions.of("1.0.0"));
            second.startWorker();

            Run run = second.await(id);

            assertEquals(RunStatus.COMPLETED, run.status(), () -> "run ended as " + run.status() + " " + run.error());
            assertEquals(1, ran.get(), "the dead worker never got to run it: the new one did, once");
            assertEquals(List.of(EventType.RUN_STARTED, EventType.RUN_RECOVERED, EventType.RUN_COMPLETED),
                    second.events(id).stream().map(e -> e.type()).toList());
            second.assertConsistent(id);
        }
    }

    @Test
    void aSignalSentFromAnotherRuntimeWakesTheRun() throws Exception {
        try (RuntimeFixture executing = RuntimeFixture.open(PostgresTestDatabase.postgres("signal"));
             RuntimeFixture controlling = RuntimeFixture.open(PostgresTestDatabase.postgres("signal"))) {
            executing.runtime.register("waiter", (ctx, input) -> "{\"got\":" + ctx.waitForSignal("go") + "}",
                    RegisterOptions.of("1.0.0"));
            executing.startWorker();
            String id = executing.start("waiter", "null");
            executing.awaitStatus(id, RunStatus.SUSPENDED);

            // the control plane of the other process delivers the signal over its own connections
            controlling.runtime.client().signal(id, null, "go", "{\"ok\":true}");
            Run run = executing.await(id);

            assertEquals(RunStatus.COMPLETED, run.status(), () -> "run ended as " + run.status() + " " + run.error());
            assertEquals("{\"got\":{\"ok\":true}}", run.output());
            executing.assertConsistent(id);
        }
    }
}
