package io.github.shangxinxiaolin.spool.internal.sched;

import io.github.shangxinxiaolin.spool.store.Store;
import io.github.shangxinxiaolin.spool.store.error.StoreException;
import io.github.shangxinxiaolin.spool.store.model.Run;
import io.github.shangxinxiaolin.spool.store.model.RunStatus;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.function.IntSupplier;

/**
 * The scanners a worker runs alongside its claim loop, and its watch over the runs it executes.
 *
 * <p>The three scans are store-wide and take no lease: due timers, run deadlines and expired
 * leases. Any worker may issue them because the predicate decides. The watch looks at every
 * executing run and stops the fragment of a run this worker no longer holds, or that was asked to
 * cancel from elsewhere, so that such a change takes effect within one scan interval.
 */
public final class Scanner {

    private static final Logger LOG = LoggerFactory.getLogger(Scanner.class);

    /** Upper bound on what one pass handles of each kind, so that a burst cannot monopolize the loop. */
    private static final int BATCH = 100;

    private final Store store;
    private final String ownerId;
    private final InFlight inFlight;

    public Scanner(Store store, String ownerId, InFlight inFlight) {
        this.store = store;
        this.ownerId = ownerId;
        this.inFlight = inFlight;
    }

    /** Fires the timers that are due: sleeps, wait timeouts, approval deadlines and retry back-offs. */
    public void fireTimers() {
        scan("timer", () -> store.fireDueTimers(BATCH));
    }

    /** Fails the runs whose deadline has passed. */
    public void enforceDeadlines() {
        scan("deadline", () -> store.enforceDeadlines(BATCH));
    }

    /** Puts runs whose lease expired back to the queue, where another worker, or this one, takes them over. */
    public void reapLeases() {
        scan("expired lease", () -> store.releaseExpiredLeases(BATCH));
    }

    /** Stops the fragment of a run that is no longer this worker's to execute, or that was asked to cancel. */
    public void watch() {
        for (InFlight.Entry entry : inFlight.snapshot()) {
            Run run;
            try {
                run = store.getRun(entry.runId());
            } catch (StoreException e) {
                continue; // gone, or unreadable for now: the next pass looks again
            }
            boolean mine = run.status() == RunStatus.RUNNING
                    && ownerId.equals(run.ownerId()) && run.ownerEpoch() == entry.epoch();
            if (!mine) {
                // ended, taken over or released: whatever the fragment writes now would be refused
                entry.abandon();
            } else if (run.cancelRequested()) {
                entry.cancel();
            }
        }
    }

    private static void scan(String what, IntSupplier work) {
        try {
            work.getAsInt();
        } catch (StoreException e) {
            LOG.error("the {} scan failed; it runs again on the next pass", what, e);
        }
    }
}
