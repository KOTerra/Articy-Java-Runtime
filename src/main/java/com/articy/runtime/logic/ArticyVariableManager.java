package com.articy.runtime.logic;

import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * Manages the global variables of an Articy project.
 * Supports "shadow states" for non-destructive flow forecasting.
 * <p>
 * Type enforcement: variable types are recorded at load time via {@link #declareVariable}
 * and validated on every {@link #setVariable} call. JEXL writes are routed through a validating
 * map view (see {@code ExpressoEngine.ValidatingVariableMap}), so script mutations are also
 * type-checked and coerced.
 * <p>
 * <b>Null policy:</b> the backing store is a {@link ConcurrentHashMap}, which forbids null values,
 * and a null must never propagate an NPE to the host (a host may legitimately pass a {@code null}
 * to clear a variable, and a foreign or hand-edited save may contain a JSON {@code null}).
 * A {@code null} value is therefore interpreted as <em>"reset this variable to its declared
 * default"</em>: {@link #setVariable}, {@link #declareVariable} and {@link #restoreState} all
 * replace a {@code null} with the variable's declared default (recorded at load time). If the
 * variable was never declared — so there is no default and no type to fall back to — the null
 * assignment is ignored with a warning rather than stored. Declared defaults are themselves
 * coerced to a non-null, type-appropriate neutral value ({@code false}/{@code 0}/{@code ""}) so the
 * store never holds a null. Because a reset is treated as an ordinary write, it fires a change
 * event only when it genuinely changes the value, and listeners never receive a null new-value.
 */
public class ArticyVariableManager {
    private final Map<String, Map<String, Object>> variableSets;
    /**
     * Type registry — shared (not cloned) across shadow states because types are
     * declared only during loading and are effectively immutable at runtime.
     */
    private final Map<String, Map<String, String>> variableTypes;
    /**
     * Declared-default registry — the initial (non-null) value each variable was declared with.
     * Used to resolve a {@code null} assignment back to a sensible value. Shared (not cloned)
     * across shadow states because defaults are declared only during loading and are immutable
     * at runtime.
     */
    private final Map<String, Map<String, Object>> variableDefaults;
    /**
     * Description registry — like {@link #variableTypes}, shared (not cloned) across shadow states
     * because descriptions are metadata declared only during loading.
     */
    private final Map<String, Map<String, String>> variableDescriptions;
    private final boolean isShadowState;
    private volatile boolean isDirty = false;

    private static final Logger LOG = Logger.getLogger(ArticyVariableManager.class.getName());

    /**
     * Global change listeners — notified for any variable write. {@link CopyOnWriteArrayList}
     * makes registration/removal during notification iteration safe.
     * <p>Not cloned into shadow states: only a live manager ever fires.
     */
    private final CopyOnWriteArrayList<IVariableChangeListener> globalListeners =
            new CopyOnWriteArrayList<>();

    /**
     * Targeted change listeners, keyed by {@code "set.variable"}. Each value is a concurrent list so
     * add/remove during iteration is safe. Not cloned into shadow states.
     */
    private final Map<String, CopyOnWriteArrayList<IVariableChangeListener>> targetedListeners =
            new ConcurrentHashMap<>();

    public ArticyVariableManager() {
        this.variableSets = new ConcurrentHashMap<>();
        this.variableTypes = new ConcurrentHashMap<>();
        this.variableDefaults = new ConcurrentHashMap<>();
        this.variableDescriptions = new ConcurrentHashMap<>();
        this.isShadowState = false;
    }

    /** Private constructor used by {@link #createShadowState()}. */
    private ArticyVariableManager(Map<String, Map<String, Object>> variableSets,
                                   Map<String, Map<String, String>> variableTypes,
                                   Map<String, Map<String, Object>> variableDefaults,
                                   Map<String, Map<String, String>> variableDescriptions,
                                   boolean isShadowState) {
        this.variableSets = variableSets;
        this.variableTypes = variableTypes; // shared reference — read-only after load
        this.variableDefaults = variableDefaults; // shared reference — read-only after load
        this.variableDescriptions = variableDescriptions; // shared reference — read-only after load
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
        declareVariable(set, var, type, defaultValue, null);
    }

    /**
     * Declares a variable, additionally retaining its authored {@code Description}. The description
     * is optional metadata from {@code global_variables.json}; passing {@code null} is equivalent to
     * {@link #declareVariable(String, String, String, Object)}.
     *
     * <p>A {@code null} {@code defaultValue} is coerced to a non-null, type-appropriate neutral
     * ({@code false} for Boolean, {@code 0} for Integer, {@code ""} otherwise) with a warning, so
     * the store never holds a null and the recorded default is always usable when a later
     * {@code null} write needs to reset the variable.
     */
    public void declareVariable(String set, String var, String type, Object defaultValue,
                                String description) {
        if (defaultValue == null) {
            defaultValue = neutralValueFor(type);
            LOG.warning("[ArticyRuntime] Null default for variable " + set + "." + var
                    + " (type " + type + ") — using " + defaultValue + " instead.");
        }
        variableTypes.computeIfAbsent(set, k -> new ConcurrentHashMap<>()).put(var, type);
        variableDefaults.computeIfAbsent(set, k -> new ConcurrentHashMap<>()).put(var, defaultValue);
        variableSets.computeIfAbsent(set, k -> new ConcurrentHashMap<>()).put(var, defaultValue);
        if (description != null) {
            variableDescriptions.computeIfAbsent(set, k -> new ConcurrentHashMap<>())
                    .put(var, description);
        }
    }

    /**
     * A non-null, type-appropriate neutral value used to stand in for a null default:
     * {@code false} for Boolean, {@code 0} for Integer, and {@code ""} for String or any
     * unrecognised type. Never returns null so the backing {@link ConcurrentHashMap} is safe.
     */
    private static Object neutralValueFor(String type) {
        if ("Boolean".equals(type)) return Boolean.FALSE;
        if ("Integer".equals(type)) return Integer.valueOf(0);
        return "";
    }

    /**
     * Resolves the value to store in place of a {@code null} write to {@code set.var}: the
     * variable's declared default when it was declared, otherwise {@code null} to signal that the
     * variable is unknown and the null write should be ignored.
     */
    private Object resolveNullReplacement(String set, String var) {
        Map<String, Object> defaults = variableDefaults.get(set);
        if (defaults != null && defaults.containsKey(var)) {
            return defaults.get(var); // always non-null (coerced at declare time)
        }
        return null;
    }

    /** The authored description of a variable, or {@code null} when none was declared. */
    public String getVariableDescription(String set, String var) {
        Map<String, String> setDescs = variableDescriptions.get(set);
        return setDescs != null ? setDescs.get(var) : null;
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
     *
     * <p>A {@code null} {@code value} is treated as a request to reset the variable to its declared
     * default (see the class-level null policy). If the variable was never declared, the null write
     * is ignored with a warning instead of being stored. The store therefore never holds a null and
     * this method never throws for a null argument.
     */
    public void setVariable(String set, String var, Object value) {
        if (value == null) {
            Object replacement = resolveNullReplacement(set, var);
            if (replacement == null) {
                LOG.warning("[ArticyRuntime] Null assignment to undeclared variable "
                        + set + "." + var + " — ignored.");
                return;
            }
            // Reset to the declared default; falls through to the normal (change-notifying) write.
            value = replacement;
        }

        // Type enforcement (now also applied to JEXL context mutations via a validating map view)
        if (value != null) {
            Map<String, String> setTypes = variableTypes.get(set);
            if (setTypes != null) {
                String expectedType = setTypes.get(var);
                if (expectedType != null) {
                    // Numeric coercion: JEXL arithmetic may yield Long/Double for an Integer
                    // variable (e.g. GS.n = GS.n + 1). Normalise widened numbers back to Integer
                    // so increments and other integer math preserve the declared type.
                    if ("Integer".equals(expectedType) && value instanceof Number
                            && !(value instanceof Integer)) {
                        value = Integer.valueOf(((Number) value).intValue());
                    }
                    boolean valid;
                    switch (expectedType) {
                        case "Boolean": valid = value instanceof Boolean; break;
                        case "Integer": valid = value instanceof Integer; break;
                        case "String":  valid = value instanceof String;  break;
                        default:        valid = true; break;
                    }
                    if (!valid) {
                        LOG.warning("[ArticyRuntime] Type mismatch for variable "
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
        // Notifications: only on a live (non-shadow) manager, and only when the value truly changed.
        // A no-op write (including null -> null) must never notify. Speculative writes made while
        // forecasting branches happen on a shadow clone and are therefore silent by construction.
        if (!isShadowState && !Objects.equals(oldValue, value)) {
            notifyVariableChanged(set, var, oldValue, value);
        }
    }

    /**
     * Registers a global listener notified whenever any variable changes on this (live) manager.
     * Fires only for committed writes that change a value; never during shadow-state forecasting.
     *
     * @return {@code true} if the listener was added (i.e. not already registered).
     */
    public boolean addVariableChangeListener(IVariableChangeListener listener) {
        if (listener == null) {
            return false;
        }
        return globalListeners.addIfAbsent(listener);
    }

    /** Removes a previously registered global listener. */
    public boolean removeVariableChangeListener(IVariableChangeListener listener) {
        return listener != null && globalListeners.remove(listener);
    }

    /**
     * Registers a listener scoped to a single {@code set.variable}, mirroring Unity's
     * {@code AddListener("Namespace.Variable", …)}. The listener fires only when that specific
     * variable changes on this (live) manager.
     */
    public boolean addVariableChangeListener(String set, String var, IVariableChangeListener listener) {
        if (set == null || var == null || listener == null) {
            return false;
        }
        return targetedListeners
                .computeIfAbsent(targetKey(set, var), k -> new CopyOnWriteArrayList<>())
                .addIfAbsent(listener);
    }

    /**
     * Registers a targeted listener using a combined {@code "Namespace.Variable"} key, matching
     * Unity's {@code AddListener("Namespace.Variable", …)} call style. The key is split on the first
     * {@code '.'}; everything before it is the set, everything after is the variable.
     */
    public boolean addVariableChangeListener(String setDotVar, IVariableChangeListener listener) {
        if (setDotVar == null || listener == null) {
            return false;
        }
        int dot = setDotVar.indexOf('.');
        if (dot <= 0 || dot == setDotVar.length() - 1) {
            return false;
        }
        return addVariableChangeListener(setDotVar.substring(0, dot),
                setDotVar.substring(dot + 1), listener);
    }

    /** Removes a previously registered targeted listener for {@code set.variable}. */
    public boolean removeVariableChangeListener(String set, String var, IVariableChangeListener listener) {
        if (set == null || var == null || listener == null) {
            return false;
        }
        List<IVariableChangeListener> list = targetedListeners.get(targetKey(set, var));
        return list != null && list.remove(listener);
    }

    /**
     * Removes a previously registered targeted listener using a combined
     * {@code "Namespace.Variable"} key.
     */
    public void removeVariableChangeListener(String setDotVar, IVariableChangeListener listener) {
        if (setDotVar == null || listener == null) {
            return;
        }
        int dot = setDotVar.indexOf('.');
        if (dot <= 0 || dot == setDotVar.length() - 1) {
            return;
        }
        removeVariableChangeListener(setDotVar.substring(0, dot),
                setDotVar.substring(dot + 1), listener);
    }

    /**
     * Resets every declared variable back to its declared default value.
     * On a live (non-shadow) manager, each variable whose value actually changes emits a change
     * notification and marks the manager dirty.
     */
    public void resetAllVariables() {
        for (Map.Entry<String, Map<String, Object>> setEntry : variableDefaults.entrySet()) {
            String set = setEntry.getKey();
            Map<String, Object> defaults = setEntry.getValue();
            if (defaults == null) {
                continue;
            }
            for (Map.Entry<String, Object> varEntry : defaults.entrySet()) {
                setVariable(set, varEntry.getKey(), varEntry.getValue());
            }
        }
    }

    private static String targetKey(String set, String var) {
        return set + "." + var;
    }

    /**
     * Dispatches a change to global and targeted listeners. Each listener is isolated: a thrown
     * exception is caught and logged (never propagated into script evaluation), so one misbehaving
     * host callback cannot break flow.
     */
    private void notifyVariableChanged(String set, String var, Object oldValue, Object newValue) {
        for (IVariableChangeListener listener : globalListeners) {
            dispatch(listener, set, var, oldValue, newValue);
        }
        List<IVariableChangeListener> targeted = targetedListeners.get(targetKey(set, var));
        if (targeted != null) {
            for (IVariableChangeListener listener : targeted) {
                dispatch(listener, set, var, oldValue, newValue);
            }
        }
    }

    private void dispatch(IVariableChangeListener listener, String set, String var,
                          Object oldValue, Object newValue) {
        try {
            listener.onVariableChanged(set, var, oldValue, newValue);
        } catch (RuntimeException e) {
            LOG.log(Level.WARNING, "[ArticyRuntime] Variable change listener threw for "
                    + set + "." + var + " — ignoring.", e);
        }
    }

    public boolean isDirty() {
        return isDirty;
    }

    public void clearDirty() {
        isDirty = false;
    }

    /**
     * Bulk-loads a variable state (e.g. loading a save game), replacing all current values.
     *
     * <p><b>Notification policy:</b> this deliberately does <em>not</em> emit per-variable
     * {@link IVariableChangeListener#onVariableChanged} events. A host reacting to dozens of
     * individual "changes" while a save loads is almost always wrong (it would fire transient,
     * order-dependent callbacks for values that are simply being reinstated). Instead, on a live
     * (non-shadow) manager it fires a single {@link IVariableChangeListener#onStateRestored} hook so
     * hosts can refresh everything variable-derived in one pass. Shadow states stay silent.
     */
    public void restoreState(Map<String, Map<String, Object>> state) {
        // Build the new state seeded with declared defaults so variables added after a save was
        // created retain their defaults instead of disappearing.
        Map<String, Map<String, Object>> nextSets = new ConcurrentHashMap<>();
        for (Map.Entry<String, Map<String, Object>> defEntry : variableDefaults.entrySet()) {
            Map<String, Object> defs = defEntry.getValue();
            if (defs != null) {
                nextSets.put(defEntry.getKey(), new ConcurrentHashMap<>(defs));
            }
        }
        if (state != null) {
            for (Map.Entry<String, Map<String, Object>> entry : state.entrySet()) {
                Map<String, Object> src = entry.getValue();
                if (src == null) {
                    continue;
                }
                String set = entry.getKey();
                Map<String, Object> dst = nextSets.computeIfAbsent(set, k -> new ConcurrentHashMap<>());
                Map<String, String> setTypes = variableTypes.get(set);
                for (Map.Entry<String, Object> e : src.entrySet()) {
                    String var = e.getKey();
                    Object value = e.getValue();
                    if (value == null) {
                        value = resolveNullReplacement(set, var);
                        if (value == null) {
                            LOG.warning("[ArticyRuntime] Null value for undeclared variable "
                                    + set + "." + var + " in restored state — omitted.");
                            continue;
                        }
                    } else if (setTypes != null) {
                        String expectedType = setTypes.get(var);
                        if (expectedType != null) {
                            if ("Integer".equals(expectedType) && value instanceof Number
                                    && !(value instanceof Integer)) {
                                value = Integer.valueOf(((Number) value).intValue());
                            }
                            boolean valid;
                            switch (expectedType) {
                                case "Boolean": valid = value instanceof Boolean; break;
                                case "Integer": valid = value instanceof Integer; break;
                                case "String":  valid = value instanceof String;  break;
                                default:        valid = true; break;
                            }
                            if (!valid) {
                                LOG.warning("[ArticyRuntime] Type mismatch for variable "
                                        + set + "." + var + " in restored state: expected "
                                        + expectedType + ", got " + value.getClass().getSimpleName()
                                        + " — keeping default.");
                                continue;
                            }
                        }
                    }
                    dst.put(var, value);
                }
            }
        }
        this.variableSets.clear();
        this.variableSets.putAll(nextSets);
        this.isDirty = true;
        if (!isShadowState) {
            Set<IVariableChangeListener> notified =
                    Collections.newSetFromMap(new IdentityHashMap<IVariableChangeListener, Boolean>());
            for (IVariableChangeListener listener : globalListeners) {
                if (notified.add(listener)) {
                    notifyRestored(listener);
                }
            }
            for (List<IVariableChangeListener> list : targetedListeners.values()) {
                for (IVariableChangeListener listener : list) {
                    if (notified.add(listener)) {
                        notifyRestored(listener);
                    }
                }
            }
        }
    }

    private void notifyRestored(IVariableChangeListener listener) {
        try {
            listener.onStateRestored(this);
        } catch (RuntimeException e) {
            LOG.log(Level.WARNING,
                    "[ArticyRuntime] Variable change listener threw during state restore "
                            + "— ignoring.", e);
        }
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
        return new ArticyVariableManager(clonedSets, variableTypes, variableDefaults,
                variableDescriptions, true);
    }

    /**
     * Creates an independent live ({@code isShadowState == false}) copy of this variable manager
     * with deep-copied variable sets, types, defaults, and descriptions, and no listeners.
     * Intended for isolated parallel execution streams.
     */
    public ArticyVariableManager createDetachedCopy() {
        Map<String, Map<String, Object>> clonedSets = new ConcurrentHashMap<>();
        for (Map.Entry<String, Map<String, Object>> e : variableSets.entrySet()) {
            clonedSets.put(e.getKey(), new ConcurrentHashMap<>(e.getValue()));
        }
        Map<String, Map<String, String>> clonedTypes = new ConcurrentHashMap<>();
        for (Map.Entry<String, Map<String, String>> e : variableTypes.entrySet()) {
            clonedTypes.put(e.getKey(), new ConcurrentHashMap<>(e.getValue()));
        }
        Map<String, Map<String, Object>> clonedDefaults = new ConcurrentHashMap<>();
        for (Map.Entry<String, Map<String, Object>> e : variableDefaults.entrySet()) {
            clonedDefaults.put(e.getKey(), new ConcurrentHashMap<>(e.getValue()));
        }
        Map<String, Map<String, String>> clonedDescriptions = new ConcurrentHashMap<>();
        for (Map.Entry<String, Map<String, String>> e : variableDescriptions.entrySet()) {
            clonedDescriptions.put(e.getKey(), new ConcurrentHashMap<>(e.getValue()));
        }
        return new ArticyVariableManager(clonedSets, clonedTypes, clonedDefaults,
                clonedDescriptions, false);
    }
}
