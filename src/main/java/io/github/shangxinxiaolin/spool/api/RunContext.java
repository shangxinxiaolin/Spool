package io.github.shangxinxiaolin.spool.api;

import io.github.shangxinxiaolin.spool.api.error.PayloadTooLargeException;
import io.github.shangxinxiaolin.spool.api.step.EffectHandler;
import io.github.shangxinxiaolin.spool.api.step.EffectOptions;
import io.github.shangxinxiaolin.spool.api.step.LlmCall;
import io.github.shangxinxiaolin.spool.api.step.SubAgentOptions;
import io.github.shangxinxiaolin.spool.api.step.parallel.Branch;
import io.github.shangxinxiaolin.spool.api.step.parallel.ParallelOptions;
import io.github.shangxinxiaolin.spool.api.step.wait.ApprovalRequest;
import io.github.shangxinxiaolin.spool.api.step.wait.WaitOptions;
import io.github.shangxinxiaolin.spool.store.wait.approval.ApprovalOutcome;

import java.time.Duration;
import java.time.Instant;
import java.util.List;

/**
 * The step API: the only channel between an agent function and the outside world. Agent code
 * receives the context as its first argument and passes it unchanged into every step call.
 *
 * <p>Every call takes one step number in call order. On replay a step with a recorded result returns
 * it without running its handler. Control signals ({@code Suspended}, {@code Cancelled},
 * {@code ContinueAsNew}) and step failures ({@code StepException}) propagate out of each call;
 * catching {@code Exception} does not intercept the control signals.
 */
public interface RunContext {

    /** The current {@code run_id}. */
    String runId();

    /** Whether the current fragment is replaying recorded steps. For de-duplicating side work only. */
    boolean isReplaying();

    /** Runs an in-process effect that is not idempotent and has no timeout. */
    String effect(String name, String input, EffectHandler handler);

    /** Runs an in-process effect. */
    String effect(String name, String input, EffectHandler handler, EffectOptions options)
            throws PayloadTooLargeException;

    /** Calls a registered tool. */
    String tool(String name, String input) throws PayloadTooLargeException;

    /** Performs one model call and memoizes its output. */
    String llm(LlmCall call);

    /** Sleeps durably. The run is {@code SUSPENDED} and holds no thread while it waits. */
    void sleep(Duration duration);

    /** Sleeps until the given instant, compared against the database clock. */
    void sleepUntil(Instant instant);

    /** Waits for a named signal without a timeout and returns its payload. */
    String waitForSignal(String name);

    /** Waits for a named signal. A timeout raises a {@code Timeout} step error. */
    String waitForSignal(String name, WaitOptions options);

    /** Waits for a human decision. */
    ApprovalOutcome approval(ApprovalRequest request);

    /** Runs another registered agent as an independent child run and returns its output. */
    String subAgent(String agentType, String input);

    /** Runs another registered agent as a child run with options. */
    String subAgent(String agentType, String input, SubAgentOptions options);

    /** Runs one executable step per branch concurrently; results come back in declaration order. */
    List<String> parallel(ParallelOptions options, Branch... branches);

    /** Reads the database clock once and records it as an implicit {@code sys.clock} step. */
    Instant now();

    /** Records a one-shot branch marker; the first evaluation appends {@code PATCH_MARKER}. */
    boolean patch(String patchId);

    /** Ends this run and starts a successor with {@code newInput}. Only a top-level run may call it. */
    void continueAsNew(String newInput);
}
