package com.articy.runtime.core;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Describes a single template/type entry from {@code object_definitions.json}.
 * Maps an articy {@code Type} to the base {@code Class} used to instantiate it.
 *
 * <p>Also retains two kinds of metadata that hosts need in order to interpret raw property values:
 * <ul>
 *   <li>For enum definitions ({@code Class == "Enum"}), the {@code Values} (name-&gt;int) and
 *       {@code DisplayNames} (name-&gt;label). Objects store the raw int for enum-typed properties,
 *       so {@link #getEnumName(int)} / {@link #getEnumDisplayName(int)} map it back.</li>
 *   <li>The declared {@code Type} of each property (e.g. {@code Id}, {@code Float}, an enum type
 *       name, {@code Array} + {@code ItemType}), so a host can tell an object-reference property
 *       from a plain string, or know which property is an enum. See {@link #getPropertyType(String)}.
 *       </li>
 * </ul>
 */
public class ObjectDefinition {
    private String type;
    private String baseClass;
    private String inheritsFrom;
    private final List<String> featureNames = new ArrayList<>();
    private final Map<String, List<String>> featureProperties = new LinkedHashMap<>();

    // Enum metadata (populated only when Class == "Enum").
    private boolean isEnum;
    private final Map<String, Integer> enumValues = new LinkedHashMap<>();
    private final Map<String, String> enumDisplayNames = new LinkedHashMap<>();
    private final Map<Integer, String> enumNamesByValue = new LinkedHashMap<>();

    // Per-property declared Type / Array ItemType (from base Properties[] and feature Properties[]).
    private final Map<String, String> propertyTypes = new LinkedHashMap<>();
    private final Map<String, String> propertyItemTypes = new LinkedHashMap<>();

    public String getType() {
        return type;
    }

    public void setType(String type) {
        this.type = type;
    }

    public String getBaseClass() {
        return baseClass;
    }

    public void setBaseClass(String baseClass) {
        this.baseClass = baseClass;
    }

    public String getInheritsFrom() {
        return inheritsFrom;
    }

    public void setInheritsFrom(String inheritsFrom) {
        this.inheritsFrom = inheritsFrom;
    }

    public List<String> getFeatureNames() {
        return featureNames;
    }

    public Map<String, List<String>> getFeatureProperties() {
        return featureProperties;
    }

    /** Registers a feature and its property names (order preserved). */
    public void addFeature(String featureName, List<String> propertyNames) {
        if (!featureNames.contains(featureName)) {
            featureNames.add(featureName);
        }
        featureProperties.put(featureName, new ArrayList<>(propertyNames));
    }

    public boolean isTemplate() {
        return inheritsFrom != null && !inheritsFrom.isEmpty();
    }

    // --- enum metadata ---

    /** True when this definition describes an enum (its {@code Class} is {@code "Enum"}). */
    public boolean isEnum() {
        return isEnum;
    }

    public void setEnum(boolean isEnum) {
        this.isEnum = isEnum;
    }

    /** Registers one enum member (name, integer value and display label). */
    public void addEnumValue(String name, int value, String displayName) {
        isEnum = true;
        enumValues.put(name, value);
        enumDisplayNames.put(name, displayName != null ? displayName : name);
        enumNamesByValue.put(value, name);
    }

    /** All enum members as name-&gt;int, in declaration order. Empty for non-enums. */
    public Map<String, Integer> getEnumValues() {
        return Collections.unmodifiableMap(enumValues);
    }

    /** All enum members as name-&gt;label, in declaration order. Empty for non-enums. */
    public Map<String, String> getEnumDisplayNames() {
        return Collections.unmodifiableMap(enumDisplayNames);
    }

    /** Resolves a member name to its integer value, or {@code null} when unknown. */
    public Integer getEnumValue(String name) {
        return enumValues.get(name);
    }

    /** Resolves a raw integer to its member name, or {@code null} when unknown. */
    public String getEnumName(int value) {
        return enumNamesByValue.get(value);
    }

    /** Resolves a raw integer to its display label, or {@code null} when unknown. */
    public String getEnumDisplayName(int value) {
        String name = enumNamesByValue.get(value);
        return name != null ? enumDisplayNames.get(name) : null;
    }

    // --- property type metadata ---

    /** Records a property's declared type (and, for arrays, its item type). */
    public void addPropertyType(String property, String type, String itemType) {
        if (property == null) {
            return;
        }
        if (type != null) {
            propertyTypes.put(property, type);
        }
        if (itemType != null) {
            propertyItemTypes.put(property, itemType);
        }
    }

    /**
     * Records a feature-qualified property's declared type (stored under both
     * {@code featureName.property} and, if not already registered, the bare {@code property} name
     * for backward-compatible lookups).
     */
    public void addPropertyType(String featureName, String property, String type, String itemType) {
        if (property == null) {
            return;
        }
        if (featureName != null && !featureName.isEmpty()) {
            String qualified = featureName + "." + property;
            if (type != null) {
                propertyTypes.put(qualified, type);
                if (!propertyTypes.containsKey(property)) {
                    propertyTypes.put(property, type);
                }
            }
            if (itemType != null) {
                propertyItemTypes.put(qualified, itemType);
                if (!propertyItemTypes.containsKey(property)) {
                    propertyItemTypes.put(property, itemType);
                }
            }
        } else {
            addPropertyType(property, type, itemType);
        }
    }

    /** The declared type of a property (e.g. {@code Id}, {@code Float}, an enum name), or null. */
    public String getPropertyType(String property) {
        return property != null ? propertyTypes.get(property) : null;
    }

    /**
     * The declared type of {@code featureName.propertyName}, falling back to the bare
     * {@code propertyName} entry when no qualified entry is present.
     */
    public String getPropertyType(String featureName, String propertyName) {
        if (propertyName == null) {
            return null;
        }
        if (featureName != null && !featureName.isEmpty()) {
            String qualified = propertyTypes.get(featureName + "." + propertyName);
            if (qualified != null) {
                return qualified;
            }
        }
        return propertyTypes.get(propertyName);
    }

    /** For an {@code Array} property, the declared item type (e.g. {@code Id}), or null. */
    public String getPropertyItemType(String property) {
        return property != null ? propertyItemTypes.get(property) : null;
    }

    /**
     * For an {@code Array} property, the declared item type of {@code featureName.propertyName},
     * falling back to the bare {@code propertyName} entry when no qualified entry is present.
     */
    public String getPropertyItemType(String featureName, String propertyName) {
        if (propertyName == null) {
            return null;
        }
        if (featureName != null && !featureName.isEmpty()) {
            String qualified = propertyItemTypes.get(featureName + "." + propertyName);
            if (qualified != null) {
                return qualified;
            }
        }
        return propertyItemTypes.get(propertyName);
    }

    public Map<String, String> getPropertyTypes() {
        return Collections.unmodifiableMap(propertyTypes);
    }
}
