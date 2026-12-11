package io.github.shangxinxiaolin.spool.store.error;

/** {@code Store.getRun} found no row for the given id. */
public final class RunNotFoundException extends StoreException {

    @java.io.Serial
    private static final long serialVersionUID = 1L;

    public RunNotFoundException(String runId) {
        super("run not found: " + runId);
    }
}
