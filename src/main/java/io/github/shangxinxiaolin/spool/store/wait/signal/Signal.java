package io.github.shangxinxiaolin.spool.store.wait.signal;

/**
 * A named message delivered to a run. Re-sending the same signal must reuse {@code id}; the
 * primary key {@code (run_id, signal_id)} is what makes delivery deduplicate.
 */
public record Signal(String id, String name, String payload) {
}
