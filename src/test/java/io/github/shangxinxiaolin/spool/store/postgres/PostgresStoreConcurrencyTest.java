package io.github.shangxinxiaolin.spool.store.postgres;

import io.github.shangxinxiaolin.spool.journal.codec.Codec;
import io.github.shangxinxiaolin.spool.journal.event.EventType;
import io.github.shangxinxiaolin.spool.journal.projection.Descriptor;
import io.github.shangxinxiaolin.spool.journal.projection.StepKind;
import io.github.shangxinxiaolin.spool.journal.projection.StepResult;
import io.github.shangxinxiaolin.spool.journal.projection.StepState;
import io.github.shangxinxiaolin.spool.store.Store;
import io.github.shangxinxiaolin.spool.store.Tx;
import io.github.shangxinxiaolin.spool.store.error.LeaseLostException;
import io.github.shangxinxiaolin.spool.store.model.ClaimQuery;
import io.github.shangxinxiaolin.spool.store.model.Run;
import io.github.shangxinxiaolin.spool.store.model.RunStatus;
import io.github.shangxinxiaolin.spool.store.wait.signal.Signal;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * What only shows when several transactions really overlap, which needs the row locks of
 * PostgreSQL: on SQLite one write transaction at a time makes every one of these outcomes true by
 * construction. These tests fail when a transaction that should wait reads a stale row instead,
 * when a deadlock escapes the store, or when two workers get the same run.
 */
class PostgresStoreConcurrencyTest {

    private static final Duration LEASE = Duration.ofSeconds(30);
    private static final List<ClaimQuery.Version> VERSIONS = List.of(new ClaimQuery.Version("refund", "1"));
    /** Deadlocks are detected after this; the default of one second would make these tests crawl. */
    private static final String FAST_DEADLOCK_DETECTION = "SET deadlock_timeout = 20";

    @BeforeAll
    static void database() {
        PostgresTestDatabase.require();
    }

    @Test
    @Tag("gauntlet")
    void claimersWorkingAtOnceNeverShareARun() throws Exception {
        int runs = 240;
        Set<String> claimed = ConcurrentHashMap.newKeySet();
        try (PostgresStore store = PostgresTestDatabase.require().open(8);
             ExecutorService workers = Executors.newFixedThreadPool(8)) {
            store.migrate();
            for (int i = 0; i < runs; i++) {
                store.createRun(pending("run-" + i));
            }
            List<Future<Integer>> taken = new ArrayList<>();
            for (int worker = 0; worker < 8; worker++) {
                String owner = "w-" + worker;
                taken.add(workers.submit(() -> claimEverything(store, owner, claimed)));
            }
            int total = 0;
            for (Future<Integer> count : taken) {
                total += count.get(60, TimeUnit.SECONDS);
            }

            assertEquals(runs, total);
            assertEquals(runs, claimed.size(), "a run was claimed twice");
            for (int i = 0; i < runs; i++) {
                Run run = store.getRun("run-" + i);
                assertEquals(RunStatus.RUNNING, run.status(), run.id());
                // one claim each: the epoch was bumped once and only one start was recorded
                assertEquals(1, run.ownerEpoch(), run.id());
                assertEquals(List.of(EventType.RUN_STARTED), types(store, run.id()), run.id());
            }
        }
    }

    @Test
    @Tag("gauntlet")
    void aSignalNeverLeavesAWaitingRunStranded() throws Exception {
        try (PostgresStore store = PostgresTestDatabase.require().open(2);
             ExecutorService threads = Executors.newFixedThreadPool(2)) {
            store.migrate();
            for (int round = 0; round < 200; round++) {
                String runId = "run-" + round;
                store.createRun(pending(runId));
                Run run = store.claimNext(claim("w", 1, LEASE)).get(0);
                Signal signal = new Signal("s-" + round, "go", "{}");
                CountDownLatch together = new CountDownLatch(1);
                // one thread decides whether to wait for the signal, the other delivers it, at the same moment
                Future<?> waiting = threads.submit(() -> {
                    together.await();
                    store.withRun(runId, "w", run.ownerEpoch(), tx -> {
                        Signal arrived = tx.findUnconsumedSignal("go");
                        if (arrived == null) {
                            waitForSignal(tx, runId);
                        } else {
                            tx.consumeSignal(arrived.id(), 1);
                        }
                    });
                    return null;
                });
                Future<?> delivering = threads.submit(() -> {
                    together.await();
                    store.addSignal(runId, signal);
                    return null;
                });
                together.countDown();
                waiting.get(60, TimeUnit.SECONDS);
                delivering.get(60, TimeUnit.SECONDS);

                // whichever ran first, the run is not left suspended beside a signal it waits for
                assertNotEquals(RunStatus.SUSPENDED, store.getRun(runId).status(), "round " + round);
                finishWokenRun(store, runId);
            }
        }
    }

