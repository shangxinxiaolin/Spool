package io.github.shangxinxiaolin.spool.api.error;

/** An input or output failed validation, or a hard budget was exhausted. Never retried. */
public class ValidationException extends StepException {

    @java.io.Serial
    private static final long serialVersionUID = 1L;

    public ValidationException(String code, String message) {
        super(ErrorKind.VALIDATION, code, message);
    }
}
