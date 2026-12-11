package io.github.shangxinxiaolin.spool.journal.codec;

import io.github.shangxinxiaolin.spool.journal.projection.StepKind;

import java.lang.reflect.RecordComponent;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * JSON mapping for the payload records in {@code journal.payload}. It only understands the shapes
 * those records use: strings, booleans, boxed integers and longs, instants, raw JSON values, enums,
 * lists of strings and nested records. Names convert between camel case in Java and snake case on
 * the wire, which is what the Go prototype writes.
 *
 * <p>A {@link RawJson} component is written verbatim and read back as the original text, so a JSON
 * value is never encoded twice. A component whose key is absent in the input is {@code null}.
 */
public final class Json {

    private Json() {
    }

    public static String encode(Object value) {
        StringBuilder out = new StringBuilder();
        write(out, value);
        return out.toString();
    }

    public static <T> T decode(String json, Class<T> type) {
        JsonValue value = JsonValue.parse(json);
        Object decoded = read(value, type);
        if (decoded == null) {
            throw new JournalException("missing payload object");
        }
        return type.cast(decoded);
    }

    private static void write(StringBuilder out, Object value) {
        switch (value) {
            case null -> out.append("null");
            case String s -> writeString(out, s);
            case Boolean b -> out.append(b);
            case Integer i -> out.append(i);
            case Long l -> out.append(l);
            case Instant instant -> writeString(out, instant.toString());
            case RawJson raw -> out.append(raw.text());
            case Enum<?> e -> writeString(out, wire(e));
            case List<?> list -> {
                out.append('[');
                boolean first = true;
                for (Object item : list) {
                    if (!first) {
                        out.append(',');
                    }
                    first = false;
                    write(out, item);
                }
                out.append(']');
            }
            case Record record -> {
                out.append('{');
                RecordComponent[] components = record.getClass().getRecordComponents();
                boolean first = true;
                for (RecordComponent component : components) {
                    Object field = readComponent(record, component);
                    if (field == null) {
                        continue;
                    }
                    if (!first) {
                        out.append(',');
                    }
                    first = false;
                    writeString(out, snake(component.getName()));
                    out.append(':');
                    write(out, field);
                }
                out.append('}');
            }
            default -> throw new IllegalArgumentException("cannot encode " + value.getClass().getName());
        }
    }

    private static String wire(Enum<?> value) {
        if (value instanceof StepKind kind) {
            return kind.name();
        }
        throw new IllegalArgumentException("cannot encode enum " + value.getClass().getName());
    }

    private static Object read(JsonValue value, Class<?> type) {
        // before the null test: an explicit JSON null is a value for a raw field, not a missing one
        if (type == RawJson.class) {
            return new RawJson(value.raw());
        }
        Object node = value.node();
        if (node == null) {
            return null;
        }
        if (type == Boolean.class || type == boolean.class) {
            return cast(scalar(node), Boolean.class, "boolean");
        }
        if (type == String.class) {
            if (node instanceof String s) {
                return s;
            }
            // Numbers and literals are kept verbatim when a payload field is raw JSON text.
            return value.canonical();
        }
        if (type == Integer.class || type == int.class) {
            return Math.toIntExact(cast(scalar(node), Long.class, "integer"));
        }
        if (type == Long.class || type == long.class) {
            return cast(scalar(node), Long.class, "integer");
        }
        if (type == Instant.class) {
            return Instant.parse(cast(scalar(node), String.class, "timestamp"));
        }
        if (type == StepKind.class) {
            return StepKind.valueOf(cast(scalar(node), String.class, "step kind"));
        }
        if (type == List.class) {
            // the only list in the payloads is a list of strings, such as the approvers of a request
            if (!(node instanceof List<?> items)) {
                throw new JournalException("expected a list but got " + node.getClass().getSimpleName());
            }
            List<String> strings = new ArrayList<>();
            for (Object item : items) {
                strings.add(cast(read(new JsonValue(item), String.class), String.class, "string"));
            }
            return List.copyOf(strings);
        }
        if (type.isRecord()) {
            return readRecord(value, type);
        }
        throw new IllegalArgumentException("cannot decode " + type.getName());
    }

    /** Reads a record from a parsed object whose members are {@code JsonValue}s with their raw text. */
    private static Object readRecord(JsonValue value, Class<?> type) {
        Map<?, ?> fields = cast(value.node(), Map.class, type.getSimpleName());
        RecordComponent[] components = type.getRecordComponents();
        Object[] args = new Object[components.length];
        Class<?>[] parameterTypes = new Class<?>[components.length];
        for (int i = 0; i < components.length; i++) {
            RecordComponent component = components[i];
            parameterTypes[i] = component.getType();
            Object member = fields.get(snake(component.getName()));
            // an absent key leaves the component null; an explicit JSON null is a value, and for a
            // raw component that value is the text {@code null}
            args[i] = member instanceof JsonValue parsed ? read(parsed, component.getType()) : null;
        }
        try {
            return type.getDeclaredConstructor(parameterTypes).newInstance(args);
        } catch (ReflectiveOperationException e) {
            throw new JournalException("cannot construct " + type.getSimpleName() + ": " + e.getMessage());
        }
    }

    /**
     * Reads the parsed node without canonicalizing, so numbers stay exact. Containers are returned
     * as is.
     */
    private static Object scalar(Object node) {
        if (node == null || node instanceof String || node instanceof Boolean
                || node instanceof Map<?, ?> || node instanceof List<?>) {
            return node;
        }
        // A JSON number is kept as text. Only integers that fit in a long become numbers;
        // anything else (fractions, exponents, oversized integers) stays text and fails the
        // field conversion with a clear message.
        String text = ((JsonValue.NumberText) node).text();
        try {
            return Long.parseLong(text);
        } catch (NumberFormatException e) {
            return text;
        }
    }

    private static Object readComponent(Record record, RecordComponent component) {
        try {
            return component.getAccessor().invoke(record);
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException("cannot read " + component.getName(), e);
        }
    }

    private static <T> T cast(Object value, Class<T> type, String expected) {
        if (!type.isInstance(value)) {
            throw new JournalException("expected " + expected + " but got "
                    + (value == null ? "null" : value.getClass().getSimpleName()));
        }
        return type.cast(value);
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

    private static String snake(String camel) {
        StringBuilder out = new StringBuilder();
        for (int i = 0; i < camel.length(); i++) {
            char c = camel.charAt(i);
            if (c >= 'A' && c <= 'Z') {
                out.append('_').append((char) (c - 'A' + 'a'));
            } else {
                out.append(c);
            }
        }
        return out.toString();
    }
}
