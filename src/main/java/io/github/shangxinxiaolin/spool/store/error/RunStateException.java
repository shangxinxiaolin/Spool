package io.github.shangxinxiaolin.spool.store.error;

/** The run exists but is in a state that does not allow the operation, such as a terminal run. */
public final class RunStateException extends StoreException {

    @java.io.Serial
    private static final long serialVersionUID = 1L;

    public RunStateException(String message) {
        super(message);
    }
}
