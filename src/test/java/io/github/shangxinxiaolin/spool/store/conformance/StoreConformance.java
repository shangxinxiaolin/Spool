package io.github.shangxinxiaolin.spool.store.conformance;

import io.github.shangxinxiaolin.spool.journal.codec.Codec;
import io.github.shangxinxiaolin.spool.journal.codec.Json;
import io.github.shangxinxiaolin.spool.journal.event.EventType;
import io.github.shangxinxiaolin.spool.journal.payload.Payloads;
import io.github.shangxinxiaolin.spool.journal.payload.RecordedError;
import io.github.shangxinxiaolin.spool.journal.projection.Descriptor;
import io.github.shangxinxiaolin.spool.journal.projection.Journal;
import io.github.shangxinxiaolin.spool.journal.projection.StepKind;
import io.github.shangxinxiaolin.spool.journal.projection.StepResult;
import io.github.shangxinxiaolin.spool.journal.projection.StepState;
import io.github.shangxinxiaolin.spool.store.Store;
import io.github.shangxinxiaolin.spool.store.Tx;
import io.github.shangxinxiaolin.spool.store.error.LeaseLostException;
import io.github.shangxinxiaolin.spool.store.error.RunNotFoundException;
import io.github.shangxinxiaolin.spool.store.error.StoreException;
import io.github.shangxinxiaolin.spool.store.model.ClaimQuery;
import io.github.shangxinxiaolin.spool.store.model.Run;
import io.github.shangxinxiaolin.spool.store.model.RunFilter;
import io.github.shangxinxiaolin.spool.store.model.RunStatus;
import io.github.shangxinxiaolin.spool.store.wait.timer.Timer;
import io.github.shangxinxiaolin.spool.store.wait.timer.TimerKind;
import io.github.shangxinxiaolin.spool.store.wait.timer.TimerState;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.time.Duration;
import java.time.Instant;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The {@code Store} contract. Every backend runs this same suite through a subclass, so that no
 * backend passes on a weaker reading of the contract than another. What a backend cannot show on
 * a single connection, such as two workers claiming at once, is left to its own tests.
 *
 * <p>The suite talks to the store through nothing but the {@code Store} interface: it never opens
 * the backend's connection or inspects its tables.
 */
public abstract class StoreConformance {

    private static final Duration LEASE = Duration.ofSeconds(30);
    private static final List<ClaimQuery.Version> VERSIONS = List.of(new ClaimQuery.Version("refund", "1"));

    /** A store over a private, empty database, already migrated to the version this build carries. */
    protected abstract Store migrated();

    /** A store over a private, empty database, before anything was applied to it. */
    protected abstract Store empty();

    /**
     * Told what a mixed claim recorded, once per run of the suite. A subclass that documents
     * observed behaviour writes it down here; the default does nothing.
     */
    protected void observedMixedClaim(List<EventType> freshEvents, List<EventType> recoveredEvents)
            throws IOException {
    }

    @Test
    void createsAndReadsRun() {
        try (Store store = migrated()) {
            Run created = store.createRun(newRun("run-1", null));

            assertEquals(RunStatus.PENDING, created.status());
            assertEquals("default", created.namespace());
            assertEquals("default", created.queueName());
            assertEquals(0, created.attempt());
            assertEquals(0, created.ownerEpoch());
            assertEquals("{}", created.metadata());
            assertNull(created.ownerId());
            assertNotNull(created.wakeupAt());
            assertNotNull(created.createdAt());

            assertEquals(created, store.getRun("run-1"));
        }
    }

