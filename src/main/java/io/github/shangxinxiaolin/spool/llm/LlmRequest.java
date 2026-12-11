package io.github.shangxinxiaolin.spool.llm;

import java.time.Duration;

/**
 * One request to a model provider. Only the fields that influence the answer enter an {@code LLM}
 * step's fingerprint; the timeout does not.
 */
public record LlmRequest(
        String model,
        String modelVersion,
        String systemPrompt,
        String prompt,
        Double temperature,
        Integer maxTokens,
        Duration timeout) {

    public LlmRequest {
        if (model == null || model.isBlank()) {
            throw new IllegalArgumentException("model is required");
        }
        if (prompt == null || prompt.isBlank()) {
            throw new IllegalArgumentException("prompt is required");
        }
    }
}
