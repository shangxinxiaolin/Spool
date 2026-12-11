package io.github.shangxinxiaolin.spool.runtime;

import io.github.shangxinxiaolin.spool.api.config.RegisterOptions;
import io.github.shangxinxiaolin.spool.api.config.RetryPolicy;
import io.github.shangxinxiaolin.spool.api.config.ToolOptions;
import io.github.shangxinxiaolin.spool.api.error.ErrorKind;
import io.github.shangxinxiaolin.spool.api.error.StepException;
import io.github.shangxinxiaolin.spool.api.step.EffectOptions;
import io.github.shangxinxiaolin.spool.internal.executor.support.Fingerprints;
import io.github.shangxinxiaolin.spool.journal.codec.Codec;
import io.github.shangxinxiaolin.spool.journal.codec.Json;
import io.github.shangxinxiaolin.spool.journal.event.EventType;
import io.github.shangxinxiaolin.spool.journal.payload.Payloads;
import io.github.shangxinxiaolin.spool.journal.projection.Descriptor;
import io.github.shangxinxiaolin.spool.journal.projection.Journal;
import io.github.shangxinxiaolin.spool.journal.projection.StepKind;
import io.github.shangxinxiaolin.spool.store.model.ClaimQuery;
import io.github.shangxinxiaolin.spool.store.model.Run;
import io.github.shangxinxiaolin.spool.store.model.RunStatus;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** What a run does after a worker died in the middle of it, and how a failure is retried. */
class RecoveryTest {

    @TempDir
    Path dir;

    @Test
    @Tag("gauntlet")
    void aStepSafeToRetryThatLostItsReceiptIsRunAgain() throws Exception {
        AtomicInteger ran = new AtomicInteger();
        try (RuntimeFixture fx = RuntimeFixture.open(db())) {
            fx.runtime.register("agent", (ctx, input) -> ctx.effect("once", "null", (c, in) -> {
                ran.incrementAndGet();
                return "\"done\"";
            }, EffectOptions.safeToRetry()), RegisterOptions.of("1.0.0"));
            String id = fx.start("agent", "null");
            // a worker that died right after committing the intent of the first step
            leaveAnIntentBehind(fx, id, StepKind.EFFECT, "once", Fingerprints.effect("once", ""));

            fx.startWorker();
            Run run = fx.await(id);

            assertEquals(RunStatus.COMPLETED, run.status(), () -> "run ended as " + run.status() + " " + run.error());
            assertEquals("\"done\"", run.output());
            assertEquals(1, ran.get());
            // the intent of the dead worker is the only one: the new owner ran the same attempt
            assertEquals(1, count(fx, id, EventType.STEP_SCHEDULED));
            assertEquals(1, count(fx, id, EventType.RUN_RECOVERED));
            fx.assertConsistent(id);
        }
    }

    @Test
    @Tag("gauntlet")
    void aStepNotSafeToRetryThatLostItsReceiptReportsAnUnknownOutcome() throws Exception {
        AtomicInteger ran = new AtomicInteger();
        try (RuntimeFixture fx = RuntimeFixture.open(db())) {
            fx.runtime.register("agent", (ctx, input) -> ctx.effect("pay", "null", (c, in) -> {
                ran.incrementAndGet();
                return "\"paid\"";
            }), RegisterOptions.of("1.0.0"));
            String id = fx.start("agent", "null");
            leaveAnIntentBehind(fx, id, StepKind.EFFECT, "pay", Fingerprints.effect("pay", ""));

            fx.startWorker();
            Run run = fx.await(id);

            assertEquals(RunStatus.FAILED, run.status());
            assertEquals("OutcomeUnknown", run.error().kind());
            assertEquals("outcome_unknown", run.error().code());
            assertEquals(0, ran.get(), "the payment may already have happened: it is not made again");
            // the step keeps its intent and never gets a receipt: it is for the caller to reconcile
            assertEquals("scheduled", fx.store.loadJournal(id).steps().get(1).state().wire());
            fx.assertConsistent(id);
        }
    }

