package io.github.shangxinxiaolin.spool.api.step;

/**
 * What a tool or effect handler receives. {@code idempotencyKey} is {@code {runId}/{stepSeq}} and is
 * stable across retries and recovery; {@code attempt} starts at 1.
 */
public record StepContext(String runId, int stepSeq, String idempotencyKey, int attempt) {

    public StepContext {
        if (runId == null || runId.isBlank()) {
            throw new IllegalArgumentException("runId is required");
        }
        if (stepSeq < 1) {
            throw new IllegalArgumentException("stepSeq starts at 1");
        }
        if (idempotencyKey == null || idempotencyKey.isBlank()) {
            throw new IllegalArgumentException("idempotencyKey is required");
        }
        if (attempt < 1) {
            throw new IllegalArgumentException("attempt starts at 1");
        }
    }
}
