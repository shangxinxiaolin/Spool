package io.github.shangxinxiaolin.spool.journal.projection;

import io.github.shangxinxiaolin.spool.journal.codec.Codec;
import io.github.shangxinxiaolin.spool.journal.codec.JournalException;
import io.github.shangxinxiaolin.spool.journal.codec.Json;
import io.github.shangxinxiaolin.spool.journal.event.Event;
import io.github.shangxinxiaolin.spool.journal.event.EventType;
import io.github.shangxinxiaolin.spool.journal.payload.Payloads;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Pure reconstruction of a run's step projection from its event log. No sorting and no clock: the
 * caller passes events in commit order. Any violation fails the whole fold, because a projection
 * built from a prefix of a corrupt log would hide the corruption. See the design, section 5.2.
 *
 * <p>The row transitions are public: the executor writes a step's projection row through the same
 * methods, with the payload it has just appended. A written row is therefore by construction the
 * row that folding the event would derive, which is what keeps {@code fold(events) == projection}.
 */
public final class Journal {

    private Journal() {
    }

    /**
     * Folds one run. Returns steps keyed by {@code step_seq}; run-level events contribute no row.
     * An empty history folds to an empty projection.
     */
    public static Map<Integer, StepResult> fold(List<Event> events) {
        Map<Integer, StepResult> steps = new LinkedHashMap<>();
        long epoch = 0;
        boolean terminal = false;
        for (int i = 0; i < events.size(); i++) {
            Event event = events.get(i);
            if (!event.runId().equals(events.get(0).runId()) || event.seq() != i + 1L) {
                throw new JournalException(
                        "event " + (i + 1) + ": mixed runs or invalid sequence " + event.seq());
            }
            if (terminal) {
                throw new JournalException("event " + event.seq() + " after run termination");
            }
            checkEnvelope(event, epoch);
            apply(steps, event, epoch);
            if (event.writerEpoch() > 0) {
                epoch = event.writerEpoch();
            }
            if (event.type().isTerminal()) {
                terminal = true;
            }
        }
        return steps;
    }

    private static void checkEnvelope(Event event, long epoch) {
        boolean stepScoped = event.type().isStepScoped();
        if (stepScoped != (event.stepSeq() > 0)) {
            throw failure(event, "invalid step_seq");
        }
        Instant createdAt = event.createdAt();
        if (createdAt.getNano() % 1_000_000 != 0) {
            throw failure(event, "sub-millisecond created_at");
        }
        long writerEpoch = event.writerEpoch();
        if (writerEpoch > 0 && writerEpoch < epoch) {
            throw failure(event, "writer epoch decreased");
        }
        if (event.type().requiresZeroEpoch()) {
            if (writerEpoch != 0) {
                throw failure(event, "control event requires epoch zero");
            }
        } else if (event.type() != EventType.STEP_RESUMED && event.type() != EventType.RUN_FAILED) {
            if (writerEpoch == 0) {
                throw failure(event, "executor event requires positive epoch");
            }
        }
    }

    private static void apply(Map<Integer, StepResult> steps, Event event, long epoch) {
        StepResult current = steps.get(event.stepSeq());
        StepResult next;
        try {
            next = switch (event.type()) {
                case STEP_SCHEDULED -> scheduled(payload(event, Payloads.Scheduled.class), current, event.createdAt());
                case STEP_COMPLETED -> completed(payload(event, Payloads.Completed.class), current, event.createdAt());
                case STEP_FAILED -> failed(payload(event, Payloads.Failed.class), current, event.createdAt());
                case STEP_WAITING -> waiting(payload(event, Payloads.Waiting.class), current);
                case STEP_RESUMED -> resumed(payload(event, Payloads.Resumed.class), current, event.createdAt(),
                        event.writerEpoch() > 0);
                case TIMER_FIRED -> fireTimer(event, current);
                case CHILD_STARTED -> childStarted(payload(event, Payloads.Child.class), current);
                case PATCH_MARKER -> {
                    if (current != null) {
                        throw new JournalException("invalid patch marker");
                    }
                    yield patched(payload(event, Payloads.Patch.class), event.runId(), event.stepSeq(),
                            event.createdAt());
                }
                default -> {
                    checkRunEvent(event, epoch);
                    yield null;
                }
            };
        } catch (JournalException e) {
            throw failure(event, e.getMessage());
        }
        if (next != null) {
            steps.put(event.stepSeq(), next);
        }
    }

    // ---- row transitions, shared with the executor -------------------------------------------------------

