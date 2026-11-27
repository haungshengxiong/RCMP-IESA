package maxp.datastructure;

import java.util.Iterator;
import java.util.LinkedHashSet;

/** An insertion-ordered bounded set that returns the oldest element evicted after an insertion. */
public final class BoundedTabuSet<T> {
    private final int capacity;
    private final LinkedHashSet<T> values = new LinkedHashSet<>();

    public BoundedTabuSet(int capacity) {
        this.capacity = capacity;
    }

    public boolean contains(T value) {
        return values.contains(value);
    }

    public T add(T value) {
        if (capacity == 0) return null;
        values.remove(value);
        values.add(value);
        if (values.size() <= capacity) return null;
        Iterator<T> iterator = values.iterator();
        T expired = iterator.next();
        iterator.remove();
        return expired;
    }
}
