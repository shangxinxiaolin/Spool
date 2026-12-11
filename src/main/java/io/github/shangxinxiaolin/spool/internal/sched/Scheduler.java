package io.github.shangxinxiaolin.spool.internal.sched;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;

/**
 * The platform-thread timers of a worker. Every scheduling loop, such as the heartbeat or a
 * scanner, gets a thread of its own, so that a slow scan can neither delay the heartbeat nor
 * another scan. Step timeouts are armed on a thread of their own as well: nothing that a loop does
 * may hold back a timeout.
 *
 * <p>None of these threads runs agent code or SQL of a fragment.
 */
public final class Scheduler implements AutoCloseable {

    private static final Logger LOG = LoggerFactory.getLogger(Scheduler.class);

    /** How long closing waits for a loop to finish the scan it is in. */
    private static final Duration LOOP_TIMEOUT = Duration.ofSeconds(5);

    private final String workerId;
    private final List<ScheduledExecutorService> loops = new ArrayList<>();
    private final ScheduledExecutorService alarms;

    private Scheduler(String workerId) {
        this.workerId = workerId;
        this.alarms = singleThread("ar-alarm-" + workerId);
    }

    public static Scheduler create(String workerId) {
        return new Scheduler(workerId);
    }

    /**
     * Runs {@code task} every {@code interval} on a platform thread of its own, the first run
     * right away. A task that throws is logged and runs again at its next turn.
     */
    public ScheduledExecutorService loop(String name, Duration interval, Runnable task) {
        ScheduledExecutorService loop = singleThread("ar-sched-" + name + "-" + workerId);
        loops.add(loop);
        loop.scheduleAtFixedRate(() -> guard(name, task), 0, interval.toMillis(), TimeUnit.MILLISECONDS);
        return loop;
    }

    /** Where step timeouts are armed. */
    public ScheduledExecutorService alarms() {
        return alarms;
    }

    @Override
    public void close() {
        for (ScheduledExecutorService loop : loops) {
            loop.shutdown();
        }
        // the alarms of fragments that have ended are irrelevant now
        alarms.shutdownNow();
        for (ScheduledExecutorService loop : loops) {
            await(loop);
        }
    }

    private static void guard(String name, Runnable task) {
        try {
            task.run();
        } catch (Throwable t) {
            // a periodic task that throws would be silenced for good: log it and let it run again
            LOG.error("the {} loop of a worker failed; it runs again at its next turn", name, t);
        }
    }

    private static void await(ScheduledExecutorService loop) {
        try {
            if (!loop.awaitTermination(LOOP_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS)) {
                loop.shutdownNow();
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            loop.shutdownNow();
        }
    }

    private static ScheduledExecutorService singleThread(String name) {
        ThreadFactory factory = r -> {
            Thread thread = new Thread(r, name);
            thread.setDaemon(true);
            return thread;
        };
        return Executors.newSingleThreadScheduledExecutor(factory);
    }
}
