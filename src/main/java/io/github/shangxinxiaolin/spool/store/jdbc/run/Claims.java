package io.github.shangxinxiaolin.spool.store.jdbc.run;

import io.github.shangxinxiaolin.spool.journal.codec.Json;
import io.github.shangxinxiaolin.spool.journal.event.EventType;
import io.github.shangxinxiaolin.spool.journal.payload.Payloads;
import io.github.shangxinxiaolin.spool.store.error.LeaseLostException;
import io.github.shangxinxiaolin.spool.store.error.StoreException;
import io.github.shangxinxiaolin.spool.store.jdbc.JdbcTx;
import io.github.shangxinxiaolin.spool.store.jdbc.Session;
import io.github.shangxinxiaolin.spool.store.jdbc.journal.JournalTables;
import io.github.shangxinxiaolin.spool.store.model.ClaimQuery;
import io.github.shangxinxiaolin.spool.store.model.Run;

import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

/**
 * Claiming and leasing. A claim is one write transaction that selects due runs of one queue, moves
 * them to {@code RUNNING} under a new owner and epoch, and records the start or recovery event for
 * each. Every time comparison uses the database clock.
 *
 * <p>Two claimers never take the same run. On a database with row locks the select skips the rows
 * another claimer holds and locks the rest, so several workers claim at once; on SQLite the
 * {@code BEGIN IMMEDIATE} of the transaction has already kept every other writer out.
 */
public final class Claims {

    private record Candidate(String runId, String ownerId, long epoch, int attempt) {
    }

    private Claims() {
    }

    /** Atomically claims up to {@code query.limit()} runs. Empty when nothing is due. */
    public static List<Run> claim(Session session, ClaimQuery query) {
        if (query.versions().isEmpty()) {
            return List.of();
        }
        return session.inWrite(tx -> {
            long now = tx.dbNowMillis();
            String pairs = query.versions().stream().map(v -> "(?, ?)").collect(Collectors.joining(", "));
            String order = query.oldestFirst()
                    ? "created_at ASC, run_id ASC"
                    : "priority DESC, created_at ASC, run_id ASC";

            List<Object> args = new ArrayList<>();
            args.add(now);
            args.add(query.queue());
            for (ClaimQuery.Version version : query.versions()) {
                args.add(version.agentType());
                args.add(version.agentVersion());
            }
            args.add(query.limit());
            List<Candidate> candidates = tx.query("""
                    SELECT run_id, owner_id, owner_epoch, attempt FROM runs
                    WHERE status = 'PENDING' AND wakeup_at <= ? AND queue_name = ?
                      AND (agent_type, agent_version) IN (%s)
                    ORDER BY %s
                    LIMIT ?%s
                    """.formatted(pairs, order, tx.skipLockedSuffix()),
                    rs -> new Candidate(rs.getString("run_id"), rs.getString("owner_id"),
                            rs.getLong("owner_epoch"), rs.getInt("attempt")),
                    args.toArray());
            if (candidates.isEmpty()) {
                return List.of();
            }

            String ids = candidates.stream().map(c -> "?").collect(Collectors.joining(", "));
            List<Object> updateArgs = new ArrayList<>();
            updateArgs.add(query.ownerId());
            updateArgs.add(now + query.leaseTtl().toMillis());
            updateArgs.add(now);
            updateArgs.add(now);
            updateArgs.addAll(candidates.stream().map(Candidate::runId).toList());
            // status = 'PENDING' is repeated in the predicate as a guard, although the candidates
            // are locked and cannot have changed since they were selected
            List<Run> claimed = tx.query("""
                    UPDATE runs SET status = 'RUNNING', owner_id = ?, owner_epoch = owner_epoch + 1,
                        attempt = attempt + 1, lease_until = ?, heartbeat_at = ?, updated_at = ?
                    WHERE run_id IN (%s) AND status = 'PENDING'
                    RETURNING\s%s
                    """.formatted(ids, Runs.COLUMNS),
                    Runs.ROW, updateArgs.toArray());
            if (claimed.size() != candidates.size()) {
                throw new StoreException("claim updated " + claimed.size() + " of " + candidates.size()
                        + " candidates");
            }
            // UPDATE ... RETURNING need not follow the candidate SELECT's order.
            Map<String, Candidate> beforeById = new HashMap<>();
            for (Candidate candidate : candidates) {
                beforeById.put(candidate.runId(), candidate);
            }
            for (Run run : claimed) {
                recordClaim(tx, beforeById.get(run.id()), run, now);
            }
            return claimed;
        });
    }

    /**
     * Extends the lease. The predicate requires an unexpired lease: a lease that reached its
     * deadline is gone even before the reaper runs.
     */
    public static void heartbeat(Session session, String runId, String ownerId, long epoch, Duration ttl) {
        session.inWrite(tx -> {
            long now = tx.dbNowMillis();
            int renewed = tx.update("""
                    UPDATE runs SET lease_until = ?, heartbeat_at = ?, updated_at = ?
                    WHERE run_id = ? AND owner_id = ? AND owner_epoch = ?
                      AND status = 'RUNNING' AND lease_until > ?
                    """, now + ttl.toMillis(), now, now, runId, ownerId, epoch, now);
            if (renewed == 0) {
                throw new LeaseLostException(runId);
            }
            return null;
        });
    }

    /**
     * Puts runs whose lease expired back to {@code PENDING}; the next claim bumps the epoch. A run
     * whose row another transaction holds right now is left for the next round.
     */
    public static int releaseExpired(Session session, int limit) {
        return session.inWrite(tx -> {
            long now = tx.dbNowMillis();
            return tx.update("""
                    UPDATE runs SET status = 'PENDING', wakeup_at = ?, updated_at = ?,
                        lease_until = NULL, heartbeat_at = NULL
                    WHERE run_id IN (
                        SELECT run_id FROM runs WHERE status = 'RUNNING' AND lease_until <= ? LIMIT ?%s
                    )
                    """.formatted(tx.skipLockedSuffix()), now, now, now, limit);
        });
    }

    /** First claim records {@code RUN_STARTED}; every later one records {@code RUN_RECOVERED}. */
    private static void recordClaim(JdbcTx tx, Candidate before, Run claimed, long now) {
        boolean first = before.attempt() == 0;
        EventType type = first ? EventType.RUN_STARTED : EventType.RUN_RECOVERED;
        String payload = first
                ? Json.encode(new Payloads.Started(claimed.agentType(), claimed.agentVersion()))
                : Json.encode(new Payloads.Recovered(before.epoch(), claimed.ownerEpoch(), before.ownerId()));
        long seq = JournalTables.nextSeq(tx, claimed.id());
        JournalTables.append(tx, claimed.id(), seq, type, 0, payload, claimed.ownerEpoch(), now);
    }
}
