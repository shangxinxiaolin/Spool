package io.github.shangxinxiaolin.spool.store.sqlite.run;

import io.github.shangxinxiaolin.spool.journal.event.EventType;
import io.github.shangxinxiaolin.spool.journal.projection.StepResult;
import io.github.shangxinxiaolin.spool.journal.payload.RecordedError;
import io.github.shangxinxiaolin.spool.store.Tx;
import io.github.shangxinxiaolin.spool.store.TxAction;
import io.github.shangxinxiaolin.spool.store.error.LeaseLostException;
import io.github.shangxinxiaolin.spool.store.model.Run;
import io.github.shangxinxiaolin.spool.store.model.RunStatus;
import io.github.shangxinxiaolin.spool.store.sqlite.SqliteSession;
import io.github.shangxinxiaolin.spool.store.sqlite.SqliteTx;
import io.github.shangxinxiaolin.spool.store.sqlite.journal.SqliteJournal;
import io.github.shangxinxiaolin.spool.store.sqlite.wait.SqliteApprovals;
import io.github.shangxinxiaolin.spool.store.sqlite.wait.SqliteTimers;
import io.github.shangxinxiaolin.spool.store.wait.signal.Signal;
import io.github.shangxinxiaolin.spool.store.wait.approval.Approval;
import io.github.shangxinxiaolin.spool.store.wait.timer.Timer;

import java.time.Instant;

/**
 * The executor's writes, fenced by ownership. {@link #within} locks the run row and checks the
 * owner, the epoch, the status and the lease against the database clock read after the lock; only
 * then does it hand a {@link Tx} to the caller. The handle dies with the callback: after it returns
 * or throws, every method throws {@link IllegalStateException}, so a handle kept beyond its
 * transaction cannot write past the fence.
 */
public final class FencedRunTx implements Tx {

    private final SqliteTx tx;
    private final Run run;
    private final long epoch;
    private long nextSeq = -1;
    private boolean closed;

    private FencedRunTx(SqliteTx tx, Run run, long epoch) {
        this.tx = tx;
        this.run = run;
        this.epoch = epoch;
    }

    /** Runs {@code action} in one fenced transaction for the run's executing owner. */
    public static void within(SqliteSession session, String runId, String ownerId, long epoch,
            TxAction action) {
        within(session, runId, ownerId, epoch, true, action);
    }

    /**
     * Runs {@code action} in one fenced transaction for the run's owner. With {@code executing},
     * the run must be {@code RUNNING} under an unexpired lease; without it, the run must be
     * {@code SUSPENDED}, which is what its owner made of it when it last executed it.
     */
    public static void within(SqliteSession session, String runId, String ownerId, long epoch,
            boolean executing, TxAction action) {
        session.inWrite(tx -> {
            Instant now = tx.dbNow();
            Run locked = SqliteRuns.require(tx, runId);
            boolean owner = ownerId.equals(locked.ownerId()) && locked.ownerEpoch() == epoch;
            // the owner and epoch are checked in both cases: a run that was claimed again since
            // belongs to that later execution, whatever its status is now
            boolean live = executing
                    ? locked.status() == RunStatus.RUNNING
                            && locked.leaseUntil() != null && locked.leaseUntil().isAfter(now)
                    : locked.status() == RunStatus.SUSPENDED;
            if (!owner || !live) {
                throw new LeaseLostException(runId);
            }
            FencedRunTx fenced = new FencedRunTx(tx, locked, epoch);
            try {
                action.apply(fenced);
            } finally {
                // before the transaction commits or rolls back, whatever the callback did
                fenced.closed = true;
            }
            return null;
        });
    }

    @Override
    public Instant now() {
        ensureOpen();
        return tx.dbNow();
    }

    @Override
    public Run run() {
        ensureOpen();
        return run;
    }

    @Override
    public long append(EventType type, int stepSeq, String payload) {
        ensureOpen();
        if (type.isStepScoped() != (stepSeq > 0)) {
            throw new IllegalArgumentException(type + " must " + (type.isStepScoped() ? "" : "not ")
                    + "carry a step sequence, got " + stepSeq);
        }
        if (payload == null || payload.isBlank()) {
            throw new IllegalArgumentException("payload is required");
        }
        if (nextSeq < 0) {
            nextSeq = SqliteJournal.nextSeq(tx, run.id());
        }
        long seq = nextSeq++;
        SqliteJournal.append(tx, run.id(), seq, type, stepSeq, payload, epoch, tx.dbNowMillis());
        return seq;
    }

