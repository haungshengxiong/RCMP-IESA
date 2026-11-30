package maxp.algorithm;

import maxp.datastructure.RandomBestInt;
import maxp.model.ParcelNode;
import maxp.model.Region;
import maxp.utils.ShapefileLoader;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Random;
import java.util.function.Consumer;

/** Max-P region growing. */
@SuppressWarnings("AliControlFlowStatementWithoutBraces")
final class RegionGrowing {
    private final Random random;
    private final int objectiveMode;
    private ParcelNode[] nodes;
    private int[][] adjacency;
    private double[] values;
    private int[] labels;
    private int[] unassigned;
    private int[] positions;
    private int unassignedCount;
    private int[] regionUnits = new int[16];
    private LinkedHashSet<Integer> regionNeighbors = new LinkedHashSet<>();
    private final List<LinkedHashSet<Integer>> frontierQueues = new ArrayList<>();

    RegionGrowing(Random random, int objectiveMode) {
        this.random = random;
        this.objectiveMode = objectiveMode;
    }

    /** Reuses arrays during construction and restores State only for maximum-P candidates. */
    List<MaxPPureAlgorithm.State> construct(ShapefileLoader.LoadedData data, double threshold,
                                            int iterations, Consumer<MaxPPureAlgorithm.State> afterGrowth) {
        nodes = data.nodes;
        adjacency = data.adjacency;
        values = data.heterogeneity;
        labels = new int[nodes.length];
        unassigned = new int[nodes.length];
        positions = new int[nodes.length];
        List<int[]> bestLabels = new ArrayList<>();
        int bestP = 0;

        for (int iteration = 0; iteration < iterations; iteration++) {
            reset();
            int nextRegionId = 1;
            while (unassignedCount > 0) {
                int seed = nextQueueSeed();
                if (seed < 0) seed = unassigned[random.nextInt(unassignedCount)];
                if (growRegion(seed, nextRegionId, threshold)) {
                    frontierQueues.add(regionNeighbors);
                    regionNeighbors = new LinkedHashSet<>();
                    nextRegionId++;
                } else {
                    regionNeighbors.clear();
                }
            }
            int regionCount = nextRegionId - 1;
            if (regionCount < bestP) continue;
            if (regionCount > bestP) {
                bestP = regionCount;
                bestLabels.clear();
            }
            bestLabels.add(Arrays.copyOf(labels, labels.length));
        }

        List<MaxPPureAlgorithm.State> result = new ArrayList<>(bestLabels.size());
        for (int[] candidate : bestLabels) {
            MaxPPureAlgorithm.State state = restoreState(data, candidate);
            afterGrowth.accept(state);
            result.add(state);
        }
        return result;
    }

    private void reset() {
        Arrays.fill(labels, 0);
        for (int i = 0; i < nodes.length; i++) {
            unassigned[i] = i;
            positions[i] = i;
        }
        unassignedCount = nodes.length;
        frontierQueues.clear();
        regionNeighbors.clear();
    }

    private boolean growRegion(int seedId, int regionId, double threshold) {
        regionUnits[0] = 1;
        regionUnits[1] = seedId;
        regionNeighbors.clear();
        labels[seedId] = regionId;
        removeUnassigned(seedId);
        addUnassignedNeighbors(seedId);

        ParcelNode seed = nodes[seedId];
        double sum = seed.thresholdValue();
        double area = seed.area();
        double centroidX = seed.centroidX();
        double centroidY = seed.centroidY();
        double inertia = seed.inertiaG();
        while (sum < threshold) {
            int selected = selectGrowthTopOne(area, centroidX, centroidY, inertia);
            if (selected < 0) {
                for (int i = 1; i <= regionUnits[0]; i++) labels[regionUnits[i]] = 0;
                return false;
            }
            ParcelNode parcel = nodes[selected];
            regionNeighbors.remove(selected);
            removeUnassigned(selected);
            labels[selected] = regionId;
            sum += parcel.thresholdValue();
            if (++regionUnits[0] == regionUnits.length) {
                regionUnits = Arrays.copyOf(regionUnits, regionUnits.length * 2);
            }
            regionUnits[regionUnits[0]] = selected;
            if (objectiveMode == 1) {
                double nextArea = area + parcel.area();
                double nextX = (area * centroidX + parcel.area() * parcel.centroidX()) / nextArea;
                double nextY = (area * centroidY + parcel.area() * parcel.centroidY()) / nextArea;
                double dx = centroidX - nextX;
                double dy = centroidY - nextY;
                double px = parcel.centroidX() - nextX;
                double py = parcel.centroidY() - nextY;
                inertia += parcel.inertiaG() + area * (dx * dx + dy * dy)
                        + parcel.area() * (px * px + py * py);
                area = nextArea;
                centroidX = nextX;
                centroidY = nextY;
            }
            addUnassignedNeighbors(selected);
        }
        return true;
    }

