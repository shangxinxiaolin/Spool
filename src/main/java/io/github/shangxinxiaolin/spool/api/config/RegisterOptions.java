package io.github.shangxinxiaolin.spool.api.config;

import java.util.List;
import java.util.Objects;

/**
 * Registration of one agent function. {@code version} is the {@code agent_version} recorded on every
 * run this code starts; {@code acceptsVersions} lists older versions this code may also replay.
 */
public record RegisterOptions(
        String version,
        List<String> acceptsVersions,
        String queue,
        RetryPolicy defaultRetry,
        DriftPolicy defaultDriftPolicy) {

    public static final String DEFAULT_QUEUE = "default";

    public RegisterOptions {
        if (version == null || version.isBlank()) {
            throw new IllegalArgumentException("agent version is required");
        }
        acceptsVersions = acceptsVersions == null ? List.of() : List.copyOf(acceptsVersions);
        queue = queue == null || queue.isBlank() ? DEFAULT_QUEUE : queue;
        defaultRetry = defaultRetry == null ? RetryPolicy.DEFAULT : defaultRetry;
        defaultDriftPolicy = defaultDriftPolicy == null ? DriftPolicy.FAIL : defaultDriftPolicy;
    }

    public static RegisterOptions of(String version) {
        return builder(version).build();
    }

    public static Builder builder(String version) {
        return new Builder(version);
    }

    /** Whether a worker running this code may claim a run pinned to the given version. */
    public boolean accepts(String agentVersion) {
        return version.equals(agentVersion) || acceptsVersions.contains(agentVersion);
    }

    /** Builder for {@link RegisterOptions}. */
    public static final class Builder {

        private final String version;
        private List<String> acceptsVersions = List.of();
        private String queue = DEFAULT_QUEUE;
        private RetryPolicy defaultRetry = RetryPolicy.DEFAULT;
        private DriftPolicy defaultDriftPolicy = DriftPolicy.FAIL;

        private Builder(String version) {
            this.version = Objects.requireNonNull(version, "version");
        }

        public Builder acceptsVersions(String... versions) {
            this.acceptsVersions = List.of(versions);
            return this;
        }

        public Builder queue(String queue) {
            this.queue = Objects.requireNonNull(queue);
            return this;
        }

        public Builder defaultRetry(RetryPolicy policy) {
            this.defaultRetry = Objects.requireNonNull(policy);
            return this;
        }

        public Builder defaultDriftPolicy(DriftPolicy policy) {
            this.defaultDriftPolicy = Objects.requireNonNull(policy);
            return this;
        }

        public RegisterOptions build() {
            return new RegisterOptions(version, acceptsVersions, queue, defaultRetry, defaultDriftPolicy);
        }
    }
}
