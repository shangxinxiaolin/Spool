package io.github.shangxinxiaolin.spool.journal.codec;

import java.util.Objects;

/**
 * A JSON value carried verbatim: step inputs and outputs, signal payloads and wait resolutions.
 * Encoding writes {@code text} as it is instead of wrapping it in a JSON string, which is what the
 * Go prototype's {@code json.RawMessage} does; decoding gives back the original text. A field that is
 * absent stays {@code null} in Java, so "missing" and "explicit JSON null" stay distinguishable.
 *
 * <p>The text has to be one JSON value that every backend can store as written. Two escapes that
 * JSON allows are therefore refused: the NUL escape (backslash-u-0000) and an unpaired surrogate,
 * neither of which PostgreSQL keeps.
 */
public record RawJson(String text) {

    /** The JSON {@code null} value. */
    public static final RawJson NULL = new RawJson("null");

    public RawJson {
        Objects.requireNonNull(text, "text");
        JsonValue.parse(text);
    }

    /** Wraps JSON text after checking that it is exactly one JSON value. */
    public static RawJson of(String text) {
        return new RawJson(text);
    }

    /** A JSON string value. */
    public static RawJson ofString(String value) {
        return new RawJson(Json.encode(Objects.requireNonNull(value, "value")));
    }

    /** A JSON object built from a record. */
    public static RawJson ofRecord(Object record) {
        return new RawJson(Json.encode(Objects.requireNonNull(record, "record")));
    }

    /** The canonical digest input of this value. */
    public String canonical() {
        return JsonValue.parse(text).canonical();
    }
}
