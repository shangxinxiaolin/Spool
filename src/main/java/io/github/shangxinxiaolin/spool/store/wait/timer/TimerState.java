package io.github.shangxinxiaolin.spool.store.wait.timer;

/** Lifecycle of a timer row. Only {@code pending} timers are ever fired. */
public enum TimerState {
    PENDING("pending"),
    FIRED("fired"),
    CANCELLED("cancelled");

    private final String wire;

    TimerState(String wire) {
        this.wire = wire;
    }

    /** Value stored in {@code timers.state}. */
    public String wire() {
        return wire;
    }

    public static TimerState fromWire(String wire) {
        for (TimerState state : values()) {
            if (state.wire.equals(wire)) {
                return state;
            }
        }
        throw new IllegalArgumentException("unknown timer state: " + wire);
    }
}
