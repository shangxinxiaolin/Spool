package io.github.shangxinxiaolin.spool.store.jdbc.wait;

import io.github.shangxinxiaolin.spool.api.error.ErrorCodes;
import io.github.shangxinxiaolin.spool.api.error.ErrorKind;
import io.github.shangxinxiaolin.spool.journal.codec.Json;
import io.github.shangxinxiaolin.spool.journal.codec.RawJson;
import io.github.shangxinxiaolin.spool.journal.event.EventType;
import io.github.shangxinxiaolin.spool.journal.payload.Payloads;
import io.github.shangxinxiaolin.spool.journal.payload.RecordedError;
import io.github.shangxinxiaolin.spool.store.jdbc.AutoCommit;
import io.github.shangxinxiaolin.spool.store.jdbc.JdbcTx;
import io.github.shangxinxiaolin.spool.store.jdbc.RowMapper;
import io.github.shangxinxiaolin.spool.store.jdbc.Rows;
import io.github.shangxinxiaolin.spool.store.jdbc.Session;
import io.github.shangxinxiaolin.spool.store.jdbc.journal.JournalTables;
import io.github.shangxinxiaolin.spool.store.jdbc.run.RunLifecycle;
import io.github.shangxinxiaolin.spool.store.jdbc.run.Runs;
import io.github.shangxinxiaolin.spool.store.model.Run;
import io.github.shangxinxiaolin.spool.store.wait.timer.Timer;
import io.github.shangxinxiaolin.spool.store.wait.timer.TimerKind;
import io.github.shangxinxiaolin.spool.store.wait.timer.TimerState;

import java.time.Instant;
import java.util.List;

/**
 * The {@code timers} table and the scanner that fires due timers. A due timer is handled in one
 * write transaction that locks the run, moves the timer to {@code fired}, records
 * {@code TIMER_FIRED} and performs the timer's action; repeating any part of that is a no-op.
 *
 * <p>Each timer is handled under its run's lock, taken before the timer row is touched, which is
 * the same order every transaction that ends a run keeps.
 *
 * <p>An {@code approval_deadline} timer always carries the approval's id as its own id.
 */
public final class Timers {

    private static final String COLUMNS =
            "run_id, timer_id, step_seq, kind, fire_at, state, created_at, fired_at";

    private record Due(String runId, String timerId, int stepSeq, TimerKind kind, Instant fireAt) {
    }

    /** Maps a timer row. */
    public static final RowMapper<Timer> ROW = rs -> new Timer(
            rs.getString("run_id"),
            rs.getString("timer_id"),
            rs.getInt("step_seq"),
            Rows.wire(rs, "kind", TimerKind::fromWire),
            Rows.instant(rs, "fire_at"),
            Rows.wire(rs, "state", TimerState::fromWire),
            Rows.instant(rs, "created_at"),
            Rows.instant(rs, "fired_at"));

    private static final RowMapper<Due> DUE_ROW = rs -> new Due(
            rs.getString("run_id"), rs.getString("timer_id"), rs.getInt("step_seq"),
            Rows.wire(rs, "kind", TimerKind::fromWire), Rows.instant(rs, "fire_at"));

    private Timers() {
    }

    /** Stores a timer as {@code pending}. */
    public static void create(JdbcTx tx, Timer timer) {
        tx.update("""
                INSERT INTO timers (run_id, timer_id, step_seq, kind, fire_at, state, created_at)
                VALUES (?, ?, ?, ?, ?, ?, ?)
                """, timer.runId(), timer.id(), timer.stepSeq(), timer.kind().wire(), timer.fireAt(),
                (timer.state() == null ? TimerState.PENDING : timer.state()).wire(),
                timer.createdAt() == null ? tx.dbNow() : timer.createdAt());
    }

    /** Pending timers of one run, in fire order. */
    public static List<Timer> listPending(Session session, String runId) {
        return session.autoCommit(connection -> AutoCommit.query(
                connection, "SELECT " + COLUMNS + " FROM timers WHERE run_id = ? AND state = 'pending'"
                        + " ORDER BY fire_at, timer_id",
                ROW, runId));
    }

