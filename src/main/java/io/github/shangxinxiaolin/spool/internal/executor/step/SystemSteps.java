package io.github.shangxinxiaolin.spool.internal.executor.step;

import io.github.shangxinxiaolin.spool.internal.executor.Execution;
import io.github.shangxinxiaolin.spool.internal.executor.support.Fingerprints;
import io.github.shangxinxiaolin.spool.journal.codec.Json;
import io.github.shangxinxiaolin.spool.journal.codec.RawJson;
import io.github.shangxinxiaolin.spool.journal.event.EventType;
import io.github.shangxinxiaolin.spool.journal.payload.Payloads;
import io.github.shangxinxiaolin.spool.journal.projection.Descriptor;
import io.github.shangxinxiaolin.spool.journal.projection.Journal;
import io.github.shangxinxiaolin.spool.journal.projection.StepKind;
import io.github.shangxinxiaolin.spool.journal.projection.StepResult;
import io.github.shangxinxiaolin.spool.journal.projection.StepState;

import java.time.Instant;

/**
 * The two implicit steps. {@link #clock} is an {@code EFFECT} named {@code sys.clock} whose output
 * is the database clock, so that time read by agent code is recorded and replays identically.
 * {@link #patch} is the one-shot branch marker of code evolution: the first evaluation records it,
 * and every replay reads the recorded value.
 */
public final class SystemSteps {

    /** Name of the implicit clock step. */
    public static final String CLOCK_NAME = "sys.clock";

    private SystemSteps() {
    }

    /** Reads the database clock once and records it as an implicit step. */
    public static Instant clock(Execution exec) {
        Descriptor descriptor = new Descriptor(StepKind.EFFECT, CLOCK_NAME, Fingerprints.named(CLOCK_NAME));
        StepCall call = StepCall.open(exec, descriptor, null);
        StepResult rec = call.recorded();
        if (rec != null) {
            if (rec.state() != StepState.SUCCEEDED) {
                throw new IllegalStateException("clock step " + call.seq() + " is " + rec.state());
            }
            return Instant.parse(Json.decode(rec.output(), String.class));
        }
        // reading the clock is the handler, so intent and receipt share one transaction
        StepResult row = exec.fencedValue(tx -> {
            StepResult intent = call.intentIn(tx, 1);
            Payloads.Completed payload = new Payloads.Completed(RawJson.ofString(tx.now().toString()));
            StepResult completed = Journal.completed(payload, intent, tx.now());
            call.write(tx, EventType.STEP_COMPLETED, payload, completed);
            return completed;
        });
        call.remember(row);
        return Instant.parse(Json.decode(row.output(), String.class));
    }

    /**
     * Evaluates a branch marker. Where this position already holds the marker for
     * {@code patchId}, the recorded value is returned. Where it holds some other step, the run got
     * here under the old code: the marker takes no step number and the old path is taken. Where
     * nothing is recorded, this is new ground: the marker is written and the new path is taken.
     */
    public static boolean patch(Execution exec, String patchId) {
        if (patchId == null || patchId.isBlank()) {
            throw new IllegalArgumentException("patch id is required");
        }
        exec.enter();
        Descriptor descriptor = Descriptor.patch();
        int position = exec.calls() + 1;
        StepResult rec = exec.step(position);
        if (rec != null) {
            if (rec.state() == StepState.SUCCEEDED && descriptor.equals(rec.descriptor())
                    && patchId.equals(rec.patchId())) {
                exec.nextStep();
                return "true".equals(rec.output());
            }
            return false;
        }
        int seq = exec.nextStep();
        StepResult row = exec.fencedValue(tx -> {
            Payloads.Patch payload = new Payloads.Patch(patchId, true);
            StepResult marked = Journal.patched(payload, exec.runId(), seq, tx.now());
            tx.append(EventType.PATCH_MARKER, seq, Json.encode(payload));
            tx.upsertStepResult(seq, marked);
            return marked;
        });
        exec.remember(row, seq);
        return true;
    }
}
