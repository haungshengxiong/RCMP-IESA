package maxp.algorithm;

import maxp.model.ParcelNode;
import maxp.model.Region;
import maxp.datastructure.IndexedIntSet;
import maxp.datastructure.RandomBestInt;
import maxp.datastructure.UniqueIntQueue;
import maxp.utils.ShapefileLoader;

import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.function.Consumer;

/** Grows connected regions that satisfy the threshold, starting from seed units. */
@SuppressWarnings("AliControlFlowStatementWithoutBraces")
final class RegionGrowing {
    private final Random random;
    private final int objectiveMode;

    // Initializes region growing with its random source and objective mode.
    RegionGrowing(Random random, int objectiveMode) {
        this.random = random;
        this.objectiveMode = objectiveMode;
    }

    // Runs repeated constructions and retains candidates with the maximum region count.
    List<MaxPPureAlgorithm.State> construct(ShapefileLoader.LoadedData data, double threshold,
                                            int iterations, Consumer<MaxPPureAlgorithm.State> afterGrowth) {
        List<MaxPPureAlgorithm.State> bestCandidates = new ArrayList<>();
        int bestP = 0;
        for (int iteration = 0; iteration < iterations; iteration++) {
            MaxPPureAlgorithm.State state = new MaxPPureAlgorithm.State(data);
            state.initializeUnassigned();
            List<UniqueIntQueue> frontierQueues = new ArrayList<>();
            int nextRegionId = 1;
            while (true) {
                int seed = nextQueueSeed(frontierQueues, state.unassigned);
                if (seed < 0) seed = state.unassigned.getRandom(random);
                if (seed < 0) break;

                GrowResult grown = growRegion(state, seed, nextRegionId, threshold);
                if (!grown.success()) continue;
                state.regions.put(nextRegionId, grown.region());
                nextRegionId++;
                frontierQueues.add(grown.growthFrontier());
            }
            int regionCount = state.regions.size();
            if (regionCount < bestP) continue;
            if (regionCount > bestP) {
                bestP = regionCount;
                bestCandidates.clear();
            }
            bestCandidates.add(state.copy());
        }
        for (MaxPPureAlgorithm.State candidate : bestCandidates) afterGrowth.accept(candidate);
        return bestCandidates;
    }

    // Selects the best frontier unit, breaking score ties randomly.
    int selectGrowthTopOne(Region region, UniqueIntQueue growthFrontier,
                           MaxPPureAlgorithm.State state, int objectiveMode) {
        RandomBestInt best = new RandomBestInt(objectiveMode == 1);
        for (int candidateId : growthFrontier) {
            if (state.labels[candidateId] != 0) continue;
            ParcelNode candidate = state.data.nodes[candidateId];
            double score = objectiveMode == 1
                    ? region.cmiAfterAdd(candidate)
                    : region.heterogeneityContribution(candidate, state.data.heterogeneity);
            if (!Double.isFinite(score)) continue;
            best.consider(candidateId, score);
        }
        return best.choose(random);
    }

    // Takes the next eligible seed from a completed region's frontier queues.
    int nextQueueSeed(List<UniqueIntQueue> frontierQueues, IndexedIntSet unassigned) {
        while (!frontierQueues.isEmpty()) {
            int regionIndex = random.nextInt(frontierQueues.size());
            UniqueIntQueue queue = frontierQueues.get(regionIndex);
            while (!queue.isEmpty()) {
                int candidate = queue.removeFirst();
                if (unassigned.contains(candidate)) return candidate;
            }
            int lastRegionIndex = frontierQueues.size() - 1;
            if (regionIndex != lastRegionIndex) {
                frontierQueues.set(regionIndex, frontierQueues.get(lastRegionIndex));
            }
            frontierQueues.remove(lastRegionIndex);
        }
        return -1;
    }

    // Grows one connected region until it reaches the threshold or becomes infeasible.
    private GrowResult growRegion(MaxPPureAlgorithm.State state, int seedId, int regionId, double threshold) {
        Region region = new Region(regionId, state.data.nodes[seedId], objectiveMode);
        state.removeUnassigned(seedId);
        state.labels[seedId] = regionId;
        UniqueIntQueue growthFrontier = new UniqueIntQueue();
        addUnassignedNeighbors(growthFrontier, state.data.adjacency[seedId], state);

        while (region.thresholdSum() < threshold) {
            int selected = selectGrowthTopOne(region, growthFrontier, state, objectiveMode);
            if (selected < 0) {
                for (int id : region.parcelIds()) state.labels[id] = 0;
                return new GrowResult(false, null, new UniqueIntQueue());
            }
            ParcelNode parcel = state.data.nodes[selected];
            growthFrontier.remove(selected);
            state.removeUnassigned(selected);
            region.add(parcel, state.data.parcels());
            state.labels[selected] = regionId;
            addUnassignedNeighbors(growthFrontier, state.data.adjacency[parcel.id()], state);
        }
        return new GrowResult(true, region, growthFrontier);
    }

    // Adds currently unassigned neighbors to the region-growth frontier.
    private void addUnassignedNeighbors(UniqueIntQueue growthFrontier, int[] neighbors,
                                        MaxPPureAlgorithm.State state) {
        for (int neighborId : neighbors) {
            if (state.unassigned.contains(neighborId)) growthFrontier.add(neighborId);
        }
    }

    private record GrowResult(boolean success, Region region, UniqueIntQueue growthFrontier) {}
}
