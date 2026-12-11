package io.github.shangxinxiaolin.spool.internal.runtime;

import io.github.shangxinxiaolin.spool.internal.sched.WorkerLoop;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * The workers this runtime has built. It is how the control plane reaches a worker of the same
 * process directly: a cancel committed here interrupts the fragment at once, instead of at the
 * fragment's next fenced write or the next scan.
 */
public final class LocalWorkers {

    private final List<WorkerLoop> workers = new CopyOnWriteArrayList<>();

    void add(WorkerLoop worker) {
        workers.add(worker);
    }

    /** Tells every worker of this process that the run was cancelled; each one checks whether it executes it. */
    public void runCancelled(String runId) {
        for (WorkerLoop worker : workers) {
            worker.runCancelled(runId);
        }
    }
}
