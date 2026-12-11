package io.github.shangxinxiaolin.spool.runtime;

import io.github.shangxinxiaolin.spool.api.Runtime;
import io.github.shangxinxiaolin.spool.api.config.Options;
import io.github.shangxinxiaolin.spool.api.config.RegisterOptions;
import io.github.shangxinxiaolin.spool.api.config.WorkerOptions;
import io.github.shangxinxiaolin.spool.api.step.EffectOptions;
import io.github.shangxinxiaolin.spool.journal.event.EventType;
import io.github.shangxinxiaolin.spool.store.model.Run;
import io.github.shangxinxiaolin.spool.store.model.RunStatus;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Closing a worker is not cancelling its runs: what did not finish is left for whoever comes next. */
class ShutdownTest {

    @TempDir
    Path dir;

    @Test
    void aRunThatOutlivesTheDrainTimeoutIsLeftToAnotherWorker() throws Exception {
        Path file = dir.resolve("agent.db");
        CountDownLatch started = new CountDownLatch(1);
        AtomicBoolean interrupted = new AtomicBoolean();
        AtomicInteger calls = new AtomicInteger();
        String runId;
        try (RuntimeFixture fx = RuntimeFixture.open(file.toString(), options(file))) {
            fx.runtime.register("agent", (ctx, input) -> ctx.effect("work", "null", (c, in) -> {
                calls.incrementAndGet();
                started.countDown();
                try {
                    Thread.sleep(30_000);
                } catch (InterruptedException e) {
                    interrupted.set(true);
                    throw e;
                }
                return "\"done\"";
            }, EffectOptions.safeToRetry()), RegisterOptions.of("1.0.0"));
            runId = fx.start("agent", "null");
            WorkerOptions workerOptions = WorkerOptions.builder().drainTimeout(Duration.ofMillis(200)).build();
            Runtime runtime = fx.runtime;
            Thread worker = Thread.ofPlatform().daemon(true).start(() -> runtime.newWorker(workerOptions).run());
            assertTrue(started.await(10, TimeUnit.SECONDS));
            long closing = System.nanoTime();

            runtime.close();
            worker.join(10_000);

            // this worker gave up on the run after the drain timeout; it did not end it
            assertTrue(Duration.ofNanos(System.nanoTime() - closing).compareTo(Duration.ofSeconds(5)) < 0);
            assertTrue(interrupted.get());
        }
        try (RuntimeFixture fx = RuntimeFixture.open(file.toString(), options(file))) {
            assertEquals(RunStatus.RUNNING, fx.runtime.client().get(runId).status());
            assertFalse(fx.events(runId).stream().anyMatch(e -> e.type() == EventType.RUN_CANCELLED
                    || e.type() == EventType.RUN_COMPLETED));
            assertEquals("scheduled", fx.store.loadJournal(runId).steps().get(1).state().wire());
            // the lease is gone a short lease after the last heartbeat of the worker that left
            int released = 0;
            for (int i = 0; i < 100 && released == 0; i++) {
                Thread.sleep(50);
                released = fx.store.releaseExpiredLeases(10);
            }
            assertEquals(1, released);
            fx.runtime.register("agent", (ctx, input) -> ctx.effect("work", "null", (c, in) -> {
                calls.incrementAndGet();
                return "\"done\"";
            }, EffectOptions.safeToRetry()), RegisterOptions.of("1.0.0"));
            fx.startWorker();

            Run run = fx.await(runId);

            assertEquals(RunStatus.COMPLETED, run.status(), () -> "run ended as " + run.status() + " " + run.error());
            assertEquals("\"done\"", run.output());
            assertEquals(2, calls.get(), "the interrupted attempt and the one that took over");
            assertEquals(1, fx.events(runId).stream().filter(e -> e.type() == EventType.RUN_RECOVERED).count());
            fx.assertConsistent(runId);
        }
    }

    @Test
    void aWorkerThatWasBuiltButNeverRunHasNothingToDrain() throws Exception {
        try (RuntimeFixture fx = RuntimeFixture.open(dir.resolve("idle.db").toString())) {
            fx.runtime.newWorker(WorkerOptions.defaults());
            long closing = System.nanoTime();

            fx.runtime.close();

            assertTrue(Duration.ofNanos(System.nanoTime() - closing).compareTo(Duration.ofSeconds(1)) < 0);
        }
    }

    @Test
    void aHandlerThatIgnoresItsTimeoutDoesNotHoldUpTheRun() throws Exception {
        CountDownLatch started = new CountDownLatch(1);
        AtomicBoolean release = new AtomicBoolean();
        try (RuntimeFixture fx = RuntimeFixture.open(dir.resolve("timeout.db").toString())) {
            fx.runtime.register("agent", (ctx, input) -> ctx.effect("stuck", "null", (c, in) -> {
                started.countDown();
                while (!release.get()) {
                    try {
                        Thread.sleep(5);
                    } catch (InterruptedException e) {
                        // this handler does not honour its timeout
                    }
                }
                return "\"late\"";
            }, EffectOptions.builder().timeout(Duration.ofMillis(100)).build()), RegisterOptions.of("1.0.0"));
            fx.startWorker();
            String id = fx.start("agent", "null");
            assertTrue(started.await(10, TimeUnit.SECONDS));
            long began = System.nanoTime();

            Run run = fx.await(id);

            // the fixture gives half a second of grace after the timeout; then the attempt is over
            assertTrue(Duration.ofNanos(System.nanoTime() - began).compareTo(Duration.ofSeconds(5)) < 0);
            assertEquals(RunStatus.FAILED, run.status());
            assertEquals("Timeout", run.error().kind());
            assertEquals("step_timeout", run.error().code());
            fx.assertConsistent(id);
        } finally {
            release.set(true);
        }
    }

    /** A short lease, so that a run this worker gave up can be taken over soon. */
    private static Options options(Path file) {
        return RuntimeFixture.fastOptions(RuntimeFixture.migrated(file.toString()))
                .leaseTtl(Duration.ofMillis(300))
                .heartbeatInterval(Duration.ofMillis(100))
                .build();
    }
}
