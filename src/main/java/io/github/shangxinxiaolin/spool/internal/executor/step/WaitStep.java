package io.github.shangxinxiaolin.spool.internal.executor.step;

import io.github.shangxinxiaolin.spool.api.error.ErrorKind;
import io.github.shangxinxiaolin.spool.api.error.StepException;
import io.github.shangxinxiaolin.spool.api.step.wait.ApprovalRequest;
import io.github.shangxinxiaolin.spool.api.step.wait.WaitOptions;
import io.github.shangxinxiaolin.spool.internal.executor.Execution;
import io.github.shangxinxiaolin.spool.internal.executor.support.Fingerprints;
import io.github.shangxinxiaolin.spool.internal.id.UuidV7;
import io.github.shangxinxiaolin.spool.journal.codec.Json;
import io.github.shangxinxiaolin.spool.journal.codec.RawJson;
import io.github.shangxinxiaolin.spool.journal.event.EventType;
import io.github.shangxinxiaolin.spool.journal.payload.Payloads;
import io.github.shangxinxiaolin.spool.journal.payload.RecordedError;
import io.github.shangxinxiaolin.spool.journal.projection.Descriptor;
import io.github.shangxinxiaolin.spool.journal.projection.Journal;
import io.github.shangxinxiaolin.spool.journal.projection.StepKind;
import io.github.shangxinxiaolin.spool.journal.projection.StepResult;
import io.github.shangxinxiaolin.spool.journal.projection.StepState;
import io.github.shangxinxiaolin.spool.store.Tx;
import io.github.shangxinxiaolin.spool.store.wait.signal.Signal;
import io.github.shangxinxiaolin.spool.store.wait.approval.Approval;
import io.github.shangxinxiaolin.spool.store.wait.approval.ApprovalOutcome;
import io.github.shangxinxiaolin.spool.store.wait.approval.ApprovalState;
import io.github.shangxinxiaolin.spool.store.wait.timer.Timer;
import io.github.shangxinxiaolin.spool.store.wait.timer.TimerKind;
import io.github.shangxinxiaolin.spool.store.wait.timer.TimerState;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.function.UnaryOperator;

/**
 * Waiting steps: {@code TIMER}, {@code SIGNAL_WAIT} and {@code APPROVAL}. A wait never keeps a
 * thread: its row, its timer or approval and the run's {@code SUSPENDED} status are committed in
 * one transaction, and the control signal then unwinds the agent function. When the wait is
 * resolved the run is woken and the next fragment replays up to it.
 *
 * <p>A wait never fails. It ends as {@code succeeded} with a resolution, and the step API turns
 * that resolution into a return value or, for a wait that timed out, into an error.
 */
public final class WaitStep {

    /** Name of the {@code TIMER} step; its fingerprint does not depend on the duration. */
    public static final String SLEEP_NAME = "sys.sleep";
    /** Name of the {@code APPROVAL} step; its fingerprint does not depend on the request. */
    public static final String APPROVAL_NAME = "sys.approval";

    private static final String RETRY_READY = "retry_ready";

    private WaitStep() {
    }

    // ---- TIMER ---------------------------------------------------------------------------------------------

    /** Sleeps for {@code duration}; a duration already past returns after the next timer scan. */
    public static void sleep(Execution exec, Duration duration) {
        Objects.requireNonNull(duration, "duration");
        sleepTo(exec, now -> now.plus(duration));
    }

    /** Sleeps until {@code instant}, compared against the database clock. */
    public static void sleepUntil(Execution exec, Instant instant) {
        Objects.requireNonNull(instant, "instant");
        sleepTo(exec, now -> instant);
    }

    private static void sleepTo(Execution exec, UnaryOperator<Instant> fireAt) {
        Descriptor descriptor = new Descriptor(StepKind.TIMER, SLEEP_NAME, Fingerprints.named(SLEEP_NAME));
        StepCall call = StepCall.open(exec, descriptor, null);
        if (call.recorded() == null) {
            exec.fenced(tx -> {
                Instant now = tx.now();
                StepResult intent = call.intentIn(tx, 1);
                String timerId = UuidV7.next();
                Instant at = fireAt.apply(now);
                tx.createTimer(new Timer(exec.runId(), timerId, call.seq(), TimerKind.SLEEP, at,
                        TimerState.PENDING, now, null));
                call.startWaitingIn(tx, intent, new Payloads.Waiting("timer", timerId, at));
                tx.suspend();
            });
            throw exec.suspend(call.seq());
        }
        if (call.recorded().state() == StepState.WAITING) {
            // the timer may have fired while this fragment replayed its way to here
            resumeOrSuspend(exec, call);
        }
        // succeeded: the sleep is over. A timer never fails.
    }

