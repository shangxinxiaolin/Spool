package io.github.shangxinxiaolin.spool.store.wait.approval;

/** An approval decision together with the audit fields that must be persisted with it. */
public record Decision(ApprovalOutcome outcome, String actor, String reason) {
}
