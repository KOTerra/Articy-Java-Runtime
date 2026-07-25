package com.articy.runtime.logic;

import com.articy.runtime.core.ArticyDatabase;
import com.articy.runtime.core.ObjectPropertyShadow;
import com.articy.runtime.core.SeenCounterStore;
import com.articy.runtime.model.ArticyObject;

/**
 * Per-evaluation context handed to the {@link ExpressoEngine} so built-in functions such as
 * {@code self}, {@code speaker}, {@code getSeenCounter()}, {@code once()}, {@code limit()},
 * {@code unseen} and {@code fallback()} can resolve node-relative state.
 *
 * <h2>Lifecycle (flow player contract)</h2>
 * <ol>
 *   <li>The flow player constructs one context per node it evaluates, wiring {@link #setSelf},
 *       {@link #setSpeaker} and {@link #setUnseen} from the node's data.</li>
 *   <li>It runs a normal exploration pass with {@link #setFallbackMode fallbackMode == false}.</li>
 *   <li>Only if that pass yields no valid branch does it re-run exploration with
 *       {@code fallbackMode == true}.</li>
 * </ol>
 *
 * <p>{@link #isFallbackRequested()} is an <em>output</em>: the engine clears it at the start of
 * every evaluation and {@link ExpressoEngine}'s {@code fallback()} built-in sets it whenever a
 * script actually called {@code fallback()}. The flow player can inspect it to tell "this branch
 * is a designer-declared fallback" apart from "this branch simply passed".
 */
public class ScriptContext {
    /**
     * Answers whether a branching point other than the current one still has a valid, non-fallback
     * branch. Supplied by the flow player so {@code fallback(branchingPointRef)} can reason about a
     * node the current exploration is not sitting on.
     */
    public interface IFallbackResolver {
        boolean hasValidNonFallbackBranch(ArticyObject branchingPoint);
    }

    private final ArticyDatabase database;
    private final SeenCounterStore seenCounters;

    private ArticyObject self;
    private ArticyObject speaker;
    private boolean unseen = true;
    private boolean fallbackMode = false;
    private boolean fallbackRequested = false;
    private ArticyObject branchingPoint;
    private IFallbackResolver fallbackResolver;
    private ObjectPropertyShadow objectShadow;

    public ScriptContext(ArticyDatabase database, SeenCounterStore seenCounters) {
        this.database = database;
        this.seenCounters = seenCounters;
    }

    /**
     * The node whose outgoing branches are currently being explored — the branching point that a
     * bare {@code fallback()} refers to.
     */
    public ArticyObject getBranchingPoint() {
        return branchingPoint;
    }

    public ScriptContext setBranchingPoint(ArticyObject o) {
        this.branchingPoint = o;
        return this;
    }

    public IFallbackResolver getFallbackResolver() {
        return fallbackResolver;
    }

    public ScriptContext setFallbackResolver(IFallbackResolver r) {
        this.fallbackResolver = r;
        return this;
    }

    public ArticyObject getSelf() {
        return self;
    }

    public ScriptContext setSelf(ArticyObject o) {
        this.self = o;
        return this;
    }

    public ArticyObject getSpeaker() {
        return speaker;
    }

    public ScriptContext setSpeaker(ArticyObject o) {
        this.speaker = o;
        return this;
    }

    /** true when the node this script belongs to has a seen counter of 0. Default true. */
    public boolean isUnseen() {
        return unseen;
    }

    public ScriptContext setUnseen(boolean b) {
        this.unseen = b;
        return this;
    }

    /** true only during the flow player's second, fallback-mode exploration pass. Default false. */
    public boolean isFallbackMode() {
        return fallbackMode;
    }

    public ScriptContext setFallbackMode(boolean b) {
        this.fallbackMode = b;
        return this;
    }

    /** Set by the {@code fallback()} built-in when the evaluated script called it. */
    public boolean isFallbackRequested() {
        return fallbackRequested;
    }

    public void setFallbackRequested(boolean b) {
        this.fallbackRequested = b;
    }

    public ArticyDatabase getDatabase() {
        return database;
    }

    public SeenCounterStore getSeenCounters() {
        return seenCounters;
    }

    /**
     * Undo journal that object property writes must register with, or {@code null} when the script
     * runs against committed state. Non-null only while the flow player explores speculative
     * branches, so that writes performed by a branch that is never taken can be rolled back.
     */
    public ObjectPropertyShadow getObjectShadow() {
        return objectShadow;
    }

    public void setObjectShadow(ObjectPropertyShadow objectShadow) {
        this.objectShadow = objectShadow;
    }
}
