package io.github.shangxinxiaolin.spool.internal.db;

import org.junit.jupiter.api.Test;

import java.util.concurrent.CancellationException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The three rules of the store executor: never nested, never cancelled, never past closing. */
class StoreExecutorTest {

    @Test
    void runsTheTaskOnAnotherThreadAndHandsBackItsResult() {
        try (StoreExecutor executor = StoreExecutor.single("test-db")) {
            Thread caller = Thread.currentThread();

            String answer = executor.call(() -> {
                assertTrue(Thread.currentThread() != caller);
                return "done";
            });

            assertEquals("done", answer);
            executor.run(() -> { });
        }
    }

    @Test
    void refusesACallMadeFromInsideATask() {
        try (StoreExecutor executor = StoreExecutor.single("test-db")) {
            // on a single-thread executor such a call would wait for a task that can never run
            IllegalStateException refused = assertThrows(IllegalStateException.class,
                    () -> executor.call(() -> executor.call(() -> "never")));

            assertTrue(refused.getMessage().contains("inside a store callback"), refused.getMessage());
        }
    }

    @Test
    void anInterruptedCallerStopsWaitingButTheTaskStillRunsToItsEnd() throws Exception {
        try (StoreExecutor executor = StoreExecutor.single("test-db")) {
            CountDownLatch started = new CountDownLatch(1);
            CountDownLatch finished = new CountDownLatch(1);
            AtomicBoolean callerGaveUp = new AtomicBoolean();
            Thread caller = Thread.ofPlatform().start(() -> {
                try {
                    executor.call(() -> {
                        started.countDown();
                        Thread.sleep(200);
                        finished.countDown();
                        return null;
                    });
                } catch (RuntimeException e) {
                    callerGaveUp.set(e.getClass() == CancellationException.class);
                }
            });
            assertTrue(started.await(10, TimeUnit.SECONDS));

            caller.interrupt();
            caller.join(10_000);

            assertTrue(callerGaveUp.get(), "the caller stops waiting");
            // a transaction that has begun always runs to its commit or rollback
            assertTrue(finished.await(10, TimeUnit.SECONDS));
        }
    }

    @Test
    void aFailureOfTheTaskReachesTheCallerAsItWas() {
        try (StoreExecutor executor = StoreExecutor.single("test-db")) {
            IllegalStateException failure = assertThrows(IllegalStateException.class,
                    () -> executor.call(() -> { throw new IllegalStateException("boom"); }));

            assertEquals("boom", failure.getMessage());
        }
    }

    @Test
    void aClosedExecutorTakesNoMoreWork() {
        StoreExecutor executor = StoreExecutor.single("test-db");
        executor.close();

        assertThrows(IllegalStateException.class, () -> executor.call(() -> "late"));
    }
}
