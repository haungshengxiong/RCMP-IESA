package maxp.algorithm;

import maxp.model.ParcelNode;
import maxp.model.Region;
import maxp.datastructure.RandomBestInt;

import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.Random;
import java.util.Set;

/** Assigns unassigned parcels to adjacent regions. */
@SuppressWarnings("AliControlFlowStatementWithoutBraces")
final class EnclaveAssignment {
    private final Random random;
    private final int objectiveMode;

    // Initializes enclave assignment with its random source and objective mode.
    EnclaveAssignment(Random random, int objectiveMode) {
        this.random = random;
        this.objectiveMode = objectiveMode;
    }

    // Assigns every unallocated parcel to an adjacent region.
    void assign(MaxPPureAlgorithm.State state) {
        for (Region region : state.regions.values()) {
            region.setObjectiveMode(objectiveMode, state.data.parcels());
        }
        LinkedHashSet<Integer> enclaves = new LinkedHashSet<>();
        for (int id = 0; id < state.labels.length; id++) {
            if (state.labels[id] == 0) enclaves.add(id);
        }
        while (!enclaves.isEmpty()) {
            for (var iterator = enclaves.iterator(); iterator.hasNext();) {
                int parcelId = iterator.next();
                ParcelNode parcel = state.data.nodes[parcelId];
                int targetId = selectRegion(state, parcel);
                if (targetId < 0) continue;
                state.regions.get(targetId).add(parcel, state.data.parcels());
                state.labels[parcelId] = targetId;
                iterator.remove();
            }
        }
    }

    // Selects the adjacent region with the best objective score.
    int selectRegion(MaxPPureAlgorithm.State state, ParcelNode parcel) {
        RandomBestInt best = new RandomBestInt(objectiveMode == 1);
        Set<Integer> seen = new HashSet<>();
        for (int neighborId : state.data.adjacency[parcel.id()]) {
            int regionId = state.labels[neighborId];
            if (regionId <= 0 || !seen.add(regionId)) continue;
            Region region = state.regions.get(regionId);
            double score = objectiveMode == 1
                    ? region.cmiAfterAdd(parcel)
                    : region.heterogeneityContribution(parcel, state.data.heterogeneity);
            best.consider(regionId, score);
        }
        return best.choose(random);
    }
}
