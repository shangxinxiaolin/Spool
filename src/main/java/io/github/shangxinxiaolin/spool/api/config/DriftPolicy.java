package io.github.shangxinxiaolin.spool.api.config;

import java.util.List;

/**
 * What a fingerprint mismatch does on replay. Kind or name mismatches are never governed by this;
 * they are nondeterminism. See the design, section 5.5.
 */
public record DriftPolicy(Mode mode, List<String> allow) {

    /** Fail the run with {@code Drift}. */
    public static final DriftPolicy FAIL = new DriftPolicy(Mode.FAIL, List.of());

    public enum Mode {
        /** End the run as {@code FAILED} with kind {@code Drift}. */
        FAIL,
        /** Record a metric and replay the recorded output. */
        WARN,
        /** Replay the recorded output when the name matches one of the globs. */
        ALLOW
    }

    public DriftPolicy {
        if (mode == null) {
            throw new IllegalArgumentException("drift mode is required");
        }
        allow = allow == null ? List.of() : List.copyOf(allow);
    }
}
