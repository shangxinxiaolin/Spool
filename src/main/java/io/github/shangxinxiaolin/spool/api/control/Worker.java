package io.github.shangxinxiaolin.spool.api.control;

/**
 * A worker's claim loop, heartbeat and scanners. A worker claims only the agent versions registered
 * on its runtime, so registration must be complete before it runs.
 *
 * <p>{@link #run()} runs the loops on the calling thread, which must be a platform thread, and
 * blocks until the worker has stopped and drained. It does not return by itself: something else
 * calls {@link #close()} to ask for that, from another thread. An embedding application starts a
 * worker on a thread of its own and joins it after closing it.
 */
public interface Worker extends AutoCloseable {

    /** Runs the worker on the calling thread until it is closed and drained. */
    void run();

    /** Asks the worker to stop claiming and returns at once; the thread in {@link #run()} drains and returns. */
    @Override
    void close();

    /** Whether {@link #run()} has returned. */
    boolean isTerminated();
}