    @Test
    @Tag("gauntlet")
    void jsonTextIsGivenBackAsItWasWritten() {
        // key order, spacing, number spelling and escapes all survive: the agent code gets the
        // same text on replay as it produced the first time, on every backend
        String input = "{\"z\": 1.0, \"a\": [1e3, 0.100, -0], \"s\":\"\\u00e9 <>&\\u2028\", \"k\":null}";
        String odd = "{\"out\" :  [ 1.50, true ], \"n\":123456789012345678901234567890}";
        String payload = "{\"kind\":  \"TOOL\", \"name\":\"refund\"}";
        try (Store store = migrated()) {
            store.createRun(Run.pending("run-1", "refund", "1", "default", null, input, null, 0,
                    null, null, null, " {\"m\": [1, 2]} "));
            Run run = store.claimNext(query("w-1", 1, LEASE)).get(0);
            Descriptor descriptor = new Descriptor(StepKind.TOOL, "refund", Codec.sha256Hex("\"refund\""));

            store.withRun("run-1", "w-1", run.ownerEpoch(), tx -> {
                tx.append(EventType.SIGNAL_RECEIVED, 0, payload);
                tx.upsertStepResult(1, new StepResult(StepState.SUCCEEDED, descriptor, "digest", odd,
                        "run-1/1", 1, odd, null, "", "", "", "", tx.now(), tx.now()));
            });

            assertEquals(input, store.getRun("run-1").input());
            assertEquals(" {\"m\": [1, 2]} ", store.getRun("run-1").metadata());
            assertEquals(payload, store.listEvents("run-1", 1, 10).get(0).payload());
            StepResult step = store.loadJournal("run-1").steps().get(1);
            assertEquals(odd, step.input());
            assertEquals(odd, step.output());

            store.withRun("run-1", "w-1", run.ownerEpoch(), tx -> tx.complete(odd));

            assertEquals(odd, store.getRun("run-1").output());
        }
    }

    @Test
    void jsonColumnsRefuseWhatIsNotJson() {
        try (Store store = migrated()) {
            assertThrows(StoreException.class, () -> store.createRun(Run.pending("broken", "refund", "1",
                    "default", null, "{\"not\": json}", null, 0, null, null, null, "{}")));

            // the store is as usable after a rejected statement as before
            assertEquals(RunStatus.PENDING, store.createRun(newRun("run-2", null)).status());
        }
    }

    @Test
    void idempotencyKeyReturnsExistingRun() {
        try (Store store = migrated()) {
            Run first = store.createRun(newRun("run-1", "refund-42"));
            Run second = store.createRun(newRun("run-2", "refund-42"));

            assertEquals(first.id(), second.id());
            assertEquals(List.of(first), store.listRuns(new RunFilter(null, null, null, null, null, 0, 0)));
        }
    }

    @Test
    void sameKeyInAnotherAgentTypeIsDistinct() {
        try (Store store = migrated()) {
            store.createRun(newRun("run-1", "refund-42"));
            Run other = store.createRun(Run.pending("run-2", "billing", "1", "default", null,
                    null, "refund-42", 0, null, null, null, "{}"));

            assertEquals("run-2", other.id());
            assertEquals(2, store.listRuns(new RunFilter(null, null, null, null, null, 0, 0)).size());
        }
    }

    @Test
    void listsByFilterAndPages() {
        try (Store store = migrated()) {
            store.createRun(newRun("run-1", null));
            store.createRun(newRun("run-2", null));

            List<Run> page = store.listRuns(new RunFilter(null, "refund", null, null, RunStatus.PENDING, 1, 1));
            assertEquals(List.of("run-2"), ids(page));
            assertTrue(store.listRuns(new RunFilter(null, "missing", null, null, null, 0, 0)).isEmpty());
        }
    }

    @Test
    void missingRunThrows() {
        try (Store store = migrated()) {
            assertThrows(RunNotFoundException.class, () -> store.getRun("absent"));
        }
    }

    @Test
    void rejectsIncompleteRun() {
        try (Store store = migrated()) {
            assertThrows(IllegalArgumentException.class, () -> store.createRun(newRun("", null)));
        }
    }

    @Test
    void migrationsAreRepeatableAndPinnedToThisBuild() {
        try (Store store = empty()) {
            assertEquals(0, store.schemaVersion());
            store.migrate();
            store.migrate();
            assertEquals(store.supportedSchemaVersion(), store.schemaVersion());
        }
    }

    @Test
    void claimMovesDueRunsToRunningAndRecordsIt() {
        try (Store store = migrated()) {
            store.createRun(newRun("run-1", null));
            store.createRun(Run.pending("other", "billing", "2", "default", null, null, null, 0, null,
                    null, null, "{}"));

            List<Run> claimed = store.claimNext(query("w-1", 10, LEASE));

            assertEquals(List.of("run-1"), ids(claimed));
            Run run = claimed.get(0);
            assertEquals(RunStatus.RUNNING, run.status());
            assertEquals("w-1", run.ownerId());
            assertEquals(1, run.ownerEpoch());
            assertEquals(1, run.attempt());
            assertTrue(run.leaseUntil().isAfter(store.clock()));
            assertEquals(List.of(EventType.RUN_STARTED), types(store, "run-1"));
            // a claimed run is not due again, and a run of an unregistered version stays pending
            assertTrue(store.claimNext(query("w-1", 10, LEASE)).isEmpty());
            assertEquals(RunStatus.PENDING, store.getRun("other").status());
        }
    }

