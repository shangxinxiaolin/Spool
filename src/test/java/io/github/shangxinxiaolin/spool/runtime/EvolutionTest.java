package io.github.shangxinxiaolin.spool.runtime;

import io.github.shangxinxiaolin.spool.api.Agent;
import io.github.shangxinxiaolin.spool.api.Runtime;
import io.github.shangxinxiaolin.spool.api.config.DriftPolicy;
import io.github.shangxinxiaolin.spool.api.config.Options;
import io.github.shangxinxiaolin.spool.api.config.RegisterOptions;
import io.github.shangxinxiaolin.spool.api.config.RunOptions;
import io.github.shangxinxiaolin.spool.api.config.ToolOptions;
import io.github.shangxinxiaolin.spool.api.config.WorkerOptions;
import io.github.shangxinxiaolin.spool.api.error.ValidationException;
import io.github.shangxinxiaolin.spool.journal.codec.Codec;
import io.github.shangxinxiaolin.spool.journal.event.EventType;
import io.github.shangxinxiaolin.spool.journal.projection.Descriptor;
import io.github.shangxinxiaolin.spool.journal.projection.StepResult;
import io.github.shangxinxiaolin.spool.probe.BehaviorProbe;
import io.github.shangxinxiaolin.spool.store.Store;
import io.github.shangxinxiaolin.spool.store.model.Run;
import io.github.shangxinxiaolin.spool.store.model.RunFilter;
import io.github.shangxinxiaolin.spool.store.model.RunStatus;
import io.github.shangxinxiaolin.spool.store.sqlite.SqliteStore;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Code changes under a run: what is detected on replay, what a policy decides, and the tools that
 * keep old runs on their old path.
 */
class EvolutionTest {

    @TempDir
    Path dir;

    @Test
    void aPatchMarkerTakesTheNewPathOnce() throws Exception {
        AtomicInteger answered = new AtomicInteger();
        try (RuntimeFixture fx = RuntimeFixture.open(db())) {
            fx.runtime.register("agent", (ctx, input) -> {
                if (ctx.patch("add-answer")) {
                    answered.incrementAndGet();
                    return ctx.effect("answer", "null", (c, in) -> "\"42\"");
                }
                return "\"old\"";
            }, RegisterOptions.of("1.0.0"));
            String id = fx.start("agent", "null");
            fx.startWorker();
            Run run = fx.await(id);

            assertEquals(1, answered.get());
            // the marker is a step of its own: recorded, decided, and named by its patch id
            assertEquals("\"42\"", run.output());
            assertEquals(Descriptor.patch(), fx.store.loadJournal(id).steps().get(1).descriptor());
            assertEquals("add-answer", fx.store.loadJournal(id).steps().get(1).patchId());
            assertTrue(fx.events(id).stream().anyMatch(e -> e.type() == EventType.PATCH_MARKER));
            fx.assertConsistent(id);
        }
    }

    @Test
    void aPatchMarkerLetsARunRecordedUnderTheOldCodeKeepTheOldPath() throws Exception {
        String id;
        try (RuntimeFixture old = RuntimeFixture.open(db())) {
            old.runtime.register("agent", (ctx, input) -> {
                ctx.effect("old", "null", (c, in) -> "\"old\"");
                return ctx.waitForSignal("go");
            }, RegisterOptions.of("1.0.0"));
            old.startWorker();
            id = old.start("agent", "null");
            assertEquals(RunStatus.SUSPENDED, old.awaitStatus(id, RunStatus.SUSPENDED).status());
        }
        AtomicInteger answered = new AtomicInteger();
        try (RuntimeFixture next = RuntimeFixture.open(db())) {
            next.runtime.register("agent", (ctx, input) -> {
                // this run reached the first effect under the old code: the marker gives way
                if (ctx.patch("add-answer")) {
                    answered.incrementAndGet();
                    ctx.effect("answer", "null", (c, in) -> "\"42\"");
                }
                ctx.effect("old", "null", (c, in) -> "\"old\"");
                return ctx.waitForSignal("go");
            }, RegisterOptions.of("1.0.0"));
            next.startWorker();
            next.runtime.client().signal(id, null, "go", "\"go\"");

            Run run = next.await(id);

            assertEquals(RunStatus.COMPLETED, run.status(), () -> "run ended as " + run.status() + " " + run.error());
            assertEquals("\"go\"", run.output());
            assertEquals(0, answered.get());
            assertEquals(2, next.store.loadJournal(id).steps().size());
            next.assertConsistent(id);
        }
    }

