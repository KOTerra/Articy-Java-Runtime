package com.articy.runtime.core;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.io.Serializable;
import java.util.ArrayList;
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
    public static final int CURRENT_VERSION = 2;

    private static final ObjectMapper MAPPER = new ObjectMapper()
            .configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false);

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

    /**
     * Per-stream state for named parallel flow streams registered on {@link ArticySession}.
     * Absent/empty in v1 saves or when no named streams are registered.
     */
    private Map<String, FlowStreamState> streams = new LinkedHashMap<String, FlowStreamState>();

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

    /** Per-stream state for named parallel flow streams. Never null. */
    public Map<String, FlowStreamState> getStreams() {
        return streams;
    }

    public void setStreams(Map<String, FlowStreamState> streams) {
        this.streams = (streams == null)
                ? new LinkedHashMap<String, FlowStreamState>()
                : new LinkedHashMap<String, FlowStreamState>(streams);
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
     * Serialises this state to JSON using the Jackson mapper already on the classpath.
     */
    public String toJson() throws IOException {
        return MAPPER.writeValueAsString(this);
    }

    /**
     * Deserialises a state previously produced by {@link #toJson()}.
     */
    public static ArticySaveState fromJson(String json) throws IOException {
        if (json == null) {
            return new ArticySaveState();
        }
        return MAPPER.readValue(json, new TypeReference<ArticySaveState>() {
        });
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

    /**
     * Serialisable snapshot of a single named parallel flow stream registered on an
     * {@link ArticySession}. Isolated streams also persist their own variable sets and seen
     * counters.
     */
    public static class FlowStreamState implements Serializable {
        private static final long serialVersionUID = 1L;

        private String streamId;
        private long nodeId = -1L;
        private Long speakerId;
        private Long entryPinId;
        private boolean isolated;
        private Map<String, Map<String, Object>> isolatedVariables;
        private Map<Long, Integer> isolatedSeenCounters;

        public FlowStreamState() {
        }

        public String getStreamId() {
            return streamId;
        }

        public void setStreamId(String streamId) {
            this.streamId = streamId;
        }

        public long getNodeId() {
            return nodeId;
        }

        public void setNodeId(long nodeId) {
            this.nodeId = nodeId;
        }

        public Long getSpeakerId() {
            return speakerId;
        }

        public void setSpeakerId(Long speakerId) {
            this.speakerId = speakerId;
        }

        public Long getEntryPinId() {
            return entryPinId;
        }

        public void setEntryPinId(Long entryPinId) {
            this.entryPinId = entryPinId;
        }

        public boolean isIsolated() {
            return isolated;
        }

        public void setIsolated(boolean isolated) {
            this.isolated = isolated;
        }

        public Map<String, Map<String, Object>> getIsolatedVariables() {
            return isolatedVariables;
        }

        public void setIsolatedVariables(Map<String, Map<String, Object>> isolatedVariables) {
            this.isolatedVariables = (isolatedVariables == null)
                    ? null
                    : deepCopyVariables(isolatedVariables);
        }

        public Map<Long, Integer> getIsolatedSeenCounters() {
            return isolatedSeenCounters;
        }

        public void setIsolatedSeenCounters(Map<Long, Integer> isolatedSeenCounters) {
            this.isolatedSeenCounters = (isolatedSeenCounters == null)
                    ? null
                    : new HashMap<Long, Integer>(isolatedSeenCounters);
        }
    }
}
