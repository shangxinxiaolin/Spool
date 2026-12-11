package io.github.shangxinxiaolin.spool.journal;

import io.github.shangxinxiaolin.spool.journal.codec.Codec;
import io.github.shangxinxiaolin.spool.journal.codec.JournalException;
import io.github.shangxinxiaolin.spool.journal.codec.Json;
import io.github.shangxinxiaolin.spool.journal.codec.RawJson;
import io.github.shangxinxiaolin.spool.journal.event.Event;
import io.github.shangxinxiaolin.spool.journal.event.EventType;
import io.github.shangxinxiaolin.spool.journal.payload.Payloads;
import io.github.shangxinxiaolin.spool.journal.payload.RecordedError;
import io.github.shangxinxiaolin.spool.journal.projection.Descriptor;
import io.github.shangxinxiaolin.spool.journal.projection.Journal;
import io.github.shangxinxiaolin.spool.journal.projection.StepKind;
import io.github.shangxinxiaolin.spool.journal.projection.StepResult;
import io.github.shangxinxiaolin.spool.journal.projection.StepState;

import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Mirrors the Go fold tests: one successful step, a retry that ends failed, waits and a patch,
 * a terminal event freezing the projection, and the histories fold must reject.
 */
class JournalTest {

    private static final Instant INSTANT = Instant.parse("2026-01-01T12:00:00Z");

    @Test
    void reconstructsCompletedStep() {
        List<Event> events = history(
                event(EventType.RUN_STARTED, 0, 1, new Payloads.Started("refund", "1")),
                schedule("TOOL", 1, 1, 1),
                event(EventType.STEP_COMPLETED, 1, 1, new Payloads.Completed(RawJson.of("{\"refund_id\":\"r-42\"}"))),
                event(EventType.RUN_COMPLETED, 0, 1, new Payloads.Completed(RawJson.NULL)));

        StepResult initial = Journal.fold(events.subList(0, 2)).get(1);
        assertEquals(StepState.SCHEDULED, initial.state());
        assertNull(initial.output());

        StepResult done = Journal.fold(events).get(1);
        assertEquals(StepState.SUCCEEDED, done.state());
        assertEquals("{\"refund_id\":\"r-42\"}", done.output());
        assertEquals(initial.descriptor(), done.descriptor());
        assertEquals(initial.idempotencyKey(), done.idempotencyKey());
        assertEquals(1, done.attempt());
    }

    @Test
    void retryHistory() {
        Payloads.Failed first = new Payloads.Failed(
                new RecordedError("Transient", "busy", ""), 1, INSTANT, "backoff");
        List<Event> events = history(
                schedule("TOOL", 1, 1, 1),
                event(EventType.STEP_FAILED, 1, 1, first),
                event(EventType.TIMER_FIRED, 1, 0, new Payloads.Timer("backoff", "retry", INSTANT)),
                event(EventType.RUN_RECOVERED, 0, 2, new Payloads.Recovered(1, 2, "w1")),
                schedule("TOOL", 1, 2, 2),
                event(EventType.STEP_FAILED, 1, 2,
                        new Payloads.Failed(new RecordedError("Permanent", "", "denied"), 2, null, null)));

        String[] waits = {"", "retry", "retry_ready", "retry_ready", "", ""};
        StepState[] states = {
                StepState.SCHEDULED, StepState.WAITING, StepState.WAITING,
                StepState.WAITING, StepState.SCHEDULED, StepState.FAILED};
        int[] attempts = {1, 1, 1, 1, 2, 2};
        for (int n = 1; n <= events.size(); n++) {
            StepResult step = Journal.fold(events.subList(0, n)).get(1);
            assertEquals(states[n - 1], step.state(), "prefix " + n);
            assertEquals(waits[n - 1], step.waitKind(), "prefix " + n);
            assertEquals(attempts[n - 1], step.attempt(), "prefix " + n);
        }
        assertEquals("denied", Journal.fold(events).get(1).error().message());
    }

