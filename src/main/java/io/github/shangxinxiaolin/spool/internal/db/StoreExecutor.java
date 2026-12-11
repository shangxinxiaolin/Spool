package io.github.shangxinxiaolin.spool.internal.db;

import io.github.shangxinxiaolin.spool.store.Store;
import io.github.shangxinxiaolin.spool.store.error.StoreException;

import java.time.Duration;
import java.util.concurrent.Callable;
import java.util.concurrent.CancellationException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Runs store calls on platform threads so that no JDBC call ever runs on a virtual thread. A JDBC
 * call holds its carrier thread for the whole call (SQLite through JNI, PostgreSQL through its
 * driver), and a worker whose carriers are all held cannot keep up its heartbeats. Callers submit
 * and then park, which frees the carrier; waiting for the store therefore costs a slot, not a
 * thread.
 *
 * <p>Tasks are never cancelled once submitted: a transaction that has begun always runs to its
 * commit or rollback. A caller that is interrupted while waiting stops waiting and gets a
 * {@link CancellationException}; the task itself still finishes.
 *
 * <p>A store call made from inside a store task is refused: on a single-thread executor it would
 * wait for a task that can never run, which is a deadlock the program could not recover from.
 */
public final class StoreExecutor implements AutoCloseable {

    /** Set on a store thread while a task runs; a nested call comes from inside a transaction callback. */
    private static final ThreadLocal<Boolean> IN_TASK = new ThreadLocal<>();

    private final ExecutorService executor;

    private StoreExecutor(int threads, String name) {
        AtomicInteger counter = new AtomicInteger();
        ThreadFactory factory = r -> {
            Thread thread = new Thread(r, name + "-" + counter.incrementAndGet());
            thread.setDaemon(true);
            return thread;
        };
        this.executor = threads == 1
                ? Executors.newSingleThreadExecutor(factory)
                : Executors.newFixedThreadPool(threads, factory);
    }

    /** One platform thread: the right size for SQLite, which serializes everything anyway. */
    public static StoreExecutor single(String name) {
        return new StoreExecutor(threads(1), name);
    }

    /** A fixed pool, one thread per pooled connection. */
    public static StoreExecutor pooled(int threads, String name) {
        return new StoreExecutor(threads(threads), name);
    }

    /** One platform thread per thread the store admits at once: {@link Store#ioParallelism()}. */
    public static StoreExecutor forStore(Store store, String name) {
        int threads = store.ioParallelism();
        return threads == 1 ? single(name) : pooled(threads, name);
    }

    private static int threads(int threads) {
        if (threads < 1) {
            throw new IllegalArgumentException("store executor needs at least one thread");
        }
        return threads;
    }

    /** Runs the task on a platform thread and returns its result. */
    public <T> T call(Callable<T> task) {
        if (Boolean.TRUE.equals(IN_TASK.get())) {
            throw new IllegalStateException("a store call was made from inside a store callback;"
                    + " it would wait for itself: nothing in a transaction may call the store again");
        }
        try {
            return executor.submit(() -> {
                IN_TASK.set(Boolean.TRUE);
                try {
                    return task.call();
                } finally {
                    IN_TASK.remove();
                }
            }).get();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new CancellationException("interrupted while waiting for the store");
        } catch (ExecutionException e) {
            Throwable cause = e.getCause();
            if (cause instanceof RuntimeException runtime) {
                throw runtime;
            }
            if (cause instanceof Error error) {
                throw error;
            }
            throw new StoreException("store call failed", cause);
        } catch (RejectedExecutionException e) {
            throw new IllegalStateException("the store executor is closed", e);
        }
    }

    /** Runs the task on a platform thread. */
    public void run(Runnable task) {
        call(() -> {
            task.run();
            return null;
        });
    }

    @Override
    public void close() {
        executor.shutdown();
        try {
            if (!executor.awaitTermination(Duration.ofSeconds(30).toMillis(), TimeUnit.MILLISECONDS)) {
                // tasks that never started hold no transaction; nothing is left to roll back
                executor.shutdownNow();
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            executor.shutdownNow();
        }
    }
}
