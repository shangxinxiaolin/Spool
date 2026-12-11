package io.github.shangxinxiaolin.spool.runtime;

import io.github.shangxinxiaolin.spool.api.config.RegisterOptions;
import io.github.shangxinxiaolin.spool.api.config.RetryPolicy;
import io.github.shangxinxiaolin.spool.api.config.ToolOptions;
import io.github.shangxinxiaolin.spool.api.error.ErrorKind;
import io.github.shangxinxiaolin.spool.api.error.StepException;
import io.github.shangxinxiaolin.spool.api.step.parallel.Branch;
import io.github.shangxinxiaolin.spool.api.step.parallel.ParallelOptions;
import io.github.shangxinxiaolin.spool.journal.event.EventType;
import io.github.shangxinxiaolin.spool.journal.projection.StepState;
import io.github.shangxinxiaolin.spool.probe.BehaviorProbe;
import io.github.shangxinxiaolin.spool.store.model.Run;
import io.github.shangxinxiaolin.spool.store.model.RunStatus;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.BrokenBarrierException;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The {@code parallel} block: declaration order decides the numbering, completion order decides nothing. */
class ParallelTest {

    @TempDir
    Path dir;

    @Test
    @Tag("gauntlet")
    void branchesRunAtTheSameTimeAndAnswerInDeclarationOrder() throws Exception {
        // each tool waits for the other: run one after the other, neither could get past the barrier
        CyclicBarrier together = new CyclicBarrier(2);
        try (RuntimeFixture fx = RuntimeFixture.open(db())) {
            fx.runtime.registerTool("a", (ctx, input) -> meet(together, "\"a\""), ToolOptions.of("v1"));
            fx.runtime.registerTool("b", (ctx, input) -> meet(together, "\"b\""), ToolOptions.of("v1"));
            fx.runtime.register("fan", (ctx, input) -> {
                List<String> out = ctx.parallel(ParallelOptions.DEFAULTS,
                        Branch.tool("a", "null"), Branch.tool("b", "null"),
                        Branch.effect("local", "\"e\"", (c, in) -> in, null));
                return "[" + String.join(",", out) + "]";
            }, RegisterOptions.of("1.0.0"));
            fx.startWorker();
            String id = fx.start("fan", "null");

            Run run = fx.await(id);

            assertEquals(RunStatus.COMPLETED, run.status(), () -> "run ended as " + run.status() + " " + run.error());
            assertEquals("[\"a\",\"b\",\"e\"]", run.output());
            // the block takes no number of its own: the branches took 1, 2 and 3 in declaration order
            assertEquals(3, fx.store.loadJournal(id).steps().size());
            assertEquals("a", fx.store.loadJournal(id).steps().get(1).descriptor().name());
            assertEquals("b", fx.store.loadJournal(id).steps().get(2).descriptor().name());
            fx.assertConsistent(id);
        }
    }

    @Test
    void theConcurrencyOptionCapsTheBranchesRunningAtOnce() throws Exception {
        AtomicInteger running = new AtomicInteger();
        AtomicInteger peak = new AtomicInteger();
        try (RuntimeFixture fx = RuntimeFixture.open(db())) {
            fx.runtime.registerTool("counted", (ctx, input) -> {
                peak.accumulateAndGet(running.incrementAndGet(), Math::max);
                Thread.sleep(40);
                running.decrementAndGet();
                return "null";
            }, ToolOptions.of("v1"));
            fx.runtime.register("fan", (ctx, input) -> {
                ctx.parallel(ParallelOptions.concurrency(1),
                        Branch.tool("counted", "null"), Branch.tool("counted", "null"),
                        Branch.tool("counted", "null"));
                return "null";
            }, RegisterOptions.of("1.0.0"));
            fx.startWorker();

            Run run = fx.await(fx.start("fan", "null"));

            assertEquals(RunStatus.COMPLETED, run.status(), () -> "run ended as " + run.status() + " " + run.error());
            assertEquals(1, peak.get());
        }
    }

