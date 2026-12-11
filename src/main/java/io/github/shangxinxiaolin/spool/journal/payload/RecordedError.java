package io.github.shangxinxiaolin.spool.journal.payload;

/**
 * The {@code error{kind, code, message}} object stored in {@code STEP_FAILED} and {@code RUN_FAILED}.
 * {@code kind} is one of the eight error kinds in the design, section 6.4.
 */
public record RecordedError(String kind, String code, String message) {

    public RecordedError {
        if (kind == null || kind.isBlank()) {
            throw new IllegalArgumentException("error kind is required");
        }
        code = code == null ? "" : code;
        message = message == null ? "" : message;
    }
}