    @Test
    void claimOrdersByPriorityThenAgeUnlessToldToTakeTheOldest() throws Exception {
        // one claim of one run tells the order: the rows a batch returns are in no order of their own.
        // The ids are chosen so that breaking a tie by run id would pick the wrong run.
        try (Store store = migrated()) {
            store.createRun(pending("zzz-old", "refund", 0));
            Thread.sleep(5);
            store.createRun(pending("aaa-new", "refund", 5));
            assertEquals(List.of("aaa-new"), ids(store.claimNext(query("w-1", 1, LEASE))));
        }
        try (Store store = migrated()) {
            store.createRun(pending("zzz-old", "refund", 0));
            Thread.sleep(5);
            store.createRun(pending("aaa-new", "refund", 5));
            assertEquals(List.of("zzz-old"),
                    ids(store.claimNext(new ClaimQuery("default", "w-1", LEASE, 1, true, VERSIONS))));
        }
    }

    @Test
    void theOwnerThatSuspendedARunMayStillEndItAndNobodyElseMay() {
        try (Store store = migrated()) {
            store.createRun(newRun("run-1", null));
            Run run = store.claimNext(query("w-1", 1, LEASE)).get(0);
            // not suspended: the running path is the only one that admits this owner
            assertThrows(LeaseLostException.class,
                    () -> store.withSuspendedRun("run-1", "w-1", run.ownerEpoch(), tx -> { }));
            store.withRun("run-1", "w-1", run.ownerEpoch(), Tx::suspend);
            boolean[] ended = {false};

            // another epoch and another owner do not own what this owner suspended
            assertThrows(LeaseLostException.class, () -> store.withSuspendedRun("run-1", "w-1",
                    run.ownerEpoch() + 1, tx -> ended[0] = true));
            assertThrows(LeaseLostException.class, () -> store.withSuspendedRun("run-1", "w-2",
                    run.ownerEpoch(), tx -> ended[0] = true));
            assertFalse(ended[0]);

            RecordedError swallowed = new RecordedError("Nondeterministic", "suspend_swallowed", "swallowed");
            store.withSuspendedRun("run-1", "w-1", run.ownerEpoch(), tx -> {
                assertEquals(RunStatus.SUSPENDED, tx.run().status());
                tx.append(EventType.RUN_FAILED, 0, Json.encode(new Payloads.RunFailed(swallowed)));
                tx.fail(swallowed);
            });

            assertEquals(RunStatus.FAILED, store.getRun("run-1").status());
            // ended is ended: no path admits the run any more
            assertThrows(LeaseLostException.class,
                    () -> store.withSuspendedRun("run-1", "w-1", run.ownerEpoch(), tx -> { }));
        }
    }

    @Test
    void recoveryBumpsTheEpochAndRecordsIt() throws Exception {
        try (Store store = migrated()) {
            store.createRun(newRun("run-1", null));
            Run first = store.claimNext(query("w-1", 1, Duration.ofMillis(60))).get(0);
            // the owner died without a heartbeat: its lease runs out and the reaper lets go of the run
            Thread.sleep(120);
            assertEquals(1, store.releaseExpiredLeases(10));
            assertEquals(RunStatus.PENDING, store.getRun("run-1").status());
            assertEquals(0, store.releaseExpiredLeases(10));

            Run second = store.claimNext(query("w-2", 1, LEASE)).get(0);

            assertEquals("w-2", second.ownerId());
            assertEquals(first.ownerEpoch() + 1, second.ownerEpoch());
            assertEquals(2, second.attempt());
            assertEquals(List.of(EventType.RUN_STARTED, EventType.RUN_RECOVERED), types(store, "run-1"));
        }
    }

    @Test
    void mixedBatchRecordsEachRunsOwnClaimHistory() throws Exception {
        try (Store store = migrated()) {
            store.createRun(pending("old", "refund", 0));
            Run first = store.claimNext(query("w-1", 1, Duration.ofMillis(60))).getFirst();
            Thread.sleep(120);
            assertEquals(1, store.releaseExpiredLeases(10));

            // Inserted second, but selected first because of its higher priority.
            store.createRun(pending("fresh", "refund", 5));
            assertEquals(2, store.claimNext(query("w-2", 2, LEASE)).size());

            var freshEvents = types(store, "fresh");
            var oldEvents = types(store, "old");
            assertEquals(List.of(EventType.RUN_STARTED), freshEvents);
            assertEquals(List.of(EventType.RUN_STARTED, EventType.RUN_RECOVERED), oldEvents);
            var recovered = store.listEvents("old", 0, 10).getLast();
            assertEquals(new Payloads.Recovered(first.ownerEpoch(), first.ownerEpoch() + 1, first.ownerId()),
                    Json.decode(recovered.payload(), Payloads.Recovered.class));
            observedMixedClaim(freshEvents, oldEvents);
        }
    }

