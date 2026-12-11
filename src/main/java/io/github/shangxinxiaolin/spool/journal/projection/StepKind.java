package io.github.shangxinxiaolin.spool.journal.projection;

/**
 * The eight step kinds. Execution kinds run a handler; waiting kinds block until a resolution
 * is recorded and never enter {@code failed}. See the design, section 6.2.
 */
public enum StepKind {
    LLM,
    TOOL,
    EFFECT,
    SUB_AGENT,
    TIMER,
    SIGNAL_WAIT,
    APPROVAL;

    /** Waiting kinds suspend the run; {@code SUB_AGENT} waits too, but it does create a child run. */
    public boolean isWaiting() {
        return switch (this) {
            case TIMER, SIGNAL_WAIT, APPROVAL, SUB_AGENT -> true;
            default -> false;
        };
    }

    /**
     * The {@code wait_kind} a {@code STEP_WAITING} event must carry for this kind.
     * Empty for execution kinds. {@code TIMER} accepts both {@code timer} and {@code sleep}.
     */
    public String waitKind() {
        return switch (this) {
            case TIMER -> "timer";
            case SIGNAL_WAIT -> "signal";
            case APPROVAL -> "approval";
            case SUB_AGENT -> "child";
            default -> "";
        };
    }
}
