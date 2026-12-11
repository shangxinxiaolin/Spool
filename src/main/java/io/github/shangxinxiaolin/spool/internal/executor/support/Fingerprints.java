package io.github.shangxinxiaolin.spool.internal.executor.support;

import io.github.shangxinxiaolin.spool.api.step.LlmCall;
import io.github.shangxinxiaolin.spool.journal.codec.Codec;
import io.github.shangxinxiaolin.spool.journal.codec.Json;
import io.github.shangxinxiaolin.spool.journal.projection.StepKind;

/**
 * Contract fingerprints. A fingerprint is the SHA-256 of a step's contract written as canonical
 * JSON with a fixed key order: the same contract gives the same hash on every machine. It covers
 * what changes a step's result, never its retry or timeout options.
 */
public final class Fingerprints {

    private Fingerprints() {
    }

    /** A {@code TOOL} step: name, tool version, input schema hash. */
    public static String tool(String name, String version) {
        return digest("kind", StepKind.TOOL.name(), "name", name, "version", version);
    }

    /** An {@code EFFECT} step: name and declared version. */
    public static String effect(String name, String version) {
        return digest("kind", StepKind.EFFECT.name(), "name", name, "version", version);
    }

    /**
     * An {@code LLM} step: provider, model, pinned model version, hashes of the prompts and the
     * generation parameters.
     */
    public static String llm(LlmCall call) {
        return digest(
                "kind", StepKind.LLM.name(),
                "provider", call.provider(),
                "model", call.model(),
                "model_version", call.modelVersion(),
                "system_prompt_hash", call.systemPrompt() == null ? "" : Codec.sha256Hex(call.systemPrompt()),
                "prompt_hash", Codec.sha256Hex(call.prompt()),
                "temperature", call.temperature() == null ? "" : call.temperature().toString(),
                "max_tokens", call.maxTokens() == null ? "" : call.maxTokens().toString());
    }

    /** A {@code SUB_AGENT} step: the child's type and version. */
    public static String subAgent(String agentType, String agentVersion) {
        return digest("kind", StepKind.SUB_AGENT.name(), "agent_type", agentType,
                "agent_version", agentVersion);
    }

    /**
     * A waiting step or one of the implicit steps. The contract is just the step's name, hashed
     * as a JSON string literal, which is the same constant the Go prototype records.
     */
    public static String named(String name) {
        return Codec.sha256Hex(Json.encode(name));
    }

    private static String digest(String... keysAndValues) {
        StringBuilder contract = new StringBuilder("{");
        for (int i = 0; i < keysAndValues.length; i += 2) {
            if (i > 0) {
                contract.append(',');
            }
            contract.append(Json.encode(keysAndValues[i])).append(':').append(Json.encode(keysAndValues[i + 1]));
        }
        return Codec.sha256Hex(contract.append('}').toString());
    }
}
