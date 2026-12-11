package io.github.shangxinxiaolin.spool.journal.projection;

import io.github.shangxinxiaolin.spool.journal.payload.RecordedError;

import java.time.Instant;

/**
 * One row of the projection that {@link Journal#fold} rebuilds from the event log. Execution reads
 * this and never parses events on the hot path. A null JSON field means SQL NULL; the four
 * characters {@code null} mean a recorded JSON null.
 */
public record StepResult(
        StepState state,
        Descriptor descriptor,
        String inputDigest,
        String input,
        String idempotencyKey,
        int attempt,
        String output,
        RecordedError error,
        String waitKind,
        String waiterId,
        String childRunId,
        String patchId,
        Instant startedAt,
        Instant finishedAt) {

    public StepResult {
        if (state == null) {
            throw new IllegalArgumentException("step state is required");
        }
        if (descriptor == null) {
            throw new IllegalArgumentException("descriptor is required");
        }
        if (attempt < 1) {
            throw new IllegalArgumentException("attempt starts at 1");
        }
        waitKind = waitKind == null ? "" : waitKind;
        waiterId = waiterId == null ? "" : waiterId;
        childRunId = childRunId == null ? "" : childRunId;
        patchId = patchId == null ? "" : patchId;
    }

    /** A new attempt: intent recorded, no receipt yet. */
    public static StepResult scheduled(
            Descriptor descriptor,
            String inputDigest,
            String input,
            String idempotencyKey,
            int attempt,
            Instant startedAt) {
        return new StepResult(
                StepState.SCHEDULED, descriptor, inputDigest, input, idempotencyKey, attempt,
                null, null, "", "", "", "", startedAt, null);
    }
}
