package com.articy.runtime.model;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * Represents a possible path in the flow from the current node to a target "pausable" node.
 */
public class Branch {
    /**
     * Represents a single step (node and pins) along a branch's path.
     */
    public static class PathItem {
        public final FlowObject node;
        public final Pin outputPin;
        public final Pin inputPin;
        public final Connection connection;
        public final boolean sourcePinIsInput;

        public PathItem(FlowObject node, Pin outputPin, Pin inputPin) {
            this(node, outputPin, inputPin, null, false);
        }

        public PathItem(FlowObject node, Pin outputPin, Pin inputPin,
                        Connection connection, boolean sourcePinIsInput) {
            this.node = node;
            this.outputPin = outputPin;
            this.inputPin = inputPin;
            this.connection = connection;
            this.sourcePinIsInput = sourcePinIsInput;
        }
    }

    private final FlowObject targetNode;
    private final List<PathItem> path;

    private boolean valid = true;
    private int index = -1;
    private boolean fallback = false;

    public Branch(FlowObject targetNode, List<PathItem> path) {
        this.targetNode = targetNode;
        this.path = new ArrayList<>(path);
    }

    public FlowObject getTargetNode() {
        return targetNode;
    }

    public List<PathItem> getPath() {
        return Collections.unmodifiableList(path);
    }

    public boolean isValid() {
        return valid;
    }

    public void setValid(boolean v) {
        this.valid = v;
    }

    public int getIndex() {
        return index;
    }

    public void setIndex(int i) {
        this.index = i;
    }

    public boolean isFallback() {
        return fallback;
    }

    public void setFallback(boolean f) {
        this.fallback = f;
    }
}
