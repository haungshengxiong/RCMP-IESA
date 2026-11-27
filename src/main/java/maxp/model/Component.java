package maxp.model;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Queue;
import java.util.Set;

/** A connected component defined by parcel adjacency, with its total extensive-attribute value. */
public final class Component {
    private final int componentId;
    private final List<Integer> parcelIds;
    private final double thresholdSum;

    private Component(int componentId, List<Integer> parcelIds, double thresholdSum) {
        this.componentId = componentId;
        this.parcelIds = parcelIds;
        this.thresholdSum = thresholdSum;
    }

    public int componentId() {
        return componentId;
    }

    public List<Integer> parcelIds() {
        return parcelIds;
    }

    public double thresholdSum() {
        return thresholdSum;
    }

    /** Builds connected components with BFS over the adjacency graph and sums the threshold field. */
    public static List<Component> buildAllComponents(Map<Integer, ParcelNode> parcels) {
        Set<Integer> visited = new HashSet<>(Math.max(16, (int) (parcels.size() / 0.75f) + 1));
        List<Component> components = new ArrayList<>();
        Queue<Integer> queue = new ArrayDeque<>();
        int componentId = 1;
        for (Integer seed : parcels.keySet()) {
            if (!visited.add(seed)) {
                continue;
            }
            LinkedHashSet<Integer> parcelIds = new LinkedHashSet<>();
            double thresholdSum = 0.0;
            queue.add(seed);
            while (!queue.isEmpty()) {
                int parcelId = queue.remove();
                ParcelNode parcel = parcels.get(parcelId);
                parcelIds.add(parcelId);
                thresholdSum += parcel.thresholdValue();
                for (int neighborId : parcel.neighbors()) {
                    if (parcels.containsKey(neighborId) && visited.add(neighborId)) {
                        queue.add(neighborId);
                    }
                }
            }
            components.add(new Component(componentId++, List.copyOf(parcelIds), thresholdSum));
        }
        return components;
    }
}
