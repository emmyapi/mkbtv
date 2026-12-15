package android.util;

import java.util.ArrayList;
import java.util.TreeMap;

/** JVM stand-in for the Android class, so unit tests can run Media3's real SimpleCache. */
public class SparseBooleanArray {
    private final TreeMap<Integer, Boolean> values = new TreeMap<>();

    public SparseBooleanArray() {}

    public synchronized boolean get(int key) { return values.getOrDefault(key, false); }

    public synchronized void put(int key, boolean value) { values.put(key, value); }

    public synchronized void delete(int key) { values.remove(key); }

    public synchronized void clear() { values.clear(); }

    public synchronized int size() { return values.size(); }

    public synchronized int keyAt(int index) { return new ArrayList<>(values.keySet()).get(index); }
}