    @Test
    @Tag("gauntlet")
    void aTransientFailureIsRetriedAfterItsBackoffUnderTheSameKey() throws Exception {
        AtomicInteger attempts = new AtomicInteger();
        List<String> keys = new CopyOnWriteArrayList<>();
        List<Integer> numbers = new CopyOnWriteArrayList<>();
        try (RuntimeFixture fx = RuntimeFixture.open(db())) {
            fx.runtime.register("agent", (ctx, input) -> ctx.effect("flaky", "null", (c, in) -> {
                keys.add(c.idempotencyKey());
                numbers.add(c.attempt());
                if (c.attempt() < 3) {
                    throw new StepException(ErrorKind.TRANSIENT, "busy", "try again later");
                }
                return "\"ok\"";
            }, EffectOptions.builder().idempotent(true)
                    .retry(new RetryPolicy(5, Duration.ofMillis(100), 2.0, Duration.ofMillis(500))).build()),
                    RegisterOptions.of("1.0.0"));
            String id = fx.start("agent", "null");
            fx.startWorker();

            Run run = fx.await(id);

            assertEquals(RunStatus.COMPLETED, run.status(), () -> "run ended as " + run.status() + " " + run.error());
            assertEquals("\"ok\"", run.output());
            assertEquals(List.of(1, 2, 3), numbers);
            // every attempt carries the same key: that is what lets the downstream deduplicate
            String key = id + "/1";
            assertEquals(3, keys.size());
            assertTrue(keys.stream().allMatch(key::equals), keys.toString());
            assertEquals(3, count(fx, id, EventType.STEP_SCHEDULED));
            assertEquals(2, count(fx, id, EventType.STEP_FAILED));
            assertEquals(2, fx.events(id).stream()
                    .filter(e -> e.type() == EventType.TIMER_FIRED && e.payload().contains("\"retry\"")).count());
            fx.assertConsistent(id);
        }
    }

    @Test
    @Tag("gauntlet")
    void retriesStopWhenThePolicyRunsOut() throws Exception {
        AtomicInteger attempts = new AtomicInteger();
        try (RuntimeFixture fx = RuntimeFixture.open(db())) {
            fx.runtime.register("agent", (ctx, input) -> ctx.effect("flaky", "null", (c, in) -> {
                attempts.incrementAndGet();
                throw new StepException(ErrorKind.TRANSIENT, "busy", "try again later");
            }, EffectOptions.builder().idempotent(true)
                    .retry(new RetryPolicy(2, Duration.ofMillis(50), 2.0, Duration.ofMillis(200))).build()),
                    RegisterOptions.of("1.0.0"));
            fx.startWorker();

            Run run = fx.await(fx.start("agent", "null"));

            assertEquals(RunStatus.FAILED, run.status());
            assertEquals("Transient", run.error().kind());
            assertEquals("busy", run.error().code());
            assertEquals(2, attempts.get());
            assertEquals("failed", fx.store.loadJournal(run.id()).steps().get(1).state().wire());
            fx.assertConsistent(run.id());
        }
    }

