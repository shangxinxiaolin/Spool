package io.github.shangxinxiaolin.spool.store.sqlite.run;

import io.github.shangxinxiaolin.spool.journal.codec.Json;
import io.github.shangxinxiaolin.spool.journal.event.EventType;
import io.github.shangxinxiaolin.spool.journal.payload.Payloads;
import io.github.shangxinxiaolin.spool.store.model.Run;
import io.github.shangxinxiaolin.spool.store.model.RunStatus;
import io.github.shangxinxiaolin.spool.store.sqlite.SqliteSession;
import io.github.shangxinxiaolin.spool.store.sqlite.SqliteTx;
import io.github.shangxinxiaolin.spool.store.sqlite.journal.SqliteJournal;

/**
 * Cancellation from the control plane. It needs no lease and never rewrites a receipt. The request
 * is recorded, and a run that cannot learn of it by itself is dealt with here: one that was never
 * claimed is cancelled on the spot, and a suspended one is woken so that a worker claims it and
 * ends it.
 */
public final class RunControl {

    private RunControl() {
    }

    /** Records a cancel request. A terminal run is left untouched. The actor is part of the audit trail. */
    public static void cancel(SqliteSession session, String runId, String actor, String reason) {
        if (actor == null || actor.isBlank()) {
            throw new IllegalArgumentException("a cancel request must name its actor");
        }
        String why = reason == null ? "" : reason;
        session.inWrite(tx -> {
            Run run = SqliteRuns.require(tx, runId);
            if (run.status().isTerminal()) {
                return null;
            }
            long seq = SqliteJournal.nextSeq(tx, runId);
            SqliteJournal.append(tx, runId, seq, EventType.RUN_CANCEL_REQUESTED, 0,
                    Json.encode(new Payloads.CancelRequested(actor, why)), 0, tx.dbNowMillis());
            tx.update("UPDATE runs SET cancel_requested = 1, updated_at = ? WHERE run_id = ?",
                    tx.dbNowMillis(), runId);
            if (run.attempt() == 0 && run.status() == RunStatus.PENDING) {
                // nobody will ever claim it just to cancel it
                RunLifecycle.cancelInPlace(tx, run, why);
            } else {
                SqliteRuns.wake(tx, runId);
            }
            return null;
        });
    }
}