    // ---- SIGNAL_WAIT ---------------------------------------------------------------------------------------

    /**
     * Waits for a signal named {@code name} and returns its payload. A signal that arrived before
     * the run reached this step is consumed right away and the step does not suspend. A timeout
     * raises a {@code Timeout} step error.
     */
    public static String waitForSignal(Execution exec, String name, WaitOptions options) {
        if (name == null || name.isBlank()) {
            throw new IllegalArgumentException("signal name is required");
        }
        Objects.requireNonNull(options, "options");
        Descriptor descriptor = new Descriptor(StepKind.SIGNAL_WAIT, name, Fingerprints.named(name));
        StepCall call = StepCall.open(exec, descriptor, null);
        StepResult rec = call.recorded();
        if (rec == null) {
            AtomicReference<String> delivered = new AtomicReference<>();
            StepResult[] box = new StepResult[1];
            exec.fenced(tx -> {
                Instant now = tx.now();
                StepResult intent = call.intentIn(tx, 1);
                Signal early = tx.findUnconsumedSignal(name);
                if (early != null) {
                    box[0] = resolveWithSignal(tx, call, intent, early, now);
                    delivered.set(early.payload());
                    return;
                }
                String waitId = UuidV7.next();
                Instant deadline = options.timeout() == null ? null : now.plus(options.timeout());
                if (deadline != null) {
                    tx.createTimer(new Timer(exec.runId(), waitId, call.seq(), TimerKind.WAIT_TIMEOUT,
                            deadline, TimerState.PENDING, now, null));
                }
                box[0] = call.startWaitingIn(tx, intent, new Payloads.Waiting("signal", waitId, deadline));
                tx.suspend();
            });
            call.remember(box[0]);
            String payload = delivered.get();
            if (payload != null) {
                return payload;
            }
            throw exec.suspend(call.seq());
        }
        if (rec.state() == StepState.WAITING) {
            // a signal that arrived while the run was executing sits in the inbox: nobody resolved
            // the step, because a signal only wakes a suspended run
            String taken = takeSignal(exec, call, name);
            if (taken != null) {
                return taken;
            }
            rec = resumeOrSuspend(exec, call);
        }
        return signalResult(call, rec);
    }

    /** Consumes a signal that is already in the inbox, if there is one; returns its payload. */
    private static String takeSignal(Execution exec, StepCall call, String name) {
        AtomicReference<String> taken = new AtomicReference<>();
        StepResult[] box = new StepResult[1];
        exec.fenced(tx -> {
            Signal early = tx.findUnconsumedSignal(name);
            if (early != null) {
                box[0] = resolveWithSignal(tx, call, call.current(), early, tx.now());
                taken.set(early.payload());
            }
        });
        if (taken.get() == null) {
            return null;
        }
        call.remember(box[0]);
        return taken.get();
    }

    /** The payload of the delivered signal, or the error of a wait that timed out first. */
    private static String signalResult(StepCall call, StepResult rec) {
        if (rec.state() != StepState.SUCCEEDED) {
            throw new IllegalStateException("signal wait " + call.seq() + " is " + rec.state());
        }
        Payloads.SignalDelivered signal = Json.decode(rec.output(), Payloads.SignalDelivered.class);
        if (signal.signalId() != null) {
            return signal.payload().text();
        }
        RecordedError error = Json.decode(rec.output(), Payloads.WaitTimedOut.class).error();
        throw new StepException(ErrorKind.TIMEOUT, error.code(), error.message());
    }

