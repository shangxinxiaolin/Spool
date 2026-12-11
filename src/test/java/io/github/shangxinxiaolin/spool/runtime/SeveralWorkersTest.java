package io.github.shangxinxiaolin.spool.runtime;

import io.github.shangxinxiaolin.spool.api.config.RegisterOptions;
import io.github.shangxinxiaolin.spool.journal.event.EventType;
import io.github.shangxinxiaolin.spool.store.model.Run;
import io.github.shangxinxiaolin.spool.store.model.RunFilter;
import io.github.shangxinxiaolin.spool.store.model.RunStatus;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** Several workers on one database: every run is executed exactly once, by exactly one of them. */
class SeveralWorkersTest {

    @TempDir
    Path dir;

    @Test
    @Tag("gauntlet")
    void twoWorkersShareTheQueueWithoutRunningAnythingTwice() throws Exception {
        String path = dir.resolve("shared.db").toString();
        AtomicInteger calls = new AtomicInteger();
        try (RuntimeFixture first = RuntimeFixture.open(path);
             RuntimeFixture second = RuntimeFixture.open(path)) {
            for (RuntimeFixture fx : List.of(first, second)) {
                fx.runtime.register("agent", (ctx, input) -> ctx.effect("work", input, (c, in) -> {
                    calls.incrementAndGet();
                    return in;
                }), RegisterOptions.of("1.0.0"));
            }
            int runs = 40;
            for (int i = 0; i < runs; i++) {
                // both runtimes start runs; which worker takes one is nobody's business
                RuntimeFixture fx = i % 2 == 0 ? first : second;
                fx.start("agent", String.valueOf(i));
            }
            first.startWorker(3);
            second.startWorker(3);

            List<Run> all = List.of();
            for (int i = 0; i < 500; i++) {
                all = first.runtime.client().listRuns(new RunFilter(null, "agent", null, null, null, runs, 0));
                if (all.size() == runs && all.stream().allMatch(run -> run.status().isTerminal())) {
                    break;
                }
                Thread.sleep(20);
            }

            assertEquals(runs, all.size());
            for (Run run : all) {
                assertEquals(RunStatus.COMPLETED, run.status(), () -> "run ended as " + run.status() + " " + run.error());
                assertEquals(1L, first.events(run.id()).stream().filter(e -> e.type() == EventType.RUN_STARTED)
                        .count(), "started exactly once: " + run.id());
                assertEquals(0L, first.events(run.id()).stream().filter(e -> e.type() == EventType.RUN_RECOVERED)
                        .count(), "nobody had to take it over: " + run.id());
                first.assertConsistent(run.id());
            }
            assertEquals(runs, calls.get(), "each effect ran exactly once");
        }
    }

    @Test
    void aWorkerRunsAtMostAsManyRunsAsItsConcurrencyAllows() throws Exception {
        AtomicInteger running = new AtomicInteger();
        AtomicInteger peak = new AtomicInteger();
        try (RuntimeFixture fx = RuntimeFixture.open(dir.resolve("limited.db").toString())) {
            fx.runtime.register("agent", (ctx, input) -> ctx.effect("work", "null", (c, in) -> {
                peak.accumulateAndGet(running.incrementAndGet(), Math::max);
                Thread.sleep(40);
                running.decrementAndGet();
                return "null";
            }), RegisterOptions.of("1.0.0"));
            for (int i = 0; i < 12; i++) {
                fx.start("agent", "null");
            }
            fx.startWorker(2);

            List<Run> all = List.of();
            for (int i = 0; i < 200; i++) {
                all = fx.runtime.client().listRuns(new RunFilter(null, "agent", null, null, null, 20, 0));
                if (all.size() == 12 && all.stream().allMatch(run -> run.status().isTerminal())) {
                    break;
                }
                Thread.sleep(20);
            }

            assertEquals(12, all.size());
            assertEquals(2, peak.get(), "two runs at a time, never more");
            for (Run run : all) {
                assertEquals(RunStatus.COMPLETED, run.status());
            }
        }
    }
}
