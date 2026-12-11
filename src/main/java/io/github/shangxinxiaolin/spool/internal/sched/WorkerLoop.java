package io.github.shangxinxiaolin.spool.internal.sched;

import io.github.shangxinxiaolin.spool.api.config.Options;
import io.github.shangxinxiaolin.spool.api.config.WorkerOptions;
import io.github.shangxinxiaolin.spool.internal.db.StoreExecutor;
import io.github.shangxinxiaolin.spool.internal.executor.Execution;
import io.github.shangxinxiaolin.spool.internal.executor.Executor;
import io.github.shangxinxiaolin.spool.internal.executor.ExecutorContext;
import io.github.shangxinxiaolin.spool.internal.registry.Registry;
import io.github.shangxinxiaolin.spool.store.Store;
import io.github.shangxinxiaolin.spool.store.error.StoreException;
import io.github.shangxinxiaolin.spool.store.model.ClaimQuery;
import io.github.shangxinxiaolin.spool.store.model.Run;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * A worker's loops. {@link #run()} claims runs on the calling thread for as long as the worker is
 * open, while the heartbeat and the scanners run on platform threads of their own. Nothing
 * coordinates the loops except the database: any worker may leave at any time.
 *
 * <p>Closing goes in three steps. Stop claiming and stop the scans. Wait up to the drain timeout
 * for the executing runs to end, the heartbeat still running. Then interrupt what is left, whose
 * leases expire and whose runs another worker, or a later start of this one, takes over.
 */
public final class WorkerLoop {

    /** Every so many claim rounds one round ignores priority, so that the oldest run always advances. */
    static final int STARVATION_PERIOD = 8;

    /** The reaper runs less often than the other scans: a lease outlives several of its turns. */
    private static final Duration REAPER_INTERVAL = Duration.ofSeconds(5);

    private static final Logger LOG = LoggerFactory.getLogger(WorkerLoop.class);

    private final Options config;
    private final WorkerOptions options;
    private final Store store;
    private final Registry registry;
    private final StoreExecutor db;
    private final InFlight inFlight = new InFlight();
    private final AtomicBoolean stopping = new AtomicBoolean();
    private volatile boolean terminated;
    private volatile Thread claimThread;

    public WorkerLoop(Options config, WorkerOptions options, Store store, Registry registry,
            StoreExecutor db) {
        this.config = config;
        this.options = options;
        this.store = store;
        this.registry = registry;
        this.db = db;
    }

    /** Runs the worker until {@link #close()} is called and the drain has finished. */
    public void run() {
        claimThread = Thread.currentThread();
        try (Scheduler scheduler = Scheduler.create(options.id())) {
            Heartbeat heartbeat = new Heartbeat(store, config, options.id(), inFlight);
            Scanner scanner = new Scanner(store, options.id(), inFlight);
            scheduler.loop("heartbeat", config.heartbeatInterval(), heartbeat);
            List<ScheduledExecutorService> scans = List.of(
                    scheduler.loop("timers", config.timerPollInterval(), scanner::fireTimers),
                    scheduler.loop("deadlines", config.timerPollInterval(), scanner::enforceDeadlines),
                    scheduler.loop("reaper", REAPER_INTERVAL, scanner::reapLeases),
                    scheduler.loop("watch", config.timerPollInterval(), scanner::watch));
            claim(new Executor(new ExecutorContext(config, registry, store, db, scheduler.alarms(),
                    options.stepConcurrency()), options.id()));
            // no new scan starts while the executing runs drain; the heartbeat goes on until they have
            scans.forEach(ScheduledExecutorService::shutdown);
            drain();
        } finally {
            terminated = true;
        }
    }

    /** Asks the worker to stop claiming; the drain that follows runs on the worker's own thread. */
    public void close() {
        stopping.set(true);
        Thread thread = claimThread;
        if (thread != null && thread != Thread.currentThread()) {
            thread.interrupt();
        }
    }

    /** Whether {@link #run()} has returned. */
    public boolean isTerminated() {
        return terminated;
    }

    /** Whether the worker was asked to stop. */
    public boolean isStopping() {
        return stopping.get();
    }

    /** How many runs the worker is executing right now. */
    public int inFlight() {
        return inFlight.size();
    }

    /** How long the worker waits for its executing runs before it interrupts them. */
    public Duration drainTimeout() {
        return options.drainTimeout();
    }

    /** Tells the fragment of a run this worker executes that the run was cancelled. */
    public void runCancelled(String runId) {
        inFlight.cancel(runId);
    }

    private void claim(Executor executor) {
        List<ClaimQuery.Version> versions = registry.versions();
        long round = 0;
        while (!stopping.get()) {
            round++;
            int budget = options.concurrency() - inFlight.size();
            int claimed = 0;
            if (budget > 0 && !versions.isEmpty()) {
                // one round in eight ignores priority, so that the oldest run keeps advancing
                boolean oldestFirst = round % STARVATION_PERIOD == 0;
                try {
                    claimed = claimFromQueues(executor, budget, oldestFirst, versions);
                } catch (StoreException e) {
                    LOG.error("claiming failed; the next poll tries again", e);
                }
            }
            // a full batch may well leave more to claim: go straight back for it. Everything else
            // waits one poll: no free slot, an empty queue, or a partial batch.
            boolean filled = budget > 0 && claimed >= budget;
            if (!filled && !pause()) {
                return;
            }
        }
    }

    private int claimFromQueues(Executor executor, int budget, boolean oldestFirst,
            List<ClaimQuery.Version> versions) {
        int claimed = 0;
        for (String queue : options.queues()) {
            List<Run> runs = store.claimNext(new ClaimQuery(queue, options.id(), config.leaseTtl(),
                    budget - claimed, oldestFirst, versions));
            for (Run run : runs) {
                // registered before it starts, so that no run is ever executing and unregistered
                InFlight.Entry entry = inFlight.add(run);
                Execution execution = executor.start(run, () -> inFlight.remove(entry));
                inFlight.attach(entry, execution);
            }
            claimed += runs.size();
            if (claimed >= budget) {
                break;
            }
        }
        return claimed;
    }

    /** Sleeps one poll interval. Returns {@code false} when the worker was closed meanwhile. */
    private boolean pause() {
        try {
            Thread.sleep(config.pollInterval().toMillis());
        } catch (InterruptedException e) {
            // closing interrupts the claim thread; an interrupt from elsewhere is simply ignored
        }
        return !stopping.get();
    }

    private void drain() {
        long until = System.nanoTime() + options.drainTimeout().toNanos();
        while (!inFlight.isEmpty() && System.nanoTime() < until) {
            sleepQuietly();
        }
        if (inFlight.isEmpty()) {
            return;
        }
        LOG.warn("{} run(s) did not finish within the drain timeout; this worker stops waiting for them",
                inFlight.size());
        // their runs are not cancelled: they stay as they are, and another worker takes them over
        // once the lease expires, or a later start of this one does
        inFlight.abandonAll();
        // after the grace period the fragment gives up on a handler that ignores the interrupt
        long grace = System.nanoTime() + config.interruptGrace().toNanos();
        while (!inFlight.isEmpty() && System.nanoTime() < grace) {
            sleepQuietly();
        }
    }

    private static void sleepQuietly() {
        try {
            Thread.sleep(20);
        } catch (InterruptedException e) {
            // closing interrupts the claim thread, which is the thread draining: meant
            Thread.interrupted();
        }
    }
}