    @Test
    void heartbeatKeepsTheLeaseButNeverRevivesAnotherOne() throws Exception {
        try (Store store = migrated()) {
            store.createRun(newRun("run-1", null));
            Run run = store.claimNext(query("w-1", 1, LEASE)).get(0);
            store.heartbeat("run-1", "w-1", run.ownerEpoch(), LEASE);
            // renewed from the database clock of the heartbeat, which is never earlier than the claim
            assertFalse(store.getRun("run-1").leaseUntil().isBefore(run.leaseUntil()));
            // another epoch and another owner are not this owner's lease
            assertThrows(LeaseLostException.class, () -> store.heartbeat("run-1", "w-1", run.ownerEpoch() + 1, LEASE));
            assertThrows(LeaseLostException.class, () -> store.heartbeat("run-1", "w-9", run.ownerEpoch(), LEASE));
        }
        try (Store store = migrated()) {
            store.createRun(newRun("run-2", null));
            Run run = store.claimNext(query("w-1", 1, Duration.ofMillis(60))).get(0);
            Thread.sleep(120);
            // expired is expired, even before the reaper has seen it
            assertThrows(LeaseLostException.class, () -> store.heartbeat("run-2", "w-1", run.ownerEpoch(), LEASE));
        }
    }

    @Test
    void aFencedWriteRefusesAStaleOwnerWithoutRunningItsAction() {
        try (Store store = migrated()) {
            store.createRun(newRun("run-1", null));
            Run run = store.claimNext(query("w-1", 1, LEASE)).get(0);
            boolean[] ran = {false};

            assertThrows(LeaseLostException.class,
                    () -> store.withRun("run-1", "w-1", run.ownerEpoch() + 1, tx -> ran[0] = true));
            assertThrows(LeaseLostException.class,
                    () -> store.withRun("run-1", "w-2", run.ownerEpoch(), tx -> ran[0] = true));
            assertFalse(ran[0]);

            store.withRun("run-1", "w-1", run.ownerEpoch(), tx -> {
                assertEquals(RunStatus.RUNNING, tx.run().status());
                assertNotNull(tx.now());
                ran[0] = true;
            });
            assertTrue(ran[0]);
        }
    }

    @Test
    void aFencedWriteCommitsEventAndRowTogether() {
        try (Store store = migrated()) {
            store.createRun(newRun("run-1", null));
            Run run = store.claimNext(query("w-1", 1, LEASE)).get(0);

            store.withRun("run-1", "w-1", run.ownerEpoch(), tx -> writeIntent(tx));

            StepResult step = store.loadJournal("run-1").steps().get(1);
            assertEquals("run-1/1", step.idempotencyKey());
            assertEquals(StepKind.TOOL, step.descriptor().kind());
            assertEquals(1, step.attempt());
            assertEquals(List.of(EventType.RUN_STARTED, EventType.STEP_SCHEDULED), types(store, "run-1"));
        }
    }

    @Test
    void aFailedActionWritesNothing() {
        try (Store store = migrated()) {
            store.createRun(newRun("run-1", null));
            Run run = store.claimNext(query("w-1", 1, LEASE)).get(0);

            assertThrows(IllegalStateException.class, () -> store.withRun("run-1", "w-1", run.ownerEpoch(), tx -> {
                writeIntent(tx);
                throw new IllegalStateException("boom");
            }));

            assertTrue(store.loadJournal("run-1").steps().isEmpty());
            assertEquals(List.of(EventType.RUN_STARTED), types(store, "run-1"));
        }
    }

    @Test
    void theTransactionHandleDiesWithItsCallback() {
        try (Store store = migrated()) {
            store.createRun(newRun("run-1", null));
            Run run = store.claimNext(query("w-1", 1, LEASE)).get(0);
            Tx[] kept = new Tx[1];
            store.withRun("run-1", "w-1", run.ownerEpoch(), tx -> kept[0] = tx);

            assertThrows(IllegalStateException.class, kept[0]::now);
            assertThrows(IllegalStateException.class, () -> kept[0].append(EventType.RUN_COMPLETED, 0, "{}"));
            assertThrows(IllegalStateException.class, kept[0]::suspend);
        }
    }

