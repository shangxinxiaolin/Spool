package io.github.shangxinxiaolin.spool.api.error;

/**
 * The eight error kinds of the design, section 6.4. Only {@link #TRANSIENT} and {@link #TIMEOUT}
 * are retried by default, and a non-idempotent tool does not retry {@link #TIMEOUT}.
 */
public enum ErrorKind {
    TRANSIENT("Transient"),
    PERMANENT("Permanent"),
    VALIDATION("Validation"),
    TIMEOUT("Timeout"),
    CANCELLED("Cancelled"),
    NONDETERMINISTIC("Nondeterministic"),
    DRIFT("Drift"),
    OUTCOME_UNKNOWN("OutcomeUnknown");

    private final String wire;

    ErrorKind(String wire) {
        this.wire = wire;
    }

    /** Value stored in {@code error.kind}. */
    public String wire() {
        return wire;
    }

    /** Whether a retry can ever help. Idempotency narrows this further for {@link #TIMEOUT}. */
    public boolean retryable() {
        return this == TRANSIENT || this == TIMEOUT;
    }
}
