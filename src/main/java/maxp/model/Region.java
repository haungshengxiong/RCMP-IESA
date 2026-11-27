package maxp.model;

import java.util.Arrays;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;

/** A Max-P region with its threshold and accumulated state for the current objective. */
@SuppressWarnings("AliControlFlowStatementWithoutBraces")
public final class Region {
    private final int id;
    private final Set<Integer> parcelIds = new LinkedHashSet<>();
    private int[] members;
    private double thresholdSum;
    private double heterogeneity;
    private Metric metric;
    private int objectiveMode;

    public Region(int id, ParcelNode seed) {
        this(id, seed, 0);
    }

    public Region(int id, ParcelNode seed, int objectiveMode) {
        this.id = id;
        this.objectiveMode = objectiveMode;
        add(seed, Map.of());
    }

    private Region(Region source) {
        id = source.id;
        parcelIds.addAll(source.parcelIds);
        thresholdSum = source.thresholdSum;
        heterogeneity = source.heterogeneity;
        metric = source.metric;
        objectiveMode = source.objectiveMode;
    }

    public Region copy() {
        return new Region(this);
    }

    public int id() {
        return id;
    }

    public Set<Integer> parcelIds() {
        return parcelIds;
    }

    public double thresholdSum() {
        return thresholdSum;
    }

    public double heterogeneity() {
        return heterogeneity;
    }

    public double cmi() {
        return metric.cmi();
    }

    public double cmiAfterAdd(ParcelNode parcel) {
        return Metric.combine(metric, Metric.from(parcel)).cmi();
    }

    public double cmiAfterRemove(ParcelNode parcel) {
        return Metric.remove(metric, Metric.from(parcel)).cmi();
    }

    public void setObjectiveMode(int objectiveMode, Map<Integer, ParcelNode> parcels) {
        if (this.objectiveMode == objectiveMode) return;
        this.objectiveMode = objectiveMode;
        if (objectiveMode == 1) {
            heterogeneity = 0.0;
            metric = null;
            for (Integer id : parcelIds) metric = Metric.combine(metric, Metric.from(parcels.get(id)));
        } else {
            metric = null;
            heterogeneity = 0.0;
            int[] indices = members();
            for (int i = 1; i <= indices[0]; i++) {
                double value = parcels.get(indices[i]).heterogeneity();
                for (int j = 1; j < i; j++) {
                    heterogeneity += Math.abs(value - parcels.get(indices[j]).heterogeneity());
                }
            }
        }
    }

    public double heterogeneityContribution(ParcelNode parcel,
                                            Map<Integer, ParcelNode> parcels) {
        double contribution = 0.0;
        for (Integer id : parcelIds) {
            contribution += Math.abs(parcel.heterogeneity() - parcels.get(id).heterogeneity());
        }
        return contribution;
    }

    public void add(ParcelNode parcel, Map<Integer, ParcelNode> parcels) {
        if (parcelIds.contains(parcel.id())) return;
        double contribution = objectiveMode != 1 ? heterogeneityContribution(parcel, parcels) : 0.0;
        parcelIds.add(parcel.id());
        updateMembers(parcel.id(), true);
        if (objectiveMode != 1) heterogeneity += contribution;
        thresholdSum += parcel.thresholdValue();
        if (objectiveMode != 2) metric = Metric.combine(metric, Metric.from(parcel));
    }

    public void remove(ParcelNode parcel, Map<Integer, ParcelNode> parcels) {
        double contribution = objectiveMode != 1 ? heterogeneityContribution(parcel, parcels) : 0.0;
        if (!parcelIds.remove(parcel.id())) return;
        updateMembers(parcel.id(), false);
        if (objectiveMode != 1) heterogeneity -= contribution;
        thresholdSum -= parcel.thresholdValue();
        if (objectiveMode != 2) metric = Metric.remove(metric, Metric.from(parcel));
        if (objectiveMode != 1 && Math.abs(heterogeneity) < 1e-10) heterogeneity = 0.0;
    }

    /** Updates the accumulated state of both regions using the current objective deltas. */
    public void transferTo(Region target, ParcelNode parcel, double removed, double added) {
        parcelIds.remove(parcel.id());
        if (objectiveMode != 1) heterogeneity -= removed;
        thresholdSum -= parcel.thresholdValue();
        if (objectiveMode != 1 && Math.abs(heterogeneity) < 1e-10) heterogeneity = 0.0;
        if (objectiveMode != 1) target.heterogeneity += added;
        target.parcelIds.add(parcel.id());
        target.thresholdSum += parcel.thresholdValue();
        updateMembers(parcel.id(), false);
        target.updateMembers(parcel.id(), true);
        if (objectiveMode != 2) {
            metric = Metric.remove(metric, Metric.from(parcel));
            target.metric = Metric.combine(target.metric, Metric.from(parcel));
        }
    }

