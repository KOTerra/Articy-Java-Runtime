package com.articy.runtime.json;

import java.util.List;
import java.util.Map;

/**
 * Serialises plain Java values to compact JSON text.
 *
 * <p>Only the shapes the runtime actually persists are supported: {@code Map}, {@code List},
 * {@code String}, {@code Number}, {@code Boolean}, {@link JsonNode} and {@code null}. Anything else
 * is written as its {@code toString()} in quotes, which keeps a save from failing outright on an
 * unexpected value.
 */
public final class JsonWriter {

    private final StringBuilder sb = new StringBuilder();

    /** Tracks whether the value about to be written is the first in its container. */
    private boolean needComma;

    public JsonWriter beginObject() {
        separate();
        sb.append('{');
        needComma = false;
        return this;
    }

    public JsonWriter endObject() {
        sb.append('}');
        needComma = true;
        return this;
    }

    public JsonWriter beginArray() {
        separate();
        sb.append('[');
        needComma = false;
        return this;
    }

    public JsonWriter endArray() {
        sb.append(']');
        needComma = true;
        return this;
    }

    /** Writes a field name. The next call must write that field's value. */
    public JsonWriter name(String name) {
        separate();
        writeString(sb, name);
        sb.append(':');
        needComma = false;
        return this;
    }

    public JsonWriter value(String text) {
        separate();
        if (text == null) {
            sb.append("null");
        } else {
            writeString(sb, text);
        }
        needComma = true;
        return this;
    }

    public JsonWriter value(long number) {
        separate();
        sb.append(number);
        needComma = true;
        return this;
    }

    public JsonWriter value(int number) {
        return value((long) number);
    }

    public JsonWriter value(double number) {
        separate();
        // Keeps the trailing ".0" so the value reloads as a double rather than an integer.
        sb.append(Double.isNaN(number) || Double.isInfinite(number) ? "null" : Double.toString(number));
        needComma = true;
        return this;
    }

    public JsonWriter value(boolean b) {
        separate();
        sb.append(b);
        needComma = true;
        return this;
    }

    public JsonWriter nullValue() {
        separate();
        sb.append("null");
        needComma = true;
        return this;
    }

    /** Writes an arbitrary Java value, recursing through maps and lists. */
    public JsonWriter value(Object object) {
        separate();
        writeAny(object);
        needComma = true;
        return this;
    }

    private void separate() {
        if (needComma) {
            sb.append(',');
        }
    }

    private void writeAny(Object object) {
        if (object == null) {
            sb.append("null");
            return;
        }
        if (object instanceof JsonNode) {
            ((JsonNode) object).write(sb);
            return;
        }
        if (object instanceof String) {
            writeString(sb, (String) object);
            return;
        }
        if (object instanceof Boolean) {
            sb.append(object);
            return;
        }
        if (object instanceof Integer || object instanceof Long
                || object instanceof Short || object instanceof Byte) {
            sb.append(((Number) object).longValue());
            return;
        }
        if (object instanceof Number) {
            double d = ((Number) object).doubleValue();
            // JSON has no NaN or infinity; degrade to null rather than emitting invalid text.
            if (Double.isNaN(d) || Double.isInfinite(d)) {
                sb.append("null");
            } else {
                sb.append(Double.toString(d));
            }
            return;
        }
        if (object instanceof Map) {
            sb.append('{');
            boolean first = true;
            for (Object entryObject : ((Map<?, ?>) object).entrySet()) {
                Map.Entry<?, ?> entry = (Map.Entry<?, ?>) entryObject;
                if (!first) {
                    sb.append(',');
                }
                first = false;
                Object key = entry.getKey();
                writeString(sb, key == null ? "null" : key.toString());
                sb.append(':');
                writeAny(entry.getValue());
            }
            sb.append('}');
            return;
        }
        if (object instanceof List) {
            sb.append('[');
            boolean first = true;
            for (Object item : (List<?>) object) {
                if (!first) {
                    sb.append(',');
                }
                first = false;
                writeAny(item);
            }
            sb.append(']');
            return;
        }
        writeString(sb, object.toString());
    }

    @Override
    public String toString() {
        return sb.toString();
    }

    /** Appends {@code text} as a quoted, escaped JSON string. */
    static void writeString(StringBuilder out, String text) {
        out.append('"');
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            switch (c) {
                case '"': out.append("\\\""); break;
                case '\\': out.append("\\\\"); break;
                case '\b': out.append("\\b"); break;
                case '\f': out.append("\\f"); break;
                case '\n': out.append("\\n"); break;
                case '\r': out.append("\\r"); break;
                case '\t': out.append("\\t"); break;
                default:
                    if (c < 0x20) {
                        out.append("\\u");
                        String hex = Integer.toHexString(c);
                        for (int pad = hex.length(); pad < 4; pad++) {
                            out.append('0');
                        }
                        out.append(hex);
                    } else {
                        out.append(c);
                    }
                    break;
            }
        }
        out.append('"');
    }
}
