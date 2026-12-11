package io.github.shangxinxiaolin.spool.store.wait.approval;

/** What an approval step returns once it is resolved. */
public enum ApprovalOutcome {
    APPROVED("Approved"),
    REJECTED("Rejected"),
    EXPIRED("Expired"),
    CANCELLED("Cancelled");

    private final String wire;

    ApprovalOutcome(String wire) {
        this.wire = wire;
    }

    /** Value recorded in {@code APPROVAL_RESOLVED.outcome}. */
    public String wire() {
        return wire;
    }

    public static ApprovalOutcome fromWire(String wire) {
        for (ApprovalOutcome outcome : values()) {
            if (outcome.wire.equals(wire)) {
                return outcome;
            }
        }
        throw new IllegalArgumentException("unknown approval outcome: " + wire);
    }
}
