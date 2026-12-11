package io.github.shangxinxiaolin.spool.internal.executor.step;

import io.github.shangxinxiaolin.spool.api.config.DriftPolicy;
import io.github.shangxinxiaolin.spool.api.error.DriftException;
import io.github.shangxinxiaolin.spool.api.error.ErrorCodes;
import io.github.shangxinxiaolin.spool.api.error.NondeterministicException;
import io.github.shangxinxiaolin.spool.api.error.PayloadTooLargeException;
import io.github.shangxinxiaolin.spool.api.step.StepContext;
import io.github.shangxinxiaolin.spool.internal.executor.Execution;
import io.github.shangxinxiaolin.spool.journal.codec.Codec;
import io.github.shangxinxiaolin.spool.journal.codec.Json;
import io.github.shangxinxiaolin.spool.journal.codec.RawJson;
import io.github.shangxinxiaolin.spool.journal.event.EventType;
import io.github.shangxinxiaolin.spool.journal.payload.Payloads;
import io.github.shangxinxiaolin.spool.journal.projection.Descriptor;
import io.github.shangxinxiaolin.spool.journal.projection.Journal;
import io.github.shangxinxiaolin.spool.journal.projection.StepResult;
import io.github.shangxinxiaolin.spool.store.Tx;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.List;

/**
 * The entry of every step call. It takes the step number, checks that what the code calls now is
 * what was recorded there, and offers the pieces every step kind needs: the idempotency key, the
 * input digest, the intent transaction and the row writes.
 *
 * <p>The check runs in a fixed order. A different kind, name or input means the code no longer
 * takes the recorded path: that is nondeterminism and fails the run. A different fingerprint means
 * the same path with a changed contract: that is drift, and the policy decides. On a step's first
 * execution there is nothing to compare; its descriptor is simply recorded.
 */
public final class StepCall {

    private static final Logger LOG = LoggerFactory.getLogger(StepCall.class);

    private final Execution exec;
    private final int seq;
    private final Descriptor descriptor;
    private final String input;
    private final StepResult recorded;

    private StepCall(Execution exec, int seq, Descriptor descriptor, String input, StepResult recorded) {
        this.exec = exec;
        this.seq = seq;
        this.descriptor = descriptor;
        this.input = input;
        this.recorded = recorded;
    }

    /** Opens a step call: the entry check, the next step number, and the descriptor check. */
    public static StepCall open(Execution exec, Descriptor descriptor, String input) {
        exec.enter();
        return at(exec, exec.nextStep(), descriptor, input);
    }

    /** Opens a step call at a step number the caller has already reserved. */
    public static StepCall at(Execution exec, int seq, Descriptor descriptor, String input) {
        StepCall call = new StepCall(exec, seq, descriptor, input == null ? "null" : input, exec.step(seq));
        call.verify();
        if (exec.context().options().recordStepInput() && Codec.utf8Length(call.input) > exec.maxPayloadBytes()) {
            throw new PayloadTooLargeException(Codec.utf8Length(call.input), exec.maxPayloadBytes());
        }
        return call;
    }

    public int seq() {
        return seq;
    }

    public String name() {
        return descriptor.name();
    }

    public Descriptor descriptor() {
        return descriptor;
    }

    /** The row as it was when the fragment started, or {@code null} for a step this code never reached before. */
    public StepResult recorded() {
        return recorded;
    }

    /** The row as the fragment knows it now: the recorded one, or what the fragment wrote since. */
    public StepResult current() {
        return exec.step(seq);
    }

    /** {@code {run_id}/{step_seq}}: the same for every attempt and every replay of this step. */
    public String idempotencyKey() {
        return exec.runId() + "/" + seq;
    }

    /** Digest of the step input, as recorded with the intent. */
    public String inputDigest() {
        return Codec.digestJson(input);
    }

    /** What the handler of attempt {@code attempt} receives. */
    public StepContext context(int attempt) {
        return new StepContext(exec.runId(), seq, idempotencyKey(), attempt);
    }