    @Test
    void waitsAndPatch() {
        RawJson resolution = RawJson.of("{\"accepted\":false}");
        List<Event> events = history(
                schedule("APPROVAL", 1, 1, 1),
                event(EventType.STEP_WAITING, 1, 1, new Payloads.Waiting("approval", "a", null)),
                event(EventType.APPROVAL_RESOLVED, 0, 0, new Payloads.Approval("a", "Rejected", "user", "")),
                event(EventType.STEP_RESUMED, 1, 0, new Payloads.Resumed(resolution)),
                schedule("SUB_AGENT", 2, 1, 1),
                event(EventType.CHILD_STARTED, 2, 1, new Payloads.Child("child")),
                event(EventType.STEP_WAITING, 2, 1, new Payloads.Waiting("child", "child", null)),
                event(EventType.STEP_RESUMED, 2, 0, new Payloads.Resumed(resolution)),
                event(EventType.SIGNAL_RECEIVED, 0, 0, new Payloads.Signal("s", "ready", RawJson.NULL)),
                schedule("SIGNAL_WAIT", 3, 1, 1),
                event(EventType.STEP_RESUMED, 3, 1, new Payloads.Resumed(resolution)),
                event(EventType.PATCH_MARKER, 4, 1, new Payloads.Patch("fix", true)),
                schedule("TIMER", 5, 1, 1),
                event(EventType.STEP_WAITING, 5, 1, new Payloads.Waiting("timer", "sleep", null)),
                event(EventType.TIMER_FIRED, 5, 0, new Payloads.Timer("sleep", "sleep", INSTANT)),
                event(EventType.STEP_RESUMED, 5, 0, new Payloads.Resumed(resolution)));

        Map<Integer, StepResult> steps = Journal.fold(events);
        assertEquals(5, steps.size());
        steps.values().forEach(step -> assertEquals(StepState.SUCCEEDED, step.state()));
        assertEquals("child", steps.get(2).childRunId());
        assertEquals("fix", steps.get(4).patchId());
        assertEquals(Descriptor.patch(), steps.get(4).descriptor());
        assertEquals("true", steps.get(4).output());
        assertEquals("{\"accepted\":false}", steps.get(3).output());
    }

    @Test
    void terminalEventFreezesProjection() {
        Event scheduled = schedule("TOOL", 1, 1, 1);
        List<Event> terminals = List.of(
                event(EventType.RUN_FAILED, 0, 0, new Payloads.RunFailed(new RecordedError("Timeout", "", ""))),
                event(EventType.RUN_CANCELLED, 0, 1, new Payloads.Cancelled("cancel")),
                event(EventType.RUN_CONTINUED, 0, 1, new Payloads.Continued("next")));
        for (Event terminal : terminals) {
            List<Event> events = history(
                    scheduled,
                    event(EventType.RUN_CANCEL_REQUESTED, 0, 0, new Payloads.CancelRequested("client", "cancel")),
                    terminal);
            assertEquals(StepState.SCHEDULED, Journal.fold(events).get(1).state());
            List<Event> extended = new ArrayList<>(events);
            extended.add(event(EventType.STEP_COMPLETED, 1, 1, new Payloads.Completed(RawJson.NULL)));
            assertThrows(JournalException.class, () -> Journal.fold(withSequence(extended)));
        }
    }

