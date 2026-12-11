package io.github.shangxinxiaolin.spool.api.step.wait;

import java.time.Duration;
import java.util.Objects;

/**
 * Options of one {@code waitForSignal} step. Without a timeout the wait lasts until a matching
 * signal arrives or the run is cancelled; with one, the step raises a {@code Timeout} error when it
 * expires first.
 */
public record WaitOptions(Duration timeout) {

    public static final WaitOptions UNBOUNDED = new WaitOptions(null);

    public WaitOptions {
        if (timeout != null && (timeout.isZero() || timeout.isNegative())) {
            throw new IllegalArgumentException("wait timeout must be positive");
        }
    }

    public static WaitOptions withTimeout(Duration timeout) {
        return new WaitOptions(Objects.requireNonNull(timeout));
    }
}
