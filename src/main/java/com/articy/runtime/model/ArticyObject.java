package com.articy.runtime.model;

import com.articy.runtime.core.LocalizationManager;

import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Base class for all objects in the Articy database.
 */
public abstract class ArticyObject {
    private long id;
    private String technicalName;
    private long parentId;
    private List<ArticyObject> children = new ArrayList<>();

    /**
     * Runtime instance id used by the cloning subsystem. Base objects (the ones loaded from the
     * export and registered in {@link com.articy.runtime.core.ArticyDatabase}) are always
     * instance {@code 0}. Clones carry a positive instance id assigned when they are created.
     */
    private int instanceId = 0;

    private String articyType;

    // --- universal properties ---
    private String displayNameKey;
    private String text;
    private String externalId;
    private Long shortId;
    private String color;
    private double positionX;
    private double positionY;
    private double width;
    private double height;
    private double zIndex;
    private long previewImageId;
    private final List<Long> attachments = new ArrayList<>();

    // --- templates / features: featureName -> (propertyName -> value) ---
    private final Map<String, Map<String, Object>> features = new LinkedHashMap<>();

    /**
     * Property paths mutated at runtime via {@link #setProperty(String, Object)} (from script
     * {@code setProp} or host code). Tracked so save/load can persist a compact <em>diff</em> of
     * runtime object state rather than serialising the whole database. Insertion-ordered for
     * deterministic snapshots. Not copied to clones: a fresh clone starts with no mutations.
     */
    private final Set<String> mutatedProperties = new LinkedHashSet<>();

    /**
     * Captures the authored default value of each mutated property path immediately before its
     * first runtime mutation, enabling {@link #revertMutatedProperties()} to restore the object
     * cleanly. Not copied to clones.
     */
    private final Map<String, Object> authoredDefaults = new LinkedHashMap<>();

    // --- localization hook ---
    private LocalizationManager localization;

    public long getId() {
        return id;
    }

    public void setId(long id) {
        this.id = id;
    }

    public String getTechnicalName() {
        return technicalName;
    }

    public void setTechnicalName(String technicalName) {
        this.technicalName = technicalName;
    }

    public long getParentId() {
        return parentId;
    }

    public void setParentId(long parentId) {
        this.parentId = parentId;
    }

    public List<ArticyObject> getChildren() {
        return children;
    }

    public void addChild(ArticyObject child) {
        this.children.add(child);
    }

    // --- cloning / instancing ---

    /**
     * The runtime instance id. Base objects are always {@code 0}; clones created through the
     * database cloning API carry a positive id.
     */
    public int getInstanceId() {
        return instanceId;
    }

    public void setInstanceId(int instanceId) {
        this.instanceId = instanceId;
    }

    /**
     * Produces an independent deep copy of this object carrying the given {@code instanceId}.
     *
     * <p>Implementation note: model subclasses are off-limits to the cloning subsystem, so this uses
     * a generic reflective field walk rather than a per-class copy constructor. This keeps subclass
     * state (e.g. a {@code DialogueFragment}'s text/speaker or an {@code AssetObject}'s assetRef)
     * intact for <em>every</em> subclass without editing each one. The JVM's tightened deep-reflection
     * rules mean we never reassign {@code final} fields; instead {@code final} collections/maps are
     * duplicated in place into the fresh instance created by the no-arg constructor.
     *
     * <p>State independence guarantees:
     * <ul>
     *   <li>The template/feature map is deep-copied (a new {@link LinkedHashMap} per feature), so
     *       {@code setProp} on a clone never touches the base or any sibling clone.</li>
     *   <li>Universal properties live in immutable scalar fields; each instance gets its own slot,
     *       so writes stay local to the instance.</li>
     *   <li>Other mutable collections (attachments, and any subclass collections such as flow pins)
     *       are duplicated shallowly — the container is independent while structural elements such as
     *       pins keep their shared identity in the registry.</li>
     * </ul>
     *
     * <p>Hierarchy: the clone deliberately gets an <em>empty</em> {@code children} list and is never
     * registered under any parent, so it cannot create a divergent object tree. The scalar
     * {@code parentId} is retained purely for reference; the clone is only reachable through the
     * database clone map, never through tree traversal.
     */
    public ArticyObject deepCopy(int instanceId) {
        try {
            ArticyObject copy = this.getClass().getDeclaredConstructor().newInstance();
            for (Class<?> c = this.getClass(); c != null && c != Object.class; c = c.getSuperclass()) {
                for (Field field : c.getDeclaredFields()) {
                    copyField(field, this, copy);
                }
            }
            copy.instanceId = instanceId;
            return copy;
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException("Unable to clone " + this.getClass().getName(), e);
        }
    }

