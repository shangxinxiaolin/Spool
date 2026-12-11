package io.github.shangxinxiaolin.spool.journal.payload;

import io.github.shangxinxiaolin.spool.journal.codec.RawJson;
import io.github.shangxinxiaolin.spool.journal.projection.Descriptor;
import io.github.shangxinxiaolin.spool.journal.projection.StepKind;

import java.time.Instant;
import java.util.List;

/**
 * Typed payloads of the seventeen events. Field names match the JSON keys of the protocol, so a
 * history written here folds the same way as one written by the Go prototype. Fields holding a JSON
 * value use {@link RawJson} and appear verbatim on the wire; optional fields that are {@code null}
 * are left out.
 */
public final class Payloads {

    private Payloads() {
    }

    /** {@code RUN_STARTED}. */
    public record Started(String agentType, String agentVersion) {
    }

    /** {@code RUN_RECOVERED}. */
    public record Recovered(long fromEpoch, long toEpoch, String previousOwner) {
    }

    /**
     * {@code STEP_SCHEDULED}, the intent. {@code kind}, {@code name} and {@code fingerprint} are
     * top-level keys, as in the Go prototype. {@code input} is present only when recording full step
     * input is enabled.
     */
    public record Scheduled(
            String kind,
            String name,
            String fingerprint,
            String inputDigest,
            RawJson input,
            String idempotencyKey,
            int attempt) {

        public Scheduled {
            if (kind == null) {
                throw new IllegalArgumentException("step kind is required");
            }
            // refuses a kind this build does not know; the fields are not set yet, so the check
            // works on the parameter rather than through an accessor
            StepKind.valueOf(kind);
        }

        public static Scheduled of(Descriptor descriptor, String inputDigest, RawJson input,
                String idempotencyKey, int attempt) {
            return new Scheduled(descriptor.kind().name(), descriptor.name(), descriptor.fingerprint(),
                    inputDigest, input, idempotencyKey, attempt);
        }

        public Descriptor descriptor() {
            return new Descriptor(StepKind.valueOf(kind), name, fingerprint);
        }
    }

    /** {@code STEP_COMPLETED} and the output of {@code RUN_COMPLETED}. */
    public record Completed(RawJson output) {
    }

    /** {@code RUN_FAILED}. */
    public record RunFailed(RecordedError error) {
    }

    /**
     * One failed attempt. {@code nextAttemptAt == null} makes the step terminally failed; otherwise
     * the step waits on the {@code retry} timer named by {@code timerId}.
     */
    public record Failed(RecordedError error, int attempt, Instant nextAttemptAt, String timerId) {
    }

    /** {@code STEP_WAITING}. */
    public record Waiting(String waitKind, String waiterId, Instant deadlineAt) {
    }

    /** Resolution of a wait: signal payload, timer, approval decision or child-run result. */
    public record Resumed(RawJson resolution) {
    }

    /** {@code SIGNAL_RECEIVED}. */
    public record Signal(String signalId, String name, RawJson payload) {
    }

    /**
     * The resolution of a wait that a signal ended. The payload sits inside an envelope, so that
     * the step can tell a delivered signal from a timeout whatever the payload's own shape.
     */
    public record SignalDelivered(String signalId, RawJson payload) {
    }

    /** The resolution of a wait that timed out before a signal arrived. */
    public record WaitTimedOut(RecordedError error) {
    }

    /** {@code TIMER_FIRED}. */
    public record Timer(String timerId, String kind, Instant fireAt) {
    }

    /** {@code APPROVAL_RESOLVED}. */
    public record Approval(String approvalId, String outcome, String actor, String reason) {
    }

    /** The request stored with an approval row and shown to the approver. */
    public record ApprovalRequested(String title, String summary, RawJson payload, List<String> approvers) {
    }

    /** How a child run ended, as the parent step receives it. */
    public record ChildResult(String status, RawJson output, RecordedError error) {
    }

    /** {@code CHILD_STARTED}. */
    public record Child(String childRunId) {
    }

    /** {@code PATCH_MARKER}. */
    public record Patch(String patchId, Boolean value) {
    }

    /** {@code RUN_CANCEL_REQUESTED}. */
    public record CancelRequested(String actor, String reason) {
    }

    /** {@code RUN_CANCELLED}. */
    public record Cancelled(String reason) {
    }

    /** {@code RUN_CONTINUED}. */
    public record Continued(String successorRunId) {
    }
}
