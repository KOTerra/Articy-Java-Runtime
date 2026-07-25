package com.articy.runtime.model;

/**
 * An immutable 2D point used for articy spatial data.
 *
 * <p>Serves as an ordered {@code Vertices} element for polygon hit-testing on clickable zones and
 * images, and also represents the {@code Pivot}/{@code Translation} points of a {@code Transform}.
 * Uses the same lowercase {@code x}/{@code y} convention as an object's {@code Position}.
 */
public final class Vertex {
    private final double x;
    private final double y;

    public Vertex(double x, double y) {
        this.x = x;
        this.y = y;
    }

    public double getX() {
        return x;
    }

    public double getY() {
        return y;
    }

    @Override
    public boolean equals(Object o) {
        if (this == o) return true;
        if (!(o instanceof Vertex)) return false;
        Vertex v = (Vertex) o;
        return Double.compare(v.x, x) == 0 && Double.compare(v.y, y) == 0;
    }

    @Override
    public int hashCode() {
        return Double.hashCode(x) * 31 + Double.hashCode(y);
    }

    @Override
    public String toString() {
        return "Vertex{x=" + x + ", y=" + y + "}";
    }
}
