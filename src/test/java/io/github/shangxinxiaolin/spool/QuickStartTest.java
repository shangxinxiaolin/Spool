package io.github.shangxinxiaolin.spool;

import io.github.shangxinxiaolin.spool.api.RunContext;
import io.github.shangxinxiaolin.spool.api.RunHandle;
import io.github.shangxinxiaolin.spool.api.Runtime;
import io.github.shangxinxiaolin.spool.api.config.Options;
import io.github.shangxinxiaolin.spool.api.config.RegisterOptions;
import io.github.shangxinxiaolin.spool.api.config.RunOptions;
import io.github.shangxinxiaolin.spool.api.config.ToolOptions;
import io.github.shangxinxiaolin.spool.api.config.WorkerOptions;
import io.github.shangxinxiaolin.spool.api.control.Client;
import io.github.shangxinxiaolin.spool.api.control.Worker;
import io.github.shangxinxiaolin.spool.api.step.LlmCall;
import io.github.shangxinxiaolin.spool.api.step.StepContext;
import io.github.shangxinxiaolin.spool.api.step.ToolHandler;
import io.github.shangxinxiaolin.spool.api.step.wait.ApprovalRequest;
import io.github.shangxinxiaolin.spool.journal.event.EventType;
import io.github.shangxinxiaolin.spool.llm.LlmRequest;
import io.github.shangxinxiaolin.spool.llm.Provider;
import io.github.shangxinxiaolin.spool.store.model.Run;
import io.github.shangxinxiaolin.spool.store.model.RunStatus;
import io.github.shangxinxiaolin.spool.store.postgres.PostgresStore;
import io.github.shangxinxiaolin.spool.store.postgres.PostgresTestDatabase;
import io.github.shangxinxiaolin.spool.store.sqlite.SqliteStore;
import io.github.shangxinxiaolin.spool.store.wait.approval.ApprovalOutcome;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The code the README shows, run as it is written there. If an example in here stops compiling or
 * passing, the README is wrong, not the test.
 */
class QuickStartTest {

    @TempDir
    Path dir;

    @Test
    void theQuickStart() throws Exception {
        SqliteStore store = SqliteStore.open(dir.resolve("agent.db").toString());
        store.migrate();
        Runtime runtime = Runtime.create(Options.of(store));
        try {
            runtime.register("triage", Triage::run, RegisterOptions.of("1.0.0"));
            runtime.registerTool("ticket.create", new TicketTool(),
                    ToolOptions.builder("1.0.0").timeout(Duration.ofSeconds(10)).build());
            Worker worker = runtime.newWorker(WorkerOptions.builder().id("worker-1").build());
            Thread workerThread = Thread.ofPlatform().name("ar-worker").start(worker::run);
            RunHandle handle = runtime.start(RunOptions.builder("triage", "{\"report_id\":\"r-42\"}")
                    .idempotencyKey("r-42").build());
            Run run = runtime.client().await(handle.id(), Duration.ofMinutes(5));
            runtime.close();
            workerThread.join();

            assertEquals(RunStatus.COMPLETED, run.status(), () -> "run ended as " + run.status() + " " + run.error());
            assertEquals("{\"ticket_id\":\"T-1\"}", run.output());
        } finally {
            runtime.close(); // the second close of a runtime does nothing
        }
    }

    @Test
    void theQuickStartOnPostgres() throws Exception {
        // the README's PostgreSQL example, run as written; skipped when there is no PostgreSQL
        PostgresStore store = PostgresTestDatabase.require().named("quick-start", 16);
        store.migrate();
        Runtime runtime = Runtime.create(Options.of(store));
        try {
            runtime.register("triage", Triage::run, RegisterOptions.of("1.0.0"));
            runtime.registerTool("ticket.create", new TicketTool(),
                    ToolOptions.builder("1.0.0").timeout(Duration.ofSeconds(10)).build());
            Worker worker = runtime.newWorker(WorkerOptions.builder().id("worker-1").build());
            Thread workerThread = Thread.ofPlatform().name("ar-worker").start(worker::run);
            RunHandle handle = runtime.start(RunOptions.builder("triage", "{\"report_id\":\"r-43\"}")
                    .idempotencyKey("r-43").build());
            Run run = runtime.client().await(handle.id(), Duration.ofMinutes(5));
            runtime.close();
            workerThread.join();

            assertEquals(RunStatus.COMPLETED, run.status(), () -> "run ended as " + run.status() + " " + run.error());
            assertEquals("{\"ticket_id\":\"T-1\"}", run.output());
        } finally {
            runtime.close();
        }
    }

