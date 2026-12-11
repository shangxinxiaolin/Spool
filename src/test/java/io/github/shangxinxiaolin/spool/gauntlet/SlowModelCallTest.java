package io.github.shangxinxiaolin.spool.gauntlet;

import io.github.shangxinxiaolin.spool.api.config.Options;
import io.github.shangxinxiaolin.spool.api.config.RegisterOptions;
import io.github.shangxinxiaolin.spool.api.step.LlmCall;
import io.github.shangxinxiaolin.spool.journal.event.EventType;
import io.github.shangxinxiaolin.spool.runtime.RuntimeFixture;
import io.github.shangxinxiaolin.spool.store.Store;
import io.github.shangxinxiaolin.spool.store.model.Run;
import io.github.shangxinxiaolin.spool.store.model.RunStatus;
import io.github.shangxinxiaolin.spool.llm.LlmRequest;
import io.github.shangxinxiaolin.spool.llm.Provider;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A model call that takes long is the normal case, not the exception. It must hold up no other
 * run, and it must not outlive its own lease: the heartbeat renews the lease while the call is in
 * flight, so the run is neither taken over nor made to call the model a second time.
 */
@Tag("gauntlet")
class SlowModelCallTest {

    /** The lease is renewed every quarter of it; the slow call is held for two and a half. */
    private static final Duration LEASE = Duration.ofSeconds(1);
    private static final Duration HELD = LEASE.multipliedBy(5).dividedBy(2);

    @TempDir
    Path dir;

    @Test
    void aSlowModelCallHoldsUpNeitherOtherRunsNorItsOwnLease() throws Exception {
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        List<String> calls = new CopyOnWriteArrayList<>();
        Provider provider = new Provider() {
            @Override
            public String name() {
                return "stub";
            }

            @Override
            public String complete(LlmRequest request) throws InterruptedException {
                calls.add(request.prompt());
                if (request.prompt().equals("slow")) {
                    entered.countDown();
                    release.await();
                }
                return "\"" + request.prompt() + "\"";
            }
        };
        Store store = RuntimeFixture.migrated(dir.resolve("slow.db").toString());
        Options options = RuntimeFixture.fastOptions(store)
                .leaseTtl(LEASE)
                .heartbeatInterval(LEASE.dividedBy(4))
                .build();
        try (RuntimeFixture fx = RuntimeFixture.open(dir.resolve("slow.db").toString(), options)) {
            fx.runtime.registerProvider(provider);
            fx.runtime.register("slow", (ctx, input) -> ctx.llm(call("slow")), RegisterOptions.of("1.0.0"));
            fx.runtime.register("quick", (ctx, input) -> ctx.llm(call("quick")), RegisterOptions.of("1.0.0"));
            fx.startWorker(2);

            String slowId = fx.start("slow", "null");
            assertTrue(entered.await(20, TimeUnit.SECONDS), "the slow call was never made");

            // the slow call is still blocked here, and outlasts two leases before it answers
            String quickId = fx.start("quick", "null");
            Run quick = fx.await(quickId);
            assertEquals(1, release.getCount(), "the slow call is still in flight");
            Thread.sleep(HELD.toMillis());
            assertEquals(1, release.getCount());
            assertEquals(RunStatus.RUNNING, fx.runtime.client().get(slowId).status(), "still its first owner's");

            release.countDown();
            Run slow = fx.await(slowId);

            assertEquals(RunStatus.COMPLETED, quick.status(), () -> "the quick run ended as " + quick.status());
            assertEquals("\"quick\"", quick.output());
            assertEquals(RunStatus.COMPLETED, slow.status(), () -> "the slow run ended as " + slow.status() + " " + slow.error());
            assertEquals("\"slow\"", slow.output());
            assertEquals(List.of("slow", "quick"), calls, "each model was called exactly once");
            List<EventType> slowEvents = fx.events(slowId).stream().map(e -> e.type()).toList();
            assertTrue(slowEvents.stream().noneMatch(t -> t == EventType.RUN_RECOVERED),
                    "the lease survived the call: " + slowEvents);
            fx.assertConsistent(slowId);
            fx.assertConsistent(quickId);
        }
    }

    private static LlmCall call(String prompt) {
        return LlmCall.builder("stub", "m-1", "2026-01-01", prompt).build();
    }
}
