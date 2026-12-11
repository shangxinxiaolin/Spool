package io.github.shangxinxiaolin.spool.store.error;

/** A storage operation failed for a reason other than a missing run or a lost lease. */
public class StoreException extends RuntimeException {

    @java.io.Serial
    private static final long serialVersionUID = 1L;

    public StoreException(String message) {
        super(message);
    }

    public StoreException(String message, Throwable cause) {
        super(message, cause);
    }
}