    @Test
    @Tag("gauntlet")
    void anAgentThatWaitsForAnApproval() throws Exception {
        AtomicInteger modelCalls = new AtomicInteger();
        AtomicInteger tickets = new AtomicInteger();
        SqliteStore store = SqliteStore.open(dir.resolve("triage.db").toString());
        store.migrate();
        Runtime runtime = Runtime.create(Options.of(store));
        try {
            runtime.register("triage", Triage::withApproval, RegisterOptions.of("1.0.0"));
            runtime.registerTool("ticket.create", (ctx, input) -> {
                tickets.incrementAndGet();
                return "\"T-1\"";
            }, ToolOptions.of("1.0.0"));
            runtime.registerProvider(new Provider() {
                @Override
                public String name() {
                    return "stub";
                }

                @Override
                public String complete(LlmRequest request) {
                    modelCalls.incrementAndGet();
                    return "\"low risk\"";
                }
            });
            Worker worker = runtime.newWorker(WorkerOptions.defaults());
            Thread workerThread = Thread.ofPlatform().name("ar-worker").start(worker::run);
            Client client = runtime.client();
            String id = runtime.start(RunOptions.of("triage", "{\"report_id\":\"r-42\"}")).id();

            // the run is suspended on its approval; the thread it used is gone
            long until = System.nanoTime() + Duration.ofSeconds(20).toNanos();
            while (client.get(id).status() != RunStatus.SUSPENDED && System.nanoTime() < until) {
                Thread.sleep(10);
            }
            assertEquals(RunStatus.SUSPENDED, client.get(id).status());
            assertEquals(1, modelCalls.get());
            assertEquals(0, tickets.get());

            client.approve(id, client.listPendingApprovals(10).get(0).id(), "auditor", "fine");
            Run run = client.await(id, Duration.ofMinutes(5));
            // the method ran again from its first line: the model call was replayed, not made again
            assertTrue(client.events(id, 0, 100).stream().anyMatch(e -> e.type() == EventType.RUN_RECOVERED));
            runtime.close();
            workerThread.join();

            assertEquals(RunStatus.COMPLETED, run.status(), () -> "run ended as " + run.status() + " " + run.error());
            assertEquals("{\"ticket\":\"T-1\"}", run.output());
            assertEquals(1, modelCalls.get());
            assertEquals(1, tickets.get());
        } finally {
            runtime.close();
        }
    }

    /** The agent of the README. */
    static final class Triage {

        private Triage() {
        }

        static String run(RunContext ctx, String input) {
            return "{\"ticket_id\":" + ctx.tool("ticket.create", input) + "}";
        }

        static String withApproval(RunContext ctx, String input) {
            // step 1: the call is recorded, so a replay answers it without calling the model
            String draft = ctx.llm(LlmCall.builder("stub", "m-1", "2026-01-01", "summarize " + input).build());
            // step 2: suspends the run until someone decides
            ApprovalOutcome decision = ctx.approval(new ApprovalRequest("Create ticket", draft, draft,
                    Duration.ofHours(24), List.of()));
            if (decision != ApprovalOutcome.APPROVED) {
                return "{\"ticket\":null}";
            }
            // step 3: runs only once the method gets here for real
            return "{\"ticket\":" + ctx.tool("ticket.create", input) + "}";
        }
    }

    /** A tool of the README. */
    static final class TicketTool implements ToolHandler {

        @Override
        public String handle(StepContext ctx, String input) {
            return "\"T-1\"";
        }
    }
}
