package io.github.shangxinxiaolin.spool.gauntlet;

import io.github.shangxinxiaolin.spool.api.config.RegisterOptions;
import io.github.shangxinxiaolin.spool.api.config.ToolOptions;
import io.github.shangxinxiaolin.spool.runtime.RuntimeFixture;
import io.github.shangxinxiaolin.spool.store.model.Run;
import io.github.shangxinxiaolin.spool.store.model.RunStatus;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.time.Duration;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A run that waits holds nothing in the process: no lease, and no thread. The thread its agent
 * method ran on, and the thread the handler of the step before the wait ran on, have both ended
 * by the time the run is suspended. A thousand runs waiting for a person would cost a thousand
 * rows, not a thousand threads.
 */
@Tag("gauntlet")
class SuspendedRunHoldsNoThreadTest {

    private static final Duration LIMIT = Duration.ofSeconds(5);

    @TempDir
    Path dir;

    @Test
    void aSuspendedRunHoldsNoThreadAndNoLeaseUntilItsSignalArrives() throws Exception {
        Map<String, Thread> threads = new ConcurrentHashMap<>();
        try (RuntimeFixture fx = RuntimeFixture.open(dir.resolve("waiting.db").toString())) {
            fx.runtime.registerTool("touch", (ctx, input) -> {
                threads.put("handler", Thread.currentThread());
                return "\"touched\"";
            }, ToolOptions.of("1"));
            fx.runtime.register("waiter", (ctx, input) -> {
                try {
                    ctx.tool("touch", "null");
                    return ctx.waitForSignal("go");
                } finally {
                    // the suspend unwinds this method like an exception does; the thread it ran on has nothing left
                    threads.put("fragment", Thread.currentThread());
                }
            }, RegisterOptions.of("1.0.0"));
            fx.startWorker();
            String id = fx.start("waiter", "null");

            Run waiting = fx.awaitStatus(id, RunStatus.SUSPENDED);
            assertEquals(RunStatus.SUSPENDED, waiting.status());
            assertNull(waiting.leaseUntil(), "a suspended run holds no lease");

            // both threads were seen, and both have ended
            await(() -> threads.size() == 2, "the fragment thread and the handler thread were both seen");
            String id8 = id.substring(0, 8);
            assertEquals("ar-run-" + id8, threads.get("fragment").getName());
            assertTrue(threads.get("handler").getName().startsWith("ar-handler-" + id8 + "-"),
                    threads.get("handler").getName());
            await(() -> threads.values().stream().noneMatch(Thread::isAlive),
                    "the fragment thread and the handler thread have both ended");
            // and none comes back while the run waits, through several scanner cycles
            Thread.sleep(400);
            assertTrue(threads.values().stream().noneMatch(Thread::isAlive));
            assertEquals(Set.of("fragment", "handler"), threads.keySet(), "no thread of this run was started again");
            Run still = fx.runtime.client().get(id);
            assertEquals(RunStatus.SUSPENDED, still.status());
            assertNull(still.leaseUntil());

            fx.runtime.client().signal(id, null, "go", "\"wake\"");

            Run run = fx.await(id);
            assertEquals(RunStatus.COMPLETED, run.status(), () -> "run ended as " + run.status() + " " + run.error());
            assertEquals("\"wake\"", run.output());
            fx.assertConsistent(id);
        }
    }

    private static void await(Checked condition, String what) throws Exception {
        long until = System.nanoTime() + LIMIT.toNanos();
        while (!condition.holds() && System.nanoTime() < until) {
            Thread.sleep(10);
        }
        assertTrue(condition.holds(), what + " within " + LIMIT);
    }

    @FunctionalInterface
    private interface Checked {

        boolean holds();
    }
}
