package io.github.shangxinxiaolin.spool.internal.executor.support;

import io.github.shangxinxiaolin.spool.api.config.RetryPolicy;

import java.time.Duration;
import java.util.concurrent.ThreadLocalRandom;
import java.util.function.LongSupplier;

/**
 * Retry back-off with full jitter: the delay of the {@code n}-th retry is drawn uniformly from
 * {@code [0, min(initial × coefficient^(n-1), max))}. The draw happens once, when the failed attempt
 * is recorded, and is then fixed as the timer's {@code fire_at}. Spreading retries over the whole
 * interval keeps a fleet that hit the same fault from retrying in lockstep.
 */
public final class Backoff {

    private Backoff() {
    }

    /** Delay before attempt {@code failedAttempt + 1}, after attempt {@code failedAttempt} failed. */
    public static Duration next(RetryPolicy policy, int failedAttempt) {
        return next(policy, failedAttempt, random());
    }

    static Duration next(RetryPolicy policy, int failedAttempt, LongSupplier uniform) {
        long base = baseMillis(policy, failedAttempt);
        return Duration.ofMillis(base <= 0 ? 0 : Math.floorMod(uniform.getAsLong(), base + 1));
    }

    /** Upper bound of the interval, before jitter. */
    public static long baseMillis(RetryPolicy policy, int failedAttempt) {
        double raw = policy.initialInterval().toMillis()
                * Math.pow(policy.backoffCoefficient(), Math.max(0, failedAttempt - 1));
        return (long) Math.min(raw, policy.maxInterval().toMillis());
    }

    private static LongSupplier random() {
        return () -> ThreadLocalRandom.current().nextLong();
    }
}
