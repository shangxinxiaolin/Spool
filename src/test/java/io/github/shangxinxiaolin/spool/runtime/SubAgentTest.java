package io.github.shangxinxiaolin.spool.runtime;

import io.github.shangxinxiaolin.spool.api.config.RegisterOptions;
import io.github.shangxinxiaolin.spool.api.error.ErrorKind;
import io.github.shangxinxiaolin.spool.api.error.StepException;
import io.github.shangxinxiaolin.spool.api.step.SubAgentOptions;
import io.github.shangxinxiaolin.spool.journal.event.EventType;
import io.github.shangxinxiaolin.spool.store.model.Run;
import io.github.shangxinxiaolin.spool.store.model.RunFilter;
import io.github.shangxinxiaolin.spool.store.model.RunStatus;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.time.Duration;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** A sub-agent is an independent run: created once, waited for without a thread, and never retried for the parent. */
class SubAgentTest {

    @TempDir
    Path dir;

    @Test
    void aChildRunHandsItsResultToTheParent() throws Exception {
        try (RuntimeFixture fx = RuntimeFixture.open(db())) {
            fx.runtime.register("child", (ctx, input) -> ctx.effect("work", input, (c, in) -> in),
                    RegisterOptions.of("1.0.0"));
            fx.runtime.register("parent", (ctx, input) -> ctx.subAgent("child", "\"for you\""),
                    RegisterOptions.of("1.0.0"));
            fx.startWorker();
            String parent = fx.start("parent", "null");

            Run done = fx.await(parent);

            assertEquals(RunStatus.COMPLETED, done.status(), () -> "run ended as " + done.status() + " " + done.error());
            assertEquals("\"for you\"", done.output());
            Run child = childOf(fx, parent);
            assertEquals(RunStatus.COMPLETED, child.status());
            assertEquals(parent, child.rootRunId());
            assertEquals(child.id(), fx.store.loadJournal(parent).steps().get(1).childRunId());
            // the parent waited without a thread: the result reached it in a later fragment
            List<EventType> types = fx.events(parent).stream().map(e -> e.type()).toList();
            assertTrue(types.contains(EventType.CHILD_STARTED), types.toString());
            assertTrue(types.contains(EventType.STEP_WAITING), types.toString());
            assertTrue(types.contains(EventType.STEP_RESUMED), types.toString());
            assertTrue(types.contains(EventType.RUN_RECOVERED), types.toString());
            fx.assertConsistent(parent);
            fx.assertConsistent(child.id());
        }
    }

    @Test
    void aChildThatTimesOutEndsTheParentWithATimeout() throws Exception {
        try (RuntimeFixture fx = RuntimeFixture.open(db())) {
            fx.runtime.register("child", (ctx, input) -> {
                ctx.sleep(Duration.ofDays(1));
                return "null";
            }, RegisterOptions.of("1.0.0"));
            fx.runtime.register("parent", (ctx, input) ->
                    ctx.subAgent("child", "null", SubAgentOptions.withTimeout(Duration.ofMillis(300))),
                    RegisterOptions.of("1.0.0"));
            fx.startWorker();

            Run run = fx.await(fx.start("parent", "null"));

            assertEquals(RunStatus.FAILED, run.status());
            assertEquals("Timeout", run.error().kind());
            assertEquals("run_timeout", run.error().code());
            fx.assertConsistent(run.id());
        }
    }

    @Test
    void aChildsFailureIsRaisedInTheParentExactlyAsRecorded() throws Exception {
        try (RuntimeFixture fx = RuntimeFixture.open(db())) {
            fx.runtime.register("child", (ctx, input) -> {
                throw new StepException(ErrorKind.PERMANENT, "child_broke", "it broke");
            }, RegisterOptions.of("1.0.0"));
            fx.runtime.register("parent", (ctx, input) -> ctx.subAgent("child", "null"),
                    RegisterOptions.of("1.0.0"));
            fx.startWorker();

            Run run = fx.await(fx.start("parent", "null"));

            assertEquals(RunStatus.FAILED, run.status());
            assertEquals("Permanent", run.error().kind());
            assertEquals("child_broke", run.error().code());
            assertEquals("it broke", run.error().message());
            assertEquals(RunStatus.FAILED, childOf(fx, run.id()).status());
            fx.assertConsistent(run.id());
        }
    }

    @Test
    void aChildRunCannotContinueAsNew() throws Exception {
        try (RuntimeFixture fx = RuntimeFixture.open(db())) {
            fx.runtime.register("child", (ctx, input) -> {
                ctx.continueAsNew("\"again\"");
                return "null";
            }, RegisterOptions.of("1.0.0"));
            fx.runtime.register("parent", (ctx, input) -> ctx.subAgent("child", "null"),
                    RegisterOptions.of("1.0.0"));
            fx.startWorker();

            Run run = fx.await(fx.start("parent", "null"));

            assertEquals(RunStatus.FAILED, run.status());
            assertEquals("Validation", run.error().kind());
            assertEquals("continue_as_new_in_child", run.error().code());
            // no successor was left behind
            assertTrue(fx.runtime.client().listRuns(new RunFilter(null, null, null, null, RunStatus.PENDING, 0, 0))
                    .isEmpty());
        }
    }

    @Test
    void cancellingTheParentCancelsTheChild() throws Exception {
        try (RuntimeFixture fx = RuntimeFixture.open(db())) {
            fx.runtime.register("child", (ctx, input) -> {
                ctx.sleep(Duration.ofDays(1));
                return "null";
            }, RegisterOptions.of("1.0.0"));
            fx.runtime.register("parent", (ctx, input) -> ctx.subAgent("child", "null"),
                    RegisterOptions.of("1.0.0"));
            fx.startWorker();
            String parent = fx.start("parent", "null");
            Run child = awaitChild(fx, parent);

            assertEquals(RunStatus.SUSPENDED, child.status());
            fx.runtime.client().cancel(parent, "user", "stop everything");

            assertEquals(RunStatus.CANCELLED, fx.await(parent).status());
            assertEquals(RunStatus.CANCELLED, fx.await(child.id()).status());
            assertNull(fx.runtime.client().get(child.id()).output());
            fx.assertConsistent(parent);
            fx.assertConsistent(child.id());
        }
    }

    private static Run childOf(RuntimeFixture fx, String parent) {
        List<Run> children = fx.runtime.client().listRuns(new RunFilter(null, "child", null, null, null, 0, 0));
        assertEquals(1, children.size());
        assertEquals(parent, children.get(0).parentRunId());
        return children.get(0);
    }

    /** Waits until the child of the run exists and is waiting on its own sleep. */
    private static Run awaitChild(RuntimeFixture fx, String parent) throws InterruptedException {
        long until = System.nanoTime() + Duration.ofSeconds(20).toNanos();
        while (System.nanoTime() < until) {
            List<Run> children = fx.runtime.client().listRuns(new RunFilter(null, "child", null, null, null, 0, 0));
            if (!children.isEmpty() && (children.get(0).status() == RunStatus.SUSPENDED
                    || children.get(0).status().isTerminal())) {
                return children.get(0);
            }
            Thread.sleep(10);
        }
        throw new AssertionError("the child of " + parent + " never reached its wait");
    }

    private String db() {
        return dir.resolve("agent.db").toString();
    }
}
