package io.github.shangxinxiaolin.spool.api.error.control;

/**
 * The control sentinels {@link Suspended}, {@link Cancelled} and {@link ContinueAsNew}. They are not
 * failures: agent code must let them propagate. They extend {@link Error} rather than
 * {@code RuntimeException} so that {@code catch (Exception e)} cannot swallow them, and they carry no
 * stack trace because unwinding is their normal use.
 */
public sealed abstract class ControlSignal extends Error permits Suspended, Cancelled, ContinueAsNew {

    @java.io.Serial
    private static final long serialVersionUID = 1L;

    private final String runId;

    ControlSignal(String kind, String runId) {
        super(kind + " [" + runId + "]", null, false, false);
        this.runId = runId;
    }

    /** The run this signal belongs to. */
    public final String runId() {
        return runId;
    }

    /** Wire name of the control flow, for logs and diagnostics. */
    public abstract String kind();
}
