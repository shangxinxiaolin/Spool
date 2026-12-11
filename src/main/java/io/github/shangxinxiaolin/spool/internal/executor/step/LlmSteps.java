package io.github.shangxinxiaolin.spool.internal.executor.step;

import io.github.shangxinxiaolin.spool.api.step.LlmCall;
import io.github.shangxinxiaolin.spool.internal.executor.Execution;
import io.github.shangxinxiaolin.spool.internal.executor.support.Fingerprints;
import io.github.shangxinxiaolin.spool.journal.projection.Descriptor;
import io.github.shangxinxiaolin.spool.journal.projection.StepKind;
import io.github.shangxinxiaolin.spool.llm.LlmRequest;
import io.github.shangxinxiaolin.spool.llm.Provider;

/**
 * The {@code LLM} step: one model call whose output is memoized. The prompt is not the step's
 * input on the wire; the call's whole contract is in the fingerprint.
 *
 * <p>A model call has no side effect beyond its cost, so a call whose receipt is missing after a
 * crash is simply made again. That is why the step counts as idempotent. A provider that wants a
 * failure retried reports it as a transient {@code StepException}; any other exception is a
 * permanent failure, as it is for every other handler.
 */
public final class LlmSteps {

    private LlmSteps() {
    }

    /** The executable step for one model call. */
    public static ExecutableStep.Spec spec(Execution exec, LlmCall call) {
        Provider provider = exec.context().registry().provider(call.provider());
        if (provider == null) {
            throw new IllegalArgumentException("model provider '" + call.provider() + "' is not registered");
        }
        Descriptor descriptor = new Descriptor(StepKind.LLM, call.model(), Fingerprints.llm(call));
        LlmRequest request = new LlmRequest(call.model(), call.modelVersion(), call.systemPrompt(),
                call.prompt(), call.temperature(), call.maxTokens(), call.timeout());
        return new ExecutableStep.Spec(descriptor, null, true, call.timeout(), null,
                ctx -> provider.complete(request));
    }
}
