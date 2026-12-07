package maxp.algorithm;

import maxp.model.ParcelNode;
import maxp.model.Region;
import maxp.datastructure.BoundedTabuSet;
import maxp.datastructure.IndexedIntSet;
import maxp.utils.ShapefileLoader;
import maxp.datastructure.IndexedMinHeap;

import java.util.ArrayList;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;

/** Implements simulated annealing, tabu search, and move-feasibility maintenance. */
@SuppressWarnings("AliControlFlowStatementWithoutBraces")
final class LocalSearch {
    private static final int PU_SAMPLE_SIZE = 2;
    private final Random random;
    private final int objectiveMode;
    private final IndexedMinHeap<MaxPPureAlgorithm.Move> globalMoveIndex =
            new IndexedMinHeap<>(MaxPPureAlgorithm.MOVE_ORDER);
    private final IndexedMinHeap<MaxPPureAlgorithm.Move> tabuMoveIndex =
            new IndexedMinHeap<>(MaxPPureAlgorithm.MOVE_ORDER);
    private final Map<Integer, MaxPPureAlgorithm.Move> globalMoveByParcel = new HashMap<>();
    private ShapefileLoader.LoadedData indexedData;
    private int[] discovery, low, parent, dfsStack, nextNeighbor;
    private boolean[] articulation, boundary;

    // Initializes local search with its random source and objective mode.
    LocalSearch(Random random, int objectiveMode) {
        this.random = random;
        this.objectiveMode = objectiveMode;
    }

    // Determines the initial temperature from the initial probability and the mean heterogeneity delta of non-improving moves.
    double determineInitialTemperature(MaxPPureAlgorithm.State base, double threshold,
                                       long budget, int tabuLength) {
        MaxPPureAlgorithm.State calibration = base.copy();
        initializePu(calibration, threshold);
        BoundedTabuSet<MaxPPureAlgorithm.MoveKey> tabu = new BoundedTabuSet<>(tabuLength);
        List<Double> deterioration = new ArrayList<>();
        int limit = (int) Math.min(calibration.pu.size(), budget);
        double currentH = objectiveCost(calibration);
        double bestH = currentH;
        for (int i = 0; i < limit; i++) {
            MaxPPureAlgorithm.Move move = selectMove(calibration, tabu, currentH, bestH);
            if (move == null) break;
            if (move.deltaObjective() > 0.0) deterioration.add(move.deltaObjective());
            applyMove(calibration, move, threshold);
            currentH += move.deltaObjective();
            bestH = Math.min(bestH, currentH);
            addReverseMove(tabu, move);
        }
        if (deterioration.isEmpty()) return 1.0;
        double mean = deterioration.stream().mapToDouble(Double::doubleValue).average().orElse(0.0);
        return mean / -Math.log(0.9);
    }

    // Runs simulated annealing and returns the best state encountered.
    SearchResult runSa(MaxPPureAlgorithm.State base, double threshold, long budget,
                                  int tabuLength, double initialTemperature, boolean recordBestState) {
        MaxPPureAlgorithm.State working = base.copy();
        initializePu(working, threshold);
        Deque<Integer> rollbackStack = recordBestState ? new ArrayDeque<>() : null;
        Set<Integer> recordedParcelIds = recordBestState ? new HashSet<>() : null;
        BoundedTabuSet<MaxPPureAlgorithm.MoveKey> tabu = new BoundedTabuSet<>(tabuLength);
        double currentH = objectiveCost(working);
        double bestH = currentH;
        double temperature = initialTemperature;
        double coolingRate = Math.pow(0.01, 1.0 / Math.max(1L, budget));

        for (long evaluation = 0; evaluation < budget; evaluation++) {
            MaxPPureAlgorithm.Move move = selectMove(working, tabu, currentH, bestH);
            if (move == null) break;
            boolean accept = move.deltaObjective() <= 0.0
                    || random.nextDouble() < Math.exp(-move.deltaObjective() / Math.max(temperature, 1e-12));
            if (accept) {
                applyMove(working, move, threshold);
                currentH += move.deltaObjective();
                addReverseMove(tabu, move);
                if (recordBestState && recordedParcelIds.add(move.parcelId())) {
                    rollbackStack.push(move.parcelId());
                    rollbackStack.push(move.sourceRegion());
                }
                if (currentH < bestH) {
                    bestH = currentH;
                    if (recordBestState) {
                        rollbackStack.clear();
                        recordedParcelIds.clear();
                    }
                }
            }
            temperature *= coolingRate;
        }
        return new SearchResult(recordBestState ? restoreBestState(working, rollbackStack) : null, bestH);
    }

