package io.github.shangxinxiaolin.spool.store.model;

import io.github.shangxinxiaolin.spool.journal.payload.RecordedError;

import java.time.Instant;

/**
 * One row of {@code runs}. Nullable identifiers and timestamps use null; a null JSON field means
 * SQL NULL, while the four characters {@code null} mean a recorded JSON null.
 *
 * <p>New runs are built through {@link #pending}, {@link #childOf} or {@link #successorOf}: the
 * canonical constructor has 29 positional components, and naming them at the call site is what
 * keeps a creation from silently shifting by one column.
 */
public record Run(
        String id,
        String namespace,
        String agentType,
        String agentVersion,
        RunStatus status,
        String queueName,
        String sessionId,
        String parentRunId,
        String rootRunId,
        String continuedFromRunId,
        String input,
        String output,
        RecordedError error,
        String idempotencyKey,
        int priority,
        int attempt,
        String ownerId,
        long ownerEpoch,
        Instant leaseUntil,
        Instant heartbeatAt,
        Instant wakeupAt,
        Instant deadlineAt,
        Integer maxSteps,
        Long maxTokens,
        boolean cancelRequested,
        String metadata,
        Instant createdAt,
        Instant updatedAt,
        Instant finishedAt) {

    /** Statuses in which a run still expects something to happen. */
    public boolean isOpen() {
        return !status.isTerminal();
    }

    /** A run that has never been claimed: what {@code Runtime.start} inserts. */
    public static Run pending(String id, String agentType, String agentVersion, String queue, String sessionId,
            String input, String idempotencyKey, int priority, Instant deadlineAt, Integer maxSteps,
            Long maxTokens, String metadata) {
        return new Run(id, null, agentType, agentVersion, RunStatus.PENDING, queue, sessionId,
                null, null, null,
                input, null, null, idempotencyKey, priority, 0, null, 0,
                null, null, null, deadlineAt, maxSteps, maxTokens, false, metadata, null, null, null);
    }

    /**
     * A child run, created by a {@code SUB_AGENT} step of {@code parent} in the parent's own
     * transaction. It belongs to the parent's session and root, takes the child agent's queue, and
     * inherits the parent's priority and step budgets.
     */
    public static Run childOf(Run parent, String id, String agentType, String agentVersion, String queue,
            String input, Instant deadlineAt) {
        String root = parent.rootRunId() == null ? parent.id() : parent.rootRunId();
        return new Run(id, parent.namespace(), agentType, agentVersion, RunStatus.PENDING, queue,
                parent.sessionId(), parent.id(), root, null,
                input, null, null, null, parent.priority(), 0, null, 0,
                null, null, null, deadlineAt, parent.maxSteps(), parent.maxTokens(), false, "{}",
                null, null, null);
    }

    /**
     * The successor of a run that ended {@code CONTINUED}. It is a fresh top-level run of the same
     * agent, queue, session and priority, with no idempotency key.
     */
    public static Run successorOf(Run run, String id, String input, Instant deadlineAt) {
        return new Run(id, run.namespace(), run.agentType(), run.agentVersion(), RunStatus.PENDING,
                run.queueName(), run.sessionId(), null, run.rootRunId(), run.id(),
                input, null, null, null, run.priority(), 0, null, 0,
                null, null, null, deadlineAt, run.maxSteps(), run.maxTokens(), false, run.metadata(),
                null, null, null);
    }
}
