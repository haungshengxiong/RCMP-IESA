package maxp.datastructure;

import java.util.Arrays;
import java.util.Random;

/** A dense integer set supporting random access, swapping, and constant-time addition and removal. */
public final class IndexedIntSet {
    private final int[] values;
    private final int[] positions;
    private int size;

    public IndexedIntSet(int universeSize) {
        values = new int[universeSize];
        positions = new int[universeSize];
        Arrays.fill(positions, -1);
    }

    public boolean add(int value) {
        if (positions[value] >= 0) return false;
        positions[value] = size;
        values[size++] = value;
        return true;
    }

    public boolean remove(int value) {
        int index = positions[value];
        if (index < 0) return false;
        int last = values[--size];
        values[index] = last;
        positions[last] = index;
        positions[value] = -1;
        return true;
    }

    public boolean contains(int value) {
        return positions[value] >= 0;
    }

    public int get(int index) {
        return values[index];
    }

    public int getRandom(Random random) {
        return size == 0 ? -1 : values[random.nextInt(size)];
    }

    public int size() {
        return size;
    }

    public void swap(int first, int second) {
        int firstValue = values[first];
        int secondValue = values[second];
        values[first] = secondValue;
        values[second] = firstValue;
        positions[firstValue] = second;
        positions[secondValue] = first;
    }
}