    // Runs tabu search and stops after a dataset-sized number of non-improving iterations.
    SearchResult runTs(MaxPPureAlgorithm.State base, double threshold, long budget, int tabuLength, boolean recordBestState) {
        MaxPPureAlgorithm.State working = base.copy();
        initializePu(working, threshold);
        BoundedTabuSet<MaxPPureAlgorithm.MoveKey> tabu = new BoundedTabuSet<>(tabuLength);
        double currentH = objectiveCost(working);
        double bestH = currentH;
        Deque<Integer> rollbackStack = recordBestState ? new ArrayDeque<>() : null;
        Set<Integer> recordedParcelIds = recordBestState ? new HashSet<>() : null;
        int noImprovementCount = 0;
        initializeMoveIndex(working, tabu);

        // 禁用连续未改进早停，仅在达到预算或没有可选移动时结束。
        for (long evaluation = 0;
             evaluation < budget /* && noImprovementCount < working.labels.length */; evaluation++) {
            MaxPPureAlgorithm.Move move = selectGlobalBestMove(working, currentH, bestH);
            if (move == null) break;

            applyMove(working, move, threshold);
            currentH += move.deltaObjective();
            if (recordBestState && recordedParcelIds.add(move.parcelId())) {
                    rollbackStack.push(move.parcelId());
                    rollbackStack.push(move.sourceRegion());
                }
            MaxPPureAlgorithm.MoveKey reverse = new MaxPPureAlgorithm.MoveKey(
                    move.parcelId(), move.targetRegion(), move.sourceRegion());
            MaxPPureAlgorithm.MoveKey expired = tabu.contains(reverse) ? null : addReverseMove(tabu, move);

            if (currentH < bestH) {
                bestH = currentH;
                if (recordBestState) {
                    rollbackStack.clear();
                    recordedParcelIds.clear();
                }
                noImprovementCount = 0;
            } else {
                noImprovementCount++;
            }

            refreshMoveIndexAfterMove(working, move, tabu, expired);
        }
        return new SearchResult(recordBestState ? restoreBestState(working, rollbackStack) : null, bestH);
    }

    private MaxPPureAlgorithm.State restoreBestState(MaxPPureAlgorithm.State working,
                                                     Deque<Integer> rollbackStack) {
        while (!rollbackStack.isEmpty()) {
            int sourceRegion = rollbackStack.pop();
            int parcelId = rollbackStack.pop();
            working.labels[parcelId] = sourceRegion;
        }
        working.regions.clear();
        for (ParcelNode parcel : working.data.parcels().values()) {
            int regionId = working.labels[parcel.id()];
            Region region = working.regions.get(regionId);
            if (region == null) working.regions.put(regionId, new Region(regionId, parcel, objectiveMode));
            else region.add(parcel, working.data.parcels());
        }
        return working;
    }

    record SearchResult(MaxPPureAlgorithm.State state, double objectiveCost) {}

    // Samples feasible parcel moves and returns the best admissible candidate.
    MaxPPureAlgorithm.Move selectMove(MaxPPureAlgorithm.State state,
                                      BoundedTabuSet<MaxPPureAlgorithm.MoveKey> tabu,
                                      double currentH, double bestH) {
        // Sample a fixed-size batch of PUs without replacement, replace tabu moves, and return the best feasible move in the batch.
        int candidateCount = state.pu.size();
        int sampleSize = Math.min(candidateCount, PU_SAMPLE_SIZE);
        for (int sampledCount = 0; sampledCount < candidateCount; ) {
            int sampleTargetCount = Math.min(candidateCount, sampledCount + sampleSize);
            MaxPPureAlgorithm.Move bestMove = null;
            while (sampledCount < sampleTargetCount) {
                int index = random.nextInt(candidateCount - sampledCount);
                int parcelId = state.pu.get(index);
                int lastIndex = candidateCount - sampledCount - 1;
                state.pu.swap(index, lastIndex);
                sampledCount++;

                MaxPPureAlgorithm.Move move = bestMoveForParcel(state, parcelId);
                if (move == null) continue;
                MaxPPureAlgorithm.MoveKey key = new MaxPPureAlgorithm.MoveKey(
                        move.parcelId(), move.sourceRegion(), move.targetRegion());
                if (tabu.contains(key) && currentH + move.deltaObjective() >= bestH - 1e-12) {
                    sampleTargetCount = Math.min(candidateCount, sampleTargetCount + 1);
                    continue;
                }
                if (bestMove == null || MaxPPureAlgorithm.MOVE_ORDER.compare(move, bestMove) < 0)
                    bestMove = move;
            }
            if (bestMove != null) return bestMove;
        }
        return null;
    }

