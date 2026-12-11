package io.github.shangxinxiaolin.spool.api.config;

import java.time.Duration;
import java.util.Objects;

/**
 * Registration of one tool. {@code version} is mandatory and enters the step fingerprint. A tool that
 * is not {@code idempotent} is never retried after a crash left its receipt missing.
 */
public record ToolOptions(
        String version,
        boolean idempotent,
        Duration timeout,
        RetryPolicy retry,
        boolean requireApproval) {

    public ToolOptions {
        if (version == null || version.isBlank()) {
            throw new IllegalArgumentException("tool version is required");
        }
        if (timeout != null && (timeout.isZero() || timeout.isNegative())) {
            throw new IllegalArgumentException("tool timeout must be positive");
        }
    }

    public static ToolOptions of(String version) {
        return builder(version).build();
    }

    public static Builder builder(String version) {
        return new Builder(version);
    }

    /** Builder for {@link ToolOptions}. */
    public static final class Builder {

        private final String version;
        private boolean idempotent;
        private Duration timeout;
        private RetryPolicy retry;
        private boolean requireApproval;

        private Builder(String version) {
            this.version = Objects.requireNonNull(version, "version");
        }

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

        public Builder requireApproval(boolean required) {
            this.requireApproval = required;
            return this;
        }

        public ToolOptions build() {
            return new ToolOptions(version, idempotent, timeout, retry, requireApproval);
        }
    }
}