    @Test
    void suspendingReleasesTheLeaseAndMakesTheRunUnclaimable() {
        try (Store store = migrated()) {
            store.createRun(newRun("run-1", null));
            Run run = store.claimNext(query("w-1", 1, LEASE)).get(0);
            store.withRun("run-1", "w-1", run.ownerEpoch(), Tx::suspend);

            Run suspended = store.getRun("run-1");
            assertEquals(RunStatus.SUSPENDED, suspended.status());
            assertNull(suspended.leaseUntil());
            assertTrue(store.claimNext(query("w-2", 1, LEASE)).isEmpty());
            // the fence refuses a fragment that kept writing a run it suspended
            assertThrows(LeaseLostException.class, () -> store.withRun("run-1", "w-1", run.ownerEpoch(), tx -> { }));
        }
    }

    @Test
    void aFiredTimerResolvesTheWaitAndWakesTheRunOnce() {
        try (Store store = migrated()) {
            store.createRun(newRun("run-1", null));
            Run run = store.claimNext(query("w-1", 1, LEASE)).get(0);
            store.withRun("run-1", "w-1", run.ownerEpoch(), tx -> {
                Instant now = tx.now();
                Descriptor descriptor = new Descriptor(StepKind.TIMER, "sys.sleep", Codec.sha256Hex("\"sys.sleep\""));
                Payloads.Scheduled intent = Payloads.Scheduled.of(descriptor, Codec.digestJson("null"), null,
                        "run-1/1", 1);
                tx.append(EventType.STEP_SCHEDULED, 1, Json.encode(intent));
                StepResult scheduled = Journal.scheduled(intent, null, now);
                tx.upsertStepResult(1, scheduled);
                tx.createTimer(new Timer("run-1", "t-1", 1, TimerKind.SLEEP, now, TimerState.PENDING, now, null));
                Payloads.Waiting waiting = new Payloads.Waiting("timer", "t-1", now);
                tx.append(EventType.STEP_WAITING, 1, Json.encode(waiting));
                tx.upsertStepResult(1, Journal.waiting(waiting, scheduled));
                tx.suspend();
            });
            assertEquals(RunStatus.SUSPENDED, store.getRun("run-1").status());

            assertEquals(1, store.fireDueTimers(10));

            assertEquals(RunStatus.PENDING, store.getRun("run-1").status());
            StepResult step = store.loadJournal("run-1").steps().get(1);
            assertEquals(StepState.SUCCEEDED, step.state());
            assertEquals("null", step.output());
            assertEquals(0, store.fireDueTimers(10));
            assertEquals(List.of(EventType.RUN_STARTED, EventType.STEP_SCHEDULED, EventType.STEP_WAITING,
                    EventType.TIMER_FIRED, EventType.STEP_RESUMED), types(store, "run-1"));
        }
    }

    private static Run newRun(String id, String idempotencyKey) {
        return pending(id, "refund", 0, idempotencyKey);
    }

    private static Run pending(String id, String agentType, int priority) {
        return pending(id, agentType, priority, null);
    }

    private static Run pending(String id, String agentType, int priority, String key) {
        return Run.pending(id, agentType, "1", "default", null, "{\"order\":1}", key, priority,
                null, null, null, "{}");
    }

    private static ClaimQuery query(String owner, int limit, Duration lease) {
        return new ClaimQuery("default", owner, lease, limit, false, VERSIONS);
    }

    private static void writeIntent(Tx tx) {
        String digest = Codec.digestJson("{\"order\":1}");
        Payloads.Scheduled payload = Payloads.Scheduled.of(
                new Descriptor(StepKind.TOOL, "refund", Codec.sha256Hex("\"refund\"")), digest, null, "run-1/1", 1);
        tx.append(EventType.STEP_SCHEDULED, 1, Json.encode(payload));
        tx.upsertStepResult(1, Journal.scheduled(payload, null, tx.now()));
    }

    private static List<String> ids(List<Run> runs) {
        return runs.stream().map(Run::id).toList();
    }

    private static List<EventType> types(Store store, String runId) {
        return store.listEvents(runId, 0, 100).stream().map(e -> e.type()).toList();
    }
}
