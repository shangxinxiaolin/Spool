package io.github.shangxinxiaolin.spool.api.control;

import io.github.shangxinxiaolin.spool.api.error.PayloadTooLargeException;
import io.github.shangxinxiaolin.spool.journal.event.Event;
import io.github.shangxinxiaolin.spool.store.error.RunNotFoundException;
import io.github.shangxinxiaolin.spool.store.model.Run;
import io.github.shangxinxiaolin.spool.store.model.RunFilter;
import io.github.shangxinxiaolin.spool.store.wait.approval.Approval;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.TimeoutException;

/**
 * Control plane. None of these calls require a lease, and none rewrite an existing receipt or the
 * result of an executable step. Embedding applications authenticate callers before handing them a
 * client: the runtime performs no authorization of its own.
 */
public interface Client {

    /** Reads one run, or throws {@link RunNotFoundException}. */
    Run get(String runId);

    /** Waits until the run reaches a terminal state. A timeout does not cancel the run. */
    Run await(String runId, Duration timeout) throws InterruptedException, TimeoutException;

    /** Lists runs matching the filter, oldest first. */
    List<Run> listRuns(RunFilter filter);

    /** Reads up to {@code limit} events after {@code afterSeq}, in sequence order. */
    List<Event> events(String runId, long afterSeq, int limit);

    /** Approvals still waiting for a decision, oldest first. */
    List<Approval> listPendingApprovals(int limit);

    /** Pending timers of one run, in fire order. */
    List<TimerView> listPendingTimers(String runId);

    /**
     * Delivers a named signal. A repeated delivery with the same {@code signalId} is a no-op; pass
     * {@code null} to let the runtime generate one.
     */
    void signal(String runId, String signalId, String name, String payload)
            throws PayloadTooLargeException;

    /** Requests cancellation of a run. Terminal runs are left untouched. */
    void cancel(String runId, String actor, String reason);

    /** Records an approval. Returns {@code false} when the approval was already decided or is unknown. */
    boolean approve(String runId, String approvalId, String actor, String reason);

    /** Records a rejection. Returns {@code false} when the approval was already decided or is unknown. */
    boolean reject(String runId, String approvalId, String actor, String reason);

    /** A timer as the control plane shows it: which step waits, for what, until when. */
    record TimerView(String timerId, int stepSeq, String kind, java.time.Instant fireAt) {
    }
}
