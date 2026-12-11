package io.github.shangxinxiaolin.spool.api.error;

/**
 * The step's intent is recorded but its receipt is missing, and the step is not safe to retry.
 * The external call may or may not have taken effect; reconcile with read-only steps before deciding.
 */
public final class OutcomeUnknownException extends StepException {

    @java.io.Serial
    private static final long serialVersionUID = 1L;

    private final int stepSeq;
    private final String stepName;

    public OutcomeUnknownException(int stepSeq, String stepName) {
        super(ErrorKind.OUTCOME_UNKNOWN, ErrorCodes.OUTCOME_UNKNOWN,
                "outcome of step " + stepSeq + " (" + stepName + ") is unknown: intent recorded, receipt missing");
        this.stepSeq = stepSeq;
        this.stepName = stepName;
    }

    public int stepSeq() {
        return stepSeq;
    }

    public String stepName() {
        return stepName;
    }
}
