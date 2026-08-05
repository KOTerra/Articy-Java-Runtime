package com.articy.runtime.core;

import com.articy.runtime.model.ArticyObject;
import com.articy.runtime.model.Pin;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Registry and lookup service for all Articy objects and pins.
 * All operations are thread-safe via ConcurrentHashMap.
 */
public class ArticyDatabase {
    private final Map<Long, ArticyObject> objectRegistry = new ConcurrentHashMap<>();
    /** Secondary index for O(1) technical-name lookups (avoids O(n) full scans). */
    private final Map<String, Long> technicalNameIndex = new ConcurrentHashMap<>();
    /** Dedicated pin registry for O(1) pin lookups without scanning parent FlowObjects. */
    private final Map<Long, Pin> pinRegistry = new ConcurrentHashMap<>();

    /**
     * Runtime clones, keyed by base object id then by instance id. Instance 0 is always the base
     * object (which lives in {@link #objectRegistry}) and is never stored here.
     */
    private final Map<Long, Map<Integer, ArticyObject>> cloneRegistry = new ConcurrentHashMap<>();

    /** Type -> ObjectDefinition from object_definitions.json. */
    private final Map<String, ObjectDefinition> definitions = new ConcurrentHashMap<>();
    /** Name -> ScriptMethodDef from script_methods.json. */
    private final Map<String, ScriptMethodDef> scriptMethods = new ConcurrentHashMap<>();

    private final SeenCounterStore seenCounters = new SeenCounterStore();

    private volatile List<String> availableLanguages = Collections.emptyList();
    private volatile String exportVersion;

    // Manifest project + per-language metadata.
    private volatile String projectName;
    private volatile String projectGuid;
    private final Map<String, Boolean> languageVoiceOver = new ConcurrentHashMap<>();
    private final Map<String, Integer> languageIds = new ConcurrentHashMap<>();

    /**
     * Registers an object in the database and updates the technical-name index.
     */
    public void registerObject(ArticyObject object) {
        objectRegistry.put(object.getId(), object);
        if (object.getTechnicalName() != null && !object.getTechnicalName().isEmpty()) {
            technicalNameIndex.put(object.getTechnicalName(), object.getId());
        }
    }

    /**
     * Registers a pin for O(1) lookup by ID.
     */
    public void registerPin(Pin pin) {
        pinRegistry.put(pin.getId(), pin);
    }

    /**
     * Retrieves a pin by its numeric ID.
     */
    public Pin getPin(long pinId) {
        return pinRegistry.get(pinId);
    }

    /**
     * Retrieves an object by its numeric ID and casts it to the requested type.
     */
    public <T extends ArticyObject> T getObject(long id, Class<T> type) {
        ArticyObject obj = objectRegistry.get(id);
        if (obj != null && type.isInstance(obj)) {
            return type.cast(obj);
        }
        return null;
    }

    /**
     * Retrieves an object by its hexadecimal string ID.
     */
    public <T extends ArticyObject> T getObject(String hexId, Class<T> type) {
        return getObject(parseHexId(hexId), type);
    }

    /**
     * Retrieves an object by its technical name using the O(1) secondary index.
     */
    public <T extends ArticyObject> T getObjectByTechnicalName(String technicalName, Class<T> type) {
        Long id = technicalNameIndex.get(technicalName);
        if (id != null) {
            return getObject(id, type);
        }
        return null;
    }

    // --- object cloning / instancing ---
    //
    // Runtime instancing lets many game entities share one authored template while keeping
    // independent property state (e.g. five guards cloned from Chr_Guard, each with its own HP).
    // Instance 0 is always the authored base object; positive instance ids are runtime clones.
    // The existing getObject(...) overloads deliberately keep returning the base — only the
    // instance-id-aware overloads and the clone* / getOrClone* methods below see clones.

