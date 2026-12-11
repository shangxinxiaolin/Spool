package io.github.shangxinxiaolin.spool.store.sqlite.run;

import io.github.shangxinxiaolin.spool.journal.codec.Json;
import io.github.shangxinxiaolin.spool.journal.payload.RecordedError;
import io.github.shangxinxiaolin.spool.store.error.RunNotFoundException;
import io.github.shangxinxiaolin.spool.store.jdbc.RowMapper;
import io.github.shangxinxiaolin.spool.store.jdbc.Rows;
import io.github.shangxinxiaolin.spool.store.model.Run;
import io.github.shangxinxiaolin.spool.store.model.RunFilter;
import io.github.shangxinxiaolin.spool.store.model.RunStatus;
import io.github.shangxinxiaolin.spool.store.sqlite.SqliteTx;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

/**
 * The {@code runs} table: reading rows, inserting one, and the status transitions that change the
 * run row alone. The events and wait bookkeeping that accompany a transition belong to the caller
 * and share its transaction.
 */
public final class SqliteRuns {

    /** Column order shared by every read of {@code runs}; it must match {@link #ROW}. */
    public static final String COLUMNS = """
            run_id, namespace, agent_type, agent_version, status, queue_name,
            session_id, parent_run_id, root_run_id, continued_from_run_id,
            input, output, error, idempotency_key, priority, attempt,
            owner_id, owner_epoch, lease_until, heartbeat_at,
            wakeup_at, deadline_at, max_steps, max_tokens, cancel_requested, metadata,
            created_at, updated_at, finished_at
            """;

    /** Maps the {@link #COLUMNS} of the current row to a {@link Run}. */
    public static final RowMapper<Run> ROW = rs -> new Run(
            rs.getString("run_id"),
            rs.getString("namespace"),
            rs.getString("agent_type"),
            rs.getString("agent_version"),
            RunStatus.valueOf(rs.getString("status")),
            rs.getString("queue_name"),
            rs.getString("session_id"),
            rs.getString("parent_run_id"),
            rs.getString("root_run_id"),
            rs.getString("continued_from_run_id"),
            rs.getString("input"),
            rs.getString("output"),
            decodeError(rs.getString("error")),
            rs.getString("idempotency_key"),
            rs.getInt("priority"),
            rs.getInt("attempt"),
            rs.getString("owner_id"),
            rs.getLong("owner_epoch"),
            Rows.instant(rs, "lease_until"),
            Rows.instant(rs, "heartbeat_at"),
            Rows.instant(rs, "wakeup_at"),
            Rows.instant(rs, "deadline_at"),
            Rows.integer(rs, "max_steps"),
            Rows.longNumber(rs, "max_tokens"),
            Rows.flag(rs, "cancel_requested"),
            rs.getString("metadata"),
            Rows.instant(rs, "created_at"),
            Rows.instant(rs, "updated_at"),
            Rows.instant(rs, "finished_at"));

    private static final String INSERT = """
            INSERT INTO runs (
                run_id, namespace, agent_type, agent_version, status, queue_name,
                session_id, parent_run_id, root_run_id, continued_from_run_id,
                input, idempotency_key, priority, deadline_at, max_steps, max_tokens, metadata,
                wakeup_at, created_at, updated_at
            ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
            ON CONFLICT (namespace, agent_type, idempotency_key)
                WHERE idempotency_key IS NOT NULL
            DO NOTHING
            RETURNING\s""" + COLUMNS;

    private SqliteRuns() {
    }

    /** The run, or {@code null} when there is none. */
    public static Run find(SqliteTx tx, String runId) {
        return tx.queryOne("SELECT " + COLUMNS + " FROM runs WHERE run_id = ?", ROW, runId);
    }

    /** The run, or throws {@link RunNotFoundException}. */
    public static Run require(SqliteTx tx, String runId) {
        Run run = find(tx, runId);
        if (run == null) {
            throw new RunNotFoundException(runId);
        }
        return run;
    }