    /** Area, centroid, and moment-of-inertia state for a region's CMI. */
    static final class Metric {
        private final double area;
        private final double centroidX;
        private final double centroidY;
        private final double inertiaG;

        private Metric(double area, double centroidX, double centroidY,
                       double inertiaG) {
            this.area = area;
            this.centroidX = centroidX;
            this.centroidY = centroidY;
            this.inertiaG = inertiaG;
        }

        private static Metric from(ParcelNode parcel) {
            return new Metric(parcel.area(), parcel.centroidX(), parcel.centroidY(),
                    parcel.inertiaG());
        }

        private static Metric combine(Metric first, Metric second) {
            if (first == null) return second;
            if (second == null) return first;
            double area = first.area + second.area;
            if (area <= 0.0) return new Metric(0.0, 0.0, 0.0, 0.0);
            double centroidX = (first.area * first.centroidX + second.area * second.centroidX) / area;
            double centroidY = (first.area * first.centroidY + second.area * second.centroidY) / area;
            double dxFirst = first.centroidX - centroidX;
            double dyFirst = first.centroidY - centroidY;
            double dxSecond = second.centroidX - centroidX;
            double dySecond = second.centroidY - centroidY;
        // Update the polar moment of inertia about the centroid using the parallel-axis theorem.
            double inertiaG = first.inertiaG + second.inertiaG
                    + first.area * (dxFirst * dxFirst + dyFirst * dyFirst)
                    + second.area * (dxSecond * dxSecond + dySecond * dySecond);
            return new Metric(area, centroidX, centroidY, inertiaG);
        }

        private static Metric remove(Metric total, Metric removed) {
            double area = total.area - removed.area;
            if (area <= 0.0) return new Metric(0.0, 0.0, 0.0, 0.0);
            double centroidX = (total.area * total.centroidX - removed.area * removed.centroidX) / area;
            double centroidY = (total.area * total.centroidY - removed.area * removed.centroidY) / area;
            double dxRemaining = centroidX - total.centroidX;
            double dyRemaining = centroidY - total.centroidY;
            double dxRemoved = removed.centroidX - total.centroidX;
            double dyRemoved = removed.centroidY - total.centroidY;
        // Reverse the parallel-axis update to remove a parcel and restore the centroidal moment of inertia.
            double inertiaG = total.inertiaG - removed.inertiaG
                    - area * (dxRemaining * dxRemaining + dyRemaining * dyRemaining)
                    - removed.area * (dxRemoved * dxRemoved + dyRemoved * dyRemoved);
            return new Metric(area, centroidX, centroidY, Math.max(0.0, inertiaG));
        }

        private double cmi() {
            double denominator = 2.0 * Math.PI * inertiaG;
            return denominator <= 0.0 ? 0.0 : area * area / denominator;
        }
    }

    /** Builds the array in region-member order once, then updates it in place as membership changes. */
    public int[] members() {
        if (members == null) {
            members = new int[Math.max(16, parcelIds.size() + 1)];
            for (int parcelId : parcelIds) members[++members[0]] = parcelId;
        }
        return members;
    }

    /** Scores with the shared attribute array, preserving the region-member iteration order. */
    public double heterogeneityContribution(ParcelNode parcel, double[] values) {
        int[] indices = members();
        double value = values[parcel.id()];
        double contribution = 0.0;
        for (int i = 1; i <= indices[0]; i++) contribution += Math.abs(value - values[indices[i]]);
        return contribution;
    }

    /** Preserves member order by shifting on removal and appending on insertion. */
    private void updateMembers(int parcelId, boolean adding) {
        if (members == null) return;
        if (adding) {
            if (members[0] + 1 == members.length) members = Arrays.copyOf(members, members.length * 2);
            members[++members[0]] = parcelId;
        } else {
            for (int i = 1; i <= members[0]; i++) {
                if (members[i] != parcelId) continue;
                System.arraycopy(members, i + 1, members, i, members[0] - i);
                members[0]--;
                break;
            }
        }
    }
}
