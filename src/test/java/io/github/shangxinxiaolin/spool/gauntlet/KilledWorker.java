package io.github.shangxinxiaolin.spool.gauntlet;

import io.github.shangxinxiaolin.spool.api.RunContext;
import io.github.shangxinxiaolin.spool.api.Runtime;
import io.github.shangxinxiaolin.spool.api.config.Options;
import io.github.shangxinxiaolin.spool.api.config.RegisterOptions;
import io.github.shangxinxiaolin.spool.api.config.RunOptions;
import io.github.shangxinxiaolin.spool.api.config.ToolOptions;
import io.github.shangxinxiaolin.spool.api.config.WorkerOptions;
import io.github.shangxinxiaolin.spool.api.control.Worker;
import io.github.shangxinxiaolin.spool.store.Store;
import io.github.shangxinxiaolin.spool.store.postgres.PostgresTestDatabase;
import io.github.shangxinxiaolin.spool.store.sqlite.SqliteStore;

import java.nio.file.Files;
import java.nio.file.Path;

/**
 * The worker process the gauntlet kills. Started as a program with the database, or the name of
 * its schema, and a marker file as arguments, it runs {@link #loop} until the handler of
 * {@link #HOT_STEP} starts, writes the marker, and never returns from it.
 *
 * <p>{@link KilledWorkerProcessTest} then kills this process and finishes the run from its own
 * process, registering the very same {@link #loop}: that is what a takeover by another process
 * is, and the agent code has to be one and the same on both sides.
 */
public final class KilledWorker {

    /** The agent both processes register: thirty tool steps. */
    static final int STEPS = 30;
    /** The step whose handler never returns in this process. */
    static final int HOT_STEP = 23;
    static final String RUN_ID = "gauntlet-killed-worker";
    static final String AGENT = "loop";
    static final String TOOL = "work";
    static final String TOOL_VERSION = "1";
    static final String AGENT_VERSION = "1.0.0";
    /** The PostgreSQL schema the run lives in, when the test run is on PostgreSQL. */
    static final String SCHEMA = "gauntlet-killed-worker";

    private KilledWorker() {
    }

    /** @param args the SQLite file, or {@code -} on PostgreSQL; then the marker file to write at the hot step */
    public static void main(String[] args) throws Exception {
        String postgres = System.getenv("SPOOL_TEST_POSTGRES_URL");
        Store store = postgres == null || postgres.isBlank()
                ? sqlite(args[0])
                : PostgresTestDatabase.postgres(SCHEMA);
        Path marker = Path.of(args[1]);
        Runtime runtime = Runtime.create(GauntletDatabase.options(store));
        runtime.registerTool(TOOL, (ctx, input) -> {
            if (Integer.toString(HOT_STEP).equals(input)) {
                // everything before this step has its receipt by now; this step has its intent and nothing more
                Files.writeString(marker, "step " + HOT_STEP + " is running in pid " + ProcessHandle.current().pid());
                Thread.sleep(Long.MAX_VALUE);
            }
            return input;
        }, ToolOptions.builder(TOOL_VERSION).idempotent(true).build());
        runtime.register(AGENT, KilledWorker::loop, RegisterOptions.of(AGENT_VERSION));
        Worker worker = runtime.newWorker(WorkerOptions.builder().concurrency(2).build());
        Thread.ofPlatform().name("gauntlet-worker").daemon(true).start(worker::run);
        runtime.start(RunOptions.builder(AGENT, "0").id(RUN_ID).build());
        System.out.println("run " + RUN_ID + " started on " + store.getClass().getSimpleName());
        Thread.sleep(Long.MAX_VALUE);
    }

    static String loop(RunContext ctx, String input) {
        StringBuilder out = new StringBuilder("[");
        for (int step = 1; step <= STEPS; step++) {
            if (step > 1) {
                out.append(',');
            }
            out.append(ctx.tool(TOOL, Integer.toString(step)));
        }
        return out.append(']').toString();
    }

    /** What a correct run answers, step by step. */
    static String expectedOutput() {
        StringBuilder out = new StringBuilder("[");
        for (int step = 1; step <= STEPS; step++) {
            if (step > 1) {
                out.append(',');
            }
            out.append(step);
        }
        return out.append(']').toString();
    }

    private static Store sqlite(String file) {
        SqliteStore store = SqliteStore.open(file);
        store.migrate();
        return store;
    }
}
