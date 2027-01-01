package com.articy.runtime.core;

import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Thread-safe store of per-object "seen" counters.
 */
public class SeenCounterStore {
    private volatile ConcurrentHashMap<Long, Integer> counters = new ConcurrentHashMap<>();

    /** Returns the current count, or 0 when the object has never been seen. */
    public int get(long objectId) {
        Integer v = counters.get(objectId);
        return v != null ? v : 0;
    }

    public void set(long objectId, int value) {
        counters.put(objectId, value);
    }

    /** Increments the counter and returns the new value. */
    public int increment(long objectId) {
        return counters.merge(objectId, 1, new java.util.function.BiFunction<Integer, Integer, Integer>() {
            @Override
            public Integer apply(Integer oldValue, Integer inc) {
                return oldValue + inc;
            }
        });
    }

    public void resetAll() {
        counters.clear();
    }

    /**
     * Returns a detached, copy-on-write shadow of this store, mirroring
     * {@link com.articy.runtime.logic.ArticyVariableManager#createShadowState()}.
     *
     * <p>The shadow starts as a snapshot of the committed master values, so reads (e.g. the
     * {@code unseen}/{@code once()} forecast) still see committed state, while any writes
     * ({@code setSeenCounter}, {@code resetAllSeenCounters}) land only on the shadow and are
     * discarded when the exploration that owns it ends. Committing a branch writes to the master
     * store instead.
     */
    public SeenCounterStore createShadowState() {
        SeenCounterStore shadow = new SeenCounterStore();
        shadow.counters.putAll(this.counters);
        return shadow;
    }

    /** Returns a defensive copy of the current state. */
    public Map<Long, Integer> snapshot() {
        return new HashMap<>(counters);
    }

    /**
     * Atomically replaces the backing map so concurrent readers never observe an empty window
     * during restore.
     */
    public void restore(Map<Long, Integer> state) {
        ConcurrentHashMap<Long, Integer> next = new ConcurrentHashMap<>();
        if (state != null) {
            for (Map.Entry<Long, Integer> e : state.entrySet()) {
                if (e.getKey() != null && e.getValue() != null) {
                    next.put(e.getKey(), e.getValue());
                }
            }
        }
        this.counters = next;
    }
}
