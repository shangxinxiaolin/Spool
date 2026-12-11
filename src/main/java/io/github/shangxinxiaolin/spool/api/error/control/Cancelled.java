package io.github.shangxinxiaolin.spool.api.error.control;

/**
 * A cancel was requested. Every later step call raises this and the run ends {@code CANCELLED}.
 */
public final class Cancelled extends ControlSignal {

    @java.io.Serial
    private static final long serialVersionUID = 1L;

    public Cancelled(String runId) {
        super("cancelled", runId);
    }

    @Override
    public String kind() {
        return "cancelled";
    }
}