    /**
     * Fires at most {@code limit} due timers and returns how many were fired. Which timers are due
     * is read once without a lock; each one is then handled under its run's lock, where the
     * conditional move to {@code fired} makes a second scanner, or a scanner racing a cancel, a no-op.
     */
    public static int fireDue(Session session, int limit) {
        List<Due> due = session.autoCommit(connection -> AutoCommit.query(connection, """
                        SELECT run_id, timer_id, step_seq, kind, fire_at FROM timers
                        WHERE state = 'pending' AND fire_at <= ?
                        ORDER BY fire_at, run_id, timer_id
                        LIMIT ?
                        """, DUE_ROW, session.now().toEpochMilli(), limit));
        int fired = 0;
        for (Due timer : due) {
            if (fire(session, timer)) {
                fired++;
            }
        }
        return fired;
    }

    private static boolean fire(Session session, Due timer) {
        return session.inWrite(tx -> {
            Run run = Runs.lockIfPresent(tx, timer.runId());
            long now = tx.dbNowMillis();
            if (run == null || run.status().isTerminal()) {
                // a terminal run is never revived; its timer is simply retired
                setState(tx, timer, TimerState.CANCELLED, now);
                return false;
            }
            if (setState(tx, timer, TimerState.FIRED, now) == 0) {
                return false;
            }
            long seq = JournalTables.nextSeq(tx, timer.runId());
            JournalTables.append(tx, timer.runId(), seq, EventType.TIMER_FIRED, timer.stepSeq(),
                    Json.encode(new Payloads.Timer(timer.timerId(), timer.kind().wire(), timer.fireAt())),
                    0, now);
            boolean tookEffect = switch (timer.kind()) {
                case SLEEP -> RunLifecycle.resolveWaitingStep(tx, timer.runId(), timer.stepSeq(), RawJson.NULL);
                case WAIT_TIMEOUT -> RunLifecycle.resolveWaitingStep(tx, timer.runId(), timer.stepSeq(),
                        RawJson.ofRecord(new Payloads.WaitTimedOut(timeoutError())));
                case APPROVAL_DEADLINE -> expireApproval(tx, timer, now);
                case RETRY -> readyRetry(tx, timer);
            };
            if (tookEffect) {
                Runs.wake(tx, timer.runId());
            }
            return true;
        });
    }

    private static int setState(JdbcTx tx, Due timer, TimerState state, long now) {
        return tx.update("""
                UPDATE timers SET state = ?, fired_at = ?
                WHERE run_id = ? AND timer_id = ? AND state = 'pending'
                """, state.wire(), now, timer.runId(), timer.timerId());
    }

    private static boolean expireApproval(JdbcTx tx, Due timer, long now) {
        int expired = tx.update("""
                UPDATE approvals SET state = 'expired', actor = 'system', reason = 'timeout', decided_at = ?
                WHERE run_id = ? AND approval_id = ? AND state = 'pending'
                """, now, timer.runId(), timer.timerId());
        if (expired == 0) {
            return false;
        }
        Payloads.Approval decision = new Payloads.Approval(timer.timerId(), "Expired", "system", "timeout");
        long seq = JournalTables.nextSeq(tx, timer.runId());
        JournalTables.append(tx, timer.runId(), seq, EventType.APPROVAL_RESOLVED, 0,
                Json.encode(decision), 0, now);
        return RunLifecycle.resolveWaitingStep(tx, timer.runId(), timer.stepSeq(),
                RawJson.ofRecord(decision));
    }

    /** Readies the step for its next attempt; the executor writes the new intent when it replays. */
    private static boolean readyRetry(JdbcTx tx, Due timer) {
        return tx.update("""
                UPDATE step_results SET wait_kind = 'retry_ready'
                WHERE run_id = ? AND step_seq = ? AND state = 'waiting'
                  AND wait_kind = 'retry' AND waiter_id = ?
                """, timer.runId(), timer.stepSeq(), timer.timerId()) == 1;
    }

    private static RecordedError timeoutError() {
        return new RecordedError(ErrorKind.TIMEOUT.wire(), ErrorCodes.WAIT_TIMEOUT,
                "wait for signal timed out");
    }
}