    /**
     * Retrieves the object for {@code id} at {@code instanceId}. Instance {@code 0} (or a negative
     * id) resolves to the base object; a positive id resolves to a clone, or {@code null} when no
     * such clone exists.
     */
    public <T extends ArticyObject> T getObject(long id, int instanceId, Class<T> type) {
        ArticyObject obj = getInstance(id, instanceId);
        if (obj != null && type.isInstance(obj)) {
            return type.cast(obj);
        }
        return null;
    }

    /** Instance-aware lookup by technical name. See {@link #getObject(long, int, Class)}. */
    public <T extends ArticyObject> T getObjectByTechnicalName(String technicalName, int instanceId, Class<T> type) {
        Long id = technicalNameIndex.get(technicalName);
        if (id != null) {
            return getObject(id, instanceId, type);
        }
        return null;
    }

    /** Base-or-clone resolution shared by the instance-aware lookups. */
    private ArticyObject getInstance(long id, int instanceId) {
        ArticyObject base = objectRegistry.get(id);
        if (base == null) {
            return null;
        }
        if (instanceId <= 0) {
            return base;
        }
        Map<Integer, ArticyObject> clones = cloneRegistry.get(id);
        return clones != null ? clones.get(instanceId) : null;
    }

    /**
     * Creates an independent deep-copy clone of the base object {@code id} at {@code instanceId}.
     * Mirrors Unity's {@code CloneFrom}: returns {@code null} when the base id is unknown, when
     * {@code instanceId} is not positive (0 is the immutable base), or when a clone already exists
     * at that instance id.
     */
    public ArticyObject cloneFrom(long id, int instanceId) {
        if (instanceId <= 0) {
            return null;
        }
        ArticyObject base = objectRegistry.get(id);
        if (base == null) {
            return null;
        }
        Map<Integer, ArticyObject> clones =
                cloneRegistry.computeIfAbsent(id, k -> new ConcurrentHashMap<>());
        if (clones.containsKey(instanceId)) {
            return null;
        }
        ArticyObject clone = base.deepCopy(instanceId);
        ArticyObject previous = clones.putIfAbsent(instanceId, clone);
        return previous == null ? clone : null;
    }

    /** Technical-name variant of {@link #cloneFrom(long, int)}. */
    public ArticyObject cloneFrom(String technicalName, int instanceId) {
        Long id = technicalNameIndex.get(technicalName);
        return id != null ? cloneFrom(id, instanceId) : null;
    }

    /**
     * Returns the existing instance at {@code instanceId} (base for 0), or creates and returns a new
     * clone when none exists yet. Mirrors Unity's {@code CloneOrGetFrom}. Returns {@code null} only
     * when the base id is unknown.
     */
    public ArticyObject getOrClone(long id, int instanceId) {
        ArticyObject base = objectRegistry.get(id);
        if (base == null) {
            return null;
        }
        if (instanceId <= 0) {
            return base;
        }
        Map<Integer, ArticyObject> clones =
                cloneRegistry.computeIfAbsent(id, k -> new ConcurrentHashMap<>());
        ArticyObject existing = clones.get(instanceId);
        if (existing != null) {
            return existing;
        }
        ArticyObject clone = base.deepCopy(instanceId);
        ArticyObject previous = clones.putIfAbsent(instanceId, clone);
        return previous != null ? previous : clone;
    }

    /** Technical-name variant of {@link #getOrClone(long, int)}. */
    public ArticyObject getOrClone(String technicalName, int instanceId) {
        Long id = technicalNameIndex.get(technicalName);
        return id != null ? getOrClone(id, instanceId) : null;
    }

    /**
     * Clones the base object {@code id} into the next free consecutive instance id (1, 2, 3, ...),
     * mirroring Unity's {@code CloneWithConsecutiveInstanceIdFrom}. The assigned id is readable via
     * {@link ArticyObject#getInstanceId()} on the returned clone. Returns {@code null} when the base
     * id is unknown.
     */
    public ArticyObject cloneWithConsecutiveInstanceId(long id) {
        ArticyObject base = objectRegistry.get(id);
        if (base == null) {
            return null;
        }
        Map<Integer, ArticyObject> clones =
                cloneRegistry.computeIfAbsent(id, k -> new ConcurrentHashMap<>());
        // Scan-and-claim with putIfAbsent rather than an unconditional put: cloneFrom and getOrClone
        // insert lock-free into this same map, so a plain "find free id then put" would race with
        // them and silently overwrite a clone another caller already holds.
        int next = 1;
        while (true) {
            if (clones.containsKey(next)) {
                next++;
                continue;
            }
            ArticyObject clone = base.deepCopy(next);
            if (clones.putIfAbsent(next, clone) == null) {
                return clone;
            }
            next++;
        }
    }

