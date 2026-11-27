package maxp.model;

import java.util.LinkedHashSet;
import java.util.Set;

/** A spatial unit from the Shapefile and its adjacency relationships. */
public final class ParcelNode {
    private final int id;
    private final double heterogeneity;
    private final double thresholdValue;
    private final Set<Integer> neighbors = new LinkedHashSet<>();

    private double area;
    private double centroidX;
    private double centroidY;
    private double inertiaG;

    public ParcelNode(int id, double heterogeneity, double thresholdValue) {
        this.id = id;
        this.heterogeneity = heterogeneity;
        this.thresholdValue = thresholdValue;
    }

    public int id() {
        return id;
    }

    public double heterogeneity() {
        return heterogeneity;
    }

    public double thresholdValue() {
        return thresholdValue;
    }

    public Set<Integer> neighbors() {
        return neighbors;
    }

    public void addNeighbor(int neighborId) {
        neighbors.add(neighborId);
    }

    public void setMetric(double area, double centroidX, double centroidY, double inertiaG) {
        this.area = area;
        this.centroidX = centroidX;
        this.centroidY = centroidY;
        this.inertiaG = inertiaG;
    }

    public double area() {
        return area;
    }

    public double centroidX() {
        return centroidX;
    }

    public double centroidY() {
        return centroidY;
    }

    public double inertiaG() {
        return inertiaG;
    }
}