    /** A {@code STEP_SCHEDULED}: a new attempt of the step, or its first intent. */
    public static StepResult scheduled(Payloads.Scheduled payload, StepResult current, Instant at) {
        Descriptor descriptor = payload.descriptor();
        if (!Codec.isDigest(payload.inputDigest()) || payload.idempotencyKey().isBlank()) {
            throw new JournalException("invalid schedule digest or key");
        }
        if (payload.input() != null
                && !Codec.digestJson(payload.input().text()).equals(payload.inputDigest())) {
            throw new JournalException("recorded input does not match input_digest");
        }
        int attempt = payload.attempt();
        int previous = current == null ? 0 : current.attempt();
        if (attempt < 1 || attempt != previous + 1) {
            throw new JournalException("invalid attempt " + attempt);
        }
        if (current != null) {
            boolean retry = current.state() == StepState.WAITING && "retry_ready".equals(current.waitKind());
            boolean sameContract = current.descriptor().equals(descriptor)
                    && current.inputDigest().equals(payload.inputDigest())
                    && current.idempotencyKey().equals(payload.idempotencyKey());
            if (!retry || !sameContract) {
                throw new JournalException("invalid retry intent");
            }
        }
        String input = payload.input() != null ? payload.input().text()
                : current == null ? null : current.input();
        return StepResult.scheduled(
                descriptor, payload.inputDigest(), input, payload.idempotencyKey(),
                attempt, at);
    }

    /** A {@code STEP_COMPLETED}: the success of the scheduled attempt. */
    public static StepResult completed(Payloads.Completed payload, StepResult current, Instant at) {
        if (current == null || current.state() != StepState.SCHEDULED
                || !current.descriptor().kind().waitKind().isEmpty() || payload.output() == null) {
            throw new JournalException("expected scheduled execution and output");
        }
        return finish(current, payload.output().text(), at);
    }

    /**
     * A {@code STEP_FAILED}: a terminal failure of the scheduled attempt, or, with a next attempt
     * time, the wait for the back-off timer named by the payload.
     */
    public static StepResult failed(Payloads.Failed payload, StepResult current, Instant at) {
        boolean executable = current != null
                && (current.descriptor().kind().waitKind().isEmpty()
                || current.descriptor().kind() == StepKind.SUB_AGENT);
        if (!executable || current.state() != StepState.SCHEDULED || payload.attempt() != current.attempt()) {
            throw new JournalException("invalid failed attempt");
        }
        if (payload.nextAttemptAt() == null) {
            return new StepResult(
                    StepState.FAILED, current.descriptor(), current.inputDigest(), current.input(),
                    current.idempotencyKey(), current.attempt(), null, payload.error(),
                    "", "", current.childRunId(), "", current.startedAt(), at);
        }
        String kind = payload.error().kind();
        if (payload.timerId() == null || payload.timerId().isBlank()
                || (!"Transient".equals(kind) && !"Timeout".equals(kind))) {
            throw new JournalException("invalid retry error or timer");
        }
        return new StepResult(
                StepState.WAITING, current.descriptor(), current.inputDigest(), current.input(),
                current.idempotencyKey(), current.attempt(), null, payload.error(),
                "retry", payload.timerId(), current.childRunId(), "", current.startedAt(), null);
    }

    /** A {@code STEP_WAITING}: the scheduled step starts waiting on a timer, an approval or a child. */
    public static StepResult waiting(Payloads.Waiting payload, StepResult current) {
        if (current == null || current.state() != StepState.SCHEDULED) {
            throw new JournalException("invalid wait");
        }
        String expected = current.descriptor().kind().waitKind();
        boolean matches = payload.waitKind().equals(expected)
                || ("timer".equals(expected) && "sleep".equals(payload.waitKind()));
        if (expected.isEmpty() || !matches || payload.waiterId().isBlank()) {
            throw new JournalException("invalid wait");
        }
        if ("child".equals(expected) && !current.childRunId().equals(payload.waiterId())) {
            throw new JournalException("child waiter mismatch");
        }
        return new StepResult(
                StepState.WAITING, current.descriptor(), current.inputDigest(), current.input(),
                current.idempotencyKey(), current.attempt(), null, current.error(),
                payload.waitKind(), payload.waiterId(), current.childRunId(), "",
                current.startedAt(), null);
    }

    /**
     * A {@code STEP_RESUMED}: the wait is over and the resolution becomes the step's output. An
     * executor may also resolve a signal wait that has not started waiting: a signal that is
     * already in the inbox is consumed in the intent transaction itself.
     */
    public static StepResult resumed(Payloads.Resumed payload, StepResult current, Instant at,
            boolean fromExecutor) {
        if (current == null || payload.resolution() == null) {
            throw new JournalException("no matching wait or missing resolution");
        }
        boolean directSignal = fromExecutor
                && current.state() == StepState.SCHEDULED
                && current.descriptor().kind() == StepKind.SIGNAL_WAIT;
        boolean normalWait = current.state() == StepState.WAITING
                && !"retry".equals(current.waitKind()) && !"retry_ready".equals(current.waitKind());
        if (!directSignal && !normalWait) {
            throw new JournalException("no matching wait or missing resolution");
        }
        return finish(current, payload.resolution().text(), at);
    }

    /** A {@code CHILD_STARTED}: the sub-agent step learns the id of the child created for it. */
    public static StepResult childStarted(Payloads.Child payload, StepResult current) {
        if (current == null || current.state() != StepState.SCHEDULED
                || current.descriptor().kind() != StepKind.SUB_AGENT
                || !current.childRunId().isEmpty() || payload.childRunId().isBlank()) {
            throw new JournalException("invalid child start");
        }
        return new StepResult(
                current.state(), current.descriptor(), current.inputDigest(), current.input(),
                current.idempotencyKey(), current.attempt(), null, null, "", "",
                payload.childRunId(), "", current.startedAt(), null);
    }