    @Test
    void failFastStopsTheOtherBranchesAndRaisesTheFailure() throws Exception {
        AtomicBoolean patient = new AtomicBoolean();
        try (RuntimeFixture fx = RuntimeFixture.open(db())) {
            fx.runtime.registerTool("patient", (ctx, input) -> {
                try {
                    Thread.sleep(30_000);
                } catch (InterruptedException e) {
                    patient.set(true);
                    throw e;
                }
                return "null";
            }, ToolOptions.of("v1"));
            fx.runtime.registerTool("bad", (ctx, input) -> {
                throw new StepException(ErrorKind.PERMANENT, "bad", "boom");
            }, ToolOptions.of("v1"));
            fx.runtime.register("fan", (ctx, input) -> {
                ctx.parallel(ParallelOptions.DEFAULTS, Branch.tool("patient", "null"), Branch.tool("bad", "null"));
                return "null";
            }, RegisterOptions.of("1.0.0"));
            fx.startWorker();
            long started = System.nanoTime();
            String id = fx.start("fan", "null");

            Run run = fx.await(id);

            assertEquals(RunStatus.FAILED, run.status());
            assertEquals("bad", run.error().code());
            // the patient branch was interrupted, and its receipt was never written
            assertTrue(patient.get());
            assertEquals(StepState.SCHEDULED, fx.store.loadJournal(id).steps().get(1).state());
            assertEquals(StepState.FAILED, fx.store.loadJournal(id).steps().get(2).state());
            assertTrue(Duration.ofNanos(System.nanoTime() - started).compareTo(Duration.ofSeconds(10)) < 0);
            fx.assertConsistent(id);
        }
    }

    @Test
    void failFastFinishesWhenOnlyQueuedBranchesRemain() throws Exception {
        AtomicInteger queuedCalls = new AtomicInteger();
        try (RuntimeFixture fx = RuntimeFixture.open(db())) {
            fx.runtime.register("fan", (ctx, input) -> {
                ctx.parallel(ParallelOptions.concurrency(1),
                        Branch.effect("bad", "null", (c, in) -> {
                            throw new StepException(ErrorKind.PERMANENT, "bad", "boom");
                        }, null),
                        Branch.effect("queued", "null", (c, in) -> {
                            queuedCalls.incrementAndGet();
                            return "null";
                        }, null));
                return "null";
            }, RegisterOptions.of("1.0.0"));
            fx.startWorker();

            Run run = fx.await(fx.start("fan", "null"));

            assertEquals(RunStatus.FAILED, run.status());
            assertEquals("bad", run.error().code());
            assertEquals(0, queuedCalls.get());
            fx.assertConsistent(run.id());
            BehaviorProbe.record("01-fail-fast", "并发度为 1，首个分支失败", getClass(),
                    "failFastFinishesWhenOnlyQueuedBranchesRemain",
                    "Run：`%s`；错误码：`%s`；排队分支实际调用次数：%d。"
                            .formatted(run.status(), run.error().code(), queuedCalls.get()));
        }
    }

    @Test
    void replayKeepsTheFailFastErrorWhenASiblingHasNoReceipt() throws Exception {
        CyclicBarrier started = new CyclicBarrier(2);
        AtomicInteger calls = new AtomicInteger();
        try (RuntimeFixture fx = RuntimeFixture.open(db())) {
            fx.runtime.registerTool("patient", (ctx, input) -> {
                calls.incrementAndGet();
                started.await(10, TimeUnit.SECONDS);
                Thread.sleep(30_000);
                return "null";
            }, ToolOptions.of("v1"));
            fx.runtime.registerTool("bad", (ctx, input) -> {
                started.await(10, TimeUnit.SECONDS);
                throw new StepException(ErrorKind.PERMANENT, "bad", "boom");
            }, ToolOptions.of("v1"));
            fx.runtime.register("fan", (ctx, input) -> {
                try {
                    ctx.parallel(ParallelOptions.concurrency(2),
                            Branch.tool("patient", "null"), Branch.tool("bad", "null"));
                } catch (StepException e) {
                    if (!"bad".equals(e.code())) {
                        throw e;
                    }
                    ctx.sleep(Duration.ofMillis(10)); // resume by replaying the failed block
                    return "\"handled\"";
                }
                return "null";
            }, RegisterOptions.of("1.0.0"));
            fx.startWorker();

            Run run = fx.await(fx.start("fan", "null"));

            assertEquals(RunStatus.COMPLETED, run.status(), () -> "run error: " + run.error());
            assertEquals("\"handled\"", run.output());
            assertEquals(1, calls.get());
            StepState sibling = fx.store.loadJournal(run.id()).steps().get(1).state();
            assertEquals(StepState.SCHEDULED, sibling);
            fx.assertConsistent(run.id());
            BehaviorProbe.record("02-replay", "捕获并行分支错误后挂起、重放", getClass(),
                    "replayKeepsTheFailFastErrorWhenASiblingHasNoReceipt",
                    "Run：`%s`；输出：`%s`；被中断分支状态：`%s`，实际调用次数：%d。"
                            .formatted(run.status(), run.output(), sibling, calls.get()));
        }
    }