    // Builds indexed heaps for the current best move of every eligible parcel.
    void initializeMoveIndex(MaxPPureAlgorithm.State state, BoundedTabuSet<MaxPPureAlgorithm.MoveKey> tabu) {
        globalMoveIndex.clear();
        tabuMoveIndex.clear();
        globalMoveByParcel.clear();
        for (int i = 0; i < state.pu.size(); i++) {
            addIndexedMove(bestIndexedMoveForParcel(state, state.pu.get(i)), tabu);
        }
    }

    // Stores a move in the heap matching its tabu status.
    private void addIndexedMove(MaxPPureAlgorithm.Move move, BoundedTabuSet<MaxPPureAlgorithm.MoveKey> tabu) {
        if (move == null) return;
        globalMoveByParcel.put(move.parcelId(), move);
        MaxPPureAlgorithm.MoveKey key = new MaxPPureAlgorithm.MoveKey(
                move.parcelId(), move.sourceRegion(), move.targetRegion());
        if (tabu.contains(key)) addToHeap(tabuMoveIndex, move, (byte) 2);
        else addToHeap(globalMoveIndex, move, (byte) 1);
    }

    // Adds a move to a heap and records its heap category.
    private static void addToHeap(IndexedMinHeap<MaxPPureAlgorithm.Move> heap,
                                  MaxPPureAlgorithm.Move move, byte kind) {
        if (move.heapKind != 0) throw new IllegalStateException("Move is already in a candidate heap");
        heap.add(move);
        move.heapKind = kind;
    }

    // Removes the first move from a heap.
    private static void pollFirst(IndexedMinHeap<MaxPPureAlgorithm.Move> heap) {
        heap.pollFirst();
    }

    // Removes a parcel's current move from its indexed heap.
    private void removeIndexedMove(int parcelId) {
        MaxPPureAlgorithm.Move indexed = globalMoveByParcel.remove(parcelId);
        if (indexed == null) return;
        if (indexed.heapKind == 1) globalMoveIndex.remove(indexed);
        else tabuMoveIndex.remove(indexed);
    }

    // Selects the best non-tabu move or an aspiration-eligible tabu move.
    MaxPPureAlgorithm.Move selectGlobalBestMove(MaxPPureAlgorithm.State state,
                                                double currentH, double bestH) {
        while (!globalMoveIndex.isEmpty()) {
            MaxPPureAlgorithm.Move move = globalMoveIndex.first();
            if (globalMoveByParcel.get(move.parcelId()) != move || !state.pu.contains(move.parcelId())) {
                pollFirst(globalMoveIndex);
                continue;
            }
            break;
        }
        while (!tabuMoveIndex.isEmpty()) {
            MaxPPureAlgorithm.Move move = tabuMoveIndex.first();
            if (globalMoveByParcel.get(move.parcelId()) != move || !state.pu.contains(move.parcelId())) {
                pollFirst(tabuMoveIndex);
                continue;
            }
            break;
        }
        MaxPPureAlgorithm.Move nonTabu = globalMoveIndex.isEmpty() ? null : globalMoveIndex.first();
        MaxPPureAlgorithm.Move tabuMove = tabuMoveIndex.isEmpty() ? null : tabuMoveIndex.first();
        if (tabuMove != null && currentH + tabuMove.deltaObjective() < bestH
                && (nonTabu == null || MaxPPureAlgorithm.MOVE_ORDER.compare(tabuMove, nonTabu) < 0)) {
            return tabuMove;
        }
        return nonTabu;
    }

