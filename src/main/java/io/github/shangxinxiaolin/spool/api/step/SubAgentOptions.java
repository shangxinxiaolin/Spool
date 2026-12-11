package io.github.shangxinxiaolin.spool.api.step;

import java.time.Duration;
import java.util.Objects;

/**
 * Options of one {@code subAgent} step. {@code timeout} becomes the child run's deadline; a child
 * that exceeds it ends {@code FAILED} with kind {@code Timeout} and the parent step raises that error.
 */
public record SubAgentOptions(Duration timeout) {

    public SubAgentOptions {
        if (timeout != null && (timeout.isZero() || timeout.isNegative())) {
            throw new IllegalArgumentException("sub-agent timeout must be positive");
        }
    }

    public static final SubAgentOptions DEFAULT = new SubAgentOptions(null);

    public static SubAgentOptions withTimeout(Duration timeout) {
        return new SubAgentOptions(Objects.requireNonNull(timeout));
    }
}
