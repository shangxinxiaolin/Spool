package io.github.shangxinxiaolin.spool.internal.client;

import io.github.shangxinxiaolin.spool.api.config.Options;
import io.github.shangxinxiaolin.spool.api.control.Client;
import io.github.shangxinxiaolin.spool.api.error.PayloadTooLargeException;
import io.github.shangxinxiaolin.spool.internal.db.StoreExecutor;
import io.github.shangxinxiaolin.spool.internal.id.UuidV7;
import io.github.shangxinxiaolin.spool.internal.runtime.LocalWorkers;
import io.github.shangxinxiaolin.spool.journal.codec.Codec;
import io.github.shangxinxiaolin.spool.journal.codec.RawJson;
import io.github.shangxinxiaolin.spool.journal.event.Event;
import io.github.shangxinxiaolin.spool.store.Store;
import io.github.shangxinxiaolin.spool.store.model.Run;
import io.github.shangxinxiaolin.spool.store.model.RunFilter;
import io.github.shangxinxiaolin.spool.store.wait.signal.Signal;
import io.github.shangxinxiaolin.spool.store.wait.approval.Approval;
import io.github.shangxinxiaolin.spool.store.wait.approval.ApprovalOutcome;
import io.github.shangxinxiaolin.spool.store.wait.approval.Decision;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.TimeoutException;

/**
 * The control plane on top of a store. Reads and writes go through the store executor, so a client
 * is safe to use from a virtual thread. It holds no lease and no worker state: it works whether or
 * not any worker is running.
 */
public final class DefaultClient implements Client {

    /** Recorded as the actor of a cancel or a decision when the caller names none. */
    private static final String UNKNOWN_ACTOR = "unknown";

    private final Store store;
    private final StoreExecutor db;
    private final Options options;
    private final LocalWorkers workers;

    public DefaultClient(Store store, StoreExecutor db, Options options, LocalWorkers workers) {
        this.store = store;
        this.db = db;
        this.options = options;
        this.workers = workers;
    }

    @Override
    public Run get(String runId) {
        return db.call(() -> store.getRun(runId));
    }

    @Override
    public Run await(String runId, Duration timeout) throws InterruptedException, TimeoutException {
        Objects.requireNonNull(timeout, "timeout");
        long until = System.nanoTime() + timeout.toNanos();
        while (true) {
            Run run = get(runId);
            if (run.status().isTerminal()) {
                return run;
            }
            long left = until - System.nanoTime();
            if (left <= 0) {
                throw new TimeoutException("run " + runId + " is still " + run.status());
            }
            // a timeout here never cancels the run: it keeps running on its own
            Thread.sleep(Math.min(left, options.pollInterval().toNanos()) / 1_000_000);
        }
    }

    @Override
    public List<Run> listRuns(RunFilter filter) {
        return db.call(() -> store.listRuns(filter));
    }

    @Override
    public List<Event> events(String runId, long afterSeq, int limit) {
        return db.call(() -> store.listEvents(runId, afterSeq, limit));
    }

    @Override
    public List<Approval> listPendingApprovals(int limit) {
        return db.call(() -> store.listPendingApprovals(limit));
    }

    @Override
    public List<TimerView> listPendingTimers(String runId) {
        return db.call(() -> store.listPendingTimers(runId).stream()
                .map(timer -> new TimerView(timer.id(), timer.stepSeq(), timer.kind().wire(), timer.fireAt()))
                .toList());
    }

    @Override
    public void signal(String runId, String signalId, String name, String payload)
            throws PayloadTooLargeException {
        if (name == null || name.isBlank()) {
            throw new IllegalArgumentException("signal name is required");
        }
        String body = checkPayload(payload);
        String id = signalId == null || signalId.isBlank() ? UuidV7.next() : signalId;
        db.run(() -> store.addSignal(runId, new Signal(id, name, body)));
    }

    @Override
    public void cancel(String runId, String actor, String reason) {
        db.run(() -> store.requestCancel(runId, actor(actor), reason == null ? "" : reason));
        // a fragment of this process learns of it now, not at its next write or scan
        workers.runCancelled(runId);
    }

    @Override
    public boolean approve(String runId, String approvalId, String actor, String reason) {
        return decide(runId, approvalId, ApprovalOutcome.APPROVED, actor, reason);
    }

    @Override
    public boolean reject(String runId, String approvalId, String actor, String reason) {
        return decide(runId, approvalId, ApprovalOutcome.REJECTED, actor, reason);
    }

    /** The database clock, for callers that need to compare against deadlines and timers. */
    public Instant clock() {
        return db.call(store::clock);
    }

    private boolean decide(String runId, String approvalId, ApprovalOutcome outcome, String actor,
            String reason) {
        return db.call(() -> store.resolveApproval(runId, approvalId,
                new Decision(outcome, actor(actor), reason == null ? "" : reason)));
    }

    /** A decision and a cancel are audit records: they always name who made them. */
    private static String actor(String actor) {
        return actor == null || actor.isBlank() ? UNKNOWN_ACTOR : actor;
    }

    /** A payload is one JSON value within the size limit; {@code null} means JSON {@code null}. */
    private String checkPayload(String payload) throws PayloadTooLargeException {
        String body = payload == null ? "null" : payload;
        int bytes = Codec.utf8Length(body);
        if (bytes > options.maxPayloadBytes()) {
            throw new PayloadTooLargeException(bytes, options.maxPayloadBytes());
        }
        try {
            RawJson.of(body);
        } catch (RuntimeException e) {
            throw new IllegalArgumentException("a payload must be one JSON value", e);
        }
        return body;
    }
}
