package io.github.shangxinxiaolin.spool.internal.executor.step;

import io.github.shangxinxiaolin.spool.api.config.RetryPolicy;
import io.github.shangxinxiaolin.spool.api.error.ErrorCodes;
import io.github.shangxinxiaolin.spool.api.error.ErrorKind;
import io.github.shangxinxiaolin.spool.api.error.OutcomeUnknownException;
import io.github.shangxinxiaolin.spool.api.error.StepException;
import io.github.shangxinxiaolin.spool.api.step.StepContext;
import io.github.shangxinxiaolin.spool.internal.executor.Execution;
import io.github.shangxinxiaolin.spool.internal.executor.handler.HandlerTask;
import io.github.shangxinxiaolin.spool.internal.executor.support.Backoff;
import io.github.shangxinxiaolin.spool.internal.executor.support.Errors;
import io.github.shangxinxiaolin.spool.internal.id.UuidV7;
import io.github.shangxinxiaolin.spool.journal.codec.RawJson;
import io.github.shangxinxiaolin.spool.journal.event.EventType;
import io.github.shangxinxiaolin.spool.journal.payload.Payloads;
import io.github.shangxinxiaolin.spool.journal.payload.RecordedError;
import io.github.shangxinxiaolin.spool.journal.projection.Descriptor;
import io.github.shangxinxiaolin.spool.journal.projection.Journal;
import io.github.shangxinxiaolin.spool.journal.projection.StepResult;
import io.github.shangxinxiaolin.spool.store.wait.timer.Timer;
import io.github.shangxinxiaolin.spool.store.wait.timer.TimerKind;
import io.github.shangxinxiaolin.spool.store.wait.timer.TimerState;

import java.time.Duration;
import java.time.Instant;

/**
 * Steps that run a handler: {@code LLM}, {@code TOOL} and {@code EFFECT}. Every one follows the
 * three-step protocol: record the intent, run the handler with the stable idempotency key, record
 * the receipt. A crash between the first and the last leaves a step without a receipt, and what a
 * replay does then depends on whether the step is safe to run again.
 *
 * <p>Deciding, running and settling are separate methods so that a {@code parallel} block can plan
 * several branches at once and settle each one as it ends.
 */
public final class ExecutableStep {

    /** What the handler of this step is. */
    @FunctionalInterface
    public interface Body {

        String invoke(StepContext ctx) throws Exception;
    }

    /**
     * The contract of one executable step. {@code retry} and {@code timeout} never enter the
     * fingerprint: they change what happens after a failure, not what the step means.
     */
    public record Spec(
            Descriptor descriptor,
            String input,
            boolean idempotent,
            Duration timeout,
            RetryPolicy retry,
            Body body) {

        public String name() {
            return descriptor.name();
        }
    }

    /** What the code does with a step it has reached. Exactly one kind applies. */
    public record Plan(Kind kind, int attempt, boolean needsIntent, String output, RecordedError error) {

        /** The four things a reached step can mean. */
        public enum Kind {
            /** The handler runs as attempt {@code attempt}; a new intent is written first when {@code needsIntent} is set. */
            EXECUTE,
            /** An earlier attempt left a receipt: the output is returned, or the error raised. */
            RECORDED,
            /** The step waits for its back-off timer; the next attempt has not started. */
            WAITING,
            /** The intent is recorded, the receipt is missing, and the step is not safe to run again. */
            UNKNOWN
        }

        private static final Plan WAITING = new Plan(Kind.WAITING, 0, false, null, null);
        private static final Plan UNKNOWN = new Plan(Kind.UNKNOWN, 0, false, null, null);

        static Plan execute(int attempt, boolean needsIntent) {
            return new Plan(Kind.EXECUTE, attempt, needsIntent, null, null);
        }

        static Plan recorded(String output, RecordedError error) {
            return new Plan(Kind.RECORDED, 0, false, output, error);
        }

        static Plan stillWaiting() {
            return WAITING;
        }

        static Plan unknownOutcome() {
            return UNKNOWN;
        }

        public boolean executes() {
            return kind == Kind.EXECUTE;
        }

        public boolean waits() {
            return kind == Kind.WAITING;
        }

        public boolean unknown() {
            return kind == Kind.UNKNOWN;
        }

        /** Whether an earlier attempt ended the step with a failure the code will be told about. */
        public boolean failed() {
            return kind == Kind.RECORDED && error != null;
        }
    }

    /** How an attempt ended for the code that called the step. */
    public record Settled(String output, RecordedError error, boolean backoff) {

        private static final Settled BACKOFF = new Settled(null, null, true);

        static Settled output(String output) {
            return new Settled(output, null, false);
        }

        static Settled failed(RecordedError error) {
            return new Settled(null, error, false);
        }

        static Settled inBackoff() {
            return BACKOFF;
        }

        /** The step failed for good; the error is raised to the code. */
        public boolean failed() {
            return error != null;
        }
    }

    private ExecutableStep() {
    }

    /** Runs the step on the fragment's thread and returns its output. */
    public static String run(Execution exec, Spec spec) {
        StepCall call = StepCall.open(exec, spec.descriptor(), spec.input());
        Plan plan = plan(call.current(), spec);
        while (plan.waits()) {
            // the back-off timer may have fired while this fragment replayed its way to here
            plan = plan(WaitStep.resumeOrSuspend(exec, call), spec);
        }
        if (plan.unknown()) {
            throw new OutcomeUnknownException(call.seq(), spec.name());
        }
        if (!plan.executes()) {
            return plan.output() != null ? plan.output() : raise(plan.error(), call, spec);
        }
        if (plan.needsIntent()) {
            call.writeIntent(plan.attempt());
        }
        return afterRun(exec, call, spec, plan.attempt());
    }

