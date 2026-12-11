package io.github.shangxinxiaolin.spool.internal.executor.support;

import io.github.shangxinxiaolin.spool.api.error.ErrorCodes;
import io.github.shangxinxiaolin.spool.api.error.ErrorKind;
import io.github.shangxinxiaolin.spool.api.error.NondeterministicException;
import io.github.shangxinxiaolin.spool.api.error.OutcomeUnknownException;
import io.github.shangxinxiaolin.spool.api.error.PayloadTooLargeException;
import io.github.shangxinxiaolin.spool.api.error.StepException;
import io.github.shangxinxiaolin.spool.api.error.ValidationException;
import io.github.shangxinxiaolin.spool.journal.payload.RecordedError;

/**
 * Turning failures into what the journal records and back. Only the kind, the code and the message
 * survive a replay, so a rebuilt error is one of the runtime's own subclasses: {@code instanceof}
 * on those stays valid across replays, while a handler's own exception type does not.
 */
public final class Errors {

    private Errors() {
    }

    /** The recorded form of a step exception. */
    public static RecordedError of(StepException e) {
        return new RecordedError(e.kind().wire(), e.code(), String.valueOf(e.getMessage()));
    }

    /** A handler failure that carries no kind: a bug or a business error, never retried. */
    public static RecordedError unhandled(Throwable t) {
        return new RecordedError(ErrorKind.PERMANENT.wire(), ErrorCodes.UNHANDLED, describe(t));
    }

    /** A handler that threw an {@code Error}. */
    public static RecordedError ofError(Throwable t) {
        return new RecordedError(ErrorKind.PERMANENT.wire(),
                ErrorCodes.ERROR + "." + t.getClass().getSimpleName(), describe(t));
    }

    /** A step or wait that ran out of time. */
    public static RecordedError timeout(String code, String message) {
        return new RecordedError(ErrorKind.TIMEOUT.wire(), code, message);
    }

    /** A handler interrupted while neither cancelled nor timed out; worth another attempt. */
    public static RecordedError interrupted(String message) {
        return new RecordedError(ErrorKind.TRANSIENT.wire(), ErrorCodes.INTERRUPTED, message);
    }

    public static RecordedError nondeterministic(String code, String message) {
        return new RecordedError(ErrorKind.NONDETERMINISTIC.wire(), code, message);
    }

    public static RecordedError validation(String code, String message) {
        return new RecordedError(ErrorKind.VALIDATION.wire(), code, message);
    }

    /**
     * Rebuilds the exception a step raises on replay from what was recorded. The size fields of a
     * rebuilt {@link PayloadTooLargeException} are zero: only its type is guaranteed to be the same.
     */
    public static StepException toException(RecordedError error, int stepSeq, String stepName) {
        String message = error.message();
        ErrorKind kind = kindOf(error);
        return switch (kind) {
            case OUTCOME_UNKNOWN -> new OutcomeUnknownException(stepSeq, stepName);
            case NONDETERMINISTIC -> new NondeterministicException(error.code(), message);
            case VALIDATION -> ErrorCodes.PAYLOAD_TOO_LARGE.equals(error.code())
                    ? new PayloadTooLargeException(0, 0)
                    : new ValidationException(error.code(), message);
            default -> new StepException(kind, error.code(), message);
        };
    }

    /** Whether another attempt can help: transient faults and timeouts. */
    public static boolean retryable(RecordedError error) {
        ErrorKind kind = kindOf(error);
        return kind == ErrorKind.TRANSIENT || kind == ErrorKind.TIMEOUT;
    }

    /** The kind of a recorded error; one this build does not know counts as permanent. */
    public static ErrorKind kindOf(RecordedError error) {
        for (ErrorKind kind : ErrorKind.values()) {
            if (kind.wire().equals(error.kind())) {
                return kind;
            }
        }
        return ErrorKind.PERMANENT;
    }

    private static String describe(Throwable t) {
        String message = t.getMessage();
        return t.getClass().getName() + (message == null || message.isBlank() ? "" : ": " + message);
    }
}