    @Test
    void aChildEndingAndItsParentCancellingBothGetThrough() throws Exception {
        try (PostgresStore store = PostgresTestDatabase.require().open(4, FAST_DEADLOCK_DETECTION);
             ExecutorService threads = Executors.newFixedThreadPool(2)) {
            store.migrate();
            for (int round = 0; round < 60; round++) {
                String parentId = "parent-" + round;
                String childId = "child-" + round;
                store.createRun(pending(parentId));
                Run parent = store.claimNext(claim("parent", 1, LEASE)).get(0);
                store.withRun(parentId, "parent", parent.ownerEpoch(), tx -> {
                    tx.append(EventType.CHILD_STARTED, 1, "{\"child_run_id\":\"" + childId + "\"}");
                    tx.upsertStepResult(1, waitingForChild(parentId, childId, tx.now()));
                    tx.createChildRun(Run.childOf(parent, childId, "refund", "1", "default", "null", null), 1);
                });
                Run child = store.claimNext(claim("child", 1, LEASE)).get(0);
                CountDownLatch together = new CountDownLatch(1);
                // the child's ending touches the parent's step and run; the parent's cancel touches
                // the child's run. Each holds its own row first, so the two can deadlock.
                Future<?> ending = threads.submit(() -> {
                    together.await();
                    store.withRun(childId, "child", child.ownerEpoch(), tx -> {
                        tx.append(EventType.RUN_COMPLETED, 0, "{\"output\":null}");
                        tx.complete("\"done\"");
                    });
                    return null;
                });
                Future<?> cancelling = threads.submit(() -> {
                    together.await();
                    store.withRun(parentId, "parent", parent.ownerEpoch(), tx -> {
                        tx.append(EventType.RUN_CANCELLED, 0, "{\"reason\":\"test\"}");
                        tx.cancel();
                    });
                    return null;
                });
                together.countDown();
                ending.get(60, TimeUnit.SECONDS);
                cancelling.get(60, TimeUnit.SECONDS);

                assertEquals(RunStatus.CANCELLED, store.getRun(parentId).status(), "round " + round);
                assertEquals(RunStatus.COMPLETED, store.getRun(childId).status(), "round " + round);
            }
        }
    }

    @Test
    void aHeartbeatRacingTheReaperHasExactlyOneWinner() throws Exception {
        try (PostgresStore store = PostgresTestDatabase.require().open(4);
             ExecutorService threads = Executors.newFixedThreadPool(2)) {
            store.migrate();
            for (int round = 0; round < 25; round++) {
                String runId = "run-" + round;
                store.createRun(pending(runId));
                Run run = store.claimNext(claim("w", 1, Duration.ofMillis(80))).get(0);
                // the lease is about to run out: renewing it and releasing it are both in time
                Thread.sleep(90);
                CountDownLatch together = new CountDownLatch(1);
                Future<Boolean> renewed = threads.submit(() -> {
                    together.await();
                    try {
                        store.heartbeat(runId, "w", run.ownerEpoch(), LEASE);
                        return true;
                    } catch (LeaseLostException e) {
                        return false;
                    }
                });
                Future<Integer> released = threads.submit(() -> {
                    together.await();
                    return store.releaseExpiredLeases(10);
                });
                together.countDown();
                boolean alive = renewed.get(60, TimeUnit.SECONDS);
                int reaped = released.get(60, TimeUnit.SECONDS);
                Run after = store.getRun(runId);

                if (alive) {
                    assertEquals(0, reaped, "round " + round);
                    assertEquals(RunStatus.RUNNING, after.status(), "round " + round);
                    assertTrue(after.leaseUntil().isAfter(run.leaseUntil()), "round " + round);
                } else {
                    assertEquals(1, reaped, "round " + round);
                    assertEquals(RunStatus.PENDING, after.status(), "round " + round);
                    assertNull(after.leaseUntil(), "round " + round);
                }
                finishWokenRun(store, runId);
            }
        }
    }

