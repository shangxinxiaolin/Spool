package io.github.shangxinxiaolin.spool.api.error;

/**
 * A step or run failure carrying the {@code kind} and {@code code} that are recorded in the
 * journal. Agent code branches on those two fields, never on the exception identity, because a
 * replayed error is rebuilt from the log: only the kind, the code and the message survive.
 *
 * <p>The runtime's own subclasses ({@link ValidationException}, {@link NondeterministicException},
 * {@link DriftException}, {@link OutcomeUnknownException}) are rebuilt as the same subclass on
 * replay, so {@code instanceof} is safe for them. It is not safe for a handler's own exception types.
 */
public class StepException extends RuntimeException {

    @java.io.Serial
    private static final long serialVersionUID = 1L;

    private final ErrorKind kind;
    private final String code;

    public StepException(ErrorKind kind, String code, String message) {
        super(message);
        this.kind = requireKind(kind);
        this.code = code == null ? "" : code;
    }

    public StepException(ErrorKind kind, String code, String message, Throwable cause) {
        super(message, cause);
        this.kind = requireKind(kind);
        this.code = code == null ? "" : code;
    }

    public final ErrorKind kind() {
        return kind;
    }

    public final String code() {
        return code;
    }

    private static ErrorKind requireKind(ErrorKind kind) {
        if (kind == null) {
            throw new IllegalArgumentException("error kind is required");
        }
        return kind;
    }
}
