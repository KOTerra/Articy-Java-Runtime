package com.articy.runtime.model;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * A location text label. In addition to the shared spatial data ({@code Vertices},
 * {@code Transform}, {@code ShapeType}), it retains its {@code ForcedWidth}/{@code ForcedHeight}.
 *
 * <p>Absent values degrade gracefully (empty list / {@code null} / {@code 0}).
 */
public class LocationText extends ArticyObject {
    private final List<Vertex> vertices = new ArrayList<>();
    private int shapeType;
    private Vertex transformPivot;
    private double transformRotation;
    private Vertex transformTranslation;
    private double[] transformMatrix = new double[0];

    private double forcedWidth;
    private double forcedHeight;

    /** Ordered polygon vertices; empty when the export carries none. */
    public List<Vertex> getVertices() {
        return Collections.unmodifiableList(vertices);
    }

    public void addVertex(Vertex v) {
        if (v != null) {
            vertices.add(v);
        }
    }

    public int getShapeType() {
        return shapeType;
    }

    public void setShapeType(int shapeType) {
        this.shapeType = shapeType;
    }

    /** Transform pivot point, or {@code null} when absent. */
    public Vertex getTransformPivot() {
        return transformPivot;
    }

    public void setTransformPivot(Vertex transformPivot) {
        this.transformPivot = transformPivot;
    }

    public double getTransformRotation() {
        return transformRotation;
    }

    public void setTransformRotation(double transformRotation) {
        this.transformRotation = transformRotation;
    }

    /** Transform translation point, or {@code null} when absent. */
    public Vertex getTransformTranslation() {
        return transformTranslation;
    }

    public void setTransformTranslation(Vertex transformTranslation) {
        this.transformTranslation = transformTranslation;
    }

    /** Flattened 3x3 transform matrix (9 elements), or an empty array when absent. */
    public double[] getTransformMatrix() {
        return transformMatrix;
    }

    public void setTransformMatrix(double[] transformMatrix) {
        this.transformMatrix = transformMatrix != null ? transformMatrix : new double[0];
    }

    public double getForcedWidth() {
        return forcedWidth;
    }

    public void setForcedWidth(double forcedWidth) {
        this.forcedWidth = forcedWidth;
    }

    public double getForcedHeight() {
        return forcedHeight;
    }

    public void setForcedHeight(double forcedHeight) {
        this.forcedHeight = forcedHeight;
    }
}
