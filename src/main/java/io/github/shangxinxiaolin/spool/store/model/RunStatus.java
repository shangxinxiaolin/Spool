package io.github.shangxinxiaolin.spool.store.model;

/**
 * {@code runs.status}. The four terminal states have no outgoing edge. See the design, section 4.3.
 */
public enum RunStatus {
    PENDING,
    RUNNING,
    SUSPENDED,
    COMPLETED,
    FAILED,
    CANCELLED,
    CONTINUED;

    public boolean isTerminal() {
        return switch (this) {
            case COMPLETED, FAILED, CANCELLED, CONTINUED -> true;
            default -> false;
        };
    }
}
