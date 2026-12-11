package io.github.shangxinxiaolin.spool.api.config;

import java.time.Duration;
import java.util.Objects;

/**
 * Parameters of one {@code Runtime.start} call. {@code id} and {@code idempotencyKey} are optional;
 * a repeated start with the same key returns the existing run.
 */
public record RunOptions(
        String agentType,
        String input,
        String id,
        String idempotencyKey,
        String sessionId,
        Duration timeout,
        Integer maxSteps,
        Long maxTokens,
        int priority,
        String metadata) {

    public RunOptions {
        requireText(agentType, "agentType");
        if (maxSteps != null && maxSteps < 1) {
            throw new IllegalArgumentException("maxSteps must be positive");
        }
        if (maxTokens != null && maxTokens < 1) {
            throw new IllegalArgumentException("maxTokens must be positive");
        }
        metadata = metadata == null ? "{}" : metadata;
    }

    public static RunOptions of(String agentType, String input) {
        return builder(agentType, input).build();
    }

    public static Builder builder(String agentType, String input) {
        return new Builder(agentType, input);
    }

    private static void requireText(String value, String name) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException(name + " is required");
        }
    }

    /** Builder for {@link RunOptions}. */
    public static final class Builder {

        private final String agentType;
        private final String input;
        private String id;
        private String idempotencyKey;
        private String sessionId;
        private Duration timeout;
        private Integer maxSteps;
        private Long maxTokens;
        private int priority;
        private String metadata = "{}";

        private Builder(String agentType, String input) {
            this.agentType = Objects.requireNonNull(agentType, "agentType");
            this.input = input;
        }

        public Builder id(String id) {
            this.id = id;
            return this;
        }

        public Builder idempotencyKey(String key) {
            this.idempotencyKey = key;
            return this;
        }

        public Builder sessionId(String sessionId) {
            this.sessionId = sessionId;
            return this;
        }

        public Builder timeout(Duration timeout) {
            this.timeout = Objects.requireNonNull(timeout);
            return this;
        }

        public Builder maxSteps(int maxSteps) {
            this.maxSteps = maxSteps;
            return this;
        }

        public Builder maxTokens(long maxTokens) {
            this.maxTokens = maxTokens;
            return this;
        }

        public Builder priority(int priority) {
            this.priority = priority;
            return this;
        }

        public Builder metadata(String metadata) {
            this.metadata = Objects.requireNonNull(metadata);
            return this;
        }

        public RunOptions build() {
            return new RunOptions(agentType, input, id, idempotencyKey, sessionId, timeout, maxSteps, maxTokens,
                    priority, metadata);
        }
    }
}
