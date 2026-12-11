package io.github.shangxinxiaolin.spool.api.step;

import io.github.shangxinxiaolin.spool.api.config.RetryPolicy;

import java.time.Duration;
import java.util.Objects;

/**
 * Options of one {@code effect} step. {@code version} enters the step's fingerprint, so bump it when
 * the effect's contract changes. {@code timeout} bounds the handler; {@code retry} overrides the
 * agent and runtime level policies when set.
 */
public record EffectOptions(boolean idempotent, Duration timeout, RetryPolicy retry, String version) {

    public static final EffectOptions DEFAULT = new EffectOptions(false, null, null, "");

    public EffectOptions {
        if (timeout != null && (timeout.isZero() || timeout.isNegative())) {
            throw new IllegalArgumentException("effect timeout must be positive");
        }
        version = version == null ? "" : version;
    }

    /** An idempotent effect with the default contract: every replay may run it again. */
    public static EffectOptions safeToRetry() {
        return new EffectOptions(true, null, null, "");
    }

    public static Builder builder() {
        return new Builder();
    }

    /** Builder for {@link EffectOptions}. */
    public static final class Builder {

        private boolean idempotent;
        private Duration timeout;
        private RetryPolicy retry;
        private String version = "";

        public Builder idempotent(boolean idempotent) {
            this.idempotent = idempotent;
            return this;
        }

        public Builder timeout(Duration timeout) {
            this.timeout = Objects.requireNonNull(timeout);
            return this;
        }

        public Builder retry(RetryPolicy policy) {
            this.retry = Objects.requireNonNull(policy);
            return this;
        }

        public Builder version(String version) {
            this.version = Objects.requireNonNull(version);
            return this;
        }

        public EffectOptions build() {
            return new EffectOptions(idempotent, timeout, retry, version);
        }
    }
}