    @Test
    void continueAsNewStartsASuccessorWithTheNewInput() throws Exception {
        try (RuntimeFixture fx = RuntimeFixture.open(db())) {
            fx.runtime.register("loop", (ctx, input) -> {
                int round = Integer.parseInt(input);
                if (round < 2) {
                    ctx.continueAsNew(String.valueOf(round + 1));
                }
                return "\"done\"";
            }, RegisterOptions.of("1.0.0"));
            fx.startWorker();
            String first = fx.start("loop", "0");

            Run ended = fx.await(first);

            assertEquals(RunStatus.CONTINUED, ended.status());
            Run second = successor(fx, first);
            assertEquals(RunStatus.CONTINUED, fx.await(second.id()).status());
            Run third = successor(fx, second.id());
            Run done = fx.await(third.id());
            assertEquals(RunStatus.COMPLETED, done.status());
            assertEquals("\"done\"", done.output());
            assertEquals(List.of("0", "1", "2"), fx.runtime.client().listRuns(
                    new RunFilter(null, "loop", null, null, null, 0, 0)).stream().map(Run::input).toList());
            fx.assertConsistent(first);
        }
    }

    @Test
    @Tag("gauntlet")
    void aChangedToolContractIsDriftAndTheDefaultPolicyFailsTheRun() throws Exception {
        String id = suspendAfterOneToolCall(RegisterOptions.of("1.0.0"), ToolOptions.of("v1"));
        try (RuntimeFixture next = RuntimeFixture.open(db())) {
            next.runtime.registerTool("t", (ctx, input) -> "\"v2\"", ToolOptions.of("v2"));
            next.runtime.register("user", oneToolCall(), RegisterOptions.of("1.0.0"));
            next.startWorker();
            next.runtime.client().signal(id, null, "go", "null");

            Run run = next.await(id);

            assertEquals(RunStatus.FAILED, run.status());
            assertEquals("Drift", run.error().kind());
            assertEquals("fingerprint_mismatch", run.error().code());
            next.assertConsistent(id);
        }
    }

    @Test
    void driftUnderTheWarnPolicyReplaysTheRecordedOutput() throws Exception {
        String id = suspendAfterOneToolCall(RegisterOptions.of("1.0.0"), ToolOptions.of("v1"));
        try (RuntimeFixture next = RuntimeFixture.open(db())) {
            AtomicInteger called = new AtomicInteger();
            next.runtime.registerTool("t", (ctx, input) -> {
                called.incrementAndGet();
                return "\"v2\"";
            }, ToolOptions.of("v2"));
            next.runtime.register("user", oneToolCall(), RegisterOptions.builder("1.0.0")
                    .defaultDriftPolicy(new DriftPolicy(DriftPolicy.Mode.WARN, List.of())).build());
            next.startWorker();
            next.runtime.client().signal(id, null, "go", "\"go\"");

            Run run = next.await(id);

            assertEquals(RunStatus.COMPLETED, run.status(), () -> "run ended as " + run.status() + " " + run.error());
            assertEquals("\"go\"", run.output());
            assertEquals(0, called.get(), "the recorded output is replayed; the changed tool is not called");
            next.assertConsistent(id);
        }
    }

    @Test
    @Tag("gauntlet")
    void aRenamedStepIsNondeterminismNotDrift() throws Exception {
        String id = suspendAfterOneToolCall(RegisterOptions.of("1.0.0"), ToolOptions.of("v1"));
        try (RuntimeFixture next = RuntimeFixture.open(db())) {
            next.runtime.registerTool("u", (ctx, input) -> "\"v1\"", ToolOptions.of("v1"));
            next.runtime.register("user", (ctx, input) -> {
                ctx.tool("u", "null");
                return ctx.waitForSignal("go");
            }, RegisterOptions.of("1.0.0"));
            next.startWorker();
            next.runtime.client().signal(id, null, "go", "null");

            Run run = next.await(id);

            assertEquals(RunStatus.FAILED, run.status());
            assertEquals("Nondeterministic", run.error().kind());
            assertEquals("name_mismatch", run.error().code());
            next.assertConsistent(id);
        }
    }