    /** Technical-name variant of {@link #cloneWithConsecutiveInstanceId(long)}. */
    public ArticyObject cloneWithConsecutiveInstanceId(String technicalName) {
        Long id = technicalNameIndex.get(technicalName);
        return id != null ? cloneWithConsecutiveInstanceId(id) : null;
    }

    /**
     * Removes the clone at {@code instanceId}. Instance 0 is the base and is never removed. Returns
     * {@code true} when a clone was actually removed.
     */
    public boolean removeClone(long id, int instanceId) {
        if (instanceId <= 0) {
            return false;
        }
        Map<Integer, ArticyObject> clones = cloneRegistry.get(id);
        return clones != null && clones.remove(instanceId) != null;
    }

    /** Technical-name variant of {@link #removeClone(long, int)}. */
    public boolean removeClone(String technicalName, int instanceId) {
        Long id = technicalNameIndex.get(technicalName);
        return id != null && removeClone(id, instanceId);
    }

    /** Removes every clone of {@code id}. The base object (instance 0) is untouched. */
    public void removeAllClones(long id) {
        cloneRegistry.remove(id);
    }

    /** Technical-name variant of {@link #removeAllClones(long)}. */
    public void removeAllClones(String technicalName) {
        Long id = technicalNameIndex.get(technicalName);
        if (id != null) {
            removeAllClones(id);
        }
    }

    /** True when a clone exists at {@code instanceId} for base {@code id}. */
    public boolean hasClone(long id, int instanceId) {
        if (instanceId <= 0) {
            return false;
        }
        Map<Integer, ArticyObject> clones = cloneRegistry.get(id);
        return clones != null && clones.containsKey(instanceId);
    }

    /** All clone instances of {@code id} (never the base); empty when there are none. */
    public Collection<ArticyObject> getClones(long id) {
        Map<Integer, ArticyObject> clones = cloneRegistry.get(id);
        return clones != null
                ? new ArrayList<>(clones.values())
                : Collections.<ArticyObject>emptyList();
    }

    // --- save/load: runtime object-state diff ---
    //
    // Full serialisation of every object would bloat saves (hundreds of objects per project), so we
    // persist only a diff: base objects that were mutated at runtime, plus every live clone (a clone
    // is state in itself and must be recreated on load, even with no property overrides).

    /**
     * Collects the runtime object-property diff: one {@link ArticySaveState.ObjectStateEntry} per
     * mutated base object and per live clone. Base entries carry only the paths recorded as mutated
     * on the object; clone entries additionally exist so the clone can be recreated on load. Returns
     * an empty list when nothing has been mutated and no clones exist.
     */
    public List<ArticySaveState.ObjectStateEntry> collectObjectState() {
        List<ArticySaveState.ObjectStateEntry> entries = new ArrayList<>();
        for (ArticyObject obj : objectRegistry.values()) {
            ArticySaveState.ObjectStateEntry entry = snapshotObject(obj.getId(), 0, obj);
            if (entry != null) {
                entries.add(entry);
            }
        }
        for (Map.Entry<Long, Map<Integer, ArticyObject>> e : cloneRegistry.entrySet()) {
            long baseId = e.getKey();
            for (ArticyObject clone : e.getValue().values()) {
                // Clones are always recorded (their existence is state), even with no overrides.
                Map<String, Object> props = mutatedPropertiesOf(clone);
                entries.add(new ArticySaveState.ObjectStateEntry(baseId, clone.getInstanceId(), props));
            }
        }
        return entries;
    }