    @Test
    void aTimedOutCallIsRetriedOnlyWhenTheToolIsSafeToRunAgain() throws Exception {
        AtomicInteger attempts = new AtomicInteger();
        try (RuntimeFixture fx = RuntimeFixture.open(db())) {
            fx.runtime.registerTool("charge", (ctx, input) -> {
                attempts.incrementAndGet();
                Thread.sleep(30_000);
                return "\"charged\"";
            }, ToolOptions.builder("v1").timeout(Duration.ofMillis(150)).build());
            fx.runtime.register("agent", (ctx, input) -> ctx.tool("charge", "null"), RegisterOptions.of("1.0.0"));
            fx.startWorker();

            Run run = fx.await(fx.start("agent", "null"));

            // the runtime's default policy allows three attempts; a payment that timed out gets one
            assertEquals(RunStatus.FAILED, run.status());
            assertEquals("Timeout", run.error().kind());
            assertEquals(1, attempts.get());
            fx.assertConsistent(run.id());
        }
        AtomicInteger retried = new AtomicInteger();
        try (RuntimeFixture fx = RuntimeFixture.open(otherDb())) {
            fx.runtime.registerTool("lookup", (ctx, input) -> {
                retried.incrementAndGet();
                Thread.sleep(30_000);
                return "\"looked\"";
            }, ToolOptions.builder("v1").idempotent(true).timeout(Duration.ofMillis(150)).build());
            fx.runtime.register("agent", (ctx, input) -> ctx.tool("lookup", "null"), RegisterOptions.of("1.0.0"));
            fx.startWorker();

            Run run = fx.await(fx.start("agent", "null"));

            assertEquals(RunStatus.FAILED, run.status());
            assertEquals("Timeout", run.error().kind());
            assertEquals(3, retried.get(), "a read is safe to repeat, so the default policy applies");
            fx.assertConsistent(run.id());
        }
    }

    @Test
    @Tag("gauntlet")
    void aRunWhoseWorkerDiedIsTakenOverWhenItsLeaseExpires() throws Exception {
        AtomicInteger ran = new AtomicInteger();
        try (RuntimeFixture fx = RuntimeFixture.open(db())) {
            fx.runtime.register("agent", (ctx, input) -> {
                ran.incrementAndGet();
                return "1";
            }, RegisterOptions.of("1.0.0"));
            String id = fx.start("agent", "null");
            // a worker that claimed the run and then vanished: no heartbeat, no event after the claim
            fx.store.claimNext(new ClaimQuery("default", "ghost", Duration.ofMillis(300), 1, false,
                    List.of(new ClaimQuery.Version("agent", "1.0.0"))));
            fx.startWorker();

            Run run = fx.await(id);

            assertEquals(RunStatus.COMPLETED, run.status(), () -> "run ended as " + run.status() + " " + run.error());
            assertEquals(1, ran.get());
            assertEquals(List.of(EventType.RUN_STARTED, EventType.RUN_RECOVERED, EventType.RUN_COMPLETED),
                    fx.events(id).stream().map(e -> e.type()).toList());
            fx.assertConsistent(id);
        }
    }

    /**
     * Leaves the run as a worker that died right after committing the intent of its first step:
     * claimed by nobody in particular, with the intent and nothing else.
     */
    private static void leaveAnIntentBehind(RuntimeFixture fx, String runId, StepKind kind, String name,
            String fingerprint) throws InterruptedException {
        Run ghost = fx.store.claimNext(new ClaimQuery("default", "ghost", Duration.ofMillis(200), 1, false,
                List.of(new ClaimQuery.Version("agent", "1.0.0")))).get(0);
        fx.store.withRun(runId, "ghost", ghost.ownerEpoch(), tx -> {
            String digest = Codec.digestJson("null");
            Payloads.Scheduled intent = Payloads.Scheduled.of(new Descriptor(kind, name, fingerprint), digest,
                    null, runId + "/1", 1);
            tx.append(EventType.STEP_SCHEDULED, 1, Json.encode(intent));
            tx.upsertStepResult(1, Journal.scheduled(intent, null, tx.now()));
        });
        // the lease runs out, and the reaper lets go of the run
        Thread.sleep(250);
        assertEquals(1, fx.store.releaseExpiredLeases(10));
    }

    private static int count(RuntimeFixture fx, String runId, EventType type) {
        return (int) fx.events(runId).stream().filter(e -> e.type() == type).count();
    }

    private String db() {
        return dir.resolve("agent.db").toString();
    }

    private String otherDb() {
        return dir.resolve("other.db").toString();
    }
}
