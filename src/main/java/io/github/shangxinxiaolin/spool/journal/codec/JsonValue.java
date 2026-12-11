package io.github.shangxinxiaolin.spool.journal.codec;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * Minimal JSON reader that keeps numbers as text. {@link Codec#digestJson} needs that: converting
 * through {@code double} would collapse integers above 2^53, and the canonical form rejects
 * fractions and exponents outright.
 */
final class JsonValue {

    private final Object value;
    private final String source;

    JsonValue(Object value) {
        this(value, null);
    }

    JsonValue(Object value, String source) {
        this.value = value;
        this.source = source;
    }

    /** The parsed node: null, Boolean, String, NumberText, List or Map. Package-private on purpose. */
    Object node() {
        return value;
    }

    /**
     * The text of this value exactly as it appeared in the input, without leading or trailing
     * whitespace. Values built in memory rather than parsed fall back to {@link #canonical()}.
     */
    String raw() {
        return source == null ? canonical() : source;
    }

    static JsonValue parse(String json) {
        if (json == null) {
            throw new IllegalArgumentException("digest: expected one JSON value");
        }
        Parser parser = new Parser(json);
        JsonValue value = parser.parseValue();
        parser.skipWhitespace();
        if (!parser.done()) {
            throw new IllegalArgumentException("digest: trailing data after JSON value");
        }
        return value;
    }

    /** Canonical JSON: keys sorted by code point, no insignificant whitespace, integers only. */
    String canonical() {
        StringBuilder out = new StringBuilder();
        write(out);
        return out.toString();
    }

    private void write(StringBuilder out) {
        writeNode(out, value);
    }

    /** Containers hold nested {@code JsonValue}s; scalars hold their unwrapped node. */
    private static void writeNode(StringBuilder out, Object node) {
        if (node instanceof JsonValue nested) {
            nested.write(out);
            return;
        }
        switch (node) {
            case null -> out.append("null");
            case Boolean b -> out.append(b ? "true" : "false");
            case String s -> writeString(out, s);
            case NumberText n -> out.append(n.canonical());
            case List<?> list -> {
                out.append('[');
                for (int i = 0; i < list.size(); i++) {
                    if (i > 0) {
                        out.append(',');
                    }
                    writeNode(out, list.get(i));
                }
                out.append(']');
            }
            case Map<?, ?> map -> {
                out.append('{');
                boolean first = true;
                for (Map.Entry<?, ?> entry : map.entrySet()) {
                    if (!first) {
                        out.append(',');
                    }
                    first = false;
                    writeString(out, (String) entry.getKey());
                    out.append(':');
                    writeNode(out, entry.getValue());
                }
                out.append('}');
            }
            default -> throw new IllegalStateException("unexpected JSON node " + node.getClass());
        }
    }

    private static void writeString(StringBuilder out, String s) {
        out.append('"');
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '"' -> out.append("\\\"");
                case '\\' -> out.append("\\\\");
                case '\b' -> out.append("\\b");
                case '\f' -> out.append("\\f");
                case '\n' -> out.append("\\n");
                case '\r' -> out.append("\\r");
                case '\t' -> out.append("\\t");
                default -> {
                    if (c < 0x20) {
                        out.append(String.format("\\u%04x", (int) c));
                    } else {
                        out.append(c);
                    }
                }
            }
        }
        out.append('"');
    }

    /** A JSON number kept verbatim so large integers survive the round trip. */
    record NumberText(String text) {

        /**
         * Canonical digits. An integer keeps its text (big ones included), so {@code -0} becomes
         * {@code 0}. Any other number is written as the plain decimal without trailing zeros and
         * without an exponent: {@code 1.50} and {@code 1.5e0} both become {@code 1.5}. The rule is
         * the same in every language and needs no floating point.
         */
        String canonical() {
            if (text.indexOf('.') < 0 && text.indexOf('e') < 0 && text.indexOf('E') < 0) {
                return "-0".equals(text) ? "0" : text;
            }
            return new BigDecimal(text).stripTrailingZeros().toPlainString();
        }
    }

    private static final class Parser {

        private final String json;
        private int pos;

        Parser(String json) {
            this.json = json;
        }

        boolean done() {
            return pos >= json.length();
        }

        JsonValue parseValue() {
            skipWhitespace();
            if (done()) {
                throw error("unexpected end of input");
            }
            int start = pos;
            char c = json.charAt(pos);
            Object node = switch (c) {
                case '{' -> parseObject().node();
                case '[' -> parseArray().node();
                case '"' -> parseString();
                case 't' -> literal("true", Boolean.TRUE).node();
                case 'f' -> literal("false", Boolean.FALSE).node();
                case 'n' -> literal("null", null).node();
                default -> {
                    if (c == '-' || (c >= '0' && c <= '9')) {
                        yield parseNumber().node();
                    }
                    throw error("unexpected character '" + c + "'");
                }
            };
            return new JsonValue(node, json.substring(start, pos));
        }

        private JsonValue parseObject() {
            pos++;
            Map<String, Object> fields = new TreeMap<>();
            skipWhitespace();
            if (peek('}')) {
                pos++;
                return new JsonValue(fields);
            }
            while (true) {
                skipWhitespace();
                if (done() || json.charAt(pos) != '"') {
                    throw error("expected object key");
                }
                String key = parseString();
                skipWhitespace();
                expect(':');
                // the value is kept as a JsonValue so that its raw text survives; a JSON null is a
                // non-null object here, which is what makes the duplicate-key check work for it too
                if (fields.put(key, parseValue()) != null) {
                    throw error("duplicate object key \"" + key + "\"");
                }
                skipWhitespace();
                if (peek('}')) {
                    pos++;
                    return new JsonValue(fields);
                }
                expect(',');
            }
        }

        private JsonValue parseArray() {
            pos++;
            List<Object> items = new ArrayList<>();
            skipWhitespace();
            if (peek(']')) {
                pos++;
                return new JsonValue(items);
            }
            while (true) {
                items.add(parseValue());
                skipWhitespace();
                if (peek(']')) {
                    pos++;
                    return new JsonValue(items);
                }
                expect(',');
            }
        }

        private String parseString() {
            pos++;
            StringBuilder out = new StringBuilder();
            while (!done()) {
                char c = json.charAt(pos++);
                if (c == '"') {
                    return out.toString();
                }
                if (c == '\\') {
                    if (done()) {
                        throw error("truncated escape");
                    }
                    char esc = json.charAt(pos++);
                    switch (esc) {
                        case '"', '\\', '/' -> out.append(esc);
                        case 'b' -> out.append('\b');
                        case 'f' -> out.append('\f');
                        case 'n' -> out.append('\n');
                        case 'r' -> out.append('\r');
                        case 't' -> out.append('\t');
                        case 'u' -> unicode(out);
                        default -> throw error("invalid escape \\" + esc);
                    }
                } else if (c < 0x20) {
                    throw error("unescaped control character");
                } else {
                    out.append(c);
                }
            }
            throw error("unterminated string");
        }

        /**
         * A backslash-u escape, on its own or as half of a surrogate pair. Two escapes are
         * refused although JSON allows them: the NUL escape (backslash-u-0000) and an unpaired
         * surrogate. PostgreSQL rejects both, so a step output carrying either would have its
         * receipt refused on that backend over and over; refusing it here fails the step cleanly,
         * on every backend alike.
         */
        private void unicode(StringBuilder out) {
            char code = parseHex4();
            if (code == 0) {
                throw error("\\u0000 cannot be stored");
            }
            if (Character.isHighSurrogate(code)) {
                if (!json.startsWith("\\u", pos)) {
                    throw error("unpaired high surrogate");
                }
                pos += 2;
                char low = parseHex4();
                if (!Character.isLowSurrogate(low)) {
                    throw error("unpaired high surrogate");
                }
                out.append(code).append(low);
            } else if (Character.isLowSurrogate(code)) {
                throw error("unpaired low surrogate");
            } else {
                out.append(code);
            }
        }

        private char parseHex4() {
            if (pos + 4 > json.length()) {
                throw error("truncated unicode escape");
            }
            int code = 0;
            for (int i = 0; i < 4; i++) {
                int digit = Character.digit(json.charAt(pos++), 16);
                if (digit < 0) {
                    throw error("invalid unicode escape");
                }
                code = (code << 4) + digit;
            }
            return (char) code;
        }

        private JsonValue parseNumber() {
            int start = pos;
            if (peek('-')) {
                pos++;
            }
            if (done() || !digit(json.charAt(pos))) {
                throw error("invalid number");
            }
            if (json.charAt(pos) == '0') {
                pos++;
            } else {
                while (!done() && digit(json.charAt(pos))) {
                    pos++;
                }
            }
            if (!done() && json.charAt(pos) == '.') {
                pos++;
                int fraction = pos;
                while (!done() && digit(json.charAt(pos))) {
                    pos++;
                }
                if (pos == fraction) {
                    throw error("invalid fraction");
                }
            }
            if (!done() && (json.charAt(pos) == 'e' || json.charAt(pos) == 'E')) {
                pos++;
                if (!done() && (json.charAt(pos) == '+' || json.charAt(pos) == '-')) {
                    pos++;
                }
                int exponent = pos;
                while (!done() && digit(json.charAt(pos))) {
                    pos++;
                }
                if (pos == exponent) {
                    throw error("invalid exponent");
                }
            }
            return new JsonValue(new NumberText(json.substring(start, pos)));
        }

        private JsonValue literal(String text, Object value) {
            if (!json.startsWith(text, pos)) {
                throw error("expected " + text);
            }
            pos += text.length();
            return new JsonValue(value);
        }

        void skipWhitespace() {
            while (!done()) {
                char c = json.charAt(pos);
                if (c != ' ' && c != '\n' && c != '\r' && c != '\t') {
                    return;
                }
                pos++;
            }
        }

        private void expect(char c) {
            if (!peek(c)) {
                throw error("expected '" + c + "'");
            }
            pos++;
        }

        private boolean peek(char c) {
            return !done() && json.charAt(pos) == c;
        }

        private static boolean digit(char c) {
            return c >= '0' && c <= '9';
        }

        private IllegalArgumentException error(String message) {
            return new IllegalArgumentException("digest: " + message + " at offset " + pos);
        }
    }
}