    /** Builds an entry for a base object, or {@code null} when it has no mutated properties. */
    private ArticySaveState.ObjectStateEntry snapshotObject(long id, int instanceId, ArticyObject obj) {
        if (!obj.hasMutatedProperties()) {
            return null;
        }
        return new ArticySaveState.ObjectStateEntry(id, instanceId, mutatedPropertiesOf(obj));
    }

    private Map<String, Object> mutatedPropertiesOf(ArticyObject obj) {
        Map<String, Object> props = new LinkedHashMap<>();
        for (String path : obj.getMutatedProperties()) {
            props.put(path, obj.getProperty(path));
        }
        return props;
    }

    /**
     * Reapplies a diff produced by {@link #collectObjectState()}: recreates any missing clones first
     * (via {@link #getOrClone(long, int)}), then writes each recorded property back onto the base or
     * clone. Unknown object ids are skipped. Properties are re-flagged as mutated so a subsequent
     * save round-trips them again.
     */
    public void applyObjectState(List<ArticySaveState.ObjectStateEntry> entries) {
        if (entries == null) {
            return;
        }
        for (ArticySaveState.ObjectStateEntry entry : entries) {
            ArticyObject target;
            if (entry.getInstanceId() <= 0) {
                target = objectRegistry.get(entry.getObjectId());
            } else {
                target = getOrClone(entry.getObjectId(), entry.getInstanceId());
            }
            if (target == null) {
                continue;
            }
            Map<String, Object> props = entry.getProperties();
            if (props != null) {
                for (Map.Entry<String, Object> p : props.entrySet()) {
                    target.setProperty(p.getKey(), p.getValue());
                }
            }
        }
    }

    // --- iteration / bulk access ---

    /** All registered objects. */
    public Collection<ArticyObject> getAllObjects() {
        return objectRegistry.values();
    }

    /** All registered objects assignable to {@code type}. */
    public <T extends ArticyObject> List<T> getObjectsOfType(Class<T> type) {
        List<T> result = new ArrayList<>();
        for (ArticyObject obj : objectRegistry.values()) {
            if (type.isInstance(obj)) {
                result.add(type.cast(obj));
            }
        }
        return result;
    }

    /** All registered objects whose articy type name equals {@code articyType}. */
    public List<ArticyObject> getObjectsByArticyType(String articyType) {
        List<ArticyObject> result = new ArrayList<>();
        for (ArticyObject obj : objectRegistry.values()) {
            if (articyType != null && articyType.equals(obj.getArticyType())) {
                result.add(obj);
            }
        }
        return result;
    }

    public int size() {
        return objectRegistry.size();
    }

    // --- object definitions ---

    public void registerDefinition(ObjectDefinition def) {
        if (def != null && def.getType() != null) {
            definitions.put(def.getType(), def);
        }
    }

    public ObjectDefinition getDefinition(String articyType) {
        return articyType != null ? definitions.get(articyType) : null;
    }

    /**
     * Convenience: returns the {@link ObjectDefinition} for {@code enumType} only when it actually
     * describes an enum, otherwise {@code null}. Use it to map an object's raw enum int back to a
     * member name / display label, e.g.
     * {@code db.getEnumDefinition("CameraAngle").getEnumName(0)}.
     */
    public ObjectDefinition getEnumDefinition(String enumType) {
        ObjectDefinition def = getDefinition(enumType);
        return def != null && def.isEnum() ? def : null;
    }

    /** Resolves an enum member name from a raw int, or {@code null} when the enum/value is unknown. */
    public String resolveEnumName(String enumType, int value) {
        ObjectDefinition def = getEnumDefinition(enumType);
        return def != null ? def.getEnumName(value) : null;
    }

    /** Resolves an enum display label from a raw int, or {@code null} when unknown. */
    public String resolveEnumDisplayName(String enumType, int value) {
        ObjectDefinition def = getEnumDefinition(enumType);
        return def != null ? def.getEnumDisplayName(value) : null;
    }