    // Refreshes move candidates affected by an accepted parcel transfer.
    void refreshMoveIndexAfterMove(MaxPPureAlgorithm.State state, MaxPPureAlgorithm.Move move,
                                   BoundedTabuSet<MaxPPureAlgorithm.MoveKey> tabu,
                                   MaxPPureAlgorithm.MoveKey expired) {
        Set<Integer> affectedParcelIds = new LinkedHashSet<>();
        for (int regionId : new int[]{move.sourceRegion(), move.targetRegion()}) {
            Region region = state.regions.get(regionId);
            int[] members = region.members();
            for (int i = 1; i <= members[0]; i++) {
                int parcelId = members[i];
                affectedParcelIds.add(parcelId);
                for (int neighborId : state.data.adjacency[parcelId]) {
                    if (state.labels[neighborId] != regionId && state.pu.contains(neighborId)) {
                        affectedParcelIds.add(neighborId);
                    }
                }
            }
        }
        if (expired != null) affectedParcelIds.add(expired.parcelId());
        for (int parcelId : affectedParcelIds) {
            removeIndexedMove(parcelId);
            if (state.pu.contains(parcelId)) {
                addIndexedMove(bestIndexedMoveForParcel(state, parcelId), tabu);
            }
        }
    }

    // Finds the best adjacent-region move for one parcel for indexed search.
    private MaxPPureAlgorithm.Move bestIndexedMoveForParcel(MaxPPureAlgorithm.State state, int parcelId) {
        ParcelNode parcel = state.data.nodes[parcelId];
        int sourceId = state.labels[parcelId];
        Region source = state.regions.get(sourceId);
        double removed = objectiveMode == 2
                ? source.heterogeneityContribution(parcel, state.data.heterogeneity) : 0.0;
        MaxPPureAlgorithm.Move bestMove = null;
        Set<Integer> seen = new HashSet<>();
        for (int neighborId : state.data.adjacency[parcel.id()]) {
            int targetId = state.labels[neighborId];
            if (targetId <= 0 || targetId == sourceId || !seen.add(targetId)) continue;
            Region target = state.regions.get(targetId);
            MaxPPureAlgorithm.Move candidate = new MaxPPureAlgorithm.Move(
                    parcelId, sourceId, targetId, moveDelta(state, parcel, source, target, removed));
            if (bestMove == null || MaxPPureAlgorithm.MOVE_ORDER.compare(candidate, bestMove) < 0)
                bestMove = candidate;
        }
        return bestMove;
    }

    // Finds a feasible adjacent-region move for one sampled parcel.
    private MaxPPureAlgorithm.Move bestMoveForParcel(MaxPPureAlgorithm.State state,
                                                      int parcelId) {
        ParcelNode parcel = state.data.nodes[parcelId];
        int sourceId = state.labels[parcelId];
        Region source = state.regions.get(sourceId);
        double removed = objectiveMode == 2
                ? source.heterogeneityContribution(parcel, state.data.heterogeneity) : 0.0;
        double bestDelta;
        int bestTarget = -1;
        int feasibleTargetCount = 0;
        Set<Integer> seen = new HashSet<>();
        for (int neighborId : state.data.adjacency[parcel.id()]) {
            int targetId = state.labels[neighborId];
            if (targetId <= 0 || targetId == sourceId || !seen.add(targetId)) continue;
            feasibleTargetCount++;
            if (random.nextInt(feasibleTargetCount) == 0) bestTarget = targetId;
        }
        if (bestTarget < 0) return null;
        Region target = state.regions.get(bestTarget);
        bestDelta = moveDelta(state, parcel, source, target, removed);
        return new MaxPPureAlgorithm.Move(parcelId, sourceId, bestTarget, bestDelta);
    }

    // Applies a parcel transfer and refreshes eligibility in the affected regions.
    void applyMove(MaxPPureAlgorithm.State state, MaxPPureAlgorithm.Move move,
                   double threshold) {
        ParcelNode parcel = state.data.nodes[move.parcelId()];
        Region source = state.regions.get(move.sourceRegion());
        Region target = state.regions.get(move.targetRegion());
        // Recompute the committed delta from current membership while preserving the existing TS cache and search rules.
        double removed = objectiveMode == 2
                ? source.heterogeneityContribution(parcel, state.data.heterogeneity) : 0.0;
        double added = objectiveMode == 2
                ? target.heterogeneityContribution(parcel, state.data.heterogeneity) : 0.0;
        source.transferTo(target, parcel, removed, added);
        state.labels[move.parcelId()] = move.targetRegion();
        // No other region membership or boundary eligibility changed; refresh only the source and target regions.
        refreshPu(state, Set.of(move.sourceRegion(), move.targetRegion()), threshold);
    }

    // Initializes movable parcel eligibility.
    void initializePu(MaxPPureAlgorithm.State state, double threshold) {
        if (indexedData != state.data) {
            indexedData = state.data;
            int size = state.data.nodes.length;
            discovery = new int[size];
            low = new int[size];
            parent = new int[size];
            dfsStack = new int[size];
            nextNeighbor = new int[size];
            articulation = new boolean[size];
            boundary = new boolean[size];
        }
        state.pu = new IndexedIntSet(state.data.parcels().size());
        for (Region region : state.regions.values())
            refreshRegionPu(state, region, threshold);
    }

