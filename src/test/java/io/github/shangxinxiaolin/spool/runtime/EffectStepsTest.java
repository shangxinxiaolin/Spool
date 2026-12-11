package io.github.shangxinxiaolin.spool.runtime;

import io.github.shangxinxiaolin.spool.api.config.RegisterOptions;
import io.github.shangxinxiaolin.spool.api.config.ToolOptions;
import io.github.shangxinxiaolin.spool.api.error.ErrorKind;
import io.github.shangxinxiaolin.spool.api.error.StepException;
import io.github.shangxinxiaolin.spool.api.step.EffectOptions;
import io.github.shangxinxiaolin.spool.api.step.LlmCall;
import io.github.shangxinxiaolin.spool.journal.codec.Json;
import io.github.shangxinxiaolin.spool.journal.event.EventType;
import io.github.shangxinxiaolin.spool.llm.LlmRequest;
import io.github.shangxinxiaolin.spool.llm.Provider;
import io.github.shangxinxiaolin.spool.store.model.Run;
import io.github.shangxinxiaolin.spool.store.model.RunStatus;
import io.github.shangxinxiaolin.spool.store.wait.approval.Approval;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** An agent through the public API: effect, tool and model steps, their receipts and their replay. */
class EffectStepsTest {

    @TempDir
    Path dir;

    @Test
    void runsAnEffectOnceAndCompletes() throws Exception {
        AtomicInteger calls = new AtomicInteger();
        try (RuntimeFixture fx = RuntimeFixture.open(db())) {
            fx.runtime.register("upper", (ctx, input) -> {
                String upper = ctx.effect("upper", input, (c, in) -> {
                    calls.incrementAndGet();
                    return in.toUpperCase();
                });
                return "{\"out\":" + upper + "}";
            }, RegisterOptions.of("1.0.0"));
            fx.startWorker();

            Run run = fx.await(fx.start("upper", "\"hi\""));

            assertEquals(RunStatus.COMPLETED, run.status(), () -> "run ended as " + run.status() + " " + run.error());
            assertEquals("{\"out\":\"HI\"}", run.output());
            assertEquals(1, calls.get());
            assertEquals(List.of(EventType.RUN_STARTED, EventType.STEP_SCHEDULED, EventType.STEP_COMPLETED,
                    EventType.RUN_COMPLETED), types(fx, run));
            fx.assertConsistent(run.id());
        }
    }

    @Test
    @Tag("gauntlet")
    void replaysRecordedStepsWithoutRunningTheirHandlersAgain() throws Exception {
        AtomicInteger first = new AtomicInteger();
        AtomicInteger second = new AtomicInteger();
        try (RuntimeFixture fx = RuntimeFixture.open(db())) {
            fx.runtime.register("two", (ctx, input) -> {
                String a = ctx.effect("a", "\"a\"", (c, in) -> {
                    first.incrementAndGet();
                    return in;
                });
                ctx.sleep(Duration.ofMillis(150));
                String b = ctx.effect("b", "\"b\"", (c, in) -> {
                    second.incrementAndGet();
                    return in;
                });
                return "[" + a + "," + b + "]";
            }, RegisterOptions.of("1.0.0"));
            fx.startWorker();

            Run run = fx.await(fx.start("two", "null"));

            assertEquals(RunStatus.COMPLETED, run.status(), () -> "run ended as " + run.status() + " " + run.error());
            assertEquals("[\"a\",\"b\"]", run.output());
            // the first fragment ended at the sleep; the second replayed step 1 from its receipt
            assertEquals(1, first.get());
            assertEquals(1, second.get());
            assertEquals(1, types(fx, run).stream().filter(t -> t == EventType.RUN_RECOVERED).count());
            assertEquals(3, fx.store.loadJournal(run.id()).steps().size());
            fx.assertConsistent(run.id());
        }
    }

    @Test
    void aStepOutputThatIsNotJsonFailsTheStep() throws Exception {
        try (RuntimeFixture fx = RuntimeFixture.open(db())) {
            fx.runtime.register("bad", (ctx, input) -> ctx.effect("bad", "null", (c, in) -> "not json"),
                    RegisterOptions.of("1.0.0"));
            fx.startWorker();

            Run run = fx.await(fx.start("bad", "null"));

            assertEquals(RunStatus.FAILED, run.status(), () -> "run ended as " + run.status() + " " + run.error());
            assertEquals("Validation", run.error().kind());
            assertEquals("invalid_argument", run.error().code());
            assertEquals(List.of(EventType.RUN_STARTED, EventType.STEP_SCHEDULED, EventType.STEP_FAILED,
                    EventType.RUN_FAILED), types(fx, run));
            fx.assertConsistent(run.id());
        }
    }

    @Test
    void aHandlerFailureIsRecordedWithItsKindAndCode() throws Exception {
        try (RuntimeFixture fx = RuntimeFixture.open(db())) {
            fx.runtime.register("failing", (ctx, input) -> ctx.effect("boom", "null", (c, in) -> {
                throw new StepException(ErrorKind.PERMANENT, "denied", "no way");
            }), RegisterOptions.of("1.0.0"));
            fx.startWorker();

            Run run = fx.await(fx.start("failing", "null"));

            assertEquals(RunStatus.FAILED, run.status(), () -> "run ended as " + run.status() + " " + run.error());
            assertEquals("Permanent", run.error().kind());
            assertEquals("denied", run.error().code());
            fx.assertConsistent(run.id());
        }
    }

