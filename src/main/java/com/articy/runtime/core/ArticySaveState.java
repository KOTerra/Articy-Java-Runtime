package com.articy.runtime.core;

import com.articy.runtime.json.JsonMapper;
import com.articy.runtime.json.JsonNode;
import com.articy.runtime.json.JsonWriter;
import java.io.IOException;
import java.io.Serializable;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.HashMap;
import java.util.Map;

/**
 * A serialisable snapshot of a runtime's mutable state: global variables, the flow cursor,
 * seen counters and the active language. Produced by {@link ArticySession#save()} and consumed
 * by {@link ArticySession#load(ArticySaveState)}.
 *
 * <p>Values held here are defensive deep copies, so mutating the live session after a save does
 * not corrupt the snapshot (and vice versa).
 */
public class ArticySaveState implements Serializable {

    private static final long serialVersionUID = 1L;

    /** Current on-disk format version. Bumped when the serialised shape changes. */
    public static final int CURRENT_VERSION = 1;

    private static final JsonMapper MAPPER = new JsonMapper();

    private int version = CURRENT_VERSION;
    private Map<String, Map<String, Object>> variables = new HashMap<String, Map<String, Object>>();
    private long currentNodeId = -1L;
    private Map<Long, Integer> seenCounters = new HashMap<Long, Integer>();
    private String language;

    /**
     * The id of the sticky flow speaker at save time, or {@code null} when none was in effect.
     * Persisted separately from the cursor node because the speaker is inherited along the
     * committed path and cannot be re-derived from a non-{@code DialogueFragment} cursor node.
     */
    private Long speakerId;

    /**
     * Compact diff of runtime object/feature-property state: only objects that were mutated via
     * {@code setProp}/{@code setProperty}, plus every live clone (so clones can be recreated).
     * Absent/empty for an unmodified database.
     */
    private List<ObjectStateEntry> objectStates = new ArrayList<ObjectStateEntry>();

    public ArticySaveState() {
    }

    public int getVersion() {
        return version;
    }

    public void setVersion(int version) {
        this.version = version;
    }

    /** Returns the variable sets as {@code setName -> (varName -> value)}. */
    public Map<String, Map<String, Object>> getVariables() {
        return variables;
    }

    /** Stores a defensive deep copy of {@code vars}. */
    public void setVariables(Map<String, Map<String, Object>> vars) {
        this.variables = deepCopyVariables(vars);
    }

    public long getCurrentNodeId() {
        return currentNodeId;
    }

    public void setCurrentNodeId(long currentNodeId) {
        this.currentNodeId = currentNodeId;
    }

    public Map<Long, Integer> getSeenCounters() {
        return seenCounters;
    }

    public void setSeenCounters(Map<Long, Integer> seenCounters) {
        this.seenCounters = (seenCounters == null)
                ? new HashMap<Long, Integer>()
                : new HashMap<Long, Integer>(seenCounters);
    }

    public String getLanguage() {
        return language;
    }

    public void setLanguage(String language) {
        this.language = language;
    }

    /** The sticky speaker id at save time, or {@code null} when there was none. */
    public Long getSpeakerId() {
        return speakerId;
    }

    public void setSpeakerId(Long speakerId) {
        this.speakerId = speakerId;
    }

    /** The runtime object-property diff (mutated base objects + all live clones). Never null. */
    public List<ObjectStateEntry> getObjectStates() {
        return objectStates;
    }

    public void setObjectStates(List<ObjectStateEntry> objectStates) {
        this.objectStates = (objectStates == null)
                ? new ArrayList<ObjectStateEntry>()
                : new ArrayList<ObjectStateEntry>(objectStates);
    }

    /** Deep-copies the two-level variable-set map so callers cannot mutate shared state. */
    static Map<String, Map<String, Object>> deepCopyVariables(Map<String, Map<String, Object>> src) {
        Map<String, Map<String, Object>> copy = new HashMap<String, Map<String, Object>>();
        if (src == null) return copy;
        for (Map.Entry<String, Map<String, Object>> e : src.entrySet()) {
            Map<String, Object> inner = new HashMap<String, Object>();
            if (e.getValue() != null) {
                inner.putAll(e.getValue());
            }
            copy.put(e.getKey(), inner);
        }
        return copy;
    }

    /**
     * Serialises this state to JSON.
     *
     * <p>Written by hand rather than by a databinding library: the field set is small and stable,
     * and reflection-driven binding is not available on the ahead-of-time compiled console and
     * Xbox/UWP targets. The emitted shape matches what the previous Jackson bean serialisation
     * produced, so saves written by older builds still load.
     */
    public String toJson() throws IOException {
        JsonWriter writer = new JsonWriter();
        writer.beginObject();

        writer.name("version").value(version);

        writer.name("variables").beginObject();
        for (Map.Entry<String, Map<String, Object>> setEntry : variables.entrySet()) {
            writer.name(setEntry.getKey()).value(setEntry.getValue());
        }
        writer.endObject();

        writer.name("currentNodeId").value(currentNodeId);

        // Map keys are always strings in JSON; the long ids are re-parsed on the way back in.
        writer.name("seenCounters").beginObject();
        for (Map.Entry<Long, Integer> counter : seenCounters.entrySet()) {
            if (counter.getKey() == null) {
                continue;
            }
            writer.name(counter.getKey().toString());
            if (counter.getValue() == null) {
                writer.nullValue();
            } else {
                writer.value(counter.getValue().intValue());
            }
        }
        writer.endObject();

        writer.name("language").value(language);

        writer.name("speakerId");
        if (speakerId == null) {
            writer.nullValue();
        } else {
            writer.value(speakerId.longValue());
        }

        writer.name("objectStates").beginArray();
        for (ObjectStateEntry entry : objectStates) {
            if (entry == null) {
                continue;
            }
            writer.beginObject()
                    .name("objectId").value(entry.getObjectId())
                    .name("instanceId").value(entry.getInstanceId())
                    .name("properties").value(entry.getProperties())
                    .endObject();
        }
        writer.endArray();

        writer.endObject();
        return writer.toString();
    }

