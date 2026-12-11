package io.github.shangxinxiaolin.spool.journal.codec;

/**
 * A history that cannot be folded. The message names the offending event so a corrupt log can be
 * located; folding never returns a partial projection alongside an error.
 */
public final class JournalException extends IllegalArgumentException {

    @java.io.Serial
    private static final long serialVersionUID = 1L;

    public JournalException(String message) {
        super(message);
    }
}