    /** Records the intent of an attempt in one fenced transaction and refreshes the fragment's copy of the row. */
    public StepResult writeIntent(int attempt) {
        StepResult row = exec.fencedValue(tx -> intentIn(tx, attempt));
        exec.remember(row, seq);
        return row;
    }

    /**
     * Appends the intent of an attempt and writes its row, inside a transaction the caller has
     * opened. The caller refreshes the fragment's copy once the transaction has committed.
     */
    public StepResult intentIn(Tx tx, int attempt) {
        RawJson keptInput = exec.context().options().recordStepInput() ? RawJson.of(input) : null;
        Payloads.Scheduled payload = Payloads.Scheduled.of(descriptor, inputDigest(), keptInput,
                idempotencyKey(), attempt);
        StepResult row = Journal.scheduled(payload, current(), tx.now());
        write(tx, EventType.STEP_SCHEDULED, payload, row);
        return row;
    }

    /** Appends the event that makes a scheduled step wait, and returns the waiting row. */
    public StepResult startWaitingIn(Tx tx, StepResult scheduled, Payloads.Waiting payload) {
        StepResult row = Journal.waiting(payload, scheduled);
        write(tx, EventType.STEP_WAITING, payload, row);
        return row;
    }

    /** Appends one event of this step and writes the row it produces. */
    public void write(Tx tx, EventType type, Object payload, StepResult row) {
        tx.append(type, seq, Json.encode(payload));
        tx.upsertStepResult(seq, row);
    }

    /** Replaces the fragment's copy of the row after the transaction that wrote it has committed. */
    public void remember(StepResult row) {
        exec.remember(row, seq);
    }

    private void verify() {
        if (recorded == null) {
            return;
        }
        Descriptor seen = recorded.descriptor();
        if (seen.kind() != descriptor.kind()) {
            throw new NondeterministicException(ErrorCodes.KIND_MISMATCH, "step " + seq + ": recorded "
                    + seen.kind() + " but the code called " + descriptor.kind());
        }
        if (!seen.name().equals(descriptor.name())) {
            throw new NondeterministicException(ErrorCodes.NAME_MISMATCH, "step " + seq + ": recorded '"
                    + seen.name() + "' but the code called '" + descriptor.name() + "'");
        }
        String digest = inputDigest();
        if (recorded.inputDigest() != null && !recorded.inputDigest().equals(digest)) {
            // the recorded result belongs to another input: replaying it would answer another question
            throw new NondeterministicException(ErrorCodes.INPUT_MISMATCH, "step " + seq + " (" + name()
                    + "): the input changed since its intent was recorded");
        }
        if (seen.fingerprint().equals(descriptor.fingerprint())) {
            return;
        }
        DriftPolicy policy = exec.driftPolicy();
        boolean replayRecorded = switch (policy.mode()) {
            case WARN -> true;
            case ALLOW -> matchesAny(policy.allow(), name());
            case FAIL -> false;
        };
        if (!replayRecorded) {
            throw new DriftException(seq, name(), seen.fingerprint(), descriptor.fingerprint());
        }
        LOG.warn("drift at step {} ({}) of run {}: the fingerprint changed from {} to {};"
                + " the recorded output is replayed under policy {}", seq, name(), exec.runId(),
                seen.fingerprint(), descriptor.fingerprint(), policy.mode());
    }

    private static boolean matchesAny(List<String> patterns, String name) {
        for (String pattern : patterns) {
            if (glob(pattern, name)) {
                return true;
            }
        }
        return false;
    }

    /** Glob match where {@code *} stands for any run of characters and {@code ?} for one. */
    private static boolean glob(String pattern, String text) {
        int p = 0;
        int t = 0;
        int star = -1;
        int mark = 0;
        while (t < text.length()) {
            if (p < pattern.length()
                    && (pattern.charAt(p) == '?' || pattern.charAt(p) == text.charAt(t))) {
                p++;
                t++;
            } else if (p < pattern.length() && pattern.charAt(p) == '*') {
                star = p++;
                mark = t;
            } else if (star >= 0) {
                p = star + 1;
                t = ++mark;
            } else {
                return false;
            }
        }
        while (p < pattern.length() && pattern.charAt(p) == '*') {
            p++;
        }
        return p == pattern.length();
    }
}
