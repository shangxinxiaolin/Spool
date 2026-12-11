package io.github.shangxinxiaolin.spool.internal.sched;

import io.github.shangxinxiaolin.spool.api.config.Options;
import io.github.shangxinxiaolin.spool.store.Store;
import io.github.shangxinxiaolin.spool.store.error.LeaseLostException;
import io.github.shangxinxiaolin.spool.store.error.StoreException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Renews the lease of every executing run. It runs on a platform thread of its own, so that a
 * worker whose agents are all busy still keeps its leases.
 *
 * <p>Only a conditional update that touches no row counts as a lost lease: then the fragment is
 * cancelled, and its next fenced write is refused. A storage error proves nothing: it is logged
 * and the renewal is simply attempted again, until the lease expires or the database answers.
 */
public final class Heartbeat implements Runnable {

    private static final Logger LOG = LoggerFactory.getLogger(Heartbeat.class);

    private final Store store;
    private final Options options;
    private final String ownerId;
    private final InFlight inFlight;

    public Heartbeat(Store store, Options options, String ownerId, InFlight inFlight) {
        this.store = store;
        this.options = options;
        this.ownerId = ownerId;
        this.inFlight = inFlight;
    }

    @Override
    public void run() {
        for (InFlight.Entry entry : inFlight.snapshot()) {
            renew(entry);
        }
    }

    private void renew(InFlight.Entry entry) {
        try {
            store.heartbeat(entry.runId(), ownerId, entry.epoch(), options.leaseTtl());
        } catch (LeaseLostException e) {
            LOG.warn("the lease of run {} at epoch {} is gone; its fragment is stopped", entry.runId(), entry.epoch());
            // nothing more may be written for the run: the fence would refuse it anyway
            entry.abandon();
        } catch (StoreException e) {
            // not proof of anything: keep trying until the database answers or the lease expires
            LOG.error("could not renew the lease of run {}", entry.runId(), e);
        }
    }
}
