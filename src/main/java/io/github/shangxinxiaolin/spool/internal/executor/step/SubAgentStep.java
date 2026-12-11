package io.github.shangxinxiaolin.spool.internal.executor.step;

import io.github.shangxinxiaolin.spool.api.error.ErrorCodes;
import io.github.shangxinxiaolin.spool.api.error.ErrorKind;
import io.github.shangxinxiaolin.spool.api.step.SubAgentOptions;
import io.github.shangxinxiaolin.spool.internal.executor.Execution;
import io.github.shangxinxiaolin.spool.internal.executor.support.Errors;
import io.github.shangxinxiaolin.spool.internal.executor.support.Fingerprints;
import io.github.shangxinxiaolin.spool.internal.id.UuidV7;
import io.github.shangxinxiaolin.spool.internal.registry.AgentDefinition;
import io.github.shangxinxiaolin.spool.journal.codec.Json;
import io.github.shangxinxiaolin.spool.journal.event.EventType;
import io.github.shangxinxiaolin.spool.journal.payload.Payloads;
import io.github.shangxinxiaolin.spool.journal.payload.RecordedError;
import io.github.shangxinxiaolin.spool.journal.projection.Descriptor;
import io.github.shangxinxiaolin.spool.journal.projection.Journal;
import io.github.shangxinxiaolin.spool.journal.projection.StepKind;
import io.github.shangxinxiaolin.spool.journal.projection.StepResult;
import io.github.shangxinxiaolin.spool.journal.projection.StepState;
import io.github.shangxinxiaolin.spool.store.model.Run;
import io.github.shangxinxiaolin.spool.store.model.RunStatus;

import java.time.Instant;
import java.util.Objects;

/**
 * The {@code SUB_AGENT} step. The child is an independent run with its own journal, lease and
 * recovery. Creating it and suspending the parent is one transaction, so a crash can neither
 * orphan the child nor create a second one: a replay finds the recorded child and keeps waiting.
 *
 * <p>When the child ends, its terminal transaction hands the outcome to this step and wakes the
 * parent. The child's failure is raised here as it was recorded there, and is never retried
 * automatically: to try again, the agent code calls the child again, as a new step.
 */
public final class SubAgentStep {

    private SubAgentStep() {
    }

    /** Runs {@code agentType} as a child run with {@code input} and returns the child's output. */
    public static String run(Execution exec, String agentType, String input, SubAgentOptions options) {
        if (agentType == null || agentType.isBlank()) {
            throw new IllegalArgumentException("agent type is required");
        }
        Objects.requireNonNull(options, "options");
        exec.enter();
        String payload = input == null ? "null" : input;
        RecordedError invalid = exec.invalidOutput(payload, "the input for the child run");
        if (invalid != null) {
            throw Errors.toException(invalid, 0, "subAgent");
        }
        AgentDefinition child = exec.context().registry().agent(agentType);
        if (child == null) {
            throw new IllegalArgumentException("agent '" + agentType + "' is not registered");
        }
        String version = child.options().version();
        Descriptor descriptor = new Descriptor(StepKind.SUB_AGENT, agentType,
                Fingerprints.subAgent(agentType, version));
        StepCall call = StepCall.at(exec, exec.nextStep(), descriptor, payload);
        StepResult rec = call.recorded();
        if (rec == null) {
            String childRunId = UuidV7.next();
            exec.fenced(tx -> {
                Instant now = tx.now();
                StepResult intent = call.intentIn(tx, 1);
                Instant deadline = options.timeout() == null ? null : now.plus(options.timeout());
                tx.createChildRun(Run.childOf(exec.run(), childRunId, agentType, version,
                        child.options().queue(), payload, deadline), call.seq());
                Payloads.Child started = new Payloads.Child(childRunId);
                StepResult withChild = Journal.childStarted(started, intent);
                call.write(tx, EventType.CHILD_STARTED, started, withChild);
                call.startWaitingIn(tx, withChild, new Payloads.Waiting("child", childRunId, null));
                tx.suspend();
            });
            throw exec.suspend(call.seq());
        }
        if (rec.state() == StepState.WAITING) {
            // the child may have ended while this fragment replayed its way to here
            rec = WaitStep.resumeOrSuspend(exec, call);
        }
        if (rec.state() != StepState.SUCCEEDED) {
            throw new IllegalStateException("sub-agent step " + call.seq() + " is " + rec.state());
        }
        return resultOf(call, rec);
    }

    /** The child's output, or its failure exactly as the child recorded it. */
    private static String resultOf(StepCall call, StepResult rec) {
        Payloads.ChildResult result = Json.decode(rec.output(), Payloads.ChildResult.class);
        if (RunStatus.COMPLETED.name().equals(result.status())) {
            return result.output().text();
        }
        RecordedError error = result.error() != null ? result.error()
                : new RecordedError(ErrorKind.CANCELLED.wire(), ErrorCodes.CHILD_FAILED,
                        "the child run ended as " + result.status());
        throw Errors.toException(error, call.seq(), call.name());
    }
}
