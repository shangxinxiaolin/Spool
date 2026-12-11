package io.github.shangxinxiaolin.spool.store.sqlite.run;

import io.github.shangxinxiaolin.spool.api.error.ErrorCodes;
import io.github.shangxinxiaolin.spool.api.error.ErrorKind;
import io.github.shangxinxiaolin.spool.journal.codec.Json;
import io.github.shangxinxiaolin.spool.journal.codec.RawJson;
import io.github.shangxinxiaolin.spool.journal.event.EventType;
import io.github.shangxinxiaolin.spool.journal.payload.Payloads;
import io.github.shangxinxiaolin.spool.journal.payload.RecordedError;
import io.github.shangxinxiaolin.spool.store.jdbc.AutoCommit;
import io.github.shangxinxiaolin.spool.store.model.Run;
import io.github.shangxinxiaolin.spool.store.model.RunStatus;
import io.github.shangxinxiaolin.spool.store.sqlite.SqliteSession;
import io.github.shangxinxiaolin.spool.store.sqlite.SqliteTx;
import io.github.shangxinxiaolin.spool.store.sqlite.journal.SqliteJournal;

import java.util.List;

/**
 * What happens around the end of a run, shared by every path that ends one: the executor holding a
 * lease, the deadline scanner holding none, and a cancel cascading down to children. Every method
 * runs inside the transaction that ends the run or, for a cascade, inside the parent's.
 */
public final class RunLifecycle {

    private RunLifecycle() {
    }

    /** Cancels every timer and approval of the run that is still pending. */
    public static void cancelPendingWaits(SqliteTx tx, String runId) {
        long now = tx.dbNowMillis();
        tx.update("UPDATE timers SET state = 'cancelled' WHERE run_id = ? AND state = 'pending'", runId);
        tx.update("UPDATE approvals SET state = 'cancelled', decided_at = ? WHERE run_id = ? AND state = 'pending'",
                now, runId);
    }

    /**
     * Ends all non-terminal runs whose deadline passed. Returns how many were ended. A run that is
     * executing elsewhere stops at its next fenced write, which fails the ownership check.
     */
    public static int enforceDeadlines(SqliteSession session, int limit) {
        List<String> due = session.autoCommit(connection -> AutoCommit.query(connection, """
                        SELECT run_id FROM runs
                        WHERE deadline_at IS NOT NULL AND deadline_at <= ?
                          AND status IN ('PENDING', 'RUNNING', 'SUSPENDED')
                        ORDER BY deadline_at, run_id
                        LIMIT ?
                        """, rs -> rs.getString(1), session.now().toEpochMilli(), limit));
        int ended = 0;
        for (String runId : due) {
            if (endAtDeadline(session, runId)) {
                ended++;
            }
        }
        return ended;
    }

    /**
     * Resolves a waiting step from outside the executor and records the resolution. Returns
     * {@code false} when the run has ended or the step is no longer waiting, which makes a late
     * resolution a no-op: a terminal run takes no further event, and its projection is frozen.
     * Retry back-off is excluded: a retry timer readies the step instead of resolving it.
     */
    public static boolean resolveWaitingStep(SqliteTx tx, String runId, int stepSeq, RawJson resolution) {
        Run run = SqliteRuns.find(tx, runId);
        if (run == null || run.status().isTerminal()) {
            return false;
        }
        long now = tx.dbNowMillis();
        Long step = tx.queryOne("""
                UPDATE step_results
                SET state = 'succeeded', output = ?, wait_kind = NULL, waiter_id = NULL, finished_at = ?
                WHERE run_id = ? AND step_seq = ? AND state = 'waiting'
                  AND wait_kind NOT IN ('retry', 'retry_ready')
                RETURNING step_seq
                """, rs -> rs.getLong(1), resolution.text(), now, runId, stepSeq);
        if (step == null) {
            return false;
        }
        append(tx, runId, EventType.STEP_RESUMED, stepSeq,
                Json.encode(new Payloads.Resumed(resolution)));
        return true;
    }