    @Test
    void aChangedInputIsNondeterminism() throws Exception {
        String id = suspendAfterOneToolCall(RegisterOptions.of("1.0.0"), ToolOptions.of("v1"));
        try (RuntimeFixture next = RuntimeFixture.open(db())) {
            next.runtime.registerTool("t", (ctx, input) -> "\"v1\"", ToolOptions.of("v1"));
            next.runtime.register("user", (ctx, input) -> {
                ctx.tool("t", "\"another input\"");
                return ctx.waitForSignal("go");
            }, RegisterOptions.of("1.0.0"));
            next.startWorker();
            next.runtime.client().signal(id, null, "go", "null");

            Run run = next.await(id);

            assertEquals(RunStatus.FAILED, run.status());
            assertEquals("Nondeterministic", run.error().kind());
            assertEquals("input_mismatch", run.error().code());
            next.assertConsistent(id);
        }
    }

    @Test
    @Tag("gauntlet")
    void fewerStepCallsThanRecordedIsNondeterminism() throws Exception {
        String id = suspendAfterOneToolCall(RegisterOptions.of("1.0.0"), ToolOptions.of("v1"));
        try (RuntimeFixture next = RuntimeFixture.open(db())) {
            next.runtime.registerTool("t", (ctx, input) -> "\"v1\"", ToolOptions.of("v1"));
            // the first call matches what was recorded; the second one is simply missing
            next.runtime.register("user", (ctx, input) -> {
                ctx.tool("t", "null");
                return "null";
            }, RegisterOptions.of("1.0.0"));
            next.startWorker();
            next.runtime.client().signal(id, null, "go", "null");

            Run run = next.await(id);

            assertEquals(RunStatus.FAILED, run.status());
            assertEquals("Nondeterministic", run.error().kind());
            assertEquals("step_count", run.error().code());
            next.assertConsistent(id);
        }
    }

    @Test
    void swallowingASuspendFailsTheRun() throws Exception {
        try (RuntimeFixture fx = RuntimeFixture.open(db())) {
            fx.runtime.register("agent", (ctx, input) -> {
                try {
                    ctx.sleep(Duration.ofDays(1));
                } catch (Throwable t) {
                    // the suspend must propagate: catching it is a programming error
                }
                return "1";
            }, RegisterOptions.of("1.0.0"));
            fx.startWorker();
            String id = fx.start("agent", "null");

            Run run = fx.await(id);

            assertEquals(RunStatus.FAILED, run.status());
            assertEquals("Nondeterministic", run.error().kind());
            assertEquals("suspend_swallowed", run.error().code());
            fx.assertConsistent(id);
        }
    }

    @Test
    void theStepBudgetEndsTheRun() throws Exception {
        AtomicInteger made = new AtomicInteger();
        try (RuntimeFixture fx = RuntimeFixture.open(db())) {
            fx.runtime.register("looper", (ctx, input) -> {
                for (int i = 0; i < 10; i++) {
                    ctx.effect("step" + i, "null", (c, in) -> {
                        made.incrementAndGet();
                        return "null";
                    });
                }
                return "null";
            }, RegisterOptions.of("1.0.0"));
            fx.startWorker();

            Run run = fx.await(fx.start(RunOptions.builder("looper", "null").maxSteps(3).build()));

            assertEquals(RunStatus.FAILED, run.status());
            assertEquals("Validation", run.error().kind());
            assertEquals("budget_exceeded", run.error().code());
            assertEquals(3, made.get());
        }
    }

