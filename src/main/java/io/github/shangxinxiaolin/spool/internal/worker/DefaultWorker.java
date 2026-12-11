package io.github.shangxinxiaolin.spool.internal.worker;

import io.github.shangxinxiaolin.spool.api.control.Worker;
import io.github.shangxinxiaolin.spool.internal.sched.WorkerLoop;

import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * A worker bound to the thread that calls {@link #run()}. The loops start with that call, not
 * with the object: nothing claims runs before the embedding application says so.
 */
public final class DefaultWorker implements Worker {

    private final WorkerLoop loop;
    private final CountDownLatch done = new CountDownLatch(1);
    private final AtomicBoolean started = new AtomicBoolean();

    public DefaultWorker(WorkerLoop loop) {
        this.loop = loop;
    }

    /**
     * {@inheritDoc}
     *
     * <p>A second call does not start the loops again; it waits for the first run to finish.
     */
    @Override
    public void run() {
        if (Thread.currentThread().isVirtual()) {
            // the loops execute SQL directly, and a JDBC call pins a virtual thread's carrier
            throw new IllegalStateException("a worker must run on a platform thread");
        }
        if (started.compareAndSet(false, true)) {
            try {
                loop.run();
            } finally {
                done.countDown();
            }
            return;
        }
        boolean interrupted = false;
        while (true) {
            try {
                done.await();
                break;
            } catch (InterruptedException e) {
                // waiting for a worker to drain is not abandoned because the waiter was interrupted
                interrupted = true;
            }
        }
        if (interrupted) {
            Thread.currentThread().interrupt();
        }
    }

    @Override
    public void close() {
        loop.close();
    }

    @Override
    public boolean isTerminated() {
        return loop.isTerminated();
    }

    /** Whether {@link #run()} has started the loops. A worker that never ran has nothing to drain. */
    public boolean hasStarted() {
        return started.get();
    }

    /** Waits up to {@code bound} for a worker that has started to stop and drain. */
    public void awaitTermination(Duration bound) {
        Duration longest = Duration.ofNanos(Long.MAX_VALUE);
        long nanos = bound.compareTo(longest) >= 0 ? Long.MAX_VALUE : Math.max(0, bound.toNanos());
        try {
            done.await(nanos, TimeUnit.NANOSECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    /** How long the worker waits for its executing runs before it interrupts them. */
    public Duration drainTimeout() {
        return loop.drainTimeout();
    }
}