    /**
     * Ends the run as cancelled right here and cascades the cancel to its children. Used for a run
     * that holds no lease, such as one that was never claimed.
     */
    static void cancelInPlace(SqliteTx tx, Run run, String reason) {
        append(tx, run.id(), EventType.RUN_CANCELLED, 0, Json.encode(new Payloads.Cancelled(reason)));
        SqliteRuns.end(tx, run.id(), RunStatus.CANCELLED, null, null);
        cancelPendingWaits(tx, run.id());
        cascadeCancel(tx, run.id(), reason);
    }

    /**
     * Asks every non-terminal direct child to cancel. A child that was never claimed is cancelled
     * here and now; a claimed one learns of the request at its next fenced write or heartbeat.
     */
    static void cascadeCancel(SqliteTx tx, String runId, String reason) {
        for (Run child : SqliteRuns.openChildren(tx, runId)) {
            if (child.attempt() == 0) {
                cancelInPlace(tx, child, reason);
            } else {
                append(tx, child.id(), EventType.RUN_CANCEL_REQUESTED, 0,
                        Json.encode(new Payloads.CancelRequested("system", reason)));
                tx.update("UPDATE runs SET cancel_requested = 1, updated_at = ? WHERE run_id = ?",
                        tx.dbNowMillis(), child.id());
                SqliteRuns.wake(tx, child.id());
            }
        }
    }

    private static boolean endAtDeadline(SqliteSession session, String runId) {
        return session.inWrite(tx -> {
            long now = tx.dbNowMillis();
            Run run = SqliteRuns.find(tx, runId);
            if (run == null || run.status().isTerminal()
                    || run.deadlineAt() == null || run.deadlineAt().toEpochMilli() > now) {
                return false;
            }
            RecordedError error = new RecordedError(ErrorKind.TIMEOUT.wire(), ErrorCodes.RUN_TIMEOUT,
                    "run deadline " + run.deadlineAt() + " exceeded");
            append(tx, runId, EventType.RUN_FAILED, 0, Json.encode(new Payloads.RunFailed(error)));
            SqliteRuns.end(tx, runId, RunStatus.FAILED, null, error);
            cancelPendingWaits(tx, runId);
            cascadeCancel(tx, runId, "parent run " + runId + " failed");
            resolveParent(tx, run, RunStatus.FAILED, null, error);
            return true;
        });
    }

    /**
     * Hands a child run's outcome to the parent step that waits for it, if that step still waits,
     * and wakes the parent when it is suspended. Nothing happens once the parent has ended.
     */
    static void resolveParent(SqliteTx tx, Run child, RunStatus status, String output,
            RecordedError error) {
        if (child.parentRunId() == null) {
            return;
        }
        Integer step = tx.queryOne("""
                SELECT step_seq FROM step_results
                WHERE run_id = ? AND child_run_id = ? AND state = 'waiting' AND wait_kind = 'child'
                """, rs -> rs.getInt(1), child.parentRunId(), child.id());
        if (step == null) {
            return;
        }
        RawJson resolution = RawJson.ofRecord(new Payloads.ChildResult(status.name(),
                output == null ? RawJson.NULL : RawJson.of(output), error));
        resolveWaitingStep(tx, child.parentRunId(), step, resolution);
        // resolution and wake-up are two steps on purpose: a parent that is replaying right now
        // takes the resolution but must not be woken
        SqliteRuns.wake(tx, child.parentRunId());
    }

    /** Appends a run-level or step-level event with {@code writer_epoch = 0}: no lease is held. */
    private static void append(SqliteTx tx, String runId, EventType type, int stepSeq, String payload) {
        long seq = SqliteJournal.nextSeq(tx, runId);
        SqliteJournal.append(tx, runId, seq, type, stepSeq, payload, 0, tx.dbNowMillis());
    }
}
