package io.github.shangxinxiaolin.spool.runtime;

import io.github.shangxinxiaolin.spool.api.config.RegisterOptions;
import io.github.shangxinxiaolin.spool.api.control.Client;
import io.github.shangxinxiaolin.spool.api.step.wait.ApprovalRequest;
import io.github.shangxinxiaolin.spool.api.step.wait.WaitOptions;
import io.github.shangxinxiaolin.spool.journal.event.EventType;
import io.github.shangxinxiaolin.spool.store.model.Run;
import io.github.shangxinxiaolin.spool.store.model.RunStatus;
import io.github.shangxinxiaolin.spool.store.wait.approval.Approval;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The durable waits: a suspended run holds no thread, and only its resolution wakes it. */
class WaitStepsTest {

    @TempDir
    Path dir;

    @Test
    void aSignalWakesASuspendedRun() throws Exception {
        try (RuntimeFixture fx = RuntimeFixture.open(db())) {
            fx.runtime.register("waiter", (ctx, input) -> "{\"got\":" + ctx.waitForSignal("go") + "}",
                    RegisterOptions.of("1.0.0"));
            fx.startWorker();
            String id = fx.start("waiter", "null");

            Run waiting = fx.awaitStatus(id, RunStatus.SUSPENDED);
            assertEquals(RunStatus.SUSPENDED, waiting.status());
            assertTrue(fx.events(id).stream().anyMatch(e -> e.type() == EventType.STEP_WAITING));

            fx.runtime.client().signal(id, null, "go", "{\"ok\":true}");
            Run run = fx.await(id);

            assertEquals(RunStatus.COMPLETED, run.status(), () -> "run ended as " + run.status() + " " + run.error());
            assertEquals("{\"got\":{\"ok\":true}}", run.output());
            // the signal itself woke the run: the next fragment is a recovery of the suspended one
            assertTrue(fx.events(id).stream().anyMatch(e -> e.type() == EventType.RUN_RECOVERED));
            fx.assertConsistent(id);
        }
    }

    @Test
    void aSignalThatArrivesFirstIsConsumedWithoutSuspending() throws Exception {
        try (RuntimeFixture fx = RuntimeFixture.open(db())) {
            fx.runtime.register("waiter", (ctx, input) -> ctx.waitForSignal("go"), RegisterOptions.of("1.0.0"));
            String id = fx.start("waiter", "null");
            // nobody waits for it yet: the signal sits in the inbox until the run gets there
            fx.runtime.client().signal(id, null, "go", "\"early\"");
            fx.startWorker();

            Run run = fx.await(id);

            assertEquals(RunStatus.COMPLETED, run.status(), () -> "run ended as " + run.status() + " " + run.error());
            assertEquals("\"early\"", run.output());
            List<EventType> types = fx.events(id).stream().map(e -> e.type()).toList();
            assertTrue(types.contains(EventType.STEP_RESUMED), types.toString());
            assertFalse(types.contains(EventType.STEP_WAITING), "the step never waited: " + types);
            // one fragment was enough
            assertEquals(1, types.stream().filter(t -> t == EventType.RUN_STARTED || t == EventType.RUN_RECOVERED)
                    .count(), types.toString());
            fx.assertConsistent(id);
        }
    }

    @Test
    void theSameSignalIsDeliveredOnce() throws Exception {
        try (RuntimeFixture fx = RuntimeFixture.open(db())) {
            fx.runtime.register("waiter", (ctx, input) ->
                    "[" + ctx.waitForSignal("go") + "," + ctx.waitForSignal("go") + "]", RegisterOptions.of("1.0.0"));
            String id = fx.start("waiter", "null");
            Client client = fx.runtime.client();
            client.signal(id, "s-1", "go", "1");
            client.signal(id, "s-1", "go", "1");
            fx.startWorker();

            Run once = fx.awaitStatus(id, RunStatus.SUSPENDED);
            assertEquals(RunStatus.SUSPENDED, once.status(), "the second wait has no signal yet");
            // the second delivery of s-1 was a no-op: one event for two sends
            assertEquals(1, fx.events(id).stream().filter(e -> e.type() == EventType.SIGNAL_RECEIVED).count());
            client.signal(id, "s-2", "go", "2");
            Run run = fx.await(id);

            assertEquals(RunStatus.COMPLETED, run.status(), () -> "run ended as " + run.status() + " " + run.error());
            assertEquals("[1,2]", run.output());
            assertEquals(2, fx.events(id).stream().filter(e -> e.type() == EventType.SIGNAL_RECEIVED).count());
            fx.assertConsistent(id);
        }
    }

