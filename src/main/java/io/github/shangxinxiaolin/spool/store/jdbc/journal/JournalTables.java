package io.github.shangxinxiaolin.spool.store.jdbc.journal;

import io.github.shangxinxiaolin.spool.journal.codec.Json;
import io.github.shangxinxiaolin.spool.journal.event.Event;
import io.github.shangxinxiaolin.spool.journal.event.EventType;
import io.github.shangxinxiaolin.spool.journal.projection.Descriptor;
import io.github.shangxinxiaolin.spool.journal.projection.StepKind;
import io.github.shangxinxiaolin.spool.journal.projection.StepResult;
import io.github.shangxinxiaolin.spool.journal.projection.StepState;
import io.github.shangxinxiaolin.spool.journal.payload.RecordedError;
import io.github.shangxinxiaolin.spool.store.jdbc.AutoCommit;
import io.github.shangxinxiaolin.spool.store.jdbc.JdbcTx;
import io.github.shangxinxiaolin.spool.store.jdbc.RowMapper;
import io.github.shangxinxiaolin.spool.store.jdbc.Rows;
import io.github.shangxinxiaolin.spool.store.jdbc.Session;

import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * The {@code events} table, which is append-only, and the {@code step_results} table, which is the
 * projection rebuilt by folding the events. A step row is always written in the same transaction as
 * the event that produced it.
 *
 * <p>Both tables hold JSON as the text it was written with. The runtime reads a step's output back
 * and hands it to the agent code on replay, and folds the events to check the projection against
 * them, so a database that reordered keys, dropped whitespace or rewrote numbers on storage would
 * change what the agent code sees. Each backend therefore declares these columns as text that must
 * be valid JSON, never as a type that normalizes it.
 */
public final class JournalTables {

    private static final String EVENT_COLUMNS = "run_id, seq, type, step_seq, payload, writer_epoch, created_at";

    /** Column order shared by every read of {@code step_results}; it must match {@link #STEP_ROW}. */
    public static final String STEP_COLUMNS = """
            run_id, step_seq, kind, name, fingerprint, state, attempt, idempotency_key,
            input_digest, input, output, error, wait_kind, waiter_id, child_run_id, patch_id,
            started_at, finished_at
            """;

    /** Maps an event row. A run-level event has a {@code NULL} step, read as {@code 0}. */
    public static final RowMapper<Event> EVENT_ROW = rs -> new Event(
            rs.getString("run_id"),
            rs.getLong("seq"),
            EventType.valueOf(rs.getString("type")),
            rs.getInt("step_seq"),
            rs.getString("payload"),
            rs.getLong("writer_epoch"),
            Rows.instant(rs, "created_at"));

    /** Maps a step projection row. */
    public static final RowMapper<StepResult> STEP_ROW = rs -> new StepResult(
            StepState.fromWire(rs.getString("state")),
            new Descriptor(StepKind.valueOf(rs.getString("kind")), rs.getString("name"),
                    rs.getString("fingerprint")),
            rs.getString("input_digest"),
            rs.getString("input"),
            rs.getString("idempotency_key"),
            rs.getInt("attempt"),
            rs.getString("output"),
            decodeError(rs.getString("error")),
            rs.getString("wait_kind"),
            rs.getString("waiter_id"),
            rs.getString("child_run_id"),
            rs.getString("patch_id"),
            Rows.instant(rs, "started_at"),
            Rows.instant(rs, "finished_at"));

    private static final String UPSERT_STEP = """
            INSERT INTO step_results (%s)
            VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, {json}, {json}, {json}, ?, ?, ?, ?, ?, ?)
            ON CONFLICT (run_id, step_seq) DO UPDATE SET
                kind = excluded.kind, name = excluded.name, fingerprint = excluded.fingerprint,
                state = excluded.state, attempt = excluded.attempt,
                idempotency_key = excluded.idempotency_key, input_digest = excluded.input_digest,
                input = excluded.input, output = excluded.output, error = excluded.error,
                wait_kind = excluded.wait_kind, waiter_id = excluded.waiter_id,
                child_run_id = excluded.child_run_id, patch_id = excluded.patch_id,
                started_at = excluded.started_at, finished_at = excluded.finished_at
            """.formatted(STEP_COLUMNS);

    private JournalTables() {
    }

    /** Events after {@code afterSeq}, in sequence order. Each statement is its own read. */
    public static List<Event> list(Session session, String runId, long afterSeq, int limit) {
        return session.autoCommit(connection -> AutoCommit.query(
                connection, "SELECT " + EVENT_COLUMNS + " FROM events WHERE run_id = ? AND seq > ?"
                        + " ORDER BY seq ASC LIMIT ?",
                EVENT_ROW, runId, afterSeq, limit));
    }

    /** The whole step projection of a run, keyed by step number. */
    public static Map<Integer, StepResult> steps(JdbcTx tx, String runId) {
        Map<Integer, StepResult> steps = new TreeMap<>();
        for (Map.Entry<Integer, StepResult> row : tx.query(
                "SELECT step_seq, " + STEP_COLUMNS + " FROM step_results WHERE run_id = ? ORDER BY step_seq ASC",
                rs -> Map.entry(rs.getInt("step_seq"), STEP_ROW.map(rs)), runId)) {
            steps.put(row.getKey(), row.getValue());
        }
        return steps;
    }

    /** The next event sequence number of a run, assuming no concurrent append in this transaction. */
    public static long nextSeq(JdbcTx tx, String runId) {
        return tx.scalar("SELECT COALESCE(MAX(seq), 0) + 1 FROM events WHERE run_id = ?", runId);
    }

    /** Appends one event with an explicitly assigned sequence number. */
    public static void append(JdbcTx tx, String runId, long seq, EventType type, int stepSeq,
            String payload, long writerEpoch, long createdAtMillis) {
        Object step = stepSeq == 0 ? null : stepSeq;
        tx.update("INSERT INTO events (" + EVENT_COLUMNS + ") VALUES (?, ?, ?, ?, {json}, ?, ?)",
                runId, seq, type.name(), step, payload, writerEpoch, createdAtMillis);
    }

    /** Writes the projection row of one step. */
    public static void upsertStep(JdbcTx tx, String runId, int stepSeq, StepResult result) {
        tx.update(UPSERT_STEP,
                runId,
                stepSeq,
                result.descriptor().kind().name(),
                result.descriptor().name(),
                result.descriptor().fingerprint(),
                result.state().wire(),
                result.attempt(),
                result.idempotencyKey(),
                result.inputDigest(),
                result.input(),
                result.output(),
                result.error() == null ? null : Json.encode(result.error()),
                result.waitKind().isEmpty() ? null : result.waitKind(),
                result.waiterId().isEmpty() ? null : result.waiterId(),
                result.childRunId().isEmpty() ? null : result.childRunId(),
                result.patchId().isEmpty() ? null : result.patchId(),
                result.startedAt(),
                result.finishedAt());
    }

    private static RecordedError decodeError(String json) {
        return json == null ? null : Json.decode(json, RecordedError.class);
    }
}