    @Test
    void catchingTheBudgetErrorCannotCompleteTheRun() throws Exception {
        AtomicInteger made = new AtomicInteger();
        try (RuntimeFixture fx = RuntimeFixture.open(db())) {
            fx.runtime.register("count", (ctx, input) -> {
                try {
                    for (int i = 0; i < Integer.parseInt(input); i++) {
                        ctx.effect("count", "null", (c, in) -> {
                            made.incrementAndGet();
                            return "null";
                        });
                    }
                } catch (ValidationException e) {
                    return "\"fallback\"";
                }
                return "null";
            }, RegisterOptions.of("1.0.0"));
            fx.startWorker();

            Run atLimit = fx.await(fx.start(RunOptions.builder("count", "3").maxSteps(3).build()));
            assertEquals(RunStatus.COMPLETED, atLimit.status());
            int atLimitCalls = made.get();
            assertEquals(3, atLimitCalls);

            Run overLimit = fx.await(fx.start(RunOptions.builder("count", "4").maxSteps(3).build()));
            assertEquals(RunStatus.FAILED, overLimit.status());
            assertEquals("budget_exceeded", overLimit.error().code());
            int overLimitCalls = made.get() - atLimitCalls;
            assertEquals(3, overLimitCalls);
            assertEquals(1, fx.events(overLimit.id()).stream().filter(e -> e.type() == EventType.RUN_FAILED).count());
            assertTrue(fx.events(overLimit.id()).stream().noneMatch(e -> e.type() == EventType.RUN_COMPLETED));
            fx.assertConsistent(overLimit.id());
            BehaviorProbe.record("04-budget", "步数上限为 3，Agent 捕获超限异常", getClass(),
                    "catchingTheBudgetErrorCannotCompleteTheRun",
                    "请求 3 步：`%s`，实际执行 %d 步；请求 4 步：`%s`，实际执行 %d 步，错误码 `%s`。"
                            .formatted(atLimit.status(), atLimitCalls, overLimit.status(), overLimitCalls,
                                    overLimit.error().code()));
        }
    }

    @Test
    void theStepApiRefusesThreadsTheRuntimeDidNotStart() throws Exception {
        AtomicInteger ran = new AtomicInteger();
        AtomicReference<String> refusal = new AtomicReference<>("nothing");
        try (RuntimeFixture fx = RuntimeFixture.open(db())) {
            fx.runtime.register("agent", (ctx, input) -> {
                Thread own = Thread.ofPlatform().start(() -> {
                    try {
                        ctx.effect("from my own thread", "null", (c, in) -> {
                            ran.incrementAndGet();
                            return "null";
                        });
                    } catch (RuntimeException e) {
                        refusal.set(e.getClass().getSimpleName());
                    }
                });
                join(own);
                return "\"" + refusal.get() + "\"";
            }, RegisterOptions.of("1.0.0"));
            fx.startWorker();

            Run run = fx.await(fx.start("agent", "null"));

            assertEquals(RunStatus.COMPLETED, run.status(), () -> "run ended as " + run.status() + " " + run.error());
            assertEquals("\"IllegalStateException\"", run.output());
            assertEquals(0, ran.get());
        }
    }

    @Test
    void registrationClosesOnceAWorkerExists() throws Exception {
        try (RuntimeFixture fx = RuntimeFixture.open(db())) {
            fx.runtime.newWorker(WorkerOptions.defaults());

            assertThrows(IllegalStateException.class,
                    () -> fx.runtime.register("late", (ctx, input) -> "null", RegisterOptions.of("1.0.0")));
        }
    }

    @Test
    @Tag("sqlite")
    void aRuntimeRefusesADatabaseThatWasNotMigratedToThisBuild() {
        SqliteStore store = SqliteStore.open(":memory:");
        IllegalStateException refused = assertThrows(IllegalStateException.class,
                () -> Runtime.create(Options.of(store)));
        assertTrue(refused.getMessage().contains("migrate"), refused.getMessage());
        store.close();
    }

    @Test
    void anInvalidRunInputIsRefusedBeforeAnythingIsWritten() throws Exception {
        try (RuntimeFixture fx = RuntimeFixture.open(db())) {
            fx.runtime.register("agent", (ctx, input) -> "null", RegisterOptions.of("1.0.0"));

            assertThrows(ValidationException.class, () -> fx.start("agent", "not json"));
            // JSON by the letter, but no backend stores a NUL escape: refused the same way, before any write
            assertThrows(ValidationException.class, () -> fx.start("agent", "{\"s\":\"a\\u0000b\"}"));
            assertTrue(fx.runtime.client().listRuns(new RunFilter(null, null, null, null, null, 0, 0)).isEmpty());
        }
    }