    @Test
    void aSignalWaitThatTimesOutRaisesATimeout() throws Exception {
        try (RuntimeFixture fx = RuntimeFixture.open(db())) {
            fx.runtime.register("waiter", (ctx, input) ->
                    ctx.waitForSignal("never", WaitOptions.withTimeout(Duration.ofMillis(200))),
                    RegisterOptions.of("1.0.0"));
            fx.startWorker();

            Run run = fx.await(fx.start("waiter", "null"));

            assertEquals(RunStatus.FAILED, run.status());
            assertEquals("Timeout", run.error().kind());
            assertEquals("wait_timeout", run.error().code());
            // the wait was resolved, not failed: a timeout is one of its outcomes
            assertEquals("succeeded", fx.store.loadJournal(run.id()).steps().get(1).state().wire());
            fx.assertConsistent(run.id());
        }
    }

    @Test
    void aSleepLastsUntilItsTimerFiresAndTheClockReplaysTheSameValue() throws Exception {
        AtomicReference<Instant> firstReading = new AtomicReference<>();
        try (RuntimeFixture fx = RuntimeFixture.open(db())) {
            fx.runtime.register("sleeper", (ctx, input) -> {
                Instant before = ctx.now();
                firstReading.compareAndSet(null, before);
                ctx.sleep(Duration.ofMillis(400));
                // after the sleep the function runs again from the top: the first reading must repeat
                long slept = ctx.now().toEpochMilli() - before.toEpochMilli();
                return "{\"same\":" + before.equals(firstReading.get()) + ",\"slept\":" + slept + "}";
            }, RegisterOptions.of("1.0.0"));
            fx.startWorker();
            long started = System.nanoTime();

            Run run = fx.await(fx.start("sleeper", "null"));

            assertEquals(RunStatus.COMPLETED, run.status(), () -> "run ended as " + run.status() + " " + run.error());
            assertTrue(run.output().startsWith("{\"same\":true,\"slept\":"), run.output());
            assertTrue(Duration.ofNanos(System.nanoTime() - started).compareTo(Duration.ofMillis(400)) >= 0);
            assertTrue(fx.events(run.id()).stream().anyMatch(e -> e.type() == EventType.TIMER_FIRED));
            fx.assertConsistent(run.id());
        }
    }

    @Test
    void anApprovalKeepsItsRequestAndExpiresWhenNobodyDecides() throws Exception {
        try (RuntimeFixture fx = RuntimeFixture.open(db())) {
            fx.runtime.register("gated", (ctx, input) -> {
                String outcome = ctx.approval(new ApprovalRequest("Pay", "one payment",
                        "{\"amount\":1}", Duration.ofMillis(300), List.of("auditor"))).name();
                return "\"" + outcome + "\"";
            }, RegisterOptions.of("1.0.0"));
            String id = fx.start("gated", "null");
            fx.startWorker();

            Run waiting = fx.awaitStatus(id, RunStatus.SUSPENDED);
            assertEquals(RunStatus.SUSPENDED, waiting.status());
            Approval approval = fx.runtime.client().listPendingApprovals(10).get(0);
            assertTrue(approval.request().contains("\"approvers\":[\"auditor\"]"), approval.request());

            Run run = fx.await(id);

            assertEquals(RunStatus.COMPLETED, run.status(), () -> "run ended as " + run.status() + " " + run.error());
            assertEquals("\"EXPIRED\"", run.output());
            assertTrue(fx.runtime.client().listPendingApprovals(10).isEmpty());
            fx.assertConsistent(id);
        }
    }

    private String db() {
        return dir.resolve("agent.db").toString();
    }
}
