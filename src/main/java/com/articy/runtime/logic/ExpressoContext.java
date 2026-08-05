package com.articy.runtime.logic;

import java.util.HashMap;
import java.util.Map;

/**
 * Variable bindings and namespace resolution for a single Expresso evaluation.
 *
 * <p>Replaces JEXL's {@code MapContext} + {@code NamespaceResolver} pair. A binding may legitimately
 * hold {@code null} (for example {@code self} or {@code speaker} outside a dialogue), so presence is
 * tested with {@link #has(String)} rather than by comparing the value against {@code null}.
 *
 * <p>Reads of an unbound name throw, mirroring the strict JEXL engine this replaced: a condition
 * that references a variable which does not exist is a script bug, and surfacing it as a logged
 * failure is more useful than silently treating it as {@code null}.
 */
public final class ExpressoContext {

    private final Map<String, Object> bindings = new HashMap<String, Object>();

    /** Receiver for unqualified built-in calls, i.e. JEXL's null namespace. */
    private final Object defaultNamespace;

    public ExpressoContext(Object defaultNamespace) {
        this.defaultNamespace = defaultNamespace;
    }

    public void set(String name, Object value) {
        bindings.put(name, value);
    }

    public boolean has(String name) {
        return bindings.containsKey(name);
    }

    public Object get(String name) {
        if (!bindings.containsKey(name)) {
            throw new ExpressoException("Unknown variable '" + name + "'");
        }
        return bindings.get(name);
    }

    public Object getDefaultNamespace() {
        return defaultNamespace;
    }
}