    @Test
    void aRunStaysPinnedToTheCodeVersionItWasStartedWith() throws Exception {
        Path file = dir.resolve("pinned.db");
        String pinned;
        try (RuntimeFixture fx = RuntimeFixture.open(file.toString())) {
            // a run left behind by the code of version 1, which this runtime no longer carries
            pinned = fx.store.createRun(Run.pending("pinned", "agent", "1.0.0", "default", null, "null", null,
                    0, null, null, null, "{}")).id();
            fx.runtime.register("agent", (ctx, input) -> "\"v2\"", RegisterOptions.of("2.0.0"));
            fx.startWorker();
            Thread.sleep(300);

            // the only worker registered 2.0.0: a run of 1.0.0 waits, and costs nothing
            assertEquals(RunStatus.PENDING, fx.runtime.client().get(pinned).status());
            assertTrue(fx.events(pinned).isEmpty());
        }
        try (RuntimeFixture fx = RuntimeFixture.open(file.toString())) {
            fx.runtime.register("agent", (ctx, input) -> "\"v2\"", RegisterOptions.builder("2.0.0")
                    .acceptsVersions("1.0.0").build());
            fx.startWorker();

            Run run = fx.await(pinned);

            // a worker that declares it may replay 1.0.0 takes the run
            assertEquals(RunStatus.COMPLETED, run.status(), () -> "run ended as " + run.status() + " " + run.error());
            assertEquals("1.0.0", run.agentVersion());
            assertEquals("\"v2\"", run.output());
        }
    }

    @Test
    void recordingTheStepInputKeepsItNextToItsDigest() throws Exception {
        Store store = RuntimeFixture.migrated(dir.resolve("recorded.db").toString());
        try (RuntimeFixture fx = RuntimeFixture.open("unused",
                RuntimeFixture.fastOptions(store).recordStepInput(true).build())) {
            fx.runtime.register("agent", (ctx, input) -> ctx.effect("echo", input, (c, in) -> in),
                    RegisterOptions.of("1.0.0"));
            fx.startWorker();
            String id = fx.start("agent", "{\"b\": 2, \"a\": 1}");

            Run run = fx.await(id);

            assertEquals(RunStatus.COMPLETED, run.status(), () -> "run ended as " + run.status() + " " + run.error());
            StepResult step = fx.store.loadJournal(id).steps().get(1);
            assertEquals("{\"b\": 2, \"a\": 1}", step.input());
            assertEquals(Codec.digestJson("{\"a\":1,\"b\":2}"), step.inputDigest());
            fx.assertConsistent(id);
        }
    }

    private static Agent oneToolCall() {
        return (ctx, input) -> {
            ctx.tool("t", "null");
            return ctx.waitForSignal("go");
        };
    }

    /** Runs one tool call under the given options, then leaves the run suspended on a signal. */
    private String suspendAfterOneToolCall(RegisterOptions register, ToolOptions tool) throws Exception {
        try (RuntimeFixture first = RuntimeFixture.open(db())) {
            first.runtime.registerTool("t", (ctx, input) -> "\"v1\"", tool);
            first.runtime.register("user", oneToolCall(), register);
            first.startWorker();
            String id = first.start("user", "null");
            assertEquals(RunStatus.SUSPENDED, first.awaitStatus(id, RunStatus.SUSPENDED).status());
            return id;
        }
    }

    /** The run that continues {@code runId}, found by what it continues rather than by when it was made. */
    private static Run successor(RuntimeFixture fx, String runId) {
        List<Run> runs = fx.runtime.client().listRuns(new RunFilter(null, "loop", null, null, null, 0, 0)).stream()
                .filter(run -> runId.equals(run.continuedFromRunId())).toList();
        assertEquals(1, runs.size(), "exactly one successor for " + runId);
        return runs.get(0);
    }

    private static void join(Thread thread) {
        try {
            thread.join();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("interrupted while waiting for a thread of my own", e);
        }
    }

    private String db() {
        return dir.resolve("agent.db").toString();
    }
}
