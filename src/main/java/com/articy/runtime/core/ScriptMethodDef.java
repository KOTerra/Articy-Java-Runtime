package com.articy.runtime.core;

import java.util.ArrayList;
import java.util.List;

/**
 * Describes a host script method declared in {@code script_methods.json}.
 *
 * <p>Two export schemas exist and both populate this class. Legacy exports declare
 * {@code "ParameterTypes": ["System.String", ...]} (types only). Exports from articy:draft X
 * (export version 2.1) instead declare {@code "Parameters": [{"Param": "aParam0", "Type": "string"}]},
 * which carries parameter names as well. {@link #getParameterNames()} is therefore only populated
 * for the modern schema and may be empty even when {@link #getParameterTypes()} is not.
 */
public class ScriptMethodDef {
    private String name;
    private String returnType;
    private final List<String> parameterTypes = new ArrayList<>();
    private final List<String> parameterNames = new ArrayList<>();

    public String getName() {
        return name;
    }

    public void setName(String name) {
        this.name = name;
    }

    public String getReturnType() {
        return returnType;
    }

    public void setReturnType(String returnType) {
        this.returnType = returnType;
    }

    public List<String> getParameterTypes() {
        return parameterTypes;
    }

    public void setParameterTypes(List<String> types) {
        parameterTypes.clear();
        if (types != null) {
            parameterTypes.addAll(types);
        }
    }

    /**
     * Declared parameter names, in order. Only present for exports using the modern
     * {@code Parameters} schema; empty otherwise.
     */
    public List<String> getParameterNames() {
        return parameterNames;
    }

    public void setParameterNames(List<String> names) {
        parameterNames.clear();
        if (names != null) {
            parameterNames.addAll(names);
        }
    }

    public int getParameterCount() {
        return parameterTypes.size();
    }
}