    @SuppressWarnings("unchecked")
    private static void copyField(Field field, ArticyObject src, ArticyObject dest) {
        if (Modifier.isStatic(field.getModifiers()) || field.isSynthetic()) {
            return;
        }
        String name = field.getName();
        if ("instanceId".equals(name)) {
            return;
        }
        // A fresh clone starts with no runtime mutations of its own; never inherit the base's
        // dirty set or authored-default rollback snapshot.
        if ("mutatedProperties".equals(name) || "authoredDefaults".equals(name)) {
            return;
        }
        try {
            field.setAccessible(true);
        } catch (RuntimeException inaccessible) {
            return;
        }
        try {
            Object value = field.get(src);

            // Clones must never inherit a divergent object tree.
            if ("children".equals(name)) {
                return;
            }

            // Deep-copy the template/feature map: new outer + new inner maps + deep-copied values.
            if ("features".equals(name) && value instanceof Map) {
                Object destVal = field.get(dest);
                if (destVal instanceof Map) {
                    Map<String, Object> destMap = (Map<String, Object>) destVal;
                    destMap.clear();
                    for (Map.Entry<String, Map<String, Object>> e
                            : ((Map<String, Map<String, Object>>) value).entrySet()) {
                        Map<String, Object> innerCopy = new LinkedHashMap<>();
                        if (e.getValue() != null) {
                            for (Map.Entry<String, Object> pe : e.getValue().entrySet()) {
                                innerCopy.put(pe.getKey(), deepCopyValue(pe.getValue()));
                            }
                        }
                        destMap.put(e.getKey(), innerCopy);
                    }
                }
                return;
            }

            // Clone double[] arrays (e.g. transform matrices) so clones never share mutable buffers.
            if (value instanceof double[] && !Modifier.isFinal(field.getModifiers())) {
                field.set(dest, ((double[]) value).clone());
                return;
            }

            // Other collections/maps: duplicate the container in place (shallow elements).
            if (value instanceof Collection) {
                Object destVal = field.get(dest);
                if (destVal instanceof Collection) {
                    Collection<Object> destColl = (Collection<Object>) destVal;
                    destColl.clear();
                    destColl.addAll((Collection<Object>) value);
                    return;
                }
            }
            if (value instanceof Map) {
                Object destVal = field.get(dest);
                if (destVal instanceof Map) {
                    Map<Object, Object> destMap = (Map<Object, Object>) destVal;
                    destMap.clear();
                    destMap.putAll((Map<Object, Object>) value);
                    return;
                }
            }

            // Scalars / immutable references: only reassignable when not final.
            if (!Modifier.isFinal(field.getModifiers())) {
                field.set(dest, value);
            }
        } catch (IllegalAccessException ignored) {
            // Field left at its default; happens only for locked-down final fields.
        }
    }

    /** Recursively clones mutable {@link List}, {@link Map}, and {@code double[]} values. */
    @SuppressWarnings("unchecked")
    private static Object deepCopyValue(Object value) {
        if (value instanceof List) {
            List<Object> copy = new ArrayList<>(((List<?>) value).size());
            for (Object item : (List<?>) value) {
                copy.add(deepCopyValue(item));
            }
            return copy;
        }
        if (value instanceof Map) {
            Map<Object, Object> copy = new LinkedHashMap<>(((Map<?, ?>) value).size());
            for (Map.Entry<Object, Object> e : ((Map<Object, Object>) value).entrySet()) {
                copy.put(e.getKey(), deepCopyValue(e.getValue()));
            }
            return copy;
        }
        if (value instanceof double[]) {
            return ((double[]) value).clone();
        }
        return value;
    }

    // --- identity / typing ---

    public String getArticyType() {
        return articyType;
    }

    public void setArticyType(String t) {
        this.articyType = t;
    }

    // --- universal properties ---

    /** LOCALIZED display name; falls back to the raw key when unresolved. */
    public String getDisplayName() {
        return loc(displayNameKey);
    }

    /** Raw value from JSON (frequently a localization key). */
    public String getDisplayNameKey() {
        return displayNameKey;
    }

    public void setDisplayName(String raw) {
        this.displayNameKey = raw;
    }

    /** LOCALIZED text; falls back to the raw value/key when unresolved. */
    public String getText() {
        return loc(text);
    }

    /** Raw text value from JSON (frequently a localization key). */
    public String getRawText() {
        return text;
    }

    public void setText(String text) {
        this.text = text;
    }

    public String getExternalId() {
        return externalId;
    }

    public void setExternalId(String s) {
        this.externalId = s;
    }

    /** articy short ids are unsigned 32-bit and routinely exceed {@code Integer.MAX_VALUE}. */
    public Long getShortId() {
        return shortId;
    }

