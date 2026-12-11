package io.github.shangxinxiaolin.spool.store.wait.approval;

import java.time.Instant;

/**
 * One row of {@code approvals}. New rows are {@code pending} with the decision fields empty;
 * a recorded decision is immutable.
 */
public record Approval(
        String runId,
        String id,
        int stepSeq,
        String request,
        Instant deadlineAt,
        ApprovalState state,
        String actor,
        String reason,
        Instant decidedAt,
        Instant createdAt) {
}
