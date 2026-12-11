package io.github.shangxinxiaolin.spool.api.step.parallel;

import io.github.shangxinxiaolin.spool.api.step.EffectHandler;
import io.github.shangxinxiaolin.spool.api.step.EffectOptions;
import io.github.shangxinxiaolin.spool.api.step.LlmCall;
import io.github.shangxinxiaolin.spool.journal.projection.StepKind;

import java.util.Objects;

/**
 * One branch of a {@code parallel} block: exactly one executable step whose input is known when the
 * block is entered. Waiting steps are rejected at planning time. Step numbers are assigned to
 * branches in declaration order, the first branch getting the smallest ones.
 */
public record Branch(StepKind kind, String name, String input, LlmCall llmCall, EffectHandler effect, EffectOptions effectOptions) {

    public Branch {
        Objects.requireNonNull(kind, "kind");
        if (kind.isWaiting()) {
            throw new IllegalArgumentException("waiting steps are not allowed inside parallel: " + kind);
        }
        if (name == null || name.isBlank()) {
            throw new IllegalArgumentException("branch step name is required");
        }
    }

    /** A {@code TOOL} step calling the registered tool {@code name}. */
    public static Branch tool(String name, String input) {
        return new Branch(StepKind.TOOL, name, input, null, null, null);
    }

    /** An {@code EFFECT} step running {@code handler} with the fixed {@code input}. */
    public static Branch effect(String name, String input, EffectHandler handler, EffectOptions options) {
        return new Branch(StepKind.EFFECT, name, input, null,
                Objects.requireNonNull(handler, "handler"), options == null ? EffectOptions.DEFAULT : options);
    }

    /** An {@code LLM} step. */
    public static Branch llm(LlmCall call) {
        LlmCall llmCall = Objects.requireNonNull(call, "call");
        return new Branch(StepKind.LLM, llmCall.model(), null, llmCall, null, null);
    }
}
