package io.github.shangxinxiaolin.spool.store.sqlite;

import io.github.shangxinxiaolin.spool.journal.event.Event;
import io.github.shangxinxiaolin.spool.store.Store;
import io.github.shangxinxiaolin.spool.store.TxAction;
import io.github.shangxinxiaolin.spool.store.error.RunNotFoundException;
import io.github.shangxinxiaolin.spool.store.error.StoreException;
import io.github.shangxinxiaolin.spool.store.jdbc.AutoCommit;
import io.github.shangxinxiaolin.spool.store.model.ClaimQuery;
import io.github.shangxinxiaolin.spool.store.model.Projection;
import io.github.shangxinxiaolin.spool.store.model.Run;
import io.github.shangxinxiaolin.spool.store.model.RunFilter;
import io.github.shangxinxiaolin.spool.store.sqlite.journal.SqliteJournal;
import io.github.shangxinxiaolin.spool.store.sqlite.run.FencedRunTx;
import io.github.shangxinxiaolin.spool.store.sqlite.run.RunControl;
import io.github.shangxinxiaolin.spool.store.sqlite.run.RunLifecycle;
import io.github.shangxinxiaolin.spool.store.sqlite.run.SqliteClaims;
import io.github.shangxinxiaolin.spool.store.sqlite.run.SqliteRuns;
import io.github.shangxinxiaolin.spool.store.sqlite.wait.SqliteApprovals;
import io.github.shangxinxiaolin.spool.store.sqlite.wait.SqliteSignals;
import io.github.shangxinxiaolin.spool.store.sqlite.wait.SqliteTimers;
import io.github.shangxinxiaolin.spool.store.wait.signal.Signal;
import io.github.shangxinxiaolin.spool.store.wait.approval.Approval;
import io.github.shangxinxiaolin.spool.store.wait.approval.Decision;
import io.github.shangxinxiaolin.spool.store.wait.timer.Timer;

import java.time.Duration;
import java.time.Instant;
import java.util.List;

/**
 * SQLite backend for one database file. A single connection behind a single lock is the whole
 * concurrency model, matching SQLite's single writer. Timestamps are UTC epoch milliseconds.
 *
 * <p>Every method runs on the caller's thread and completes before returning. Callers must not run
 * it on a virtual thread: the driver holds the carrier thread for the whole call.
 */
public final class SqliteStore implements Store {

    private final SqliteSession session;

    private SqliteStore(SqliteSession session) {
        this.session = session;
    }

    /**
     * Opens or creates the database at {@code path}, a SQLite file name; {@code ":memory:"} opens a
     * private in-memory database. The caller still has to {@link #migrate()}.
     */
    public static SqliteStore open(String path) {
        return new SqliteStore(SqliteSession.open(path));
    }

    @Override
    public void migrate() {
        SqliteMigrations.apply(session);
    }

    @Override
    public int schemaVersion() {
        return SqliteMigrations.version(session);
    }

    @Override
    public int supportedSchemaVersion() {
        return SqliteMigrations.LATEST;
    }

    @Override
    public Run createRun(Run run) {
        if (run == null || run.id() == null || run.id().isBlank()
                || run.agentType() == null || run.agentType().isBlank()
                || run.agentVersion() == null || run.agentVersion().isBlank()) {
            throw new IllegalArgumentException("create run: id, agent type and agent version are required");
        }
        return session.inWrite(tx -> {
            Run created = SqliteRuns.insert(tx, run);
            if (created != null) {
                return created;
            }
            if (run.idempotencyKey() == null) {
                throw new StoreException("create run " + run.id() + ": a run with this id already exists");
            }
            Run existing = SqliteRuns.byIdempotencyKey(tx, namespaceOf(run), run.agentType(), run.idempotencyKey());
            if (existing == null) {
                throw new StoreException("create run " + run.id() + ": idempotency key conflict left no row");
            }
            return existing;
        });
    }

    @Override
    public Run getRun(String runId) {
        Run run = session.autoCommit(connection -> AutoCommit.queryOne(connection,
                "SELECT " + SqliteRuns.COLUMNS + " FROM runs WHERE run_id = ?", SqliteRuns.ROW, runId));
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
        return session.inRead(tx -> SqliteRuns.list(tx, filter));
    }

    @Override
    public List<Run> claimNext(ClaimQuery query) {
        return SqliteClaims.claim(session, query);
    }

    @Override
    public void heartbeat(String runId, String ownerId, long epoch, Duration ttl) {
        SqliteClaims.heartbeat(session, runId, ownerId, epoch, ttl);
    }

    @Override
    public Projection loadJournal(String runId) {
        return session.inRead(tx -> new Projection(SqliteRuns.require(tx, runId),
                SqliteJournal.steps(tx, runId)));
    }

    @Override
    public List<Event> listEvents(String runId, long afterSeq, int limit) {
        return SqliteJournal.list(session, runId, afterSeq, limit);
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
        SqliteSignals.add(session, runId, signal);
    }

    @Override
    public boolean resolveApproval(String runId, String approvalId, Decision decision) {
        return SqliteApprovals.resolve(session, runId, approvalId, decision);
    }

    @Override
    public void requestCancel(String runId, String actor, String reason) {
        RunControl.cancel(session, runId, actor, reason);
    }

    @Override
    public int fireDueTimers(int limit) {
        return SqliteTimers.fireDue(session, limit);
    }

    @Override
    public int enforceDeadlines(int limit) {
        return RunLifecycle.enforceDeadlines(session, limit);
    }

    @Override
    public int releaseExpiredLeases(int limit) {
        return SqliteClaims.releaseExpired(session, limit);
    }

    @Override
    public List<Approval> listPendingApprovals(int limit) {
        return SqliteApprovals.listPending(session, limit);
    }

    @Override
    public List<Timer> listPendingTimers(String runId) {
        return SqliteTimers.listPending(session, runId);
    }

    @Override
    public void close() {
        session.close();
    }

    private static String namespaceOf(Run run) {
        return run.namespace() == null || run.namespace().isBlank() ? "default" : run.namespace();
    }
}
