package com.articy.runtime.json;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * A minimal, dependency-free JSON tree node.
 *
 * <p>This exists because the runtime previously parsed articy exports with Jackson. Jackson's
 * databind reaches for {@code VarHandle}, {@code java.beans} introspection, {@code java.util.stream}
 * and {@code AccessController}, none of which exist in the stripped-down class library used by
 * ahead-of-time targets such as the Clearwing transpiler that backs the console and Xbox/UWP
 * builds. Articy exports only ever need the read-only tree API, so carrying a full databinding
 * stack was paying a very large portability cost for a very small slice of function.
 *
 * <p>The method names deliberately mirror the subset of Jackson's {@code JsonNode} the loader used,
 * so the call sites did not have to change shape when the dependency was dropped.
 *
 * <p>Absent values are represented by a shared {@link #missing()} node rather than {@code null}, so
 * chained lookups on optional export sections stay null-safe exactly as they were under Jackson.
 */
public final class JsonNode implements Iterable<JsonNode> {

    private enum Kind { OBJECT, ARRAY, STRING, NUMBER, BOOLEAN, NULL, MISSING }

    private static final JsonNode MISSING = new JsonNode(Kind.MISSING, null, false);
    private static final JsonNode NULL = new JsonNode(Kind.NULL, null, false);

    private final Kind kind;
    private final Object value;

    /**
     * Whether a {@code NUMBER} was written as an integer literal (no decimal point or exponent).
     *
     * <p>Tracked because articy variable sets are typed: an integer variable must round-trip as an
     * {@code Integer} and not silently widen to a {@code Double}, or the variable manager's type
     * enforcement rejects it after a save/load cycle. Jackson preserved this distinction by binding
     * untyped integral numbers to {@code Integer}/{@code Long}; this flag lets {@link #asJavaValue()}
     * reproduce that behaviour without a databinding layer.
     *
     * <p>When set, {@link #value} holds a {@code Long}; otherwise it holds a {@code Double}. Integral
     * numbers must not be kept as doubles: articy ids are 64-bit and commonly need more than the 53
     * bits of mantissa a double provides, so storing them as doubles would silently round them.
     */
    private final boolean integral;

    private JsonNode(Kind kind, Object value, boolean integral) {
        this.kind = kind;
        this.value = value;
        this.integral = integral;
    }

    static JsonNode object(Map<String, JsonNode> fields) {
        return new JsonNode(Kind.OBJECT, fields, false);
    }

    static JsonNode array(List<JsonNode> items) {
        return new JsonNode(Kind.ARRAY, items, false);
    }

    static JsonNode string(String text) {
        return new JsonNode(Kind.STRING, text, false);
    }

    /** A number written as an integer literal, kept at full 64-bit precision. */
    static JsonNode integralNumber(long number) {
        return new JsonNode(Kind.NUMBER, Long.valueOf(number), true);
    }

    /** A number written with a decimal point or exponent. */
    static JsonNode decimalNumber(double number) {
        return new JsonNode(Kind.NUMBER, Double.valueOf(number), false);
    }

    static JsonNode bool(boolean b) {
        return new JsonNode(Kind.BOOLEAN, Boolean.valueOf(b), false);
    }

    static JsonNode nullNode() {
        return NULL;
    }

    /** The node returned for any lookup that does not exist. Never {@code null}. */
    public static JsonNode missing() {
        return MISSING;
    }

    // --- type tests ---

    public boolean isObject() {
        return kind == Kind.OBJECT;
    }

    public boolean isArray() {
        return kind == Kind.ARRAY;
    }

    public boolean isTextual() {
        return kind == Kind.STRING;
    }

    public boolean isNumber() {
        return kind == Kind.NUMBER;
    }

    public boolean isBoolean() {
        return kind == Kind.BOOLEAN;
    }

    public boolean isNull() {
        return kind == Kind.NULL;
    }

    public boolean isMissingNode() {
        return kind == Kind.MISSING;
    }

    /** True when this node carries no usable value, i.e. it is missing or an explicit JSON null. */
    public boolean isAbsent() {
        return kind == Kind.MISSING || kind == Kind.NULL;
    }

    // --- traversal ---

    @SuppressWarnings("unchecked")
    private Map<String, JsonNode> fieldMap() {
        return kind == Kind.OBJECT ? (Map<String, JsonNode>) value : Collections.<String, JsonNode>emptyMap();
    }

    @SuppressWarnings("unchecked")
    private List<JsonNode> items() {
        return kind == Kind.ARRAY ? (List<JsonNode>) value : Collections.<JsonNode>emptyList();
    }

    /**
     * Returns the named child, or {@code null} when this is not an object or has no such field.
     *
     * <p>Returning {@code null} rather than a missing node is deliberate: the loader distinguishes
     * "absent" from "present" by null-checking the result of a lookup (for example to skip an
     * exported object that carries no {@code Type} or {@code Id}), so a non-null placeholder would
     * silently defeat those guards. Use {@link #path(String)} for a never-null lookup.
     */
    public JsonNode get(String field) {
        return fieldMap().get(field);
    }

    /** Returns the element at {@code index}, or {@code null} when out of range. */
    public JsonNode get(int index) {
        List<JsonNode> list = items();
        return index >= 0 && index < list.size() ? list.get(index) : null;
    }

    /** Like {@link #get(String)} but returns {@link #missing()} instead of {@code null}. */
    public JsonNode path(String field) {
        JsonNode child = fieldMap().get(field);
        return child != null ? child : MISSING;
    }

    /** Like {@link #get(int)} but returns {@link #missing()} instead of {@code null}. */
    public JsonNode path(int index) {
        List<JsonNode> list = items();
        return index >= 0 && index < list.size() ? list.get(index) : MISSING;
    }

    /** True when the field is present and is not JSON null. */
    public boolean has(String field) {
        JsonNode child = fieldMap().get(field);
        return child != null && child.kind != Kind.NULL;
    }

    public int size() {
        if (kind == Kind.ARRAY) {
            return items().size();
        }
        if (kind == Kind.OBJECT) {
            return fieldMap().size();
        }
        return 0;
    }

    public Iterator<Map.Entry<String, JsonNode>> fields() {
        return fieldMap().entrySet().iterator();
    }

    public Iterable<String> fieldNames() {
        return fieldMap().keySet();
    }

    /** Iterates array elements, or object values, matching Jackson's for-each behaviour. */
    @Override
    public Iterator<JsonNode> iterator() {
        if (kind == Kind.OBJECT) {
            return new ArrayList<JsonNode>(fieldMap().values()).iterator();
        }
        return items().iterator();
    }

    public Iterator<JsonNode> elements() {
        return iterator();
    }

    // --- scalar accessors ---

    public String asText() {
        return asText("");
    }

    public String asText(String fallback) {
        switch (kind) {
            case STRING:
                return (String) value;
            case NUMBER:
                return integral
                        ? Long.toString(((Long) value).longValue())
                        : Double.toString(((Double) value).doubleValue());
            case BOOLEAN:
                return value.toString();
            default:
                return fallback;
        }
    }

    /** The textual value, or {@code null} when this node is not a JSON string. */
    public String textValue() {
        return kind == Kind.STRING ? (String) value : null;
    }

    public double asDouble() {
        return asDouble(0d);
    }

    public double asDouble(double fallback) {
        if (kind == Kind.NUMBER) {
            return ((Number) value).doubleValue();
        }
        if (kind == Kind.BOOLEAN) {
            return ((Boolean) value).booleanValue() ? 1 : 0;
        }
        if (kind == Kind.STRING) {
            try {
                return Double.parseDouble(((String) value).trim());
            } catch (NumberFormatException ignored) {
                return fallback;
            }
        }
        return fallback;
    }

    public int asInt() {
        return asInt(0);
    }

    public int asInt(int fallback) {
        return (int) asLong(fallback);
    }

    public long asLong() {
        return asLong(0L);
    }

    public long asLong(long fallback) {
        if (kind == Kind.NUMBER) {
            return integral ? ((Long) value).longValue() : (long) ((Double) value).doubleValue();
        }
        if (kind == Kind.BOOLEAN) {
            return ((Boolean) value).booleanValue() ? 1 : 0;
        }
        if (kind == Kind.STRING) {
            String text = ((String) value).trim();
            try {
                return Long.parseLong(text);
            } catch (NumberFormatException ignored) {
                // Articy writes some numbers with a fractional part even when they are whole.
                try {
                    return (long) Double.parseDouble(text);
                } catch (NumberFormatException alsoIgnored) {
                    return fallback;
                }
            }
        }
        return fallback;
    }

    public boolean asBoolean() {
        return asBoolean(false);
    }

    public boolean asBoolean(boolean fallback) {
        if (kind == Kind.BOOLEAN) {
            return ((Boolean) value).booleanValue();
        }
        if (kind == Kind.NUMBER) {
            return ((Number) value).doubleValue() != 0;
        }
        if (kind == Kind.STRING) {
            String text = ((String) value).trim();
            if ("true".equalsIgnoreCase(text)) {
                return true;
            }
            if ("false".equalsIgnoreCase(text)) {
                return false;
            }
        }
        return fallback;
    }

    /**
     * The node as a plain Java value: {@code Map}, {@code List}, {@code String}, {@code Integer},
     * {@code Long}, {@code Double}, {@code Boolean} or {@code null}.
     *
     * <p>Integral literals bind to {@code Integer} when they fit and {@code Long} otherwise, which
     * is what Jackson's untyped binding did. Articy variable sets rely on that: an integer variable
     * that came back as a {@code Double} would fail the variable manager's type check.
     */
    public Object asJavaValue() {
        switch (kind) {
            case OBJECT: {
                Map<String, Object> out = new LinkedHashMap<String, Object>();
                for (Map.Entry<String, JsonNode> e : fieldMap().entrySet()) {
                    out.put(e.getKey(), e.getValue().asJavaValue());
                }
                return out;
            }
            case ARRAY: {
                List<Object> out = new ArrayList<Object>();
                for (JsonNode item : items()) {
                    out.add(item.asJavaValue());
                }
                return out;
            }
            case STRING:
            case BOOLEAN:
                return value;
            case NUMBER: {
                if (!integral) {
                    return value;
                }
                long asLong = ((Long) value).longValue();
                if (asLong >= Integer.MIN_VALUE && asLong <= Integer.MAX_VALUE) {
                    return Integer.valueOf((int) asLong);
                }
                return Long.valueOf(asLong);
            }
            default:
                return null;
        }
    }

    @Override
    public String toString() {
        StringBuilder sb = new StringBuilder();
        write(sb);
        return sb.toString();
    }

    void write(StringBuilder sb) {
        switch (kind) {
            case OBJECT: {
                sb.append('{');
                boolean first = true;
                for (Map.Entry<String, JsonNode> e : fieldMap().entrySet()) {
                    if (!first) {
                        sb.append(',');
                    }
                    first = false;
                    JsonWriter.writeString(sb, e.getKey());
                    sb.append(':');
                    e.getValue().write(sb);
                }
                sb.append('}');
                break;
            }
            case ARRAY: {
                sb.append('[');
                boolean first = true;
                for (JsonNode item : items()) {
                    if (!first) {
                        sb.append(',');
                    }
                    first = false;
                    item.write(sb);
                }
                sb.append(']');
                break;
            }
            case STRING:
                JsonWriter.writeString(sb, (String) value);
                break;
            case NUMBER:
                // A double keeps its trailing ".0" so it reloads as a double: articy variable sets
                // are typed and a float variable must not come back as an integer.
                sb.append(integral
                        ? Long.toString(((Long) value).longValue())
                        : Double.toString(((Double) value).doubleValue()));
                break;
            case BOOLEAN:
                sb.append(value.toString());
                break;
            default:
                sb.append("null");
                break;
        }
    }
}
