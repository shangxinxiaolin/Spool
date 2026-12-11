package io.github.shangxinxiaolin.spool.api.error.control;

/**
 * {@code continueAsNew} was requested. Only a top-level run may raise it; the executor creates the
 * successor run and ends the current one {@code CONTINUED} in one transaction.
 */
public final class ContinueAsNew extends ControlSignal {

    @java.io.Serial
    private static final long serialVersionUID = 1L;

    private final String newInput;

    public ContinueAsNew(String runId, String newInput) {
        super("continue-as-new", runId);
        this.newInput = newInput;
    }

    @Override
    public String kind() {
        return "continue-as-new";
    }

    /** JSON text that becomes the successor run's input. */
    public String newInput() {
        return newInput;
    }
}