    /** A retry timer fired: the step is ready for the intent of its next attempt. */
    public static StepResult retryReady(StepResult current, String timerId) {
        if (current.state() != StepState.WAITING || !"retry".equals(current.waitKind())
                || !current.waiterId().equals(timerId)) {
            throw new JournalException("no matching retry timer");
        }
        return new StepResult(
                current.state(), current.descriptor(), current.inputDigest(), current.input(),
                current.idempotencyKey(), current.attempt(), null, current.error(),
                "retry_ready", current.waiterId(), current.childRunId(), "",
                current.startedAt(), null);
    }

    /** A {@code PATCH_MARKER}: a step of its own that is recorded and decided in one event. */
    public static StepResult patched(Payloads.Patch payload, String runId, int stepSeq, Instant at) {
        if (payload.patchId().isBlank() || payload.value() == null) {
            throw new JournalException("invalid patch marker");
        }
        StepResult scheduled = StepResult.scheduled(
                Descriptor.patch(), "", null, runId + "/" + stepSeq, 1, at);
        StepResult done = finish(scheduled, payload.value() ? "true" : "false", at);
        return new StepResult(
                done.state(), done.descriptor(), done.inputDigest(), done.input(), done.idempotencyKey(),
                done.attempt(), done.output(), null, "", "", "", payload.patchId(),
                done.startedAt(), done.finishedAt());
    }

    // ---- fold-only checks --------------------------------------------------------------------------------

    private static StepResult fireTimer(Event event, StepResult current) {
        Payloads.Timer payload = payload(event, Payloads.Timer.class);
        if (current == null || payload.timerId().isBlank() || payload.fireAt() == null) {
            throw new JournalException("invalid timer");
        }
        return switch (payload.kind()) {
            case "sleep", "wait_timeout", "approval_deadline" -> null; // STEP_RESUMED carries it
            case "retry" -> retryReady(current, payload.timerId());
            default -> throw new JournalException("unknown timer kind \"" + payload.kind() + "\"");
        };
    }

    /** Run-level events add no step row, but a corrupt payload must still be rejected. */
    private static void checkRunEvent(Event event, long epoch) {
        switch (event.type()) {
            case RUN_STARTED -> {
                Payloads.Started payload = payload(event, Payloads.Started.class);
                if (epoch != 0 || payload.agentType().isBlank() || payload.agentVersion().isBlank()) {
                    throw new JournalException("invalid run start");
                }
            }
            case RUN_RECOVERED -> {
                Payloads.Recovered payload = payload(event, Payloads.Recovered.class);
                if (epoch == 0 || payload.fromEpoch() != epoch
                        || payload.toEpoch() != event.writerEpoch() || payload.toEpoch() <= epoch) {
                    throw new JournalException("invalid recovery epochs");
                }
            }
            case SIGNAL_RECEIVED -> {
                Payloads.Signal payload = payload(event, Payloads.Signal.class);
                if (payload.signalId().isBlank() || payload.name().isBlank() || payload.payload() == null) {
                    throw new JournalException("invalid signal");
                }
            }
            case APPROVAL_RESOLVED -> {
                Payloads.Approval payload = payload(event, Payloads.Approval.class);
                if (payload.approvalId().isBlank() || payload.outcome().isBlank() || payload.actor().isBlank()) {
                    throw new JournalException("invalid approval");
                }
            }
            case RUN_COMPLETED -> {
                if (payload(event, Payloads.Completed.class).output() == null) {
                    throw new JournalException("missing run output");
                }
            }
            case RUN_FAILED -> payload(event, Payloads.RunFailed.class);
            case RUN_CONTINUED -> {
                if (payload(event, Payloads.Continued.class).successorRunId().isBlank()) {
                    throw new JournalException("missing successor");
                }
            }
            case RUN_CANCEL_REQUESTED -> {
                if (payload(event, Payloads.CancelRequested.class).actor().isBlank()) {
                    throw new JournalException("missing cancel actor");
                }
            }
            case RUN_CANCELLED -> payload(event, Payloads.Cancelled.class);
            default -> throw new JournalException("unhandled run event");
        }
    }

    private static <T> T payload(Event event, Class<T> type) {
        return Json.decode(event.payload(), type);
    }

    private static StepResult finish(StepResult current, String output, Instant at) {
        return new StepResult(
                StepState.SUCCEEDED, current.descriptor(), current.inputDigest(), current.input(),
                current.idempotencyKey(), current.attempt(), output, null, "", "",
                current.childRunId(), current.patchId(), current.startedAt(),
                at.truncatedTo(ChronoUnit.MILLIS));
    }

    private static JournalException failure(Event event, String message) {
        return new JournalException("event " + event.seq() + " (" + event.type() + "): " + message);
    }
}
