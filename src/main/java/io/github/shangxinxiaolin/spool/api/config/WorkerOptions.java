package io.github.shangxinxiaolin.spool.api.config;

import java.time.Duration;
import java.util.List;
import java.util.Objects;
import java.util.UUID;

/**
 * Construction of one worker. {@code concurrency} caps the runs this process executes at once; each
 * of them occupies one virtual thread and one slot.
 */
public record WorkerOptions(
        String id,
        int concurrency,
        int stepConcurrency,
        List<String> queues,
        Duration drainTimeout) {

    public WorkerOptions {
        if (id == null || id.isBlank()) {
            throw new IllegalArgumentException("worker id is required");
        }
        if (concurrency < 1) {
            throw new IllegalArgumentException("concurrency must be positive");
        }
        stepConcurrency = stepConcurrency < 1 ? 8 : stepConcurrency;
        queues = queues == null || queues.isEmpty() ? List.of("default") : List.copyOf(queues);
        drainTimeout = drainTimeout == null ? Duration.ofSeconds(30) : drainTimeout;
    }

    public static WorkerOptions defaults() {
        return builder().build();
    }

    public static Builder builder() {
        return new Builder();
    }

    /** Builder for {@link WorkerOptions}. */
    public static final class Builder {

        private String id = "worker-" + UUID.randomUUID();
        private int concurrency = 32;
        private int stepConcurrency = 8;
        private List<String> queues = List.of("default");
        private Duration drainTimeout = Duration.ofSeconds(30);

        public Builder id(String id) {
            this.id = Objects.requireNonNull(id);
            return this;
        }

        public Builder concurrency(int concurrency) {
            this.concurrency = concurrency;
            return this;
        }

        public Builder stepConcurrency(int stepConcurrency) {
            this.stepConcurrency = stepConcurrency;
            return this;
        }

        public Builder queues(String... queues) {
            this.queues = List.of(queues);
            return this;
        }

        public Builder drainTimeout(Duration timeout) {
            this.drainTimeout = Objects.requireNonNull(timeout);
            return this;
        }

        public WorkerOptions build() {
            return new WorkerOptions(id, concurrency, stepConcurrency, queues, drainTimeout);
        }
    }
}
