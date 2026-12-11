package io.github.shangxinxiaolin.spool.store.sqlite.wait;

import io.github.shangxinxiaolin.spool.journal.codec.Json;
import io.github.shangxinxiaolin.spool.journal.codec.RawJson;
import io.github.shangxinxiaolin.spool.journal.event.EventType;
import io.github.shangxinxiaolin.spool.journal.payload.Payloads;
import io.github.shangxinxiaolin.spool.store.jdbc.AutoCommit;
import io.github.shangxinxiaolin.spool.store.jdbc.RowMapper;
import io.github.shangxinxiaolin.spool.store.jdbc.Rows;
import io.github.shangxinxiaolin.spool.store.model.Run;
import io.github.shangxinxiaolin.spool.store.sqlite.SqliteSession;
import io.github.shangxinxiaolin.spool.store.sqlite.SqliteTx;
import io.github.shangxinxiaolin.spool.store.sqlite.journal.SqliteJournal;
import io.github.shangxinxiaolin.spool.store.sqlite.run.RunLifecycle;
import io.github.shangxinxiaolin.spool.store.sqlite.run.SqliteRuns;
import io.github.shangxinxiaolin.spool.store.wait.approval.Approval;
import io.github.shangxinxiaolin.spool.store.wait.approval.ApprovalState;
import io.github.shangxinxiaolin.spool.store.wait.approval.Decision;

import java.util.List;

/**
 * The {@code approvals} table. A decision is recorded exactly once, together with the actor and the
 * reason, and never changed afterwards; a second decision returns {@code false} and writes nothing.
 *
 * <p>The wait of an approved or rejected run is resolved in the same transaction as the decision, so
 * an approval can never be recorded while the step keeps waiting.
 */
public final class SqliteApprovals {

    private static final String COLUMNS =
            "run_id, approval_id, step_seq, request, deadline_at, state, actor, reason, decided_at, created_at";

    /** Maps an approval row. */
    public static final RowMapper<Approval> ROW = rs -> new Approval(
            rs.getString("run_id"),
            rs.getString("approval_id"),
            rs.getInt("step_seq"),
            rs.getString("request"),
            Rows.instant(rs, "deadline_at"),
            Rows.wire(rs, "state", ApprovalState::fromWire),
            rs.getString("actor"),
            rs.getString("reason"),
            Rows.instant(rs, "decided_at"),
            Rows.instant(rs, "created_at"));

    private SqliteApprovals() {
    }

    /** Stores an approval as {@code pending} with the decision fields empty. */
    public static void create(SqliteTx tx, Approval approval) {
        tx.update("""
                INSERT INTO approvals (run_id, approval_id, step_seq, request, deadline_at, state, created_at)
                VALUES (?, ?, ?, ?, ?, ?, ?)
                """, approval.runId(), approval.id(), approval.stepSeq(), approval.request(),
                approval.deadlineAt(), (approval.state() == null ? ApprovalState.PENDING : approval.state()).wire(),
                approval.createdAt() == null ? tx.dbNow() : approval.createdAt());
    }

    /**
     * Records the decision and resolves the waiting step. Returns {@code false} when the approval is
     * unknown or was already decided.
     */
    public static boolean resolve(SqliteSession session, String runId, String approvalId, Decision decision) {
        return session.inWrite(tx -> {
            long now = tx.dbNowMillis();
            Run run = SqliteRuns.find(tx, runId);
            if (run == null) {
                return false;
            }
            int decided = tx.update("""
                    UPDATE approvals SET state = ?, actor = ?, reason = ?, decided_at = ?
                    WHERE run_id = ? AND approval_id = ? AND state = 'pending'
                    """, ApprovalState.of(decision.outcome()).wire(), decision.actor(), decision.reason(),
                    now, runId, approvalId);
            if (decided == 0) {
                return false;
            }
            Integer step = tx.queryOne("SELECT step_seq FROM approvals WHERE run_id = ? AND approval_id = ?",
                    rs -> rs.getInt(1), runId, approvalId);
            Payloads.Approval outcome = new Payloads.Approval(approvalId, decision.outcome().wire(),
                    decision.actor(), decision.reason());
            long seq = SqliteJournal.nextSeq(tx, runId);
            SqliteJournal.append(tx, runId, seq, EventType.APPROVAL_RESOLVED, 0, Json.encode(outcome), 0, now);
            tx.update("""
                    UPDATE timers SET state = 'cancelled'
                    WHERE run_id = ? AND step_seq = ? AND kind = 'approval_deadline' AND state = 'pending'
                    """, runId, step);
            if (run.status().isTerminal()) {
                return true;
            }
            RunLifecycle.resolveWaitingStep(tx, runId, step, RawJson.ofRecord(outcome));
            SqliteRuns.wake(tx, runId);
            return true;
        });
    }

    /** Approvals still waiting for a decision, oldest first. */
    public static List<Approval> listPending(SqliteSession session, int limit) {
        return session.autoCommit(connection -> AutoCommit.query(
                connection, "SELECT " + COLUMNS + " FROM approvals WHERE state = 'pending'"
                        + " ORDER BY created_at, run_id, approval_id LIMIT ?",
                ROW, limit));
    }
}