    public Map<String, ObjectDefinition> getDefinitions() {
        return definitions;
    }

    // --- script methods ---

    public void registerScriptMethod(ScriptMethodDef m) {
        if (m != null && m.getName() != null) {
            scriptMethods.put(m.getName(), m);
        }
    }

    public ScriptMethodDef getScriptMethod(String name) {
        return name != null ? scriptMethods.get(name) : null;
    }

    public Collection<ScriptMethodDef> getScriptMethods() {
        return scriptMethods.values();
    }

    // --- seen counters ---

    public SeenCounterStore getSeenCounters() {
        return seenCounters;
    }

    // --- manifest metadata ---

    public List<String> getAvailableLanguages() {
        return availableLanguages;
    }

    public void setAvailableLanguages(List<String> langs) {
        this.availableLanguages = langs != null
                ? Collections.unmodifiableList(new ArrayList<>(langs))
                : Collections.<String>emptyList();
    }

    public String getExportVersion() {
        return exportVersion;
    }

    public void setExportVersion(String v) {
        this.exportVersion = v;
    }

    // --- manifest project metadata ---

    public String getProjectName() {
        return projectName;
    }

    public void setProjectName(String projectName) {
        this.projectName = projectName;
    }

    public String getProjectGuid() {
        return projectGuid;
    }

    public void setProjectGuid(String projectGuid) {
        this.projectGuid = projectGuid;
    }

    /** Records a language's manifest metadata, keyed by its culture name (e.g. {@code "en"}). */
    public void setLanguageMetadata(String cultureName, Boolean isVoiceOver, Integer articyLanguageId) {
        if (cultureName == null) {
            return;
        }
        if (isVoiceOver != null) {
            languageVoiceOver.put(cultureName, isVoiceOver);
        }
        if (articyLanguageId != null) {
            languageIds.put(cultureName, articyLanguageId);
        }
    }

    /** True when the given language is flagged as voice-over in the manifest. */
    public boolean isVoiceOverLanguage(String cultureName) {
        Boolean v = languageVoiceOver.get(cultureName);
        return v != null && v;
    }

    /** The articy language id for a culture, or {@code null} when unknown. */
    public Integer getArticyLanguageId(String cultureName) {
        return languageIds.get(cultureName);
    }

    /**
     * Parses a hexadecimal ID string into a long. Supports '0x'/'0X' prefix.
     */
    public static long parseHexId(String hexId) {
        if (hexId == null || hexId.isEmpty()) {
            return 0L;
        }
        if (hexId.startsWith("0x") || hexId.startsWith("0X")) {
            return parseUnsignedHex(hexId, 2);
        }
        return parseUnsignedHex(hexId, 0);
    }

    /**
     * Parses an unsigned 16-digit hexadecimal id.
     *
     * <p>Hand-rolled rather than delegating to {@code Long.parseUnsignedLong}, which the Clearwing
     * runtime used by the console/UWP backend does not provide. Articy ids set the top bit
     * (they look like {@code 0x8...}), so a signed parse would overflow; accumulating nibbles into
     * a long reproduces the unsigned wraparound exactly.
     */
    private static long parseUnsignedHex(String text, int from) {
        int length = text.length();
        if (from >= length) {
            throw new NumberFormatException("Empty hexadecimal id: \"" + text + "\"");
        }
        if (length - from > 16) {
            throw new NumberFormatException("Hexadecimal id exceeds 64 bits: \"" + text + "\"");
        }
        long value = 0L;
        for (int i = from; i < length; i++) {
            char c = text.charAt(i);
            int digit;
            if (c >= '0' && c <= '9') {
                digit = c - '0';
            } else if (c >= 'a' && c <= 'f') {
                digit = c - 'a' + 10;
            } else if (c >= 'A' && c <= 'F') {
                digit = c - 'A' + 10;
            } else {
                throw new NumberFormatException("Invalid hexadecimal id: \"" + text + "\"");
            }
            value = (value << 4) | digit;
        }
        return value;
    }
}