    @Test
    void rejectsInvalidHistory() {
        Event scheduled = schedule("TOOL", 1, 1, 1);
        Event completed = event(EventType.STEP_COMPLETED, 1, 1, new Payloads.Completed(RawJson.NULL));

        assertThrows(JournalException.class, () -> Journal.fold(history(schedule("TOOL", 0, 1, 1))));
        assertThrows(JournalException.class, () -> Journal.fold(history(schedule("TOOL", 1, 2, 1))));
        assertThrows(JournalException.class, () -> Journal.fold(history(scheduled, scheduled)));
        assertThrows(JournalException.class, () -> Journal.fold(history(completed)));
        assertThrows(JournalException.class, () -> Journal.fold(history(scheduled, completed, completed)));
        assertThrows(JournalException.class, () -> Journal.fold(List.of(scheduled, completed)));

        Event first = schedule("TOOL", 1, 1, 2);
        Event stale = event(EventType.STEP_COMPLETED, 1, 1, new Payloads.Completed(RawJson.NULL));
        assertThrows(JournalException.class, () -> Journal.fold(history(first, stale)));
    }

    @Test
    void digestIgnoresKeyOrderAndNormalizesZero() {
        String a = Codec.digestJson("{\"b\":[-0,9007199254740993],\"a\":1}");
        String b = Codec.digestJson("{ \"a\":1, \"b\":[0,9007199254740993] }");
        assertEquals(a, b);
        assertTrue(Codec.isDigest(a));
        assertTrue(!a.equals(Codec.digestJson("{\"a\":1,\"b\":[0,9007199254740992]}")));

        assertEquals(Codec.digestJson("[1.0]"), Codec.digestJson("[1]"));
        assertEquals(Codec.digestJson("{\"x\":1e2}"), Codec.digestJson("{\"x\":100}"));
        assertEquals(Codec.digestJson("{\"x\":1.50}"), Codec.digestJson("{\"x\":1.5}"));
        assertThrows(IllegalArgumentException.class, () -> Codec.digestJson("true false"));
    }

    @Test
    void digestFollowsRfc8785StringsAndKeyOrder() {
        // RFC 8785: no HTML escaping, U+2028 left alone, keys ordered by UTF-16 code unit
        assertEquals(Codec.digestJson("{\"k\":\"<>&\"}"), Codec.digestJson("{\"k\" : \"<>&\"}"));
        assertEquals(
                Codec.digestJson("{\"k\":\"\\u003c\\u003e\\u0026\"}"),
                Codec.digestJson("{\"k\":\"<>&\"}"));
        assertEquals(
                Codec.digestJson("{\"\\ud83d\\ude00\":2,\"\\ue000\":1}"),
                Codec.digestJson("{\"\\ue000\":1,\"\\ud83d\\ude00\":2}"));
    }

    @Test
    void payloadRoundTrips() {
        Payloads.Scheduled scheduled = Payloads.Scheduled.of(
                new Descriptor(StepKind.TOOL, "refund", Codec.digestJson("{\"order\":1}")),
                Codec.digestJson("{\"order\":1}"), null, "refund-order-1", 1);
        Payloads.Scheduled decoded = Json.decode(Json.encode(scheduled), Payloads.Scheduled.class);
        assertEquals(scheduled, decoded);
        assertEquals(scheduled.descriptor(), decoded.descriptor());
    }

    private static Event schedule(String kind, int step, int attempt, long epoch) {
        String digest = Codec.digestJson("{\"order\":1}");
        return event(EventType.STEP_SCHEDULED, step, epoch, Payloads.Scheduled.of(
                new Descriptor(StepKind.valueOf(kind), "refund", digest),
                digest, null, "refund-order-1", attempt));
    }

    private static Event event(EventType type, int step, long epoch, Object payload) {
        return new Event("run-A", 1, type, step, Json.encode(payload), epoch, INSTANT);
    }

    private static List<Event> history(Event... events) {
        return withSequence(List.of(events));
    }

    private static List<Event> withSequence(List<Event> events) {
        List<Event> numbered = new ArrayList<>();
        for (int i = 0; i < events.size(); i++) {
            Event event = events.get(i);
            numbered.add(new Event(
                    event.runId(), i + 1L, event.type(), event.stepSeq(),
                    event.payload(), event.writerEpoch(), event.createdAt()));
        }
        return numbered;
    }
}
