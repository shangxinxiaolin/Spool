package io.github.shangxinxiaolin.spool.store;

import io.github.shangxinxiaolin.spool.journal.event.Event;
import io.github.shangxinxiaolin.spool.store.error.LeaseLostException;
import io.github.shangxinxiaolin.spool.store.error.RunNotFoundException;
import io.github.shangxinxiaolin.spool.store.model.ClaimQuery;
import io.github.shangxinxiaolin.spool.store.model.Projection;
import io.github.shangxinxiaolin.spool.store.model.Run;
import io.github.shangxinxiaolin.spool.store.model.RunFilter;
import io.github.shangxinxiaolin.spool.store.wait.signal.Signal;
import io.github.shangxinxiaolin.spool.store.wait.approval.Approval;
import io.github.shangxinxiaolin.spool.store.wait.approval.Decision;
import io.github.shangxinxiaolin.spool.store.wait.timer.Timer;

import java.time.Duration;
import java.time.Instant;
import java.util.List;

/**
 * The only boundary between the runtime and the database. SQLite and PostgreSQL implement the same
 * contract and pass the same conformance suite.
 *
 * <p>All due-time operations compare against the database clock, never the worker's. Control-plane
 * and scanner methods take no lease and append their events with {@code writer_epoch = 0}.
 */
public interface Store extends AutoCloseable {

    /** Applies forward-only migrations. Workers never call this on startup; they only check the version. */
    void migrate();

    /** Highest applied schema version, {@code 0} for an empty database. */
    int schemaVersion();

    /** The schema version this build carries. A worker starts only when both are equal. */
    int supportedSchemaVersion();

    /**
     * How many threads may call this store at once, which is how many platform threads the
     * runtime dedicates to it. {@code 1} unless the backend is pooled: a pooled store answers
     * with the number of its connections, so that a thread never waits for a connection.
     */
    default int ioParallelism() {
        return 1;
    }

    /** Inserts a {@code PENDING} run. A conflicting idempotency key returns the existing run. */
    Run createRun(Run run);

    /** Reads one run, or throws {@link RunNotFoundException}. */
    Run getRun(String runId);

    /** The database clock, which every deadline, lease and timer is compared against. */
    Instant clock();

    /** Lists one page of runs matching the filter, oldest first. */
    List<Run> listRuns(RunFilter filter);

    /** Atomically claims up to {@code query.limit()} runs from one queue. Empty when nothing is due. */
    List<Run> claimNext(ClaimQuery query);

    /**
     * Extends the lease using the database clock. Zero rows updated means the lease is gone and
     * throws {@link LeaseLostException}; a storage error does not.
     */
    void heartbeat(String runId, String ownerId, long epoch, Duration ttl);

    /** Reads the run and its whole step projection in one consistent snapshot, without parsing events. */
    Projection loadJournal(String runId);

    /** Reads up to {@code limit} events after {@code afterSeq}, in sequence order. */
    List<Event> listEvents(String runId, long afterSeq, int limit);

    /**
     * Runs {@code action} in one transaction after locking the run row and checking the owner, epoch,
     * status and lease. A failed check throws {@link LeaseLostException} without calling
     * {@code action}; an exception from {@code action} rolls the transaction back.
     *
     * <p>{@code action} may run more than once: a backend whose database throws away a
     * transaction outright, as PostgreSQL does to one side of a deadlock, starts it over on a new
     * one. Everything {@code action} does must therefore go through the {@link Tx} it is given.
     */
    void withRun(String runId, String ownerId, long epoch, TxAction action);

    /**
     * Like {@link #withRun}, for a run that this owner suspended in its latest execution and that
     * nobody has touched since: it is {@code SUSPENDED}, still at the same epoch. This is how the
     * fragment that created a wait still ends the run when the agent function swallowed the
     * suspend instead of propagating it. Fails with {@link LeaseLostException} for any other run.
     */
    void withSuspendedRun(String runId, String ownerId, long epoch, TxAction action);

    /**
     * Delivers a signal into the inbox; a repeated {@code signalId} is a no-op. When the run is
     * suspended on a matching wait, the same transaction consumes the signal and wakes the run.
     */
    void addSignal(String runId, Signal signal);

    /**
     * Records the decision of a pending approval and resolves the waiting step. Returns
     * {@code false} when the approval is unknown or was already decided.
     */
    boolean resolveApproval(String runId, String approvalId, Decision decision);

    /** Records a cancel request. A run that was never claimed is cancelled in the same transaction. */
    void requestCancel(String runId, String actor, String reason);

    /** Fires due timers, at most {@code limit} of them. Returns how many were fired. */
    int fireDueTimers(int limit);

    /** Fails non-terminal runs whose deadline has passed. Returns how many runs were ended. */
    int enforceDeadlines(int limit);

    /** Puts runs whose lease expired back to {@code PENDING}, at most {@code limit} of them. */
    int releaseExpiredLeases(int limit);

    /** Approvals still waiting for a decision, oldest first. */
    List<Approval> listPendingApprovals(int limit);

    /** Pending timers of one run, in fire order. */
    List<Timer> listPendingTimers(String runId);

    @Override
    void close();
}
