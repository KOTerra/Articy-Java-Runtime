package com.articy.runtime.model;

public class Connection {
    private long targetPinId;
    private long targetNodeId;
    private String label;
    private String color;

    public Connection(long targetPinId, long targetNodeId) {
        this.targetPinId = targetPinId;
        this.targetNodeId = targetNodeId;
    }

    public long getTargetPinId() {
        return targetPinId;
    }

    public long getTargetNodeId() {
        return targetNodeId;
    }

    public String getLabel() {
        return label;
    }

    public void setLabel(String label) {
        this.label = label;
    }

    /** Connection colour as a {@code "#RRGGBB"} string (consistent with object colour), or null. */
    public String getColor() {
        return color;
    }

    public void setColor(String color) {
        this.color = color;
    }
}
