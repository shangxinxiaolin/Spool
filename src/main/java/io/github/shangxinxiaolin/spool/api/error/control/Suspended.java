package io.github.shangxinxiaolin.spool.api.error.control;

/**
 * The run is durably suspended and the executing fragment must end. The wait that caused it has
 * already been committed in the same transaction that put the run into {@code SUSPENDED}.
 */
public final class Suspended extends ControlSignal {

    @java.io.Serial
    private static final long serialVersionUID = 1L;

    /** Step that has no resolution yet, or {@code -1} when the signal was raised outside a step. */
    private final int stepSeq;

    public Suspended(String runId, int stepSeq) {
        super("suspended", runId);
        this.stepSeq = stepSeq;
    }

    @Override
    public String kind() {
        return "suspended";
    }

    public int stepSeq() {
        return stepSeq;
    }
}