    private int selectGrowthTopOne(double area, double centroidX, double centroidY, double inertia) {
        RandomBestInt best = new RandomBestInt(objectiveMode == 1);
        for (int candidateId : regionNeighbors) {
            if (labels[candidateId] != 0) continue;
            ParcelNode candidate = nodes[candidateId];
            double score = objectiveMode == 1
                    ? cmiAfterAdd(area, centroidX, centroidY, inertia, candidate)
                    : heterogeneityDelta(candidate.heterogeneity());
            if (Double.isFinite(score)) best.consider(candidateId, score);
        }
        return best.choose(random);
    }

    private double heterogeneityDelta(double value) {
        double result = 0.0;
        for (int i = 1; i <= regionUnits[0]; i++) result += Math.abs(value - values[regionUnits[i]]);
        return result;
    }

    private static double cmiAfterAdd(double area, double x, double y, double inertia, ParcelNode parcel) {
        double nextArea = area + parcel.area();
        double nextX = (area * x + parcel.area() * parcel.centroidX()) / nextArea;
        double nextY = (area * y + parcel.area() * parcel.centroidY()) / nextArea;
        double dx = x - nextX;
        double dy = y - nextY;
        double px = parcel.centroidX() - nextX;
        double py = parcel.centroidY() - nextY;
        double nextInertia = inertia + parcel.inertiaG() + area * (dx * dx + dy * dy)
                + parcel.area() * (px * px + py * py);
        double denominator = 2.0 * Math.PI * nextInertia;
        return denominator <= 0.0 ? 0.0 : nextArea * nextArea / denominator;
    }

    private int nextQueueSeed() {
        while (!frontierQueues.isEmpty()) {
            int index = random.nextInt(frontierQueues.size());
            LinkedHashSet<Integer> queue = frontierQueues.get(index);
            var iterator = queue.iterator();
            while (iterator.hasNext()) {
                int candidate = iterator.next();
                iterator.remove();
                if (positions[candidate] >= 0) return candidate;
            }
            int last = frontierQueues.size() - 1;
            if (index != last) frontierQueues.set(index, frontierQueues.get(last));
            frontierQueues.remove(last);
        }
        return -1;
    }

    private void removeUnassigned(int parcelId) {
        int position = positions[parcelId];
        if (position < 0) return;
        int lastPosition = --unassignedCount;
        int lastParcel = unassigned[lastPosition];
        unassigned[position] = lastParcel;
        positions[lastParcel] = position;
        positions[parcelId] = -1;
    }

    private void addUnassignedNeighbors(int parcelId) {
        for (int neighborId : adjacency[parcelId]) {
            if (labels[neighborId] == 0 && positions[neighborId] >= 0) regionNeighbors.add(neighborId);
        }
    }

    private MaxPPureAlgorithm.State restoreState(ShapefileLoader.LoadedData data, int[] candidate) {
        MaxPPureAlgorithm.State state = new MaxPPureAlgorithm.State(data);
        System.arraycopy(candidate, 0, state.labels, 0, candidate.length);
        for (int parcelId = 0; parcelId < candidate.length; parcelId++) {
            int regionId = candidate[parcelId];
            if (regionId == 0) continue;
            Region region = state.regions.get(regionId);
            if (region == null) {
                region = new Region(regionId, data.nodes[parcelId], objectiveMode);
                state.regions.put(regionId, region);
            } else {
                region.add(data.nodes[parcelId], data.parcels());
            }
        }
        return state;
    }
}
