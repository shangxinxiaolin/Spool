package io.github.shangxinxiaolin.spool.api.config;

import java.time.Duration;

/**
 * Step retry policy. {@code maxAttempts} counts the first execution; {@code 1} disables retries.
 * Defaults are 3 attempts, 1 second initial, coefficient 2.0 and a 30 second cap, with full
 * jitter applied by the scheduler. See the design, section 8.3.
 */
public record RetryPolicy(
        int maxAttempts,
        Duration initialInterval,
        double backoffCoefficient,
        Duration maxInterval) {

    public static final RetryPolicy DEFAULT = new RetryPolicy(3, Duration.ofSeconds(1), 2.0, Duration.ofSeconds(30));

    public RetryPolicy {
        if (maxAttempts < 1) {
            throw new IllegalArgumentException("max attempts must be at least 1");
        }
        if (initialInterval == null || initialInterval.isNegative()) {
            throw new IllegalArgumentException("initial interval must be non-negative");
        }
        if (backoffCoefficient < 1.0) {
            throw new IllegalArgumentException("backoff coefficient must be at least 1");
        }
        if (maxInterval == null || maxInterval.compareTo(initialInterval) < 0) {
            throw new IllegalArgumentException("max interval must be at least the initial interval");
        }
    }
}
