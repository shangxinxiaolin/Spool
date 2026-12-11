package io.github.shangxinxiaolin.spool.store.wait.timer;

import java.time.Instant;

/**
 * One row of {@code timers}. New timers are written {@code pending}; {@code fireAt} is compared
 * against the database clock by the scanner.
 */
public record Timer(
        String runId,
        String id,
        int stepSeq,
        TimerKind kind,
        Instant fireAt,
        TimerState state,
        Instant createdAt,
        Instant firedAt) {
}