    /**
     * Deserialises a state previously produced by {@link #toJson()}.
     *
     * <p>Unknown fields are ignored and missing ones fall back to the constructed defaults, which
     * preserves the forwards/backwards tolerance the Jackson configuration used to provide.
     */
    public static ArticySaveState fromJson(String json) throws IOException {
        ArticySaveState state = new ArticySaveState();
        if (json == null || json.trim().isEmpty()) {
            return state;
        }

        JsonNode root = MAPPER.readTree(json);
        if (!root.isObject()) {
            return state;
        }

        if (root.has("version")) {
            state.version = root.get("version").asInt(CURRENT_VERSION);
        }

        if (root.has("variables")) {
            Map<String, Map<String, Object>> sets = new HashMap<String, Map<String, Object>>();
            Iterator<Map.Entry<String, JsonNode>> setIt = root.get("variables").fields();
            while (setIt.hasNext()) {
                Map.Entry<String, JsonNode> setEntry = setIt.next();
                Map<String, Object> vars = new HashMap<String, Object>();
                Iterator<Map.Entry<String, JsonNode>> varIt = setEntry.getValue().fields();
                while (varIt.hasNext()) {
                    Map.Entry<String, JsonNode> varEntry = varIt.next();
                    vars.put(varEntry.getKey(), varEntry.getValue().asJavaValue());
                }
                sets.put(setEntry.getKey(), vars);
            }
            state.variables = sets;
        }

        if (root.has("currentNodeId")) {
            state.currentNodeId = root.get("currentNodeId").asLong(-1L);
        }

        if (root.has("seenCounters")) {
            Map<Long, Integer> counters = new HashMap<Long, Integer>();
            Iterator<Map.Entry<String, JsonNode>> it = root.get("seenCounters").fields();
            while (it.hasNext()) {
                Map.Entry<String, JsonNode> entry = it.next();
                try {
                    counters.put(Long.valueOf(entry.getKey()),
                            Integer.valueOf(entry.getValue().asInt(0)));
                } catch (NumberFormatException ignored) {
                    // A non-numeric key cannot identify a node; drop it rather than fail the load.
                }
            }
            state.seenCounters = counters;
        }

        if (root.has("language")) {
            state.language = root.get("language").asText(null);
        }

        if (root.has("speakerId")) {
            state.speakerId = Long.valueOf(root.get("speakerId").asLong(-1L));
        }

        if (root.has("objectStates")) {
            List<ObjectStateEntry> entries = new ArrayList<ObjectStateEntry>();
            for (JsonNode node : root.get("objectStates")) {
                if (!node.isObject()) {
                    continue;
                }
                Map<String, Object> properties = new LinkedHashMap<String, Object>();
                Iterator<Map.Entry<String, JsonNode>> propIt = node.path("properties").fields();
                while (propIt.hasNext()) {
                    Map.Entry<String, JsonNode> property = propIt.next();
                    properties.put(property.getKey(), property.getValue().asJavaValue());
                }
                entries.add(new ObjectStateEntry(
                        node.path("objectId").asLong(0L),
                        node.path("instanceId").asInt(0),
                        properties));
            }
            state.objectStates = entries;
        }

        return state;
    }

    /**
     * One entry in the object-property diff. Identifies an object by its base id and instance id
     * (0 for the authored base object, positive for a runtime clone) and carries the property paths
     * that were mutated at runtime along with their values.
     *
     * <p>The id is a primitive {@code long} field (not a generic map value) so it survives the JSON
     * round-trip as a {@code long} and is never narrowed to an {@code Integer} by Jackson's untyped
     * number binding. Property values keep their JSON-native types ({@code Double} stays a
     * {@code Double}, {@code Integer} stays an {@code Integer}).
     */
    public static class ObjectStateEntry implements Serializable {
        private static final long serialVersionUID = 1L;

        private long objectId;
        private int instanceId;
        private Map<String, Object> properties = new LinkedHashMap<String, Object>();

        public ObjectStateEntry() {
        }

        public ObjectStateEntry(long objectId, int instanceId, Map<String, Object> properties) {
            this.objectId = objectId;
            this.instanceId = instanceId;
            if (properties != null) {
                this.properties = new LinkedHashMap<String, Object>(properties);
            }
        }

        public long getObjectId() {
            return objectId;
        }

        public void setObjectId(long objectId) {
            this.objectId = objectId;
        }

        public int getInstanceId() {
            return instanceId;
        }

        public void setInstanceId(int instanceId) {
            this.instanceId = instanceId;
        }

        public Map<String, Object> getProperties() {
            return properties;
        }

        public void setProperties(Map<String, Object> properties) {
            this.properties = (properties == null)
                    ? new LinkedHashMap<String, Object>()
                    : new LinkedHashMap<String, Object>(properties);
        }
    }
}