    public void setShortId(Long i) {
        this.shortId = i;
    }

    public String getColor() {
        return color;
    }

    public void setColor(String hexOrNull) {
        this.color = hexOrNull;
    }

    public double getPositionX() {
        return positionX;
    }

    public double getPositionY() {
        return positionY;
    }

    public void setPosition(double x, double y) {
        this.positionX = x;
        this.positionY = y;
    }

    public double getWidth() {
        return width;
    }

    public double getHeight() {
        return height;
    }

    public void setSize(double w, double h) {
        this.width = w;
        this.height = h;
    }

    public double getZIndex() {
        return zIndex;
    }

    public void setZIndex(double z) {
        this.zIndex = z;
    }

    public long getPreviewImageId() {
        return previewImageId;
    }

    public void setPreviewImageId(long id) {
        this.previewImageId = id;
    }

    public List<Long> getAttachments() {
        return attachments;
    }

    // --- templates / features ---

    /** featureName -> (propertyName -> value). Never null. Empty when the object has no template. */
    public Map<String, Map<String, Object>> getFeatures() {
        return features;
    }

    public boolean hasFeature(String featureName) {
        return features.containsKey(featureName);
    }

    /** Returns the feature's property map, or null when the feature is absent. */
    public Map<String, Object> getFeature(String featureName) {
        return features.get(featureName);
    }

    public void putFeatureProperty(String featureName, String propertyName, Object value) {
        Map<String, Object> feature = features.get(featureName);
        if (feature == null) {
            feature = new LinkedHashMap<>();
            features.put(featureName, feature);
        }
        feature.put(propertyName, value);
    }

    /**
     * Resolves "Feature.Property" or a bare "Property".
     * Lookup order: (1) exact Feature.Property; (2) bare name searched across all features
     * in insertion order; (3) built-in universal property by name.
     * Returns null when unresolvable.
     */
    public Object getProperty(String path) {
        if (path == null) {
            return null;
        }
        int dot = path.indexOf('.');
        if (dot > 0 && dot < path.length() - 1) {
            String featureName = path.substring(0, dot);
            String propName = path.substring(dot + 1);
            Map<String, Object> feature = features.get(featureName);
            if (feature != null && feature.containsKey(propName)) {
                return feature.get(propName);
            }
        }

        for (Map<String, Object> feature : features.values()) {
            if (feature.containsKey(path)) {
                return feature.get(path);
            }
        }

        return getUniversalProperty(path);
    }

    /** Same resolution order. Returns true when a target was found and written. */
    public boolean setProperty(String path, Object value) {
        if (path == null) {
            return false;
        }
        boolean captureDefault = !authoredDefaults.containsKey(path);
        Object prev = captureDefault ? deepCopyValue(getProperty(path)) : null;
        if (writePropertyRaw(path, value)) {
            if (captureDefault) {
                authoredDefaults.put(path, prev);
            }
            mutatedProperties.add(path);
            return true;
        }
        return false;
    }

    private boolean writePropertyRaw(String path, Object value) {
        int dot = path.indexOf('.');
        if (dot > 0 && dot < path.length() - 1) {
            String featureName = path.substring(0, dot);
            String propName = path.substring(dot + 1);
            Map<String, Object> feature = features.get(featureName);
            if (feature != null && feature.containsKey(propName)) {
                feature.put(propName, value);
                return true;
            }
        }

        for (Map<String, Object> feature : features.values()) {
            if (feature.containsKey(path)) {
                feature.put(path, value);
                return true;
            }
        }

        return setUniversalProperty(path, value);
    }

    /**
     * Property paths written at runtime through {@link #setProperty(String, Object)}, in the order
     * first mutated. Used by the save system to persist only the changed object state. Never null.
     */
    public Set<String> getMutatedProperties() {
        return Collections.unmodifiableSet(new LinkedHashSet<>(mutatedProperties));
    }

    /**
     * Zero-copy unmodifiable view of {@link #mutatedProperties}.
     */
    public Set<String> getMutatedPropertiesView() {
        return Collections.unmodifiableSet(mutatedProperties);
    }

    /** True when at least one property has been mutated at runtime. */
    public boolean hasMutatedProperties() {
        return !mutatedProperties.isEmpty();
    }

    /** Forgets all recorded runtime mutations (e.g. after they have been persisted/reset). */
    public void clearMutatedProperties() {
        mutatedProperties.clear();
        authoredDefaults.clear();
    }

