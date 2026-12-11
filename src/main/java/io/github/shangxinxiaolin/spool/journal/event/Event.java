package io.github.shangxinxiaolin.spool.journal.event;

import java.time.Instant;

/**
 * One committed journal record. {@code stepSeq == 0} marks a run-level event, which is stored as
 * SQL NULL. Payload is raw JSON text; {@code null} is never a valid payload.
 */
public record Event(
        String runId,
        long seq,
        EventType type,
        int stepSeq,
        String payload,
        long writerEpoch,
        Instant createdAt) {

    public Event {
        if (runId == null || runId.isBlank()) {
            throw new IllegalArgumentException("run id is required");
        }
        if (seq < 1) {
            throw new IllegalArgumentException("seq starts at 1");
        }
        if (type == null) {
            throw new IllegalArgumentException("event type is required");
        }
        if (stepSeq < 0) {
            throw new IllegalArgumentException("step seq must be non-negative");
        }
        if (payload == null || payload.isBlank()) {
            throw new IllegalArgumentException("payload is required");
        }
        if (writerEpoch < 0) {
            throw new IllegalArgumentException("writer epoch must be non-negative");
        }
        if (createdAt == null) {
            throw new IllegalArgumentException("created at is required");
        }
    }
}