    // Recomputes movable parcel eligibility for affected regions.
    private void refreshPu(MaxPPureAlgorithm.State state, Set<Integer> affected,
                           double threshold) {
        for (Integer regionId : affected) {
            Region region = state.regions.get(regionId);
            int[] members = region.members();
            for (int i = 1; i <= members[0]; i++) state.setPu(members[i], false);
            refreshRegionPu(state, region, threshold);
        }
    }

    // Recomputes boundary and articulation status for one region.
    private void refreshRegionPu(MaxPPureAlgorithm.State state, Region region, double threshold) {
        if (region.parcelIds().size() <= 1) return;
        int[] members = region.members();
        analyzeRegion(members, region.id(), state.labels, state.data.adjacency);
        for (int i = 1; i <= members[0]; i++) {
            int parcelId = members[i];
            ParcelNode parcel = state.data.nodes[parcelId];
            if (region.thresholdSum() - parcel.thresholdValue() < threshold - 1e-9) continue;
            if (boundary[parcelId] && !articulation[parcelId]) state.setPu(parcelId, true);
        }
    }

    // Finds articulation points and boundary parcels.
    private void analyzeRegion(int[] members, int regionId, int[] labels, int[][] adjacency) {
        for (int i = 1; i <= members[0]; i++) {
            int id = members[i];
            discovery[id] = -1;
            parent[id] = -1;
            nextNeighbor[id] = 0;
            articulation[id] = false;
            boundary[id] = false;
        }
        int clock = 1;
        for (int rootIndex = 1; rootIndex <= members[0]; rootIndex++) {
            int root = members[rootIndex];
            if (discovery[root] >= 0) continue;
            int rootChildren = 0;
            int depth = 0;
            discovery[root] = low[root] = clock++;
            dfsStack[0] = root;
            while (depth >= 0) {
                int current = dfsStack[depth];
                if (nextNeighbor[current] < adjacency[current].length) {
                    int next = adjacency[current][nextNeighbor[current]++];
                    if (discovery[next] == 0) {
                        if (labels[next] > 0 && labels[next] != regionId) {
                            boundary[current] = true;
                        }
                        continue;
                    }
                    if (discovery[next] < 0) {
                        parent[next] = current;
                        if (current == root) rootChildren++;
                        discovery[next] = low[next] = clock++;
                        dfsStack[++depth] = next;
                    } else if (next != parent[current]) {
                        low[current] = Math.min(low[current], discovery[next]);
                    }
                } else {
                    depth--;
                    int previous = parent[current];
                    if (previous < 0) continue;
                    low[previous] = Math.min(low[previous], low[current]);
                    if (previous != root && low[current] >= discovery[previous]) articulation[previous] = true;
                }
            }
            if (rootChildren > 1) articulation[root] = true;
        }
        // Zero marks nodes outside the current region and avoids clearing the full workspace before the next traversal.
        for (int i = 1; i <= members[0]; i++) discovery[members[i]] = 0;
    }

    // Adds the reverse of an accepted move to the tabu set.
    private MaxPPureAlgorithm.MoveKey addReverseMove(BoundedTabuSet<MaxPPureAlgorithm.MoveKey> tabu,
                                                      MaxPPureAlgorithm.Move move) {
        return tabu.add(new MaxPPureAlgorithm.MoveKey(
                move.parcelId(), move.targetRegion(), move.sourceRegion()));
    }

    // Computes the objective change caused by moving one parcel.
    private double moveDelta(MaxPPureAlgorithm.State state, ParcelNode parcel,
                             Region source, Region target, double removed) {
        if (objectiveMode == 1) {
            return source.cmi() + target.cmi()
                    - source.cmiAfterRemove(parcel) - target.cmiAfterAdd(parcel);
        }
        return target.heterogeneityContribution(parcel, state.data.heterogeneity) - removed;
    }

    // Converts the selected optimization metric into a minimization cost.
    private double objectiveCost(MaxPPureAlgorithm.State state) {
        double metric = objectiveMode == 1
                ? state.regions.values().stream().mapToDouble(Region::cmi).sum()
                : state.regions.values().stream().mapToDouble(Region::heterogeneity).sum();
        return objectiveMode == 1 ? -metric : metric;
    }
}