    @Override
    public void upsertStepResult(int stepSeq, StepResult result) {
        ensureOpen();
        SqliteJournal.upsertStep(tx, run.id(), stepSeq, result);
    }

    @Override
    public StepResult step(int stepSeq) {
        ensureOpen();
        return tx.queryOne("SELECT " + SqliteJournal.STEP_COLUMNS
                + " FROM step_results WHERE run_id = ? AND step_seq = ?", SqliteJournal.STEP_ROW,
                run.id(), stepSeq);
    }

    @Override
    public void createTimer(Timer timer) {
        ensureOpen();
        if (!run.id().equals(timer.runId())) {
            throw new IllegalArgumentException("timer targets " + timer.runId() + ", not the locked run");
        }
        SqliteTimers.create(tx, timer);
    }

    @Override
    public void createApproval(Approval approval) {
        ensureOpen();
        if (!run.id().equals(approval.runId())) {
            throw new IllegalArgumentException("approval targets " + approval.runId() + ", not the locked run");
        }
        SqliteApprovals.create(tx, approval);
    }

    @Override
    public Signal findUnconsumedSignal(String name) {
        ensureOpen();
        return tx.queryOne("""
                SELECT signal_id, name, payload FROM signals
                WHERE run_id = ? AND name = ? AND consumed_step_seq IS NULL
                ORDER BY created_at, signal_id
                LIMIT 1
                """, rs -> new Signal(rs.getString("signal_id"), rs.getString("name"), rs.getString("payload")),
                run.id(), name);
    }

    @Override
    public void consumeSignal(String signalId, int stepSeq) {
        ensureOpen();
        tx.update("""
                UPDATE signals SET consumed_step_seq = ?
                WHERE run_id = ? AND signal_id = ? AND consumed_step_seq IS NULL
                """, stepSeq, run.id(), signalId);
    }

    @Override
    public void createChildRun(Run child, int parentStepSeq) {
        ensureOpen();
        if (!run.id().equals(child.parentRunId())) {
            throw new IllegalArgumentException("child " + child.id() + " does not point at the locked run");
        }
        if (parentStepSeq < 1) {
            throw new IllegalArgumentException("parentStepSeq starts at 1");
        }
        SqliteRuns.insert(tx, child);
    }

    @Override
    public void insertRun(Run successor) {
        ensureOpen();
        SqliteRuns.insert(tx, successor);
    }

    @Override
    public void suspend() {
        ensureOpen();
        SqliteRuns.suspend(tx, run.id());
    }

    @Override
    public void complete(String output) {
        ensureOpen();
        SqliteRuns.end(tx, run.id(), RunStatus.COMPLETED, output, null);
        RunLifecycle.cancelPendingWaits(tx, run.id());
        // a child hands its outcome to the parent step in the transaction that ends it
        RunLifecycle.resolveParent(tx, run, RunStatus.COMPLETED, output, null);
    }

    @Override
    public void fail(RecordedError error) {
        ensureOpen();
        SqliteRuns.end(tx, run.id(), RunStatus.FAILED, null, error);
        RunLifecycle.cancelPendingWaits(tx, run.id());
        RunLifecycle.resolveParent(tx, run, RunStatus.FAILED, null, error);
    }

    @Override
    public void cancel() {
        ensureOpen();
        SqliteRuns.end(tx, run.id(), RunStatus.CANCELLED, null, null);
        RunLifecycle.cancelPendingWaits(tx, run.id());
        // the children follow: either right here, or at their next fenced write
        RunLifecycle.cascadeCancel(tx, run.id(), "parent run " + run.id() + " was cancelled");
        RunLifecycle.resolveParent(tx, run, RunStatus.CANCELLED, null, null);
    }

    @Override
    public void continueAsNew(Run successor) {
        ensureOpen();
        if (run.parentRunId() != null) {
            throw new IllegalArgumentException("a child run cannot continue as new: " + run.id());
        }
        if (!run.id().equals(successor.continuedFromRunId())) {
            throw new IllegalArgumentException("successor " + successor.id() + " does not continue the locked run");
        }
        SqliteRuns.insert(tx, successor);
        SqliteRuns.end(tx, run.id(), RunStatus.CONTINUED, null, null);
        RunLifecycle.cancelPendingWaits(tx, run.id());
    }

    private void ensureOpen() {
        if (closed) {
            throw new IllegalStateException("the transaction of run " + run.id() + " has ended");
        }
    }
}
