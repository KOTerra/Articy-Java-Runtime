package com.articy.runtime.core;

import com.articy.runtime.model.ArticyObject;

import java.util.ArrayList;
import java.util.List;

/**
 * Undo journal for object property writes performed while the flow player is exploring branches.
 *
 * <p>Variables and seen counters are isolated during exploration by cloning them into shadow
 * copies. Object properties cannot be cloned that cheaply — scripts mutate the live objects held
 * by the {@link ArticyDatabase} — so they are isolated by journalling the previous value before
 * every write and rolling the journal back once the speculative branch has been evaluated.
 *
 * <p>The journal behaves like a stack of savepoints: {@link #mark()} captures a position and
 * {@link #rollbackTo(int)} restores every write recorded after it, newest first. Nesting the two
 * around each connection gives sibling branches the same isolation guarantees that shadow variable
 * managers give, while still allowing a script to read back a value it wrote earlier in the same
 * branch.
 *
 * <p>Instances are not thread-safe; exploration is single-threaded per flow player.
 */
public class ObjectPropertyShadow {

    private final List<Entry> journal = new ArrayList<>();

    private static final class Entry {
        final ArticyObject object;
        final String path;
        final Object previousValue;

        Entry(ArticyObject object, String path, Object previousValue) {
            this.object = object;
            this.path = path;
            this.previousValue = previousValue;
        }
    }

    /**
     * Records the current value of {@code path} so a later rollback can restore it. Must be called
     * immediately before the write it protects.
     */
    public void record(ArticyObject object, String path) {
        if (object == null || path == null) {
            return;
        }
        journal.add(new Entry(object, path, object.getProperty(path)));
    }

    /** Returns a savepoint usable with {@link #rollbackTo(int)}. */
    public int mark() {
        return journal.size();
    }

    /** Undoes every write recorded after {@code mark}, newest first. */
    public void rollbackTo(int mark) {
        if (mark < 0) {
            mark = 0;
        }
        for (int i = journal.size() - 1; i >= mark; i--) {
            Entry entry = journal.remove(i);
            entry.object.setProperty(entry.path, entry.previousValue);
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
