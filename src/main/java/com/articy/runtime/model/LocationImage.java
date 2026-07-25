package com.articy.runtime.model;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * A location image. In addition to the shared spatial data ({@code Vertices}, {@code Transform},
 * {@code ShapeType}), it retains its {@code ImageAsset} reference and image metadata
 * ({@code ClipRect}, {@code ImageOpacity}, cached width/height). {@code DisplayCondition}
 * instantiates from this class too.
 *
 * <p>The image asset is resolved to a {@code long} id, consistent with {@code PreviewImage.Asset}.
 * Absent values degrade gracefully (empty list / {@code null} / {@code 0}).
 */
public class LocationImage extends ArticyObject {
    private final List<Vertex> vertices = new ArrayList<>();
    private int shapeType;
    private Vertex transformPivot;
    private double transformRotation;
    private Vertex transformTranslation;
    private double[] transformMatrix = new double[0];

    private long imageAssetId;
    private double imageOpacity;
    private int cachedImageWidth;
    private int cachedImageHeight;
    private double clipRectX;
    private double clipRectY;
    private double clipRectW;
    private double clipRectH;
    private boolean hasClipRect;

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

    /** The referenced image asset id, or {@code 0} when none. */
    public long getImageAssetId() {
        return imageAssetId;
    }

    public void setImageAssetId(long imageAssetId) {
        this.imageAssetId = imageAssetId;
    }

    public double getImageOpacity() {
        return imageOpacity;
    }

    public void setImageOpacity(double imageOpacity) {
        this.imageOpacity = imageOpacity;
    }

    public int getCachedImageWidth() {
        return cachedImageWidth;
    }

    public void setCachedImageWidth(int cachedImageWidth) {
        this.cachedImageWidth = cachedImageWidth;
    }

    public int getCachedImageHeight() {
        return cachedImageHeight;
    }

    public void setCachedImageHeight(int cachedImageHeight) {
        this.cachedImageHeight = cachedImageHeight;
    }

    /** True when a {@code ClipRect} was present in the export. */
    public boolean hasClipRect() {
        return hasClipRect;
    }

    public double getClipRectX() {
        return clipRectX;
    }

    public double getClipRectY() {
        return clipRectY;
    }

    public double getClipRectW() {
        return clipRectW;
    }

    public double getClipRectH() {
        return clipRectH;
    }

    public void setClipRect(double x, double y, double w, double h) {
        this.clipRectX = x;
        this.clipRectY = y;
        this.clipRectW = w;
        this.clipRectH = h;
        this.hasClipRect = true;
    }
}
