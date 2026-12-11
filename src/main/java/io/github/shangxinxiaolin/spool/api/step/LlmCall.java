package io.github.shangxinxiaolin.spool.api.step;

import java.time.Duration;
import java.util.Objects;

/**
 * One model call. Every field except {@code timeout} enters the step's fingerprint: changing the
 * model, the pinned version, a prompt or a generation parameter is a drift for in-flight runs.
 */
public record LlmCall(
        String provider,
        String model,
        String modelVersion,
        String systemPrompt,
        String prompt,
        Double temperature,
        Integer maxTokens,
        Duration timeout) {

    public LlmCall {
        requireText(provider, "provider");
        requireText(model, "model");
        requireText(modelVersion, "modelVersion");
        requireText(prompt, "prompt");
        if (timeout != null && (timeout.isZero() || timeout.isNegative())) {
            throw new IllegalArgumentException("llm call timeout must be positive");
        }
    }

    public static Builder builder(String provider, String model, String modelVersion, String prompt) {
        return new Builder(provider, model, modelVersion, prompt);
    }

    private static void requireText(String value, String name) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException(name + " is required");
        }
    }

    /** Builder for {@link LlmCall}. */
    public static final class Builder {

        private final String provider;
        private final String model;
        private final String modelVersion;
        private final String prompt;
        private String systemPrompt;
        private Double temperature;
        private Integer maxTokens;
        private Duration timeout;

        private Builder(String provider, String model, String modelVersion, String prompt) {
            this.provider = Objects.requireNonNull(provider);
            this.model = Objects.requireNonNull(model);
            this.modelVersion = Objects.requireNonNull(modelVersion);
            this.prompt = Objects.requireNonNull(prompt);
        }

        public Builder systemPrompt(String systemPrompt) {
            this.systemPrompt = Objects.requireNonNull(systemPrompt);
            return this;
        }

        public Builder temperature(double temperature) {
            this.temperature = temperature;
            return this;
        }

        public Builder maxTokens(int maxTokens) {
            this.maxTokens = maxTokens;
            return this;
        }

        public Builder timeout(Duration timeout) {
            this.timeout = Objects.requireNonNull(timeout);
            return this;
        }

        public LlmCall build() {
            return new LlmCall(provider, model, modelVersion, systemPrompt, prompt, temperature, maxTokens, timeout);
        }
    }
}
