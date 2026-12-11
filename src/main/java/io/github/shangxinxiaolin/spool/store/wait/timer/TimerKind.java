package io.github.shangxinxiaolin.spool.store.wait.timer;

/** Why a timer exists; decides what happens when it fires. Stored as its wire value. */
public enum TimerKind {
    SLEEP("sleep"),
    WAIT_TIMEOUT("wait_timeout"),
    APPROVAL_DEADLINE("approval_deadline"),
    RETRY("retry");

    private final String wire;

    TimerKind(String wire) {
        this.wire = wire;
    }

    /** Value stored in {@code timers.kind}. */
    public String wire() {
        return wire;
    }

    public static TimerKind fromWire(String wire) {
        for (TimerKind kind : values()) {
            if (kind.wire.equals(wire)) {
                return kind;
            }
        }
        throw new IllegalArgumentException("unknown timer kind: " + wire);
    }
}
