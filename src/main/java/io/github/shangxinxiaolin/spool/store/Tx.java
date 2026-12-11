package io.github.shangxinxiaolin.spool.store;

import io.github.shangxinxiaolin.spool.journal.event.EventType;
import io.github.shangxinxiaolin.spool.journal.projection.StepResult;
import io.github.shangxinxiaolin.spool.journal.payload.RecordedError;
import io.github.shangxinxiaolin.spool.store.model.Run;
import io.github.shangxinxiaolin.spool.store.wait.signal.Signal;
import io.github.shangxinxiaolin.spool.store.wait.approval.Approval;
import io.github.shangxinxiaolin.spool.store.wait.timer.Timer;

import java.time.Instant;

/**
 * The operations available inside a {@link Store#withRun} callback. Every call targets the run that
 * was locked for the callback, and everything commits or rolls back together.
 *
 * <p>The handle is valid only while the callback runs: once it returns or throws, every method
 * throws {@link IllegalStateException}. Nothing here may open another database call; the few reads
 * it offers run inside the open transaction on the same connection.
 *
 * <p>Methods that end the run or suspend it update only the {@code runs} row, together with the
 * bookkeeping that always accompanies that transition. The caller appends the matching event in the
 * same callback.
 */
public interface Tx {

    /** The database clock, read once after the write lock was taken. */
    Instant now();

    /** The locked run row as it was when the transaction started. */
    Run run();

    /**
     * Appends one event for the current owner epoch. {@code stepSeq} is {@code 0} for a run-level
     * event. Returns the assigned {@code seq}.
     */
    long append(EventType type, int stepSeq, String payload);

    /** Writes the projection row for one step. The step's event must be appended in the same callback. */
    void upsertStepResult(int stepSeq, StepResult result);

    /** The projection row of one step as it is right now in this transaction, or {@code null}. */
    StepResult step(int stepSeq);

    /** Creates a pending timer for the locked run. */
    void createTimer(Timer timer);

    /** Creates a pending approval for the locked run. */
    void createApproval(Approval approval);

    /** The oldest unconsumed signal with the given name, or {@code null} when there is none. */
    Signal findUnconsumedSignal(String name);

    /** Marks the signal as consumed by the given step. */
    void consumeSignal(String signalId, int stepSeq);

    /** Inserts a child run in the parent's transaction; the parent step links to it by the child's id. */
    void createChildRun(Run child, int parentStepSeq);

    /** Inserts a run that is not a child, such as the successor of {@code continueAsNew}. */
    void insertRun(Run run);

    /** {@code RUNNING -> SUSPENDED}: releases the lease. The run holds no thread until it is woken. */
    void suspend();

    /** Ends the run as {@code COMPLETED}, cancelling its pending waits. */
    void complete(String output);

    /** Ends the run as {@code FAILED}, cancelling its pending waits. */
    void fail(RecordedError error);

    /** Ends the run as {@code CANCELLED}, cancelling its pending waits. */
    void cancel();

    /** Ends the run as {@code CONTINUED} and inserts its successor in the same transaction. */
    void continueAsNew(Run successor);
}
