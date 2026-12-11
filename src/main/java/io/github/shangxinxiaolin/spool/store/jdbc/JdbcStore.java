package io.github.shangxinxiaolin.spool.store.jdbc;

import io.github.shangxinxiaolin.spool.journal.event.Event;
import io.github.shangxinxiaolin.spool.store.Store;
import io.github.shangxinxiaolin.spool.store.TxAction;
import io.github.shangxinxiaolin.spool.store.error.RunNotFoundException;
import io.github.shangxinxiaolin.spool.store.error.StoreException;
import io.github.shangxinxiaolin.spool.store.jdbc.journal.JournalTables;
import io.github.shangxinxiaolin.spool.store.jdbc.run.Claims;
import io.github.shangxinxiaolin.spool.store.jdbc.run.FencedRunTx;
import io.github.shangxinxiaolin.spool.store.jdbc.run.RunControl;
import io.github.shangxinxiaolin.spool.store.jdbc.run.RunLifecycle;
import io.github.shangxinxiaolin.spool.store.jdbc.run.Runs;
import io.github.shangxinxiaolin.spool.store.jdbc.wait.Approvals;
import io.github.shangxinxiaolin.spool.store.jdbc.wait.Signals;
import io.github.shangxinxiaolin.spool.store.jdbc.wait.Timers;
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
 * The {@link Store} contract on JDBC, written once for every dialect. The protocol, its statements
 * and its transactions live here; a backend supplies how work runs on its database through its
 * {@link Session}, and which migration scripts it carries.
 *
 * <p>Every write transaction begins by locking the run row it is about, and reads the database
 * clock right after that lock, so that what it decides cannot interleave with another
 * transaction's decision about the same run. A backend whose transactions are serialized as a
 * whole, like SQLite's, locks nothing extra and pays nothing for the rule.
 */
public abstract class JdbcStore implements Store {

    private final Session session;
    private final Migrations migrations;
    private final int ioParallelism;

    /**
     * @param ioParallelism how many threads may call this store at once, which a pooled backend
     *                      makes equal to the number of its connections
     */
    protected JdbcStore(Session session, Migrations migrations, int ioParallelism) {
        if (ioParallelism < 1) {
            throw new IllegalArgumentException("ioParallelism must be at least 1");
        }
        this.session = session;
        this.migrations = migrations;
        this.ioParallelism = ioParallelism;
    }

    @Override
    public void migrate() {
        migrations.apply(session);
    }

    @Override
    public int schemaVersion() {
        return migrations.version(session);
    }

    @Override
    public int supportedSchemaVersion() {
        return migrations.latest();
    }

    @Override
    public int ioParallelism() {
        return ioParallelism;
    }

    @Override
    public Run createRun(Run run) {
        if (run == null || run.id() == null || run.id().isBlank()
                || run.agentType() == null || run.agentType().isBlank()
                || run.agentVersion() == null || run.agentVersion().isBlank()) {
            throw new IllegalArgumentException("create run: id, agent type and agent version are required");
        }
        return session.inWrite(tx -> {
            Run created = Runs.insert(tx, run);
            if (created != null) {
                return created;
            }
            if (run.idempotencyKey() == null) {
                throw new StoreException("create run " + run.id() + ": a run with this id already exists");
            }
            Run existing = Runs.byIdempotencyKey(tx, namespaceOf(run), run.agentType(), run.idempotencyKey());
            if (existing == null) {
                throw new StoreException("create run " + run.id() + ": idempotency key conflict left no row");
            }
            return existing;
        });
    }

    @Override
    public Run getRun(String runId) {
        Run run = session.autoCommit(connection -> AutoCommit.queryOne(connection,
                "SELECT " + Runs.COLUMNS + " FROM runs WHERE run_id = ?", Runs.ROW, runId));
        if (run == null) {
            throw new RunNotFoundException(runId);
        }
        return run;
    }

    @Override
    public Instant clock() {
        return session.now();
    }

    @Override
    public List<Run> listRuns(RunFilter filter) {
        return session.inRead(tx -> Runs.list(tx, filter));
    }

    @Override
    public List<Run> claimNext(ClaimQuery query) {
        return Claims.claim(session, query);
    }

    @Override
    public void heartbeat(String runId, String ownerId, long epoch, Duration ttl) {
        Claims.heartbeat(session, runId, ownerId, epoch, ttl);
    }

    @Override
    public Projection loadJournal(String runId) {
        return session.inRead(tx -> new Projection(Runs.require(tx, runId),
                JournalTables.steps(tx, runId)));
    }

    @Override
    public List<Event> listEvents(String runId, long afterSeq, int limit) {
        return JournalTables.list(session, runId, afterSeq, limit);
    }

    @Override
    public void withRun(String runId, String ownerId, long epoch, TxAction action) {
        if (action == null) {
            throw new IllegalArgumentException("action is required");
        }
        FencedRunTx.within(session, runId, ownerId, epoch, true, action);
    }

    @Override
    public void withSuspendedRun(String runId, String ownerId, long epoch, TxAction action) {
        FencedRunTx.within(session, runId, ownerId, epoch, false, action);
    }

    @Override
    public void addSignal(String runId, Signal signal) {
        Signals.add(session, runId, signal);
    }

    @Override
    public boolean resolveApproval(String runId, String approvalId, Decision decision) {
        return Approvals.resolve(session, runId, approvalId, decision);
    }

    @Override
    public void requestCancel(String runId, String actor, String reason) {
        RunControl.cancel(session, runId, actor, reason);
    }

    @Override
    public int fireDueTimers(int limit) {
        return Timers.fireDue(session, limit);
    }

    @Override
    public int enforceDeadlines(int limit) {
        return RunLifecycle.enforceDeadlines(session, limit);
    }

    @Override
    public int releaseExpiredLeases(int limit) {
        return Claims.releaseExpired(session, limit);
    }

    @Override
    public List<Approval> listPendingApprovals(int limit) {
        return Approvals.listPending(session, limit);
    }

    @Override
    public List<Timer> listPendingTimers(String runId) {
        return Timers.listPending(session, runId);
    }

    @Override
    public void close() {
        session.close();
    }

    private static String namespaceOf(Run run) {
        return run.namespace() == null || run.namespace().isBlank() ? "default" : run.namespace();
    }
}
