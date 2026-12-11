package io.github.shangxinxiaolin.spool.api.step.parallel;

/**
 * Options of one {@code parallel} block. {@code failFast} cancels the remaining branches after the
 * first failed receipt; {@code concurrency} caps branches running at once, {@code 0} meaning the
 * worker's {@code stepConcurrency}. Neither option enters a fingerprint.
 */
public record ParallelOptions(boolean failFast, int concurrency) {

    public static final ParallelOptions DEFAULTS = new ParallelOptions(true, 0);

    public ParallelOptions {
        if (concurrency < 0) {
            throw new IllegalArgumentException("concurrency must not be negative");
        }
    }

    public static ParallelOptions failFast(boolean failFast) {
        return new ParallelOptions(failFast, 0);
    }

    public static ParallelOptions concurrency(int concurrency) {
        return new ParallelOptions(true, concurrency);
    }
}