    /** One page of runs matching the filter, oldest first. */
    public static List<Run> list(SqliteTx tx, RunFilter filter) {
        List<String> conditions = new ArrayList<>();
        List<Object> args = new ArrayList<>();
        equal(conditions, args, "namespace", filter.namespace());
        equal(conditions, args, "agent_type", filter.agentType());
        equal(conditions, args, "queue_name", filter.queue());
        equal(conditions, args, "session_id", filter.sessionId());
        if (filter.status() != null) {
            conditions.add("status = ?");
            args.add(filter.status().name());
        }
        StringBuilder sql = new StringBuilder("SELECT ").append(COLUMNS).append(" FROM runs");
        if (!conditions.isEmpty()) {
            sql.append(" WHERE ").append(String.join(" AND ", conditions));
        }
        sql.append(" ORDER BY created_at ASC, run_id ASC LIMIT ? OFFSET ?");
        args.add(filter.limit() == 0 ? 100 : filter.limit());
        args.add(filter.offset());
        return tx.query(sql.toString(), ROW, args.toArray());
    }

    /**
     * Inserts a run and returns the row as stored, with defaults filled in. Returns {@code null}
     * when the idempotency key already belongs to another run.
     */
    public static Run insert(SqliteTx tx, Run run) {
        long now = tx.dbNowMillis();
        return tx.queryOne(INSERT, ROW,
                run.id(),
                orDefault(run.namespace()),
                run.agentType(),
                run.agentVersion(),
                // a new run is pending unless the caller says otherwise; the column has no default
                run.status() == null ? RunStatus.PENDING.name() : run.status().name(),
                orDefault(run.queueName()),
                run.sessionId(),
                run.parentRunId(),
                run.rootRunId(),
                run.continuedFromRunId(),
                run.input(),
                run.idempotencyKey(),
                run.priority(),
                run.deadlineAt(),
                run.maxSteps(),
                run.maxTokens(),
                run.metadata() == null ? "{}" : run.metadata(),
                orNow(run.wakeupAt(), now),
                orNow(run.createdAt(), now),
                now);
    }

    /** The run that owns the idempotency key, or {@code null}. */
    public static Run byIdempotencyKey(SqliteTx tx, String namespace, String agentType, String key) {
        return tx.queryOne("SELECT " + COLUMNS
                + " FROM runs WHERE namespace = ? AND agent_type = ? AND idempotency_key = ?",
                ROW, namespace, agentType, key);
    }

    /** Direct children of a run that have not ended. */
    public static List<Run> openChildren(SqliteTx tx, String runId) {
        return tx.query("SELECT " + COLUMNS + " FROM runs WHERE parent_run_id = ?"
                + " AND status IN ('PENDING', 'RUNNING', 'SUSPENDED') ORDER BY run_id", ROW, runId);
    }

    /** {@code RUNNING -> SUSPENDED}: releases the lease. */
    public static void suspend(SqliteTx tx, String runId) {
        tx.update("""
                UPDATE runs SET status = 'SUSPENDED', updated_at = ?, lease_until = NULL, heartbeat_at = NULL
                WHERE run_id = ?
                """, tx.dbNowMillis(), runId);
    }

    /** {@code SUSPENDED -> PENDING}, claimable right away. Returns whether the run was suspended. */
    public static boolean wake(SqliteTx tx, String runId) {
        return tx.update("""
                UPDATE runs SET status = 'PENDING', wakeup_at = ?, updated_at = ?, lease_until = NULL,
                    heartbeat_at = NULL
                WHERE run_id = ? AND status = 'SUSPENDED'
                """, tx.dbNowMillis(), tx.dbNowMillis(), runId) == 1;
    }

    /**
     * Ends the run: terminal status, result or error, {@code finished_at}, and no lease. The caller
     * appends the terminal event in the same transaction.
     */
    public static void end(SqliteTx tx, String runId, RunStatus terminal, String output, RecordedError error) {
        if (!terminal.isTerminal()) {
            throw new IllegalArgumentException(terminal + " is not terminal");
        }
        tx.update("""
                UPDATE runs SET status = ?, output = ?, error = ?, finished_at = ?, updated_at = ?,
                    lease_until = NULL, heartbeat_at = NULL
                WHERE run_id = ?
                """, terminal.name(), output, error == null ? null : Json.encode(error),
                tx.dbNowMillis(), tx.dbNowMillis(), runId);
    }

    private static void equal(List<String> conditions, List<Object> args, String column, String value) {
        if (value != null && !value.isBlank()) {
            conditions.add(column + " = ?");
            args.add(value);
        }
    }

    private static String orDefault(String value) {
        return value == null || value.isBlank() ? "default" : value;
    }

    private static long orNow(Instant value, long now) {
        return value == null ? now : value.toEpochMilli();
    }

    private static RecordedError decodeError(String json) {
        return json == null ? null : Json.decode(json, RecordedError.class);
    }
}