    /**
     * Restores every mutated property back to the authored default captured before its first
     * runtime mutation, then clears both {@code mutatedProperties} and {@code authoredDefaults}.
     */
    public void revertMutatedProperties() {
        for (String path : new ArrayList<>(mutatedProperties)) {
            if (authoredDefaults.containsKey(path)) {
                writePropertyRaw(path, deepCopyValue(authoredDefaults.get(path)));
            }
        }
        mutatedProperties.clear();
        authoredDefaults.clear();
    }

    /**
     * Restores a property's value and mutation flag (used by shadow-state rollback so aborted
     * speculative branches never leave {@code mutatedProperties} dirty).
     */
    public void restorePropertyState(String path, Object previousValue, boolean wasMutated) {
        if (path == null) {
            return;
        }
        writePropertyRaw(path, deepCopyValue(previousValue));
        if (wasMutated) {
            mutatedProperties.add(path);
        } else {
            mutatedProperties.remove(path);
            authoredDefaults.remove(path);
        }
    }

    /**
     * Resolves a property path and, if the value is a string, runs it through the attached
     * {@link LocalizationManager}. Returns {@code null} when the property is absent or null.
     */
    public String getLocalizedProperty(String path) {
        Object v = getProperty(path);
        if (v == null) {
            return null;
        }
        if (v instanceof String) {
            return loc((String) v);
        }
        return String.valueOf(v);
    }

    public String getPropertyAsString(String path, String def) {
        Object v = getProperty(path);
        return v != null ? String.valueOf(v) : def;
    }

    public int getPropertyAsInt(String path, int def) {
        Object v = getProperty(path);
        if (v instanceof Number) {
            return ((Number) v).intValue();
        }
        if (v instanceof Boolean) {
            return ((Boolean) v) ? 1 : 0;
        }
        if (v instanceof String) {
            try {
                return (int) Double.parseDouble(((String) v).trim());
            } catch (NumberFormatException e) {
                return def;
            }
        }
        return def;
    }

    public double getPropertyAsDouble(String path, double def) {
        Object v = getProperty(path);
        if (v instanceof Number) {
            return ((Number) v).doubleValue();
        }
        if (v instanceof Boolean) {
            return ((Boolean) v) ? 1.0 : 0.0;
        }
        if (v instanceof String) {
            try {
                return Double.parseDouble(((String) v).trim());
            } catch (NumberFormatException e) {
                return def;
            }
        }
        return def;
    }

    public boolean getPropertyAsBoolean(String path, boolean def) {
        Object v = getProperty(path);
        if (v instanceof Boolean) {
            return (Boolean) v;
        }
        if (v instanceof Number) {
            return ((Number) v).doubleValue() != 0.0;
        }
        if (v instanceof String) {
            String s = ((String) v).trim();
            if ("true".equalsIgnoreCase(s)) return true;
            if ("false".equalsIgnoreCase(s)) return false;
        }
        return def;
    }

    /**
     * Built-in universal property lookup by name. Subclasses override to expose their
     * own universal fields (e.g. Text, Speaker, Expression, AssetRef), delegating to
     * {@code super.getUniversalProperty} for the shared ones. Returns null when unknown.
     */
    protected Object getUniversalProperty(String name) {
        if ("DisplayName".equals(name)) return displayNameKey;
        if ("Text".equals(name)) return text;
        if ("TechnicalName".equals(name)) return technicalName;
        if ("ExternalId".equals(name)) return externalId;
        if ("Id".equals(name)) return id;
        if ("InstanceId".equals(name)) return instanceId;
        if ("ShortId".equals(name)) return shortId;
        if ("Color".equals(name)) return color;
        return null;
    }

    /** Writes a built-in universal property by name. Returns true when handled. */
    protected boolean setUniversalProperty(String name, Object value) {
        if ("DisplayName".equals(name)) {
            displayNameKey = value != null ? String.valueOf(value) : null;
            return true;
        }
        if ("Text".equals(name)) {
            text = value != null ? String.valueOf(value) : null;
            return true;
        }
        if ("TechnicalName".equals(name)) {
            technicalName = value != null ? String.valueOf(value) : null;
            return true;
        }
        if ("ExternalId".equals(name)) {
            externalId = value != null ? String.valueOf(value) : null;
            return true;
        }
        if ("Color".equals(name)) {
            color = value != null ? String.valueOf(value) : null;
            return true;
        }
        return false;
    }

    // --- localization hook ---

    public void setLocalization(LocalizationManager loc) {
        this.localization = loc;
    }

    public LocalizationManager getLocalization() {
        return localization;
    }

    /**
     * Localizes {@code key} through the attached manager; returns {@code key} unchanged when
     * no manager is attached or the key is absent. Never returns null for a non-null key.
     */
    protected String loc(String key) {
        if (key == null) {
            return null;
        }
        if (localization == null) {
            return key;
        }
        String result = localization.localize(key);
        return result != null ? result : key;
    }
}
