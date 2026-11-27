package maxp.datastructure;

import java.util.ArrayList;
import java.util.List;
import java.util.Random;

/** Collects integers with the best score and selects randomly among tied candidates. */
public final class RandomBestInt {
    private final boolean maximize;
    private final List<Integer> candidates = new ArrayList<>(1);
    private double bestScore;

    public RandomBestInt(boolean maximize) {
        this.maximize = maximize;
        bestScore = maximize ? Double.NEGATIVE_INFINITY : Double.POSITIVE_INFINITY;
    }

    public void consider(int value, double score) {
        boolean better = maximize ? score > bestScore + 1e-12 : score < bestScore - 1e-12;
        if (better) {
            bestScore = score;
            candidates.clear();
            candidates.add(value);
        } else if (Math.abs(score - bestScore) <= 1e-12) {
            candidates.add(value);
        }
    }

    public int choose(Random random) {
        return candidates.isEmpty() ? -1 : candidates.get(random.nextInt(candidates.size()));
    }
}
