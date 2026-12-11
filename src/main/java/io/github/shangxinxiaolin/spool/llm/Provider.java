package io.github.shangxinxiaolin.spool.llm;

/**
 * A model provider. Implementations only perform the call: they keep no run state and take no part in
 * replay. Thrown exceptions become step failures; a retriable one should be a
 * {@code StepException} with kind {@code TRANSIENT}.
 */
public interface Provider {

    /** Name recorded in the {@code LLM} step's fingerprint; must match {@code LlmCall.provider()}. */
    String name();

    /** Performs one completion and returns the answer as JSON text. */
    String complete(LlmRequest request) throws Exception;
}