    @Test
    void aStepTimeoutFailsTheAttemptWithoutWaitingForTheHandler() throws Exception {
        try (RuntimeFixture fx = RuntimeFixture.open(db())) {
            fx.runtime.register("slow", (ctx, input) -> ctx.effect("slow", "null", (c, in) -> {
                Thread.sleep(30_000);
                return "null";
            }, EffectOptions.builder().timeout(Duration.ofMillis(150)).build()), RegisterOptions.of("1.0.0"));
            fx.startWorker();
            long started = System.nanoTime();

            Run run = fx.await(fx.start("slow", "null"));

            assertEquals(RunStatus.FAILED, run.status(), () -> "run ended as " + run.status() + " " + run.error());
            assertEquals("Timeout", run.error().kind());
            assertEquals("step_timeout", run.error().code());
            assertTrue(Duration.ofNanos(System.nanoTime() - started).compareTo(Duration.ofSeconds(10)) < 0);
            fx.assertConsistent(run.id());
        }
    }

    @Test
    void callsRegisteredToolsAndModelProviders() throws Exception {
        try (RuntimeFixture fx = RuntimeFixture.open(db())) {
            fx.runtime.registerTool("echo", (ctx, input) ->
                    "{\"key\":" + Json.encode(ctx.idempotencyKey()) + ",\"attempt\":" + ctx.attempt() + "}",
                    ToolOptions.of("v1"));
            fx.runtime.registerProvider(new Provider() {
                @Override
                public String name() {
                    return "stub";
                }

                @Override
                public String complete(LlmRequest request) {
                    return "{\"answer\":" + Json.encode(request.prompt()) + "}";
                }
            });
            fx.runtime.register("agent", (ctx, input) -> {
                String tool = ctx.tool("echo", "null");
                String answer = ctx.llm(LlmCall.builder("stub", "m-1", "2026-01-01",
                        "what?").build());
                return "{\"tool\":" + tool + ",\"llm\":" + answer + "}";
            }, RegisterOptions.of("1.0.0"));
            fx.startWorker();

            String id = fx.start("agent", "null");
            Run run = fx.await(id);

            assertEquals(RunStatus.COMPLETED, run.status(), () -> "run ended as " + run.status() + " " + run.error());
            assertEquals("{\"tool\":{\"key\":\"" + id + "/1\",\"attempt\":1},\"llm\":{\"answer\":\"what?\"}}",
                    run.output());
            // the idempotency key is stable across attempts and replays
            assertEquals(1, fx.store.loadJournal(id).steps().get(1).attempt());
            fx.assertConsistent(id);
        }
    }

    @Test
    void aToolThatRequiresApprovalWaitsForIt() throws Exception {
        AtomicInteger paid = new AtomicInteger();
        try (RuntimeFixture fx = RuntimeFixture.open(db())) {
            fx.runtime.registerTool("pay", (ctx, input) -> {
                paid.incrementAndGet();
                return "\"paid\"";
            }, ToolOptions.builder("v1").requireApproval(true).build());
            fx.runtime.register("buyer", (ctx, input) -> ctx.tool("pay", "{\"amount\":1}"),
                    RegisterOptions.of("1.0.0"));
            fx.startWorker();
            String id = fx.start("buyer", "null");

            Run waiting = fx.awaitStatus(id, RunStatus.SUSPENDED);
            assertEquals(RunStatus.SUSPENDED, waiting.status(), () -> "run is " + waiting.status() + " " + waiting.error());
            assertEquals(0, paid.get());
            List<Approval> pending = fx.runtime.client().listPendingApprovals(10);
            assertEquals(1, pending.size());
            assertTrue(pending.get(0).request().contains("Tool call: pay"));

            assertTrue(fx.runtime.client().approve(id, pending.get(0).id(), "auditor", "looks fine"));
            Run run = fx.await(id);

            assertEquals(RunStatus.COMPLETED, run.status(), () -> "run ended as " + run.status() + " " + run.error());
            assertEquals("\"paid\"", run.output());
            assertEquals(1, paid.get());
            assertTrue(fx.runtime.client().listPendingApprovals(10).isEmpty());
            fx.assertConsistent(id);
        }
    }

    @Test
    void aRejectedToolCallNeverRunsTheTool() throws Exception {
        AtomicInteger paid = new AtomicInteger();
        try (RuntimeFixture fx = RuntimeFixture.open(db())) {
            fx.runtime.registerTool("pay", (ctx, input) -> {
                paid.incrementAndGet();
                return "\"paid\"";
            }, ToolOptions.builder("v1").requireApproval(true).build());
            fx.runtime.register("buyer", (ctx, input) -> ctx.tool("pay", "{\"amount\":1}"),
                    RegisterOptions.of("1.0.0"));
            fx.startWorker();
            String id = fx.start("buyer", "null");
            Approval approval = fx.awaitStatus(id, RunStatus.SUSPENDED).status() == RunStatus.SUSPENDED
                    ? fx.runtime.client().listPendingApprovals(10).get(0) : null;

            assertTrue(fx.runtime.client().reject(id, approval.id(), "auditor", "too much"));
            Run run = fx.await(id);

            assertEquals(RunStatus.FAILED, run.status(), () -> "run ended as " + run.status() + " " + run.error());
            assertEquals("approval_rejected", run.error().code());
            assertEquals(0, paid.get());
            fx.assertConsistent(id);
        }
    }

    private String db() {
        return dir.resolve("agent.db").toString();
    }

    private static List<EventType> types(RuntimeFixture fx, Run run) {
        return fx.events(run.id()).stream().map(e -> e.type()).toList();
    }
}
