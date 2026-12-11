package io.github.shangxinxiaolin.spool.runtime;

import io.github.shangxinxiaolin.spool.api.config.RegisterOptions;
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
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Cancellation is cooperative: the flag ends the run, the interrupt only speeds it up. */
class CancelTest {

    /** Well above the grace period of the fixture and well below what a patient handler would take. */
    private static final Duration SOON = Duration.ofSeconds(5);

    @TempDir
    Path dir;

    @Test
    void cancellingASuspendedRunEndsItWhenItIsClaimed() throws Exception {
        try (RuntimeFixture fx = RuntimeFixture.open(db())) {
            fx.runtime.register("sleeper", (ctx, input) -> {
                ctx.sleep(Duration.ofDays(1));
                return "1";
            }, RegisterOptions.of("1.0.0"));
            fx.startWorker();
            String id = fx.start("sleeper", "null");
            assertEquals(RunStatus.SUSPENDED, fx.awaitStatus(id, RunStatus.SUSPENDED).status());

            fx.runtime.client().cancel(id, "user", "changed my mind");
            Run run = fx.await(id);

            assertEquals(RunStatus.CANCELLED, run.status());
            assertNull(run.output());
            assertTrue(fx.events(id).stream().anyMatch(e -> e.type() == EventType.RUN_CANCEL_REQUESTED));
            assertTrue(fx.events(id).stream().anyMatch(e -> e.type() == EventType.RUN_CANCELLED));
            assertTrue(fx.store.listPendingTimers(id).isEmpty(), "the sleep timer went with the run");
            fx.assertConsistent(id);
        }
    }

    @Test
    void cancellingARunThatWasNeverClaimedEndsItAtOnce() throws Exception {
        AtomicInteger ran = new AtomicInteger();
        try (RuntimeFixture fx = RuntimeFixture.open(db())) {
            fx.runtime.register("agent", (ctx, input) -> {
                ran.incrementAndGet();
                return "1";
            }, RegisterOptions.of("1.0.0"));
            String id = fx.start("agent", "null");

            fx.runtime.client().cancel(id, "user", "too late");

            assertEquals(RunStatus.CANCELLED, fx.runtime.client().get(id).status());
            fx.startWorker();
            Thread.sleep(150);
            assertEquals(0, ran.get());
            assertEquals(RunStatus.CANCELLED, fx.runtime.client().get(id).status());
        }
    }

    @Test
    void aRunningHandlerIsInterruptedAndTheRunEndsCancelled() throws Exception {
        CountDownLatch started = new CountDownLatch(1);
        AtomicBoolean interrupted = new AtomicBoolean();
        try (RuntimeFixture fx = RuntimeFixture.open(db())) {
            fx.runtime.register("agent", (ctx, input) -> ctx.effect("block", "null", (c, in) -> {
                started.countDown();
                try {
                    Thread.sleep(SOON.toMillis());
                } catch (InterruptedException e) {
                    interrupted.set(true);
                    throw e;
                }
                return "\"late\"";
            }), RegisterOptions.of("1.0.0"));
            fx.startWorker();
            String id = fx.start("agent", "null");
            assertTrue(started.await(10, TimeUnit.SECONDS));
            long cancelledAt = System.nanoTime();

            fx.runtime.client().cancel(id, "user", "enough");
            Run run = fx.await(id);

            assertEquals(RunStatus.CANCELLED, run.status());
            assertNull(run.output(), "the handler's output is dropped, not recorded");
            assertTrue(interrupted.get());
            assertTrue(Duration.ofNanos(System.nanoTime() - cancelledAt).compareTo(SOON) < 0);
            // the intent is there, the receipt is not: a cancel beats the write of a receipt
            assertEquals("scheduled", fx.store.loadJournal(id).steps().get(1).state().wire());
            fx.assertConsistent(id);
        }
    }

    @Test
    void aHandlerThatSwallowsTheInterruptDoesNotSaveTheRun() throws Exception {
        CountDownLatch started = new CountDownLatch(1);
        try (RuntimeFixture fx = RuntimeFixture.open(db())) {
            fx.runtime.register("agent", (ctx, input) -> ctx.effect("stubborn", "null", (c, in) -> {
                started.countDown();
                try {
                    Thread.sleep(SOON.toMillis());
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                return "\"late\"";
            }), RegisterOptions.of("1.0.0"));
            fx.startWorker();
            String id = fx.start("agent", "null");
            assertTrue(started.await(10, TimeUnit.SECONDS));

            fx.runtime.client().cancel(id, "user", "enough");
            Run run = fx.await(id);

            assertEquals(RunStatus.CANCELLED, run.status(), () -> "run ended as " + run.status() + " " + run.error());
            assertNull(run.output());
        }
    }

    @Test
    void aHandlerThatIgnoresInterruptsIsAbandonedAfterTheGracePeriod() throws Exception {
        CountDownLatch started = new CountDownLatch(1);
        AtomicBoolean release = new AtomicBoolean();
        try (RuntimeFixture fx = RuntimeFixture.open(db())) {
            fx.runtime.register("agent", (ctx, input) -> ctx.effect("stuck", "null", (c, in) -> {
                started.countDown();
                while (!release.get()) {
                    try {
                        Thread.sleep(10);
                    } catch (InterruptedException e) {
                        // swallowed on purpose: this handler does not honour interrupts
                    }
                }
                return "\"late\"";
            }), RegisterOptions.of("1.0.0"));
            fx.startWorker();
            String id = fx.start("agent", "null");
            assertTrue(started.await(10, TimeUnit.SECONDS));
            long cancelledAt = System.nanoTime();

            fx.runtime.client().cancel(id, "user", "enough");
            Run run = fx.await(id);
            release.set(true);

            assertEquals(RunStatus.CANCELLED, run.status(), () -> "run ended as " + run.status() + " " + run.error());
            // the fixture gives half a second of grace; the run must not wait for the handler
            assertTrue(Duration.ofNanos(System.nanoTime() - cancelledAt).compareTo(SOON) < 0);
            fx.assertConsistent(id);
        } finally {
            release.set(true);
        }
    }

    @Test
    void aFunctionThatCatchesTheCancelSignalStillEndsCancelled() throws Exception {
        CountDownLatch started = new CountDownLatch(1);
        AtomicBoolean release = new AtomicBoolean();
        try (RuntimeFixture fx = RuntimeFixture.open(db())) {
            fx.runtime.register("agent", (ctx, input) -> {
                try {
                    return ctx.effect("stuck", "null", (c, in) -> {
                        started.countDown();
                        while (!release.get()) {
                            Thread.sleep(10);
                        }
                        return "\"late\"";
                    }, EffectOptions.builder().timeout(Duration.ofSeconds(30)).build());
                } catch (Throwable t) {
                    // the worst kind of handler code: it swallows the control signal and answers anyway
                    return "\"swallowed\"";
                }
            }, RegisterOptions.of("1.0.0"));
            fx.startWorker();
            String id = fx.start("agent", "null");
            assertTrue(started.await(10, TimeUnit.SECONDS));

            fx.runtime.client().cancel(id, "user", "enough");
            Run run = fx.await(id);
            release.set(true);

            assertEquals(RunStatus.CANCELLED, run.status(), () -> "run ended as " + run.status() + " " + run.error());
            assertNull(run.output(), "the answer given after a cancel is discarded");
        } finally {
            release.set(true);
        }
    }

    private String db() {
        return dir.resolve("agent.db").toString();
    }
}
