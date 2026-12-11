package io.github.shangxinxiaolin.spool.store.wait.approval;

/** Lifecycle of an approval row. A decided approval never changes again. */
public enum ApprovalState {
    PENDING("pending"),
    APPROVED("approved"),
    REJECTED("rejected"),
    EXPIRED("expired"),
    CANCELLED("cancelled");

    private final String wire;

    ApprovalState(String wire) {
        this.wire = wire;
    }

    /** Value stored in {@code approvals.state}. */
    public String wire() {
        return wire;
    }

    public static ApprovalState fromWire(String wire) {
        for (ApprovalState state : values()) {
            if (state.wire.equals(wire)) {
                return state;
            }
        }
        throw new IllegalArgumentException("unknown approval state: " + wire);
    }

    /** The state that records the given outcome. */
    public static ApprovalState of(ApprovalOutcome outcome) {
        return switch (outcome) {
            case APPROVED -> APPROVED;
            case REJECTED -> REJECTED;
            case EXPIRED -> EXPIRED;
            case CANCELLED -> CANCELLED;
        };
    }
}