    /** Resolves the step with a signal: the row keeps the envelope, so a timeout stays tellable from a payload. */
    private static StepResult resolveWithSignal(Tx tx, StepCall call, StepResult current, Signal signal,
            Instant now) {
        tx.consumeSignal(signal.id(), call.seq());
        Payloads.Resumed payload = new Payloads.Resumed(
                RawJson.ofRecord(new Payloads.SignalDelivered(signal.id(), RawJson.of(signal.payload()))));
        StepResult resolved = Journal.resumed(payload, current, now, true);
        call.write(tx, EventType.STEP_RESUMED, payload, resolved);
        return resolved;
    }

    // ---- APPROVAL ------------------------------------------------------------------------------------------

    /** Waits for a human decision and returns it. */
    public static ApprovalOutcome approval(Execution exec, ApprovalRequest request) {
        Objects.requireNonNull(request, "request");
        Descriptor descriptor = new Descriptor(StepKind.APPROVAL, APPROVAL_NAME,
                Fingerprints.named(APPROVAL_NAME));
        StepCall call = StepCall.open(exec, descriptor, null);
        StepResult rec = call.recorded();
        if (rec == null) {
            String asked = Json.encode(new Payloads.ApprovalRequested(request.title(), request.summary(),
                    RawJson.of(request.payload()), request.approvers()));
            exec.fenced(tx -> {
                Instant now = tx.now();
                StepResult intent = call.intentIn(tx, 1);
                String approvalId = UuidV7.next();
                Instant deadline = request.timeout() == null ? null : now.plus(request.timeout());
                tx.createApproval(new Approval(exec.runId(), approvalId, call.seq(), asked, deadline,
                        ApprovalState.PENDING, null, null, null, now));
                if (deadline != null) {
                    // the deadline timer carries the approval's id, so that expiry finds its row
                    tx.createTimer(new Timer(exec.runId(), approvalId, call.seq(), TimerKind.APPROVAL_DEADLINE,
                            deadline, TimerState.PENDING, now, null));
                }
                call.startWaitingIn(tx, intent, new Payloads.Waiting("approval", approvalId, deadline));
                tx.suspend();
            });
            throw exec.suspend(call.seq());
        }
        if (rec.state() == StepState.WAITING) {
            rec = resumeOrSuspend(exec, call);
        }
        if (rec.state() != StepState.SUCCEEDED) {
            throw new IllegalStateException("approval " + call.seq() + " is " + rec.state());
        }
        return ApprovalOutcome.fromWire(Json.decode(rec.output(), Payloads.Approval.class).outcome());
    }

    // ---- replay of an unresolved wait ----------------------------------------------------------------------

    /**
     * What a replaying fragment does with a step that is still waiting. The row is read again under
     * the run lock: still waiting, the run suspends again; resolved in the meantime, the fragment
     * goes on with the result instead of suspending into a wait nobody would wake.
     *
     * @return the row as it is now, to go on with
     * @throws io.github.shangxinxiaolin.spool.api.error.control.Suspended when the wait is still unresolved
     */
    static StepResult resumeOrSuspend(Execution exec, StepCall call) {
        StepResult[] box = new StepResult[1];
        resumeOrSuspend(exec, List.of(call), row -> box[0] = row);
        return box[0];
    }

    /**
     * The same for the steps a {@code parallel} block waits on. Suspends the run when any of them
     * is still waiting; otherwise every row is read again under the lock and handed to
     * {@code refreshed}, in order, for the caller to plan with.
     */
    public static void resumeOrSuspend(Execution exec, List<StepCall> calls, Consumer<StepResult> refreshed) {
        StepResult[] rows = new StepResult[calls.size()];
        boolean[] waiting = new boolean[1];
        exec.fenced(tx -> {
            for (int i = 0; i < calls.size(); i++) {
                StepResult latest = tx.step(calls.get(i).seq());
                if (latest == null || isStillWaiting(latest)) {
                    tx.suspend();
                    waiting[0] = true;
                    return;
                }
                rows[i] = latest;
            }
        });
        if (waiting[0]) {
            throw exec.suspend(calls.get(0).seq());
        }
        for (int i = 0; i < calls.size(); i++) {
            calls.get(i).remember(rows[i]);
            refreshed.accept(rows[i]);
        }
    }

    /** A waiting step whose next event has not happened yet: a retry in back-off counts, a ready retry does not. */
    static boolean isStillWaiting(StepResult row) {
        return row.state() == StepState.WAITING && !RETRY_READY.equals(row.waitKind());
    }
}
