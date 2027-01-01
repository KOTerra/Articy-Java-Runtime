package com.articy.runtime.model;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * A location path (polyline/spline). Retains its {@code Vertices}, {@code Transform},
 * {@code StartCap}, {@code EndCap}, and {@code LineWidth}.
 *
 * <p>Absent values degrade gracefully (empty list / {@code null} / {@code 0}).
 */
public class Path extends ArticyObject {
    private final List<Vertex> vertices = new ArrayList<>();
    private Vertex transformPivot;
    private double transformRotation;
    private Vertex transformTranslation;
    private double[] transformMatrix = new double[0];
    private String startCap;
    private String endCap;
    private double lineWidth;

    /** Ordered path vertices; empty when the export carries none. */
    public List<Vertex> getVertices() {
        return Collections.unmodifiableList(vertices);
    }

    public void addVertex(Vertex v) {
        if (v != null) {
            vertices.add(v);
        }
    }

    public void setVertices(List<Vertex> newVertices) {
        vertices.clear();
        if (newVertices != null) {
            for (Vertex v : newVertices) {
                if (v != null) {
                    vertices.add(v);
                }
            }
        }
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

    public String getStartCap() {
        return startCap;
    }

    public void setStartCap(String startCap) {
        this.startCap = startCap;
    }

    public String getEndCap() {
        return endCap;
    }

    public void setEndCap(String endCap) {
        this.endCap = endCap;
    }

    public double getLineWidth() {
        return lineWidth;
    }

    public void setLineWidth(double lineWidth) {
        this.lineWidth = lineWidth;
    }
}