    @Test
    void withoutFailFastEveryBranchRunsToItsReceipt() throws Exception {
        try (RuntimeFixture fx = RuntimeFixture.open(db())) {
            fx.runtime.registerTool("bad", (ctx, input) -> {
                throw new StepException(ErrorKind.PERMANENT, "bad", "boom");
            }, ToolOptions.of("v1"));
            fx.runtime.registerTool("quick", (ctx, input) -> "\"quick\"", ToolOptions.of("v1"));
            fx.runtime.register("fan", (ctx, input) -> {
                ctx.parallel(ParallelOptions.failFast(false), Branch.tool("bad", "null"),
                        Branch.tool("quick", "null"));
                return "null";
            }, RegisterOptions.of("1.0.0"));
            fx.startWorker();
            String id = fx.start("fan", "null");

            Run run = fx.await(id);

            assertEquals(RunStatus.FAILED, run.status());
            assertEquals("bad", run.error().code());
            assertEquals(StepState.FAILED, fx.store.loadJournal(id).steps().get(1).state());
            assertEquals(StepState.SUCCEEDED, fx.store.loadJournal(id).steps().get(2).state());
            fx.assertConsistent(id);
        }
    }

    @Test
    @Tag("gauntlet")
    void theFailureOfTheLowestStepIsTheOneRaised() throws Exception {
        try (RuntimeFixture fx = RuntimeFixture.open(db())) {
            fx.runtime.registerTool("first", (ctx, input) -> {
                Thread.sleep(150);
                throw new StepException(ErrorKind.PERMANENT, "first", "me first");
            }, ToolOptions.of("v1"));
            fx.runtime.registerTool("second", (ctx, input) -> {
                throw new StepException(ErrorKind.PERMANENT, "second", "me second");
            }, ToolOptions.of("v1"));
            fx.runtime.register("fan", (ctx, input) -> {
                ctx.parallel(ParallelOptions.failFast(false), Branch.tool("first", "null"),
                        Branch.tool("second", "null"));
                return "null";
            }, RegisterOptions.of("1.0.0"));
            fx.startWorker();

            Run run = fx.await(fx.start("fan", "null"));

            assertEquals(RunStatus.FAILED, run.status());
            // the second failed first; the step with the lower number is raised all the same
            assertEquals("first", run.error().code());
        }
    }

    @Test
    void aBranchWaitingOutARetrySuspendsTheRunOnceForTheWholeBlock() throws Exception {
        AtomicInteger attempts = new AtomicInteger();
        try (RuntimeFixture fx = RuntimeFixture.open(db())) {
            fx.runtime.registerTool("flaky", (ctx, input) -> {
                if (attempts.incrementAndGet() < 2) {
                    throw new StepException(ErrorKind.TRANSIENT, "busy", "later");
                }
                return "\"flaky\"";
            }, ToolOptions.builder("v1").idempotent(true)
                    .retry(new RetryPolicy(3, Duration.ofMillis(100), 2.0, Duration.ofMillis(500))).build());
            fx.runtime.registerTool("ok", (ctx, input) -> "\"ok\"", ToolOptions.of("v1"));
            fx.runtime.register("fan", (ctx, input) -> {
                List<String> out = ctx.parallel(ParallelOptions.failFast(false),
                        Branch.tool("flaky", "null"), Branch.tool("ok", "null"));
                return "[" + String.join(",", out) + "]";
            }, RegisterOptions.of("1.0.0"));
            fx.startWorker();
            String id = fx.start("fan", "null");

            Run run = fx.await(id);

            assertEquals(RunStatus.COMPLETED, run.status(), () -> "run ended as " + run.status() + " " + run.error());
            assertEquals("[\"flaky\",\"ok\"]", run.output());
            assertEquals(2, attempts.get());
            assertEquals(StepState.SUCCEEDED, fx.store.loadJournal(id).steps().get(1).state());
            assertEquals(StepState.SUCCEEDED, fx.store.loadJournal(id).steps().get(2).state());
            assertEquals(1, fx.events(id).stream()
                    .filter(e -> e.type() == EventType.TIMER_FIRED && e.payload().contains("\"retry\"")).count());
            fx.assertConsistent(id);
        }
    }

    /** Waits for the other branch, then answers {@code answer}: run one after the other, neither gets past the barrier. */
    private static String meet(CyclicBarrier together, String answer)
            throws InterruptedException, BrokenBarrierException, TimeoutException {
        together.await(10, TimeUnit.SECONDS);
        return answer;
    }

    private String db() {
        return dir.resolve("agent.db").toString();
    }
}
