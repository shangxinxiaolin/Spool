package io.github.shangxinxiaolin.spool.store.error;

/**
 * A fenced write was rejected because the epoch, owner, status or lease no longer matches.
 * The caller must stop the run; this is not an error the agent function handles. See rule F1.
 */
public final class LeaseLostException extends StoreException {

    @java.io.Serial
    private static final long serialVersionUID = 1L;

    public LeaseLostException(String runId) {
        super("lease lost for run " + runId);
    }
}