    /**
     * Ends a run the round left {@code PENDING}, so that the next round's claim gets the run it
     * created and nothing older.
     */
    private static void finishWokenRun(Store store, String runId) {
        if (store.getRun(runId).status() == RunStatus.PENDING) {
            Run again = store.claimNext(claim("finisher", 1, LEASE)).get(0);
            store.withRun(runId, "finisher", again.ownerEpoch(), tx -> {
                tx.append(EventType.RUN_COMPLETED, 0, "{\"output\":null}");
                tx.complete("null");
            });
        }
    }

    @Test
    void twoProcessesMigratingTheSameDatabaseBothFinish() throws Exception {
        PostgresTestDatabase database = PostgresTestDatabase.require();
        try (PostgresStore first = database.named("migrations", 2);
             PostgresStore second = database.named("migrations", 2);
             ExecutorService threads = Executors.newFixedThreadPool(2)) {
            assertEquals(0, first.schemaVersion());
            Future<Integer> a = threads.submit(() -> {
                first.migrate();
                return first.schemaVersion();
            });
            Future<Integer> b = threads.submit(() -> {
                second.migrate();
                return second.schemaVersion();
            });
            int firstVersion = a.get(60, TimeUnit.SECONDS);
            int secondVersion = b.get(60, TimeUnit.SECONDS);

            // the later one waited for the earlier one and found nothing left to do
            assertEquals(first.supportedSchemaVersion(), firstVersion);
            assertEquals(first.supportedSchemaVersion(), secondVersion);
            second.migrate();
            assertEquals(first.supportedSchemaVersion(), second.schemaVersion());
        }
    }

    private static int claimEverything(Store store, String owner, Set<String> claimed) {
        int taken = 0;
        while (true) {
            List<Run> batch = store.claimNext(claim(owner, 10, LEASE));
            if (batch.isEmpty()) {
                return taken;
            }
            for (Run run : batch) {
                if (!claimed.add(run.id())) {
                    throw new AssertionError(owner + " was given " + run.id() + " that another claimer already holds");
                }
                taken++;
            }
        }
    }

    /** What the executor writes when it finds no signal and waits for one, then suspends the run. */
    private static void waitForSignal(Tx tx, String runId) {
        Instant now = tx.now();
        Descriptor step = new Descriptor(StepKind.SIGNAL_WAIT, "go", Codec.sha256Hex("\"go\""));
        tx.append(EventType.STEP_SCHEDULED, 1, "{}");
        tx.append(EventType.STEP_WAITING, 1, "{}");
        tx.upsertStepResult(1, new StepResult(StepState.WAITING, step, "digest", null, runId + "/1", 1,
                null, null, "signal", null, "", "", now, null));
        tx.suspend();
    }

    private static StepResult waitingForChild(String parentId, String childId, Instant now) {
        Descriptor step = new Descriptor(StepKind.SUB_AGENT, "refund", Codec.sha256Hex("\"refund\""));
        return new StepResult(StepState.WAITING, step, "digest", null, parentId + "/1", 1,
                null, null, "child", childId, childId, "", now, null);
    }

    private static ClaimQuery claim(String owner, int limit, Duration lease) {
        return new ClaimQuery("default", owner, lease, limit, false, VERSIONS);
    }

    private static Run pending(String id) {
        return Run.pending(id, "refund", "1", "default", null, "null", null, 0, null, null, null, "{}");
    }

    private static List<EventType> types(Store store, String runId) {
        return store.listEvents(runId, 0, 100).stream().map(e -> e.type()).toList();
    }
}
