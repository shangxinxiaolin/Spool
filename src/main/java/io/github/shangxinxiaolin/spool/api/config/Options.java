package io.github.shangxinxiaolin.spool.api.config;

import io.github.shangxinxiaolin.spool.store.Store;

import java.time.Duration;
import java.util.Objects;

/**
 * Runtime configuration. The defaults match the design: a 30 second lease renewed every 10 seconds,
 * a 250 millisecond poll, a 1 second timer scan and a 1 MiB payload ceiling.
 */
public record Options(
        Store store,
        RetryPolicy defaultStepRetry,
        DriftPolicy defaultDriftPolicy,
        int maxPayloadBytes,
        boolean recordStepInput,
        Duration leaseTtl,
        Duration heartbeatInterval,
        Duration pollInterval,
        Duration timerPollInterval,
        Duration interruptGrace) {

    /** Payload ceiling applied when none is configured. */
    public static final int DEFAULT_MAX_PAYLOAD_BYTES = 1 << 20;

    public Options {
        Objects.requireNonNull(store, "store");
        Objects.requireNonNull(defaultStepRetry, "defaultStepRetry");
        Objects.requireNonNull(defaultDriftPolicy, "defaultDriftPolicy");
        Objects.requireNonNull(leaseTtl, "leaseTtl");
        Objects.requireNonNull(heartbeatInterval, "heartbeatInterval");
        Objects.requireNonNull(pollInterval, "pollInterval");
        Objects.requireNonNull(timerPollInterval, "timerPollInterval");
        Objects.requireNonNull(interruptGrace, "interruptGrace");
        requirePositive(maxPayloadBytes, "maxPayloadBytes");
        requirePositive(leaseTtl, "leaseTtl");
        requirePositive(heartbeatInterval, "heartbeatInterval");
        requirePositive(pollInterval, "pollInterval");
        requirePositive(timerPollInterval, "timerPollInterval");
        requirePositive(interruptGrace, "interruptGrace");
        if (heartbeatInterval.compareTo(leaseTtl) >= 0) {
            throw new IllegalArgumentException("heartbeatInterval must be shorter than leaseTtl");
        }
    }

    public static Options of(Store store) {
        return builder(store).build();
    }

    public static Builder builder(Store store) {
        return new Builder(store);
    }

    private static void requirePositive(int value, String name) {
        if (value < 1) {
            throw new IllegalArgumentException(name + " must be positive");
        }
    }

    private static void requirePositive(Duration value, String name) {
        if (value.isZero() || value.isNegative()) {
            throw new IllegalArgumentException(name + " must be positive");
        }
    }

    /** Builder for {@link Options}; every field has the documented default. */
    public static final class Builder {

        private final Store store;
        private RetryPolicy defaultStepRetry = RetryPolicy.DEFAULT;
        private DriftPolicy defaultDriftPolicy = DriftPolicy.FAIL;
        private int maxPayloadBytes = DEFAULT_MAX_PAYLOAD_BYTES;
        private boolean recordStepInput;
        private Duration leaseTtl = Duration.ofSeconds(30);
        private Duration heartbeatInterval = Duration.ofSeconds(10);
        private Duration pollInterval = Duration.ofMillis(250);
        private Duration timerPollInterval = Duration.ofSeconds(1);
        private Duration interruptGrace = Duration.ofSeconds(5);

        private Builder(Store store) {
            this.store = Objects.requireNonNull(store, "store");
        }

        public Builder defaultStepRetry(RetryPolicy policy) {
            this.defaultStepRetry = Objects.requireNonNull(policy);
            return this;
        }

        public Builder defaultDriftPolicy(DriftPolicy policy) {
            this.defaultDriftPolicy = Objects.requireNonNull(policy);
            return this;
        }

        public Builder maxPayloadBytes(int bytes) {
            this.maxPayloadBytes = bytes;
            return this;
        }

        public Builder recordStepInput(boolean enabled) {
            this.recordStepInput = enabled;
            return this;
        }

        public Builder leaseTtl(Duration ttl) {
            this.leaseTtl = Objects.requireNonNull(ttl);
            return this;
        }

        public Builder heartbeatInterval(Duration interval) {
            this.heartbeatInterval = Objects.requireNonNull(interval);
            return this;
        }

        public Builder pollInterval(Duration interval) {
            this.pollInterval = Objects.requireNonNull(interval);
            return this;
        }

        public Builder timerPollInterval(Duration interval) {
            this.timerPollInterval = Objects.requireNonNull(interval);
            return this;
        }

        public Builder interruptGrace(Duration grace) {
            this.interruptGrace = Objects.requireNonNull(grace);
            return this;
        }

        public Options build() {
            return new Options(store, defaultStepRetry, defaultDriftPolicy, maxPayloadBytes, recordStepInput,
                    leaseTtl, heartbeatInterval, pollInterval, timerPollInterval, interruptGrace);
        }
    }
}
