package io.github.shangxinxiaolin.spool.internal.sched;

import io.github.shangxinxiaolin.spool.internal.executor.Execution;
import io.github.shangxinxiaolin.spool.store.model.Run;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;

/**
 * The runs a worker is executing right now. Every entry is one claimed run and, once its fragment
 * has started, the fragment itself. The map is what the heartbeat renews, what the scanner watches
 * for cancels, and what a shutdown drains.
 *
 * <p>A run is registered before its fragment starts, and an entry is removed by identity: a run
 * that is re-claimed the moment its previous fragment ends can never have that fragment's exit
 * unregister its successor's entry.
 */
public final class InFlight {

    /** One executing run: its id, the epoch the worker holds, and the fragment once it runs. */
    public static final class Entry {

        private final String runId;
        private final long epoch;
        private volatile Execution execution;

        private Entry(String runId, long epoch) {
            this.runId = runId;
            this.epoch = epoch;
        }

        public String runId() {
            return runId;
        }

        public long epoch() {
            return epoch;
        }

        /** Asks the fragment of this run to stop; a fragment that has not started yet needs no asking. */
        public void cancel() {
            Execution current = execution;
            if (current != null) {
                current.cancel();
            }
        }

        /** Asks the fragment of this run to stop without writing an ending for the run. */
        public void abandon() {
            Execution current = execution;
            if (current != null) {
                current.abandon();
            }
        }
    }

    private final ConcurrentMap<String, Entry> entries = new ConcurrentHashMap<>();

    /** Registers a claimed run; its fragment has not started yet. */
    public Entry add(Run run) {
        Entry entry = new Entry(run.id(), run.ownerEpoch());
        entries.put(run.id(), entry);
        return entry;
    }

    /** Attaches the fragment of a registered run. */
    public void attach(Entry entry, Execution execution) {
        entry.execution = execution;
    }

    /** Forgets a run; its fragment has ended. */
    public void remove(Entry entry) {
        entries.remove(entry.runId(), entry);
    }

    public int size() {
        return entries.size();
    }

    public boolean isEmpty() {
        return entries.isEmpty();
    }

    /** The entries registered right now; a snapshot that may lag one change behind. */
    public List<Entry> snapshot() {
        return new ArrayList<>(entries.values());
    }

    /** Asks the fragment of one run to stop. Returns whether this worker executes that run. */
    public boolean cancel(String runId) {
        Entry entry = entries.get(runId);
        if (entry == null) {
            return false;
        }
        entry.cancel();
        return true;
    }

    /** Asks every attached fragment to stop without writing an ending: this worker is going away. */
    public void abandonAll() {
        for (Entry entry : entries.values()) {
            entry.abandon();
        }
    }
}
