package android.util;

import java.util.ArrayList;
import java.util.TreeMap;

/** JVM stand-in for the Android class, so unit tests can run Media3's real SimpleCache. */
public class SparseArray<E> {
    private final TreeMap<Integer, E> values = new TreeMap<>();

    public SparseArray() {}

    public SparseArray(int initialCapacity) {}

    public synchronized E get(int key) { return values.get(key); }

    public synchronized void put(int key, E value) { values.put(key, value); }

    public synchronized void remove(int key) { values.remove(key); }

    public synchronized void delete(int key) { values.remove(key); }

    public synchronized void clear() { values.clear(); }

    public synchronized int size() { return values.size(); }

    public synchronized int keyAt(int index) { return new ArrayList<>(values.keySet()).get(index); }

    public synchronized E valueAt(int index) { return new ArrayList<>(values.values()).get(index); }
}
