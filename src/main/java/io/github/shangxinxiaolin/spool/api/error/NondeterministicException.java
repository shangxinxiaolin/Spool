package io.github.shangxinxiaolin.spool.api.error;

/** On replay the step kind, name or count did not match what was recorded. Never retried. */
public final class NondeterministicException extends StepException {

    @java.io.Serial
    private static final long serialVersionUID = 1L;

    public NondeterministicException(String code, String message) {
        super(ErrorKind.NONDETERMINISTIC, code, message);
    }
}
