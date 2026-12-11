package io.github.shangxinxiaolin.spool.journal.codec;

import io.github.shangxinxiaolin.spool.journal.payload.Payloads;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

/** The wire rules that are easy to get wrong: raw values, missing fields and explicit nulls. */
class JsonProbeTest {

    @Test
    void patchFieldNames() {
        String json = Json.encode(new Payloads.Patch("fix", true));
        assertEquals("{\"patch_id\":\"fix\",\"value\":true}", json);
    }

    @Test
    void rawValueIsEmbeddedVerbatimNotAsString() {
        String json = Json.encode(new Payloads.Completed(RawJson.of("{\"a\": 1, \"b\":[1, 2]}")));

        assertEquals("{\"output\":{\"a\": 1, \"b\":[1, 2]}}", json);
        assertEquals("{\"a\": 1, \"b\":[1, 2]}", Json.decode(json, Payloads.Completed.class).output().text());
    }

    @Test
    void scheduledDescriptorIsFlatAndOmitsAbsentInput() {
        Payloads.Scheduled scheduled = new Payloads.Scheduled("TOOL", "refund", "ab", "cd", null, "k", 1);

        assertEquals("{\"kind\":\"TOOL\",\"name\":\"refund\",\"fingerprint\":\"ab\","
                + "\"input_digest\":\"cd\",\"idempotency_key\":\"k\",\"attempt\":1}", Json.encode(scheduled));
        assertNull(Json.decode(Json.encode(scheduled), Payloads.Scheduled.class).input());
    }

    @Test
    void rawNullIsAValueNotAMissingField() {
        Payloads.Resumed resumed = Json.decode("{\"resolution\":null}", Payloads.Resumed.class);

        assertEquals("null", resumed.resolution().text());
    }

    @Test
    void duplicateKeysAreRejectedEvenWhenTheValueIsNull() {
        assertThrows(IllegalArgumentException.class, () -> JsonValue.parse("{\"a\":null,\"a\":1}"));
    }

    @Test
    void nestedRecordKeepsRawText() {
        // the space before the inner closing brace is part of the value, so it is part of its text
        String json = "{\"signal_id\":\"s\",\"name\":\"n\",\"payload\": {\"x\":[ 3 ] }}";
        Payloads.Signal signal = Json.decode(json, Payloads.Signal.class);

        assertEquals("{\"x\":[ 3 ] }", signal.payload().text());
        assertEquals("{\"x\":[3]}", signal.payload().canonical());
    }

    @Test
    void mapRoundTripIsStableForBusinessValues() {
        String business = "{\"amount\": 12.5, \"note\": \"a<b>&c\", \"flags\": [true, null]}";
        RawJson raw = RawJson.of(business);

        assertEquals(business, Json.decode(Json.encode(new Payloads.Completed(raw)), Payloads.Completed.class)
                .output().text());
    }

    @Test
    void aNulEscapeIsRefusedBecauseNoBackendKeepsIt() {
        // PostgreSQL rejects the NUL escape inside JSON, so a step output carrying it would never
        // get its receipt there: the text is refused here, before anything is written, everywhere
        assertThrows(IllegalArgumentException.class, () -> RawJson.of("{\"s\":\"a\\u0000b\"}"));
    }

    @Test
    void anUnpairedSurrogateEscapeIsRefusedButAPairIsText() {
        assertThrows(IllegalArgumentException.class, () -> RawJson.of("{\"s\":\"\\ud83d\"}"));
        assertThrows(IllegalArgumentException.class, () -> RawJson.of("{\"s\":\"x\\ude00\"}"));

        assertEquals("\"" + new String(Character.toChars(0x1F600)) + "\"",
                RawJson.of("\"\\ud83d\\ude00\"").canonical());
    }
}
