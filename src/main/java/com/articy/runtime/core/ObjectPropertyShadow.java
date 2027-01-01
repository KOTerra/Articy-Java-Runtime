package com.articy.runtime.core;

import com.articy.runtime.model.ArticyObject;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Undo journal and non-mutating overlay for object property writes performed while the flow player
 * is exploring branches.
 *
 * <p>Variables and seen counters are isolated during exploration by cloning them into shadow
 * copies. Object properties support two isolation mechanisms on the same savepoint stack:
 * <ul>
 *   <li><b>Overlay (preferred, non-mutating)</b>: {@link #setOverlay(ArticyObject, String, Object)}
 *       and {@link #getProperty(ArticyObject, String)} store speculative values in a per-shadow map
 *       keyed by {@code (objectId, instanceId, path)}, never touching live database objects.</li>
 *   <li><b>Legacy undo journal</b>: {@link #record(ArticyObject, String)} captures both the prior
 *       value and whether {@code path} was previously flagged in {@code mutatedProperties}, so
 *       {@link #rollbackTo(int)} restores both cleanly.</li>
 * </ul>
 *
 * <p>Both entry kinds share a single savepoint stack: {@link #mark()} captures a position and
 * {@link #rollbackTo(int)} unwinds every write recorded after it, newest first.
 *
 * <p>Instances are not thread-safe; exploration is single-threaded per flow player.
 */
public class ObjectPropertyShadow {

    private final List<Entry> journal = new ArrayList<>();
    private final Map<OverlayKey, Object> overlay = new HashMap<>();

    private static final class OverlayKey {
        final long objectId;
        final int instanceId;
        final String path;

        OverlayKey(long objectId, int instanceId, String path) {
            this.objectId = objectId;
            this.instanceId = instanceId;
            this.path = path;
        }

        @Override
        public boolean equals(Object o) {
            if (this == o) return true;
            if (!(o instanceof OverlayKey)) return false;
            OverlayKey that = (OverlayKey) o;
            return objectId == that.objectId
                    && instanceId == that.instanceId
                    && Objects.equals(path, that.path);
        }

        @Override
        public int hashCode() {
            return Objects.hash(objectId, instanceId, path);
        }
    }

    private static final class Entry {
        final boolean isOverlay;
        final ArticyObject object;
        final String path;
        final Object previousValue;
        final boolean wasMutated;
        final OverlayKey overlayKey;
        final boolean hadPreviousOverlay;

        private Entry(boolean isOverlay, ArticyObject object, String path,
                      Object previousValue, boolean wasMutated,
                      OverlayKey overlayKey, boolean hadPreviousOverlay) {
            this.isOverlay = isOverlay;
            this.object = object;
            this.path = path;
            this.previousValue = previousValue;
            this.wasMutated = wasMutated;
            this.overlayKey = overlayKey;
            this.hadPreviousOverlay = hadPreviousOverlay;
        }

        static Entry forLegacy(ArticyObject object, String path, Object previousValue, boolean wasMutated) {
            return new Entry(false, object, path, previousValue, wasMutated, null, false);
        }

        static Entry forOverlay(OverlayKey key, boolean hadPrevious, Object previousValue) {
            return new Entry(true, null, null, previousValue, false, key, hadPrevious);
        }
    }

    /**
     * Records the current value and mutation flag of {@code path} so a later rollback can restore
     * both. Must be called immediately before a direct write it protects.
     */
    public void record(ArticyObject object, String path) {
        if (object == null || path == null) {
            return;
        }
        boolean wasMutated = object.getMutatedPropertiesView().contains(path);
        journal.add(Entry.forLegacy(object, path, object.getProperty(path), wasMutated));
    }

    /**
     * Writes {@code value} into the speculative overlay without mutating {@code object}. May store
     * {@code null} values. Undone cleanly by {@link #rollbackTo(int)} / {@link #rollbackAll()}.
     */
    public void setOverlay(ArticyObject object, String path, Object value) {
        if (object == null || path == null) {
            return;
        }
        OverlayKey key = new OverlayKey(object.getId(), object.getInstanceId(), path);
        boolean hadPrevious = overlay.containsKey(key);
        Object previousValue = overlay.get(key);
        journal.add(Entry.forOverlay(key, hadPrevious, previousValue));
        overlay.put(key, value);
    }

    /** Returns {@code true} if the overlay contains an entry for {@code (object, path)}. */
    public boolean hasOverlay(ArticyObject object, String path) {
        if (object == null || path == null) {
            return false;
        }
        return overlay.containsKey(new OverlayKey(object.getId(), object.getInstanceId(), path));
    }

    /** Returns the overlay value for {@code (object, path)}, or {@code null} if absent or set to null. */
    public Object getOverlay(ArticyObject object, String path) {
        if (object == null || path == null) {
            return null;
        }
        return overlay.get(new OverlayKey(object.getId(), object.getInstanceId(), path));
    }

    /**
     * Reads {@code path} from the speculative overlay if present, falling back to the underlying
     * {@link ArticyObject#getProperty(String)}.
     */
    public Object getProperty(ArticyObject object, String path) {
        if (object == null || path == null) {
            return null;
        }
        OverlayKey key = new OverlayKey(object.getId(), object.getInstanceId(), path);
        if (overlay.containsKey(key)) {
            return overlay.get(key);
        }
        return object.getProperty(path);
    }

    /** Returns a savepoint usable with {@link #rollbackTo(int)}. */
    public int mark() {
        return journal.size();
    }

    /** Undoes every write (overlay or legacy) recorded after {@code mark}, newest first. */
    public void rollbackTo(int mark) {
        if (mark < 0) {
            mark = 0;
        }
        for (int i = journal.size() - 1; i >= mark; i--) {
            Entry entry = journal.remove(i);
            if (entry.isOverlay) {
                if (entry.hadPreviousOverlay) {
                    overlay.put(entry.overlayKey, entry.previousValue);
                } else {
                    overlay.remove(entry.overlayKey);
                }
            } else {
                entry.object.restorePropertyState(entry.path, entry.previousValue, entry.wasMutated);
            }
        }
    }

    /** Undoes every recorded write. */
    public void rollbackAll() {
        rollbackTo(0);
    }

    /** Number of writes currently journalled. */
    public int size() {
        return journal.size();
    }
}
