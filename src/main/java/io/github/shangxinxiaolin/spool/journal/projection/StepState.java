package io.github.shangxinxiaolin.spool.journal.projection;

/**
 * Projection state of one step. {@code scheduled} means an attempt has an intent and no receipt;
 * {@code waiting} means the next attempt has not started. See the design, section 4.4.
 */
public enum StepState {
    SCHEDULED("scheduled"),
    WAITING("waiting"),
    SUCCEEDED("succeeded"),
    FAILED("failed");

    private final String wire;

    StepState(String wire) {
        this.wire = wire;
    }

    /** Value stored in {@code step_results.state}. */
    public String wire() {
        return wire;
    }

    public static StepState fromWire(String wire) {
        for (StepState state : values()) {
            if (state.wire.equals(wire)) {
                return state;
            }
        }
        throw new IllegalArgumentException("unknown step state: " + wire);
    }
}