    private static String afterRun(Execution exec, StepCall call, Spec spec, int attempt) {
        HandlerTask.Outcome outcome = HandlerTask.run(exec, spec.timeout(), ErrorCodes.STEP_TIMEOUT,
                call.seq(), () -> spec.body().invoke(call.context(attempt)));
        Settled settled = settle(exec, call, spec, attempt, outcome, false);
        if (settled.backoff()) {
            // the back-off is a durable timer and the run is already suspended: waiting costs no thread
            throw exec.suspend(call.seq());
        }
        return settled.failed() ? raise(settled.error(), call, spec) : settled.output();
    }

    /**
     * Decides what to do with the step, reading only; writes nothing. The row is the one the
     * fragment knows now, which may be newer than the one it started from.
     */
    public static Plan plan(StepResult rec, Spec spec) {
        if (rec == null) {
            return Plan.execute(1, true);
        }
        return switch (rec.state()) {
            case SUCCEEDED -> Plan.recorded(rec.output(), null);
            case FAILED -> Plan.recorded(null, rec.error());
            case WAITING -> {
                // the back-off timer fired: the next attempt starts with a new intent and the same key
                if (!"retry_ready".equals(rec.waitKind())) {
                    yield Plan.stillWaiting();
                }
                yield Plan.execute(rec.attempt() + 1, true);
            }
            case SCHEDULED -> {
                // the intent is recorded but the receipt is not: the handler may or may not have run
                yield spec.idempotent() ? Plan.execute(rec.attempt(), false) : Plan.unknownOutcome();
            }
        };
    }

    /**
     * Records how an attempt ended: its output, a retry with its back-off timer, or a terminal
     * failure. Outside a parallel block the retry suspends the run in the same transaction. A
     * block defers that to the moment all its branches have a receipt, because its other branches
     * still have to write.
     */
    public static Settled settle(Execution exec, StepCall call, Spec spec, int attempt,
            HandlerTask.Outcome outcome, boolean inBlock) {
        if (outcome.succeeded()) {
            return complete(exec, call, attempt, outcome.output());
        }
        if (outcome.control() != null) {
            // raised like every control signal, so that the step API closes the moment it propagates
            throw exec.raise(outcome.control());
        }
        RecordedError error = outcome.error();
        RetryPolicy policy = retryPolicy(exec, spec.retry());
        if (mayRetry(spec, error) && attempt < policy.maxAttempts()) {
            scheduleRetry(exec, call, attempt, error, policy, !inBlock);
            return Settled.inBackoff();
        }
        fail(exec, call, attempt, error);
        return Settled.failed(error);
    }

    /** The exception the code sees for a failure the step recorded. */
    public static StepException exception(StepCall call, Spec spec, RecordedError error) {
        return Errors.toException(error, call.seq(), spec.name());
    }

    private static String raise(RecordedError error, StepCall call, Spec spec) {
        throw exception(call, spec, error);
    }

    private static Settled complete(Execution exec, StepCall call, int attempt, String output) {
        String result = output == null ? "null" : output;
        RecordedError invalid = exec.invalidOutput(result, "the output of step " + call.seq());
        if (invalid != null) {
            fail(exec, call, attempt, invalid);
            return Settled.failed(invalid);
        }
        Payloads.Completed payload = new Payloads.Completed(RawJson.of(result));
        StepResult row = exec.fencedValue(tx -> {
            StepResult completed = Journal.completed(payload, call.current(), tx.now());
            call.write(tx, EventType.STEP_COMPLETED, payload, completed);
            return completed;
        });
        call.remember(row);
        return Settled.output(row.output());
    }

    private static void fail(Execution exec, StepCall call, int attempt, RecordedError error) {
        Payloads.Failed payload = new Payloads.Failed(error, attempt, null, null);
        StepResult row = exec.fencedValue(tx -> {
            StepResult failed = Journal.failed(payload, call.current(), tx.now());
            call.write(tx, EventType.STEP_FAILED, payload, failed);
            return failed;
        });
        call.remember(row);
    }

    private static void scheduleRetry(Execution exec, StepCall call, int failedAttempt,
            RecordedError error, RetryPolicy policy, boolean suspendNow) {
        String timerId = UuidV7.next();
        // the draw is made here and never again, whatever replays this step
        Duration delay = Backoff.next(policy, failedAttempt);
        StepResult row = exec.fencedValue(tx -> {
            Instant now = tx.now();
            Instant fireAt = now.plus(delay);
            Payloads.Failed payload = new Payloads.Failed(error, failedAttempt, fireAt, timerId);
            StepResult waiting = Journal.failed(payload, call.current(), now);
            call.write(tx, EventType.STEP_FAILED, payload, waiting);
            tx.createTimer(new Timer(exec.runId(), timerId, call.seq(), TimerKind.RETRY, fireAt,
                    TimerState.PENDING, now, null));
            if (suspendNow) {
                tx.suspend();
            }
            return waiting;
        });
        call.remember(row);
    }

    /** A timeout is retried only when the step is safe to run again; other transient faults always are. */
    private static boolean mayRetry(Spec spec, RecordedError error) {
        if (!Errors.retryable(error)) {
            return false;
        }
        boolean timeout = Errors.kindOf(error) == ErrorKind.TIMEOUT;
        return !timeout || spec.idempotent() || spec.retry() != null;
    }

    /** Step level, then agent level, then runtime level. */
    public static RetryPolicy retryPolicy(Execution exec, RetryPolicy stepLevel) {
        if (stepLevel != null) {
            return stepLevel;
        }
        RetryPolicy agentLevel = exec.defaultRetry();
        return agentLevel == null ? exec.context().options().defaultStepRetry() : agentLevel;
    }
}
