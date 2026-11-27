package maxp.datastructure;

import java.util.Iterator;
import java.util.LinkedHashSet;

/** An insertion-ordered integer queue that rejects duplicate values. */
public final class UniqueIntQueue implements Iterable<Integer> {
    private final LinkedHashSet<Integer> values = new LinkedHashSet<>();

    public boolean add(int value) {
        return values.add(value);
    }

    public boolean remove(int value) {
        return values.remove(value);
    }

    public int removeFirst() {
        Iterator<Integer> iterator = values.iterator();
        int first = iterator.next();
        iterator.remove();
        return first;
    }

    public boolean isEmpty() {
        return values.isEmpty();
    }

    @Override
    public Iterator<Integer> iterator() {
        return values.iterator();
    }
}
