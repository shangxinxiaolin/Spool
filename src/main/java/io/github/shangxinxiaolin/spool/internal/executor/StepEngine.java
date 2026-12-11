package io.github.shangxinxiaolin.spool.internal.executor;

import io.github.shangxinxiaolin.spool.api.RunContext;
import io.github.shangxinxiaolin.spool.api.error.ErrorCodes;
import io.github.shangxinxiaolin.spool.api.error.ErrorKind;
import io.github.shangxinxiaolin.spool.api.error.StepException;
import io.github.shangxinxiaolin.spool.api.error.ValidationException;
import io.github.shangxinxiaolin.spool.api.error.control.ContinueAsNew;
import io.github.shangxinxiaolin.spool.api.step.EffectHandler;
import io.github.shangxinxiaolin.spool.api.step.EffectOptions;
import io.github.shangxinxiaolin.spool.api.step.LlmCall;
import io.github.shangxinxiaolin.spool.api.step.SubAgentOptions;
import io.github.shangxinxiaolin.spool.api.step.parallel.Branch;
import io.github.shangxinxiaolin.spool.api.step.parallel.ParallelOptions;
import io.github.shangxinxiaolin.spool.api.step.wait.ApprovalRequest;
import io.github.shangxinxiaolin.spool.api.step.wait.WaitOptions;
import io.github.shangxinxiaolin.spool.internal.executor.parallel.ParallelBlock;
import io.github.shangxinxiaolin.spool.internal.executor.step.ExecutableStep;
import io.github.shangxinxiaolin.spool.internal.executor.step.LlmSteps;
import io.github.shangxinxiaolin.spool.internal.executor.step.SubAgentStep;
import io.github.shangxinxiaolin.spool.internal.executor.step.SystemSteps;
import io.github.shangxinxiaolin.spool.internal.executor.step.WaitStep;
import io.github.shangxinxiaolin.spool.internal.executor.support.Errors;
import io.github.shangxinxiaolin.spool.internal.executor.support.Fingerprints;
import io.github.shangxinxiaolin.spool.internal.registry.ToolDefinition;
import io.github.shangxinxiaolin.spool.journal.projection.Descriptor;
import io.github.shangxinxiaolin.spool.journal.projection.StepKind;
import io.github.shangxinxiaolin.spool.journal.payload.RecordedError;
import io.github.shangxinxiaolin.spool.store.wait.approval.ApprovalOutcome;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Locale;
import java.util.Objects;

/**
 * The step API as the agent function sees it. Each method checks its arguments, builds the step's
 * descriptor and hands over to the step kind's implementation. It holds no state of its own: the
 * fragment does.
 */
final class StepEngine implements RunContext {

    private final Execution exec;

    StepEngine(Execution exec) {
        this.exec = exec;
    }

    @Override
    public String runId() {
        return exec.runId();
    }

    @Override
    public boolean isReplaying() {
        return exec.isReplaying();
    }

    @Override
    public String effect(String name, String input, EffectHandler handler) {
        return effect(name, input, handler, EffectOptions.DEFAULT);
    }

    @Override
    public String effect(String name, String input, EffectHandler handler, EffectOptions options) {
        requireName(name, "effect");
        Objects.requireNonNull(handler, "handler");
        Objects.requireNonNull(options, "options");
        Descriptor descriptor = new Descriptor(StepKind.EFFECT, name,
                Fingerprints.effect(name, options.version()));
        return ExecutableStep.run(exec, new ExecutableStep.Spec(descriptor, input, options.idempotent(),
                options.timeout(), options.retry(), ctx -> handler.handle(ctx, input)));
    }

    @Override
    public String tool(String name, String input) {
        requireName(name, "tool");
        ToolDefinition tool = exec.context().registry().tool(name);
        if (tool == null) {
            throw new IllegalArgumentException("tool '" + name + "' is not registered");
        }
        if (tool.options().requireApproval()) {
            ApprovalOutcome outcome = WaitStep.approval(exec, ApprovalRequest.of(
                    "Tool call: " + name, "The agent wants to call the tool '" + name + "'.",
                    input == null ? "null" : input));
            if (outcome != ApprovalOutcome.APPROVED) {
                throw new StepException(ErrorKind.PERMANENT,
                        ErrorCodes.APPROVAL_PREFIX + outcome.name().toLowerCase(Locale.ROOT),
                        "the call of tool '" + name + "' was not approved: " + outcome);
            }
        }
        Descriptor descriptor = new Descriptor(StepKind.TOOL, name,
                Fingerprints.tool(name, tool.options().version()));
        return ExecutableStep.run(exec, new ExecutableStep.Spec(descriptor, input,
                tool.options().idempotent(), tool.options().timeout(), tool.options().retry(),
                ctx -> tool.handler().handle(ctx, input)));
    }

    @Override
    public String llm(LlmCall call) {
        Objects.requireNonNull(call, "call");
        return ExecutableStep.run(exec, LlmSteps.spec(exec, call));
    }

    @Override
    public void sleep(Duration duration) {
        WaitStep.sleep(exec, duration);
    }

    @Override
    public void sleepUntil(Instant instant) {
        WaitStep.sleepUntil(exec, instant);
    }

    @Override
    public String waitForSignal(String name) {
        return waitForSignal(name, WaitOptions.UNBOUNDED);
    }

    @Override
    public String waitForSignal(String name, WaitOptions options) {
        return WaitStep.waitForSignal(exec, name, options);
    }

    @Override
    public ApprovalOutcome approval(ApprovalRequest request) {
        return WaitStep.approval(exec, request);
    }

    @Override
    public String subAgent(String agentType, String input) {
        return subAgent(agentType, input, SubAgentOptions.DEFAULT);
    }

    @Override
    public String subAgent(String agentType, String input, SubAgentOptions options) {
        return SubAgentStep.run(exec, agentType, input, options);
    }

    @Override
    public List<String> parallel(ParallelOptions options, Branch... branches) {
        return ParallelBlock.run(exec, options, branches);
    }

    @Override
    public Instant now() {
        return SystemSteps.clock(exec);
    }

    @Override
    public boolean patch(String patchId) {
        return SystemSteps.patch(exec, patchId);
    }

    /**
     * Asks to end this run and start a successor with {@code newInput}. The two checks a caller
     * can act on are made here; the successor itself is created by the ending transaction.
     */
    @Override
    public void continueAsNew(String newInput) {
        exec.enter();
        if (exec.run().parentRunId() != null) {
            throw new ValidationException(ErrorCodes.CONTINUE_AS_NEW_IN_CHILD,
                    "only a top-level run may continue as new");
        }
        String input = newInput == null ? "null" : newInput;
        RecordedError invalid = exec.invalidOutput(input, "the new input");
        if (invalid != null) {
            throw Errors.toException(invalid, 0, "continueAsNew");
        }
        throw exec.raise(new ContinueAsNew(exec.runId(), input));
    }

    private static void requireName(String name, String what) {
        if (name == null || name.isBlank()) {
            throw new IllegalArgumentException(what + " name is required");
        }
    }
}
