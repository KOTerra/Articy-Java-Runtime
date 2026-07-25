package com.articy.runtime.model;

public class Instruction extends TransparentNode {
    private String expression;

    public String getExpression() {
        return expression;
    }

    public void setExpression(String expression) {
        this.expression = expression;
    }

    @Override
    protected Object getUniversalProperty(String name) {
        if ("Expression".equals(name)) return expression;
        return super.getUniversalProperty(name);
    }

    @Override
    protected boolean setUniversalProperty(String name, Object value) {
        if ("Expression".equals(name)) {
            expression = value != null ? String.valueOf(value) : null;
            return true;
        }
        return super.setUniversalProperty(name, value);
    }
}
