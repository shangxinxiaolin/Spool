package io.github.shangxinxiaolin.spool.gauntlet;

import io.github.shangxinxiaolin.spool.api.config.Options;
import io.github.shangxinxiaolin.spool.api.config.RegisterOptions;
import io.github.shangxinxiaolin.spool.api.config.ToolOptions;
import io.github.shangxinxiaolin.spool.journal.event.Event;
import io.github.shangxinxiaolin.spool.journal.event.EventType;
import io.github.shangxinxiaolin.spool.journal.projection.StepResult;
import io.github.shangxinxiaolin.spool.journal.projection.StepState;
import io.github.shangxinxiaolin.spool.runtime.RuntimeFixture;
import io.github.shangxinxiaolin.spool.store.Store;
import io.github.shangxinxiaolin.spool.store.model.Run;
import io.github.shangxinxiaolin.spool.store.model.RunStatus;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

/**
 * A worker process is killed while a step of its run is executing, the way a machine goes down.
 * Another process then takes the run over and finishes it: from the step that was interrupted,
 * not from the first, and with the interrupted step redone once under its original idempotency
 * key. This is the one barrier that cannot be faked inside a single process, so it starts a real
 * one and kills it.
 */
@Tag("gauntlet")
class KilledWorkerProcessTest {

    private static final Duration LIMIT = Duration.ofSeconds(90);

    @TempDir
    Path dir;

    @Test
    void aRunWhoseProcessIsKilledMidStepIsFinishedByAnotherProcessFromWhereItStopped() throws Exception {
        String database = GauntletDatabase.postgres() ? KilledWorker.SCHEMA : dir.resolve("killed-worker.db").toString();
        Path marker = dir.resolve("at-the-hot-step.marker");
        Path log = dir.resolve("worker.log");
        Process worker = GauntletDatabase.worker(KilledWorker.class, log, database, marker.toString()).start();
        try {
            awaitTheHotStep(marker, worker, log);
        } finally {
            // a failure before this point must not leave a blocked worker process behind
            assertTrue(worker.destroyForcibly().waitFor(30, TimeUnit.SECONDS), "the worker process could not be killed");
        }

        // what the dead process left on disk: the run still leased to it, every step before the
        // hot one with a receipt, the hot one with its intent and no receipt
        try (Store store = GauntletDatabase.open(database)) {
            Run left = store.getRun(KilledWorker.RUN_ID);
            assertEquals(RunStatus.RUNNING, left.status(), "the dead owner's lease is still on record");
            Map<Integer, StepResult> steps = store.loadJournal(KilledWorker.RUN_ID).steps();
            assertEquals(KilledWorker.HOT_STEP, steps.size());
            for (int step = 1; step < KilledWorker.HOT_STEP; step++) {
                assertEquals(StepState.SUCCEEDED, steps.get(step).state(), "step " + step);
            }
            assertEquals(StepState.SCHEDULED, steps.get(KilledWorker.HOT_STEP).state(),
                    "the interrupted step has its intent and no receipt");
        }

        // this process takes over
        Map<Integer, AtomicInteger> calls = new ConcurrentHashMap<>();
        List<String> hotKeys = new CopyOnWriteArrayList<>();
        Store store = GauntletDatabase.open(database);
        Options options = GauntletDatabase.options(store);
        try (RuntimeFixture fx = RuntimeFixture.open(database, options)) {
            fx.runtime.registerTool(KilledWorker.TOOL, (ctx, input) -> {
                int step = Integer.parseInt(input);
                calls.computeIfAbsent(step, k -> new AtomicInteger()).incrementAndGet();
                if (step == KilledWorker.HOT_STEP) {
                    hotKeys.add(ctx.idempotencyKey());
                }
                return input;
            }, ToolOptions.builder(KilledWorker.TOOL_VERSION).idempotent(true).build());
            fx.runtime.register(KilledWorker.AGENT, KilledWorker::loop, RegisterOptions.of(KilledWorker.AGENT_VERSION));
            fx.startWorker(2);

            Run run = fx.await(KilledWorker.RUN_ID);

            assertEquals(RunStatus.COMPLETED, run.status(), () -> "run ended as " + run.status() + " " + run.error());
            assertEquals(KilledWorker.expectedOutput(), run.output());
            for (int step = 1; step < KilledWorker.HOT_STEP; step++) {
                assertEquals(0, calls.getOrDefault(step, new AtomicInteger()).get(),
                        "step " + step + " had its receipt: the new process did not run it again");
            }
            for (int step = KilledWorker.HOT_STEP; step <= KilledWorker.STEPS; step++) {
                assertEquals(1, calls.get(step).get(), "step " + step + " ran exactly once in the new process");
            }
            // the interrupted step ran again, once, as the same step: under the key it had before
            assertEquals(List.of(KilledWorker.RUN_ID + "/" + KilledWorker.HOT_STEP), hotKeys);

            List<EventType> types = fx.events(KilledWorker.RUN_ID).stream().map(Event::type).toList();
            assertEquals(1, count(types, EventType.RUN_STARTED), types.toString());
            assertEquals(1, count(types, EventType.RUN_RECOVERED), types.toString());
            assertEquals(KilledWorker.STEPS, count(types, EventType.STEP_COMPLETED), types.toString());
            assertEquals(KilledWorker.STEPS, count(types, EventType.STEP_SCHEDULED), types.toString());
            fx.assertConsistent(KilledWorker.RUN_ID);
        }
    }

    private static int count(List<EventType> types, EventType type) {
        return (int) types.stream().filter(t -> t == type).count();
    }

    private static void awaitTheHotStep(Path marker, Process worker, Path log) throws Exception {
        long until = System.nanoTime() + LIMIT.toNanos();
        while (!Files.exists(marker) && worker.isAlive() && System.nanoTime() < until) {
            Thread.sleep(50);
        }
        if (!Files.exists(marker)) {
            fail("the worker never reached step " + KilledWorker.HOT_STEP
                    + (worker.isAlive() ? " in time" : "; it exited with " + worker.exitValue())
                    + "\n--- worker output ---\n" + tail(log));
        }
    }

    private static String tail(Path log) throws Exception {
        if (!Files.exists(log)) {
            return "(no output)";
        }
        String text = Files.readString(log, StandardCharsets.UTF_8);
        return text.length() <= 4000 ? text : text.substring(text.length() - 4000);
    }
}
