package io.github.shangxinxiaolin.spool.journal.event;

/**
 * The seventeen append-only event names fixed by the design, section 5.2.
 * Names are the protocol and must not be renamed.
 */
public enum EventType {
    RUN_STARTED,
    RUN_RECOVERED,
    STEP_SCHEDULED,
    STEP_COMPLETED,
    STEP_FAILED,
    STEP_WAITING,
    STEP_RESUMED,
    SIGNAL_RECEIVED,
    TIMER_FIRED,
    APPROVAL_RESOLVED,
    CHILD_STARTED,
    PATCH_MARKER,
    RUN_COMPLETED,
    RUN_FAILED,
    RUN_CANCEL_REQUESTED,
    RUN_CANCELLED,
    RUN_CONTINUED;

    /** Step-scoped events carry a positive {@code step_seq}; run-scoped events do not. */
    public boolean isStepScoped() {
        return switch (this) {
            case STEP_SCHEDULED, STEP_COMPLETED, STEP_FAILED, STEP_WAITING, STEP_RESUMED,
                    TIMER_FIRED, CHILD_STARTED, PATCH_MARKER -> true;
            default -> false;
        };
    }

    /** Control-plane and scanner events are recorded with {@code writer_epoch = 0}. */
    public boolean requiresZeroEpoch() {
        return switch (this) {
            case TIMER_FIRED, SIGNAL_RECEIVED, APPROVAL_RESOLVED, RUN_CANCEL_REQUESTED -> true;
            default -> false;
        };
    }

    /** Terminal events freeze the projection. Anything appended after one is corrupt history. */
    public boolean isTerminal() {
        return switch (this) {
            case RUN_COMPLETED, RUN_FAILED, RUN_CANCELLED, RUN_CONTINUED -> true;
            default -> false;
        };
    }
}
