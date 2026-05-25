package com.articy.runtime.logic;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Manages the global variables of an Articy project.
 * Supports "shadow states" for non-destructive flow forecasting.
 * <p>
 * Type enforcement: variable types are recorded at load time via {@link #declareVariable}
 * and validated on every {@link #setVariable} call. Direct mutations made by the JEXL
 * engine through the context map bypass this check (known limitation), but all Java-API
 * callers are protected.
 */
public class ArticyVariableManager {
    private final Map<String, Map<String, Object>> variableSets;
    /**
     * Type registry — shared (not cloned) across shadow states because types are
     * declared only during loading and are effectively immutable at runtime.
     */
    private final Map<String, Map<String, String>> variableTypes;
    private final boolean isShadowState;
    private boolean isDirty = false;

    public ArticyVariableManager() {
        this.variableSets = new ConcurrentHashMap<>();
        this.variableTypes = new ConcurrentHashMap<>();
        this.isShadowState = false;
    }

    /** Private constructor used by {@link #createShadowState()}. */
    private ArticyVariableManager(Map<String, Map<String, Object>> variableSets,
                                   Map<String, Map<String, String>> variableTypes,
                                   boolean isShadowState) {
        this.variableSets = variableSets;
        this.variableTypes = variableTypes; // shared reference — read-only after load
        this.isShadowState = isShadowState;
    }

    /**
     * Declares a variable with its Articy type and initial value. Called during loading.
     * Subsequent calls to {@link #setVariable} will be validated against this type.
     *
     * @param set          Variable set name (e.g. "GameState").
     * @param var          Variable name (e.g. "playerLevel").
     * @param type         Articy type string: "Boolean", "Integer", or "String".
     * @param defaultValue Initial value parsed from the export.
     */
    public void declareVariable(String set, String var, String type, Object defaultValue) {
        variableTypes.computeIfAbsent(set, k -> new ConcurrentHashMap<>()).put(var, type);
        variableSets.computeIfAbsent(set, k -> new ConcurrentHashMap<>()).put(var, defaultValue);
    }

    public Object getVariable(String set, String var) {
        Map<String, Object> setMap = variableSets.get(set);
        if (setMap != null) {
            return setMap.get(var);
        }
        return null;
    }

    /**
     * Sets a variable value, enforcing the declared type if one was registered.
     * Assignments of the wrong type are rejected with a console warning.
     */
    public void setVariable(String set, String var, Object value) {
        // Type enforcement (best-effort; JEXL context mutations bypass this)
        if (value != null) {
            Map<String, String> setTypes = variableTypes.get(set);
            if (setTypes != null) {
                String expectedType = setTypes.get(var);
                if (expectedType != null) {
                    boolean valid;
                    switch (expectedType) {
                        case "Boolean": valid = value instanceof Boolean; break;
                        case "Integer": valid = value instanceof Integer; break;
                        case "String":  valid = value instanceof String;  break;
                        default:        valid = true; break;
                    }
                    if (!valid) {
                        System.err.println("[ArticyRuntime] Type mismatch for variable "
                                + set + "." + var
                                + ": expected " + expectedType
                                + ", got " + value.getClass().getSimpleName()
                                + " — assignment rejected.");
                        return;
                    }
                }
            }
        }

        Map<String, Object> setMap = variableSets.computeIfAbsent(set, k -> new ConcurrentHashMap<>());
        Object oldValue = setMap.put(var, value);
        if (!isShadowState && (oldValue == null || !oldValue.equals(value))) {
            isDirty = true;
        }
    }

    public boolean isDirty() {
        return isDirty;
    }

    public void clearDirty() {
        isDirty = false;
    }

    public void restoreState(Map<String, Map<String, Object>> state) {
        this.variableSets.clear();
        for (Map.Entry<String, Map<String, Object>> entry : state.entrySet()) {
            this.variableSets.put(entry.getKey(), new ConcurrentHashMap<>(entry.getValue()));
        }
        this.isDirty = true;
    }

    public Map<String, Map<String, Object>> getVariableSets() {
        return variableSets;
    }

    public boolean isInShadowState() {
        return isShadowState;
    }

    /**
     * Creates an independent clone of the current variable state for shadow-state forecasting.
     * The type registry is shared (not cloned) since it is read-only after loading.
     */
    public ArticyVariableManager createShadowState() {
        Map<String, Map<String, Object>> clonedSets = new ConcurrentHashMap<>();
        for (Map.Entry<String, Map<String, Object>> setEntry : variableSets.entrySet()) {
            clonedSets.put(setEntry.getKey(), new ConcurrentHashMap<>(setEntry.getValue()));
        }
        return new ArticyVariableManager(clonedSets, variableTypes, true);
    }
}
