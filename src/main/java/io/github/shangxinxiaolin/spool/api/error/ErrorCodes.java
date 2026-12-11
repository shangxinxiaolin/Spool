package io.github.shangxinxiaolin.spool.api.error;

/**
 * Stable {@code code} values recorded in {@code STEP_FAILED} and {@code RUN_FAILED}. Agent code may
 * branch on them: unlike a handler's own exception class, the kind and code survive a replay.
 */
public final class ErrorCodes {

    /** A wait was created but the function returned normally instead of propagating the suspend. */
    public static final String SUSPEND_SWALLOWED = "suspend_swallowed";
    /** {@code maxSteps} or {@code maxTokens} was exhausted. */
    public static final String BUDGET_EXCEEDED = "budget_exceeded";
    /** A child run called {@code continueAsNew}. */
    public static final String CONTINUE_AS_NEW_IN_CHILD = "continue_as_new_in_child";
    /** A serialized payload exceeded {@code maxPayloadBytes}. */
    public static final String PAYLOAD_TOO_LARGE = "payload_too_large";
    /** An intent is recorded but the receipt is missing and the step is not safe to retry. */
    public static final String OUTCOME_UNKNOWN = "outcome_unknown";
    /** A wait with a timeout expired before it was resolved. */
    public static final String WAIT_TIMEOUT = "wait_timeout";
    /** A handler threw an exception that carries no kind. */
    public static final String UNHANDLED = "unhandled";
    /** A handler threw an {@code Error}; the class name is appended after a dot. */
    public static final String ERROR = "error";
    /** A handler was interrupted while neither cancelled nor timed out. */
    public static final String INTERRUPTED = "interrupted";
    /** The recorded step has a different kind than the call. */
    public static final String KIND_MISMATCH = "kind_mismatch";
    /** The recorded step has a different name than the call. */
    public static final String NAME_MISMATCH = "name_mismatch";
    /** The input of a replayed step differs from the one its intent recorded. */
    public static final String INPUT_MISMATCH = "input_mismatch";
    /** The function returned after fewer step calls than were recorded. */
    public static final String STEP_COUNT = "step_count";
    /** The contract fingerprint of a replayed step changed and the policy is {@code FAIL}. */
    public static final String FINGERPRINT_MISMATCH = "fingerprint_mismatch";
    /** A run-level deadline expired. */
    public static final String RUN_TIMEOUT = "run_timeout";
    /** A handler exceeded its step timeout. */
    public static final String STEP_TIMEOUT = "step_timeout";
    /** A child run ended before producing a result the parent could use. */
    public static final String CHILD_FAILED = "child_failed";
    /** A required approval was not granted: the code names the outcome, e.g. {@code approval_rejected}. */
    public static final String APPROVAL_PREFIX = "approval_";
    /** An input failed validation before anything was written. */
    public static final String INVALID_ARGUMENT = "invalid_argument";

    private ErrorCodes() {
    }
}
