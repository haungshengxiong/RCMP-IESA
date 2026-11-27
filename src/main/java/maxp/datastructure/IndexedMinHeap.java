package maxp.datastructure;

import java.util.Arrays;
import java.util.Comparator;
import java.util.NoSuchElementException;

/** An array-based min-heap that supports removal by element reference. */
@SuppressWarnings("AliControlFlowStatementWithoutBraces")
public final class IndexedMinHeap<E extends IndexedMinHeap.Entry> {
    public interface Entry {
        int heapIndex();
        void heapIndex(int index);
    }

    private final Comparator<? super E> comparator;
    private E[] elements;
    private int size;

    @SuppressWarnings("unchecked")
    public IndexedMinHeap(Comparator<? super E> comparator) {
        this.comparator = comparator;
        elements = (E[]) new Entry[0];
    }

    public boolean isEmpty() {
        return size == 0;
    }

    public E first() {
        if (size == 0) throw new NoSuchElementException();
        return elements[0];
    }

    public void add(E entry) {
        if (entry.heapIndex() >= 0) throw new IllegalStateException("Entry is already in the heap");
        if (size == elements.length) elements = Arrays.copyOf(elements, Math.max(16, elements.length << 1));
        int index = size++;
        elements[index] = entry;
        entry.heapIndex(index);
        siftUp(index);
    }

    public E pollFirst() {
        return size == 0 ? null : removeAt(0);
    }

    public boolean remove(E entry) {
        int index = entry.heapIndex();
        if (index < 0 || index >= size || elements[index] != entry) return false;
        removeAt(index);
        return true;
    }

    public void clear() {
        for (int index = 0; index < size; index++) elements[index].heapIndex(-1);
        Arrays.fill(elements, 0, size, null);
        size = 0;
    }

    private E removeAt(int index) {
        E removed = elements[index];
        int lastIndex = --size;
        E last = elements[lastIndex];
        elements[lastIndex] = null;
        removed.heapIndex(-1);
        if (index != lastIndex) {
            elements[index] = last;
            last.heapIndex(index);
            if (index > 0 && comparator.compare(last, elements[(index - 1) >>> 1]) < 0) siftUp(index);
            else siftDown(index);
        }
        return removed;
    }

    private void siftUp(int index) {
        E entry = elements[index];
        while (index > 0) {
            int parentIndex = (index - 1) >>> 1;
            E parent = elements[parentIndex];
            if (comparator.compare(entry, parent) >= 0) break;
            elements[index] = parent;
            parent.heapIndex(index);
            index = parentIndex;
        }
        elements[index] = entry;
        entry.heapIndex(index);
    }

    private void siftDown(int index) {
        E entry = elements[index];
        int half = size >>> 1;
        while (index < half) {
            int childIndex = (index << 1) + 1;
            E child = elements[childIndex];
            int rightIndex = childIndex + 1;
            if (rightIndex < size && comparator.compare(elements[rightIndex], child) < 0) {
                childIndex = rightIndex;
                child = elements[rightIndex];
            }
            if (comparator.compare(entry, child) <= 0) break;
            elements[index] = child;
            child.heapIndex(index);
            index = childIndex;
        }
        elements[index] = entry;
        entry.heapIndex(index);
    }
}
