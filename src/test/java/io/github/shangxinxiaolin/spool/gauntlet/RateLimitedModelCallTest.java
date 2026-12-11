package io.github.shangxinxiaolin.spool.gauntlet;

import io.github.shangxinxiaolin.spool.api.RunContext;
import io.github.shangxinxiaolin.spool.api.config.RegisterOptions;
import io.github.shangxinxiaolin.spool.api.config.RetryPolicy;
import io.github.shangxinxiaolin.spool.api.error.ErrorKind;
import io.github.shangxinxiaolin.spool.api.error.StepException;
import io.github.shangxinxiaolin.spool.api.step.LlmCall;
import io.github.shangxinxiaolin.spool.journal.event.Event;
import io.github.shangxinxiaolin.spool.journal.event.EventType;
import io.github.shangxinxiaolin.spool.llm.LlmRequest;
import io.github.shangxinxiaolin.spool.llm.Provider;
import io.github.shangxinxiaolin.spool.runtime.RuntimeFixture;
import io.github.shangxinxiaolin.spool.store.model.Run;
import io.github.shangxinxiaolin.spool.store.model.RunStatus;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * A long task meets a rate limit in the middle: the call at step 23 of 30 is refused. What has to
 * hold either way is that the twenty-two steps already finished are not paid for again. Whether
 * the run then finishes by itself depends on the retry policy: sized for the outage, it heals;
 * the default, meant for short blips, gives up, and the run fails loudly with its progress kept.
 */
@Tag("gauntlet")
class RateLimitedModelCallTest {

    private static final int STEPS = 30;
    private static final int HOT_STEP = 23;

    @TempDir
    Path dir;

    @Test
    void aRateLimitedCallHealsItselfWithoutRedoingTheStepsBeforeIt() throws Exception {
        // the provider refuses the call at step 23 twice; the policy allows five attempts, far enough apart
        RateLimited provider = new RateLimited(2);
        try (RuntimeFixture fx = RuntimeFixture.open(dir.resolve("heals.db").toString())) {
            fx.runtime.registerProvider(provider);
            fx.runtime.register("loop", RateLimitedModelCallTest::loop, RegisterOptions.builder("1.0.0")
                    .defaultRetry(new RetryPolicy(5, Duration.ofMillis(50), 2.0, Duration.ofMillis(200))).build());
            fx.startWorker();

            Run run = fx.await(fx.start("loop", "null"));

            assertEquals(RunStatus.COMPLETED, run.status(), () -> "run ended as " + run.status() + " " + run.error());
            assertEquals(expectedOutput(), run.output());
            for (int step = 1; step <= STEPS; step++) {
                assertEquals(step == HOT_STEP ? 3 : 1, provider.calls.get(step).get(),
                        "model calls for step " + step);
            }
            List<EventType> types = types(fx, run);
            assertEquals(STEPS, count(types, EventType.STEP_COMPLETED), types.toString());
            // twice refused, twice waited out a back-off that suspended the run, once answered
            assertEquals(2, count(types, EventType.STEP_FAILED), types.toString());
            assertEquals(2, count(types, EventType.TIMER_FIRED), types.toString());
            assertEquals(2, count(types, EventType.RUN_RECOVERED), types.toString());
            fx.assertConsistent(run.id());
        }
    }

    @Test
    void aCallThatStaysRateLimitedFailsLoudlyAndKeepsTheStepsBeforeIt() throws Exception {
        // the outage outlasts the default policy of three attempts
        RateLimited provider = new RateLimited(Integer.MAX_VALUE);
        try (RuntimeFixture fx = RuntimeFixture.open(dir.resolve("gives-up.db").toString())) {
            fx.runtime.registerProvider(provider);
            fx.runtime.register("loop", RateLimitedModelCallTest::loop, RegisterOptions.of("1.0.0"));
            fx.startWorker();

            Run run = fx.await(fx.start("loop", "null"));

            assertEquals(RunStatus.FAILED, run.status());
            assertEquals("Transient", run.error().kind(), "the failure says what it was");
            assertEquals("rate_limited", run.error().code());
            for (int step = 1; step < HOT_STEP; step++) {
                assertEquals(1, provider.calls.get(step).get(), "step " + step + " was not repeated");
            }
            assertEquals(3, provider.calls.get(HOT_STEP).get(), "the policy's attempts, and no more");
            assertEquals(0, provider.calls.getOrDefault(HOT_STEP + 1, new AtomicInteger()).get(),
                    "nothing after the failed step was started");
            List<EventType> types = types(fx, run);
            assertEquals(HOT_STEP - 1, count(types, EventType.STEP_COMPLETED), types.toString());
            assertEquals(3, count(types, EventType.STEP_FAILED), types.toString());
            assertEquals(EventType.RUN_FAILED, types.getLast(), types.toString());
            fx.assertConsistent(run.id());

            // ended is ended: no scanner, timer or worker adds anything from here on
            Thread.sleep(400);
            assertEquals(types, types(fx, run));
            assertEquals(HOT_STEP - 1 + 3, provider.total());
            assertEquals(RunStatus.FAILED, fx.runtime.client().get(run.id()).status());
        }
    }

    static String loop(RunContext ctx, String input) {
        StringBuilder out = new StringBuilder("\"");
        for (int turn = 1; turn <= STEPS; turn++) {
            out.append(ctx.llm(LlmCall.builder("stub", "m-1", "2026-01-01", "turn " + turn).build())).append(' ');
        }
        return out.append('"').toString();
    }

    private static String expectedOutput() {
        StringBuilder out = new StringBuilder("\"");
        for (int turn = 1; turn <= STEPS; turn++) {
            out.append(turn).append(' ');
        }
        return out.append('"').toString();
    }

    private static List<EventType> types(RuntimeFixture fx, Run run) {
        return fx.events(run.id()).stream().map(Event::type).toList();
    }

    private static int count(List<EventType> types, EventType type) {
        return (int) types.stream().filter(t -> t == type).count();
    }

    /** A model that answers each call with its turn number, and rate limits the hot step's first {@code refusals} calls. */
    static final class RateLimited implements Provider {

        private final int refusals;
        final Map<Integer, AtomicInteger> calls = new ConcurrentHashMap<>();

        RateLimited(int refusals) {
            this.refusals = refusals;
        }

        @Override
        public String name() {
            return "stub";
        }

        @Override
        public String complete(LlmRequest request) {
            int step = Integer.parseInt(request.prompt().substring("turn ".length()));
            int call = calls.computeIfAbsent(step, k -> new AtomicInteger()).incrementAndGet();
            if (step == HOT_STEP && call <= refusals) {
                throw new StepException(ErrorKind.TRANSIENT, "rate_limited", "429 from the provider");
            }
            return Integer.toString(step);
        }

        int total() {
            return calls.values().stream().mapToInt(AtomicInteger::get).sum();
        }
    }
}
