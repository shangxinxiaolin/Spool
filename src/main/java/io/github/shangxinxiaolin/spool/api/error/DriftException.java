package io.github.shangxinxiaolin.spool.api.error;

/**
 * The fingerprint of a replayed step differs from the recorded one and the drift policy is
 * {@code FAIL}: the code took the same path but the step's contract changed.
 */
public final class DriftException extends StepException {

    @java.io.Serial
    private static final long serialVersionUID = 1L;

    private final int stepSeq;
    private final String stepName;
    private final String recordedFingerprint;
    private final String currentFingerprint;

    public DriftException(int stepSeq, String stepName, String recordedFingerprint, String currentFingerprint) {
        super(ErrorKind.DRIFT, ErrorCodes.FINGERPRINT_MISMATCH,
                "step " + stepSeq + " (" + stepName + ") drifted: recorded " + recordedFingerprint
                        + ", now " + currentFingerprint);
        this.stepSeq = stepSeq;
        this.stepName = stepName;
        this.recordedFingerprint = recordedFingerprint;
        this.currentFingerprint = currentFingerprint;
    }

    public int stepSeq() {
        return stepSeq;
    }

    public String stepName() {
        return stepName;
    }

    public String recordedFingerprint() {
        return recordedFingerprint;
    }

    public String currentFingerprint() {
        return currentFingerprint;
    }
}
