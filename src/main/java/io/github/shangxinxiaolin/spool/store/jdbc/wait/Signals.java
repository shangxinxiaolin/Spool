package io.github.shangxinxiaolin.spool.store.jdbc.wait;

import io.github.shangxinxiaolin.spool.journal.codec.Json;
import io.github.shangxinxiaolin.spool.journal.codec.RawJson;
import io.github.shangxinxiaolin.spool.journal.event.EventType;
import io.github.shangxinxiaolin.spool.journal.payload.Payloads;
import io.github.shangxinxiaolin.spool.store.error.RunStateException;
import io.github.shangxinxiaolin.spool.store.jdbc.JdbcTx;
import io.github.shangxinxiaolin.spool.store.jdbc.Session;
import io.github.shangxinxiaolin.spool.store.jdbc.journal.JournalTables;
import io.github.shangxinxiaolin.spool.store.jdbc.run.RunLifecycle;
import io.github.shangxinxiaolin.spool.store.jdbc.run.Runs;
import io.github.shangxinxiaolin.spool.store.model.Run;
import io.github.shangxinxiaolin.spool.store.model.RunStatus;
import io.github.shangxinxiaolin.spool.store.wait.signal.Signal;

/**
 * The {@code signals} inbox. A signal is an input, not a command: it never takes part in the
 * determinism check. Delivery is idempotent on {@code (run_id, signal_id)}.
 *
 * <p>A run suspended on a signal wait is woken by the signal itself: the same transaction that
 * accepts the signal also consumes it, resolves the waiting step and makes the run claimable.
 *
 * <p>Delivery and the creation of a wait both start by locking the run, so they always run one
 * after the other, never in between each other. The executor checks the inbox for an
 * already-arrived signal while holding the lock, and delivery finds the run suspended, or not,
 * under the same lock. Without that order a signal could land in the inbox while the run is
 * deciding to wait on it, and the run would wait forever next to an inbox that holds what it
 * waits for.
 */
public final class Signals {

    private Signals() {
    }

    /**
     * Delivers a signal. A repeated {@code signalId} is a no-op. Throws {@link RunStateException}
     * when the run has already ended.
     */
    public static void add(Session session, String runId, Signal signal) {
        session.inWrite(tx -> {
            Run run = Runs.lock(tx, runId);
            if (run.status().isTerminal()) {
                throw new RunStateException("run " + runId + " is already " + run.status());
            }
            long now = tx.dbNowMillis();
            int inserted = tx.update("""
                    INSERT INTO signals (run_id, signal_id, name, payload, created_at)
                    VALUES (?, ?, ?, {json}, ?)
                    ON CONFLICT (run_id, signal_id) DO NOTHING
                    """, runId, signal.id(), signal.name(), signal.payload(), now);
            if (inserted == 0) {
                return null;
            }
            long seq = JournalTables.nextSeq(tx, runId);
            JournalTables.append(tx, runId, seq, EventType.SIGNAL_RECEIVED, 0,
                    Json.encode(new Payloads.Signal(signal.id(), signal.name(), RawJson.of(signal.payload()))),
                    0, now);
            if (run.status() != RunStatus.SUSPENDED) {
                return null;
            }
            Integer step = tx.queryOne("""
                    SELECT step_seq FROM step_results
                    WHERE run_id = ? AND name = ? AND kind = 'SIGNAL_WAIT'
                      AND state = 'waiting' AND wait_kind = 'signal'
                    ORDER BY step_seq
                    LIMIT 1
                    """, rs -> rs.getInt(1), runId, signal.name());
            if (step == null) {
                return null;
            }
            consume(tx, runId, signal.id(), step);
            RawJson resolution = RawJson.ofRecord(
                    new Payloads.SignalDelivered(signal.id(), RawJson.of(signal.payload())));
            RunLifecycle.resolveWaitingStep(tx, runId, step, resolution);
            tx.update("""
                    UPDATE timers SET state = 'cancelled'
                    WHERE run_id = ? AND step_seq = ? AND kind = 'wait_timeout' AND state = 'pending'
                    """, runId, step);
            Runs.wake(tx, runId);
            return null;
        });
    }

    /** Marks a signal as consumed by a step; the inbox deduplicates on this column. */
    public static void consume(JdbcTx tx, String runId, String signalId, int stepSeq) {
        tx.update("""
                UPDATE signals SET consumed_step_seq = ?
                WHERE run_id = ? AND signal_id = ? AND consumed_step_seq IS NULL
                """, stepSeq, runId, signalId);
    }
}
