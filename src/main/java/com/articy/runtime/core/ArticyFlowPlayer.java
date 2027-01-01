package com.articy.runtime.core;

import com.articy.runtime.logic.ArticyVariableManager;
import com.articy.runtime.logic.ExpressoEngine;
import com.articy.runtime.logic.IScriptMethodProvider;
import com.articy.runtime.logic.ScriptContext;
import com.articy.runtime.model.*;

import java.util.*;
import java.util.logging.Logger;

/**
 * Manages the traversal of the Articy flow (dialogues, stories, etc.).
 * Handles condition evaluation, instruction execution, and branch forecasting.
 *
 * <h2>Key design invariants</h2>
 * <ul>
 *   <li><b>Sibling shadow isolation</b>: every branch (every {@code Connection}) explored during
 *       forecasting receives its own independent shadow-state clone, so instruction side effects
 *       on one branch path cannot affect condition evaluation on a sibling branch. The master
 *       variable state is never mutated during forecasting.</li>
 *   <li><b>Depth-limited, per-path cycle safe</b>: exploration is bounded by {@link #getExploreLimit()}
 *       (articy default 128) and by per-path pin cycle detection, so legitimate reconverging
 *       (diamond) paths are preserved while true loops still terminate.</li>
 *   <li><b>Invalid branches are retained</b>: a branch whose condition fails is marked
 *       {@link Branch#isValid()}{@code == false} rather than dropped, letting a UI grey out
 *       unavailable options. They are filtered out of the callback by default for backward
 *       compatibility (see {@link #setKeepInvalidBranches(boolean)}).</li>
 *   <li><b>Commit executes side effects once</b>: {@link #advance(Branch)} executes output-pin
 *       instructions and evaluates input-pin conditions along the committed path exactly once
 *       against the master state, and increments the target node's seen counter.</li>
 * </ul>
 *
 * <p>The player holds no static mutable state; multiple instances may run concurrently over one
 * {@link ArticyDatabase}.
 */
public class ArticyFlowPlayer {

    /** Controls how forecasted branches are ordered before presentation indices are assigned. */
    public enum BranchOrdering {
        /** Sort by target node canvas X, then Y, then node id (default). */
        POSITION_XY,
        /** Sort by target node canvas Y, then X, then node id. */
        POSITION_YX,
        /** Preserve natural DFS pin and connection traversal order. */
        PIN_AND_CONNECTION_ORDER
    }

    /** Articy's default maximum exploration depth (branch path length) before aborting a descent. */
    public static final int DEFAULT_EXPLORE_LIMIT = 128;

    /**
     * Default cap on how many total exploration steps ({@code exploreFrom} visits) a single
     * exploration may perform, bounding dead-end diamond topologies where {@link #branchLimit}
     * alone would never fire.
     */
    public static final int DEFAULT_MAX_EXPLORE_STEPS = 4096;

    /**
     * Default cap on how many branches a single exploration may produce.
     *
     * <p>{@link #DEFAULT_EXPLORE_LIMIT} bounds how <em>deep</em> a path may go, but not how many
     * paths exist. Reconverging (diamond) topologies — a hub that funnels choices together and
     * re-splits, which articy authors use constantly — multiply: K binary reconvergence points on a
     * path yield 2^K distinct paths, each with its own variable and seen-counter clone. Depth alone
     * therefore does not bound the work, and forecasting runs on every {@code advance()}.
     *
     * <p>Unreal declares the same guard as {@code BranchLimit = 32}, but the field and its check are
     * commented out ({@code "TODO where should I put this?"}), so the reference implementation is
     * exposed to the same blow-up. The default here is deliberately far looser than 32: the richest
     * sample project (Manic Manfred, 253 flow nodes) peaks at 11 branches, so 256 leaves ample room
     * for a legitimately wide hub while still bounding exploration to a few hundred paths instead of
     * millions.
     */
    public static final int DEFAULT_BRANCH_LIMIT = 256;

    private static final Logger LOG = Logger.getLogger(ArticyFlowPlayer.class.getName());

    private final ArticyDatabase database;
    private final ExpressoEngine engine;
    private final ArticyVariableManager masterVars;
    private final IArticyFlowPlayerCallbacks callbacks;
    private final IScriptMethodProvider methodProvider;
    private SeenCounterStore seenCounters;

    private String streamId;
    private Set<Class<? extends FlowObject>> pauseOnTypes = new LinkedHashSet<>();
    private FlowObject currentPausedObject;
    private Pin currentEntryPin;

    /**
     * The speaker that "sticks" as flow passes through nodes that carry no speaker of their own
     * (Hubs, Conditions, Instructions, ...). Mirrors the official runtime, where {@code self} is
     * updated on every node but {@code speaker} is only overwritten by a node that actually
     * implements a speaker (a {@link DialogueFragment}). It is part of the committed cursor state:
     * only {@link #advance}/{@link #advanceTo}/{@link #startOn}/{@link #restoreState} mutate it,
     * never forecasting (which threads its own copy), so a speaker picked up on a discarded
     * exploration cannot leak into master state.
     */
    private ArticyObject currentSpeaker;

    private int exploreLimit = DEFAULT_EXPLORE_LIMIT;
    private int branchLimit = DEFAULT_BRANCH_LIMIT;
    private int maxExploreSteps = DEFAULT_MAX_EXPLORE_STEPS;
    private BranchOrdering branchOrdering = BranchOrdering.POSITION_XY;
    private boolean keepInvalidBranches = false;
    private boolean branchLimitWarned = false;
    private int exploreStepCount = 0;
    private boolean exploreStepLimitWarned = false;
    private long pauseGeneration = 0L;

    /**
     * The node whose outgoing branches the current exploration hangs off. A bare {@code fallback()}
     * in a script refers to this node; {@code fallback(ref)} may name another one.
     */
    private FlowObject currentBranchingPoint;

    /**
     * Guards {@link #resolveHasValidNonFallbackBranch} against re-entering exploration. A
     * {@code fallback(ref)} chain that points back at a node already being resolved would otherwise
     * recurse without bound.
     */
    private final Set<Long> fallbackResolutionInProgress = new HashSet<>();

    /**
     * Undo journal / overlay for object property writes, non-null only while branches are being
     * explored. Speculative writes are rolled back so a branch the player never takes cannot mutate
     * the database, mirroring how variables and seen counters are shadowed.
     */
    private ObjectPropertyShadow activeObjectShadow;

    /** Transient active branch shadow state so {@code fallback(ref)} observes in-branch mutations. */
    private ArticyVariableManager activeShadowVars;
    private SeenCounterStore activeShadowSeen;

    /** The full, unfiltered, sorted+indexed branch list from the last exploration. */
    private List<Branch> lastAllBranches = new ArrayList<>();

    public ArticyFlowPlayer(ArticyDatabase database, ArticyVariableManager variableManager,
                            ExpressoEngine engine, IScriptMethodProvider methodProvider,
                            IArticyFlowPlayerCallbacks callbacks) {
        this(database, variableManager, engine, methodProvider, callbacks,
                database != null ? database.getSeenCounters() : null);
    }

    public ArticyFlowPlayer(ArticyDatabase database, ArticyVariableManager variableManager,
                            ExpressoEngine engine, IScriptMethodProvider methodProvider,
                            IArticyFlowPlayerCallbacks callbacks, SeenCounterStore seenCounters) {
        this.database = database;
        this.masterVars = variableManager;
        this.engine = engine;
        this.methodProvider = methodProvider;
        this.callbacks = callbacks;
        this.seenCounters = seenCounters;

        // Official articy default PauseOn: DialogueFragment | Dialogue | FlowFragment.
        this.pauseOnTypes.add(DialogueFragment.class);
        this.pauseOnTypes.add(Dialogue.class);
        this.pauseOnTypes.add(FlowFragment.class);
    }

    // ------------------------------------------------------------------
    // Configuration
    // ------------------------------------------------------------------

    /**
     * Replaces the set of node types the player pauses on.
     */
    public void setPauseOn(Set<Class<? extends FlowObject>> types) {
        this.pauseOnTypes = new LinkedHashSet<>(types);
    }

    /** Returns a copy of the current pause-on type set. */
    public Set<Class<? extends FlowObject>> getPauseOn() {
        return new LinkedHashSet<>(pauseOnTypes);
    }

    public void addPauseOnType(Class<? extends FlowObject> type) {
        pauseOnTypes.add(type);
    }

    public void removePauseOnType(Class<? extends FlowObject> type) {
        pauseOnTypes.remove(type);
    }

    /**
     * Restores the pre-remediation behaviour where only {@link DialogueFragment}s halt traversal.
     * Provided so hosts written against the old default can opt back in with one call.
     */
    public void setPauseOnDialogueFragmentsOnly() {
        this.pauseOnTypes = new LinkedHashSet<>();
        this.pauseOnTypes.add(DialogueFragment.class);
    }

    public int getExploreLimit() {
        return exploreLimit;
    }

    public void setExploreLimit(int limit) {
        this.exploreLimit = limit;
    }

    public int getBranchLimit() {
        return branchLimit;
    }

    /**
     * Caps how many branches one exploration may produce; see {@link #DEFAULT_BRANCH_LIMIT} for why
     * a depth limit alone is not enough. Once the cap is hit, exploration stops and the branches
     * found so far are reported. A value {@code <= 0} disables the cap, restoring unbounded
     * exploration.
     */
    public void setBranchLimit(int limit) {
        this.branchLimit = limit;
        this.branchLimitWarned = false;
    }

    public int getMaxExploreSteps() {
        return maxExploreSteps;
    }

    /**
     * Caps total {@code exploreFrom} visits per exploration to prevent exponential blow-up on
     * dead-end diamond topologies. A value {@code <= 0} disables the step cap.
     */
    public void setMaxExploreSteps(int maxExploreSteps) {
        this.maxExploreSteps = maxExploreSteps;
        this.exploreStepLimitWarned = false;
    }

    public BranchOrdering getBranchOrdering() {
        return branchOrdering;
    }

    public void setBranchOrdering(BranchOrdering ordering) {
        this.branchOrdering = ordering != null ? ordering : BranchOrdering.POSITION_XY;
    }

    public String getStreamId() {
        return streamId;
    }

    public void setStreamId(String streamId) {
        this.streamId = streamId;
    }

    public ArticyVariableManager getVariableManager() {
        return masterVars;
    }

    public SeenCounterStore getSeenCounters() {
        return seenStore();
    }

    public void setSeenCounters(SeenCounterStore seenCounters) {
        this.seenCounters = seenCounters;
    }

    private SeenCounterStore seenStore() {
        return seenCounters != null ? seenCounters : database.getSeenCounters();
    }

    /**
     * Returns {@code true} once the branch cap is reached, warning once per exploration so a wide
     * flow does not flood the log.
     */
    private boolean branchLimitReached(List<Branch> branches) {
        if (branchLimit <= 0 || branches.size() < branchLimit) {
            return false;
        }
        if (!branchLimitWarned) {
            branchLimitWarned = true;
            LOG.warning("BranchLimit (" + branchLimit + ") reached; stopping exploration. The flow "
                    + "beyond this point is not being forecast. Raise it with setBranchLimit(int) if "
                    + "this is a legitimately wide flow.");
        }
        return true;
    }

    private boolean exploreStepLimitReached() {
        if (maxExploreSteps <= 0) {
            return false;
        }
        exploreStepCount++;
        if (exploreStepCount <= maxExploreSteps) {
            return false;
        }
        if (!exploreStepLimitWarned) {
            exploreStepLimitWarned = true;
            LOG.warning("MaxExploreSteps (" + maxExploreSteps + ") reached; aborting exploration "
                    + "to avoid exponential dead-end traversal. Raise it with "
                    + "setMaxExploreSteps(int) if needed.");
        }
        return true;
    }

    public boolean isKeepInvalidBranches() {
        return keepInvalidBranches;
    }

    /**
     * When {@code true}, invalid branches are included in the {@code onBranchesUpdated} callback
     * (with {@link Branch#isValid()}{@code == false}). Defaults to {@code false}, filtering them
     * out for backward compatibility. Regardless of this flag, {@link #getAllBranches()} always
     * returns the unfiltered list.
     */
    public void setKeepInvalidBranches(boolean keep) {
        this.keepInvalidBranches = keep;
    }

    /** Returns the unfiltered branch list (valid and invalid) from the last exploration. */
    public List<Branch> getAllBranches() {
        return new ArrayList<>(lastAllBranches);
    }

    // ------------------------------------------------------------------
    // Traversal entry points
    // ------------------------------------------------------------------

    /**
     * Starts flow traversal at the specified node id.
     */
    public void startOn(long id) {
        ArticyObject obj = database.getObject(id, ArticyObject.class);
        if (obj instanceof FlowObject) {
            startOn((FlowObject) obj);
        }
    }

    /**
     * Starts flow traversal at the node with the specified technical name.
     */
    public void startOn(String technicalName) {
        ArticyObject obj = database.getObjectByTechnicalName(technicalName, ArticyObject.class);
        if (obj instanceof FlowObject) {
            startOn((FlowObject) obj);
        }
    }

    /**
     * Starts flow traversal at the specified node. The start node itself is never a pause target
     * (matching articy's cursor exemption): a container is tunnelled into, a leaf is committed to.
     */
    public void startOn(FlowObject flowObj) {
        if (flowObj == null) {
            return;
        }
        long gen = ++pauseGeneration;

        // A fresh traversal has no inherited speaker or entry pin; the speaker is established by
        // the first node that carries one (matching articy-js, which resets speaker on start).
        currentSpeaker = null;
        currentEntryPin = null;

        // A container carries forward flow on its input pins (tunnel-in). Explore into it
        // regardless of whether the container type is itself a pause type.
        if (hasInternalFlow(flowObj)) {
            List<Branch> all = explore(flowObj, true);
            if (gen != pauseGeneration) {
                return;
            }
            present(flowObj, all, true);
        } else {
            advanceTo(flowObj, true);
        }
    }

    /** Advances along the first valid branch, if one exists. */
    public void play() {
        for (Branch b : lastAllBranches) {
            if (b.isValid()) {
                advance(b);
                return;
            }
        }
    }

    /** Advances along the branch at {@code branchIndex} in the current presentation list. */
    public void play(int branchIndex) {
        List<Branch> presented = presentation(lastAllBranches);
        if (branchIndex >= 0 && branchIndex < presented.size()) {
            advance(presented.get(branchIndex));
        }
    }

    /** Clears the current cursor, speaker, entry pin, and forecasted branches. */
    public void stop() {
        ++pauseGeneration;
        currentPausedObject = null;
        currentSpeaker = null;
        currentEntryPin = null;
        lastAllBranches = new ArrayList<>();
    }

    /**
     * Advances the flow along the specified branch, committing all side effects to the master
     * variable state. Refuses to traverse an invalid or stale branch (logs and no-ops).
     *
     * <p>Along the committed path, output-pin instruction scripts are executed and input-pin
     * condition scripts are evaluated, each exactly once, in path order. Transparent
     * {@link Instruction} node bodies are executed as they are passed through. Every node along the
     * committed path — including transparent Hubs, Conditions, Instructions and pass-through
     * fragments — has its seen counter incremented exactly once, matching the official runtime
     * (which increments the seen counter for every node in {@code Branch.Path}). The final target
     * is counted by {@link #advanceTo} so it is never double-counted here.
     */
    public void advance(Branch branch) {
        if (branch == null) {
            return;
        }
        if (!branch.isValid()) {
            LOG.warning("Refusing to advance an invalid branch to "
                    + describe(branch.getTargetNode()));
            return;
        }
        if (!lastAllBranches.isEmpty() && !lastAllBranches.contains(branch)) {
            LOG.warning("Refusing to advance a stale branch to "
                    + describe(branch.getTargetNode()));
            return;
        }

        long gen = ++pauseGeneration;
        List<Branch.PathItem> path = branch.getPath();
        FlowObject target = branch.getTargetNode();
        SeenCounterStore master = seenStore();
        ArticyObject speaker = currentSpeaker;
        Pin targetEntryPin = null;

        for (Branch.PathItem item : path) {
            // Output-pin instruction: side effect on exit of the previous node. Never run an
            // InputPin's script as an instruction when tunnelling through a container input pin.
            if (!item.sourcePinIsInput && item.outputPin != null && hasScript(item.outputPin)) {
                ScriptContext ctx = buildContext(ownerOf(item.outputPin), false, master, speaker, false);
                engine.executeInstruction(item.outputPin.getScript(), masterVars, methodProvider, ctx);
                if (gen != pauseGeneration) {
                    return;
                }
            }
            // Entering item.node: the speaker sticks unless this node defines its own.
            speaker = resolveSpeaker(item.node, speaker);
            // Input-pin condition: gating entry. Evaluated (not executed) to avoid re-applying
            // it as an instruction against the live state, while preserving void script calls.
            if (item.inputPin != null && hasScript(item.inputPin)) {
                ScriptContext ctx = buildContext(item.node, false, master, speaker, false);
                boolean ok = engine.evaluateCondition(item.inputPin.getScript(), masterVars, methodProvider, ctx);
                if (!ok) {
                    LOG.warning("Committed branch input-pin condition evaluated false at "
                            + describe(item.node) + " (pin 0x"
                            + Long.toHexString(item.inputPin.getId()) + ").");
                }
                if (gen != pauseGeneration) {
                    return;
                }
            }
            // Transparent Instruction bodies fire on commit. The target's own body (if it is a
            // pausable Instruction) is handled once by advanceTo, so skip it here.
            if (item.node != target) {
                executeNodeInstructions(item.node, masterVars, speaker);
                if (gen != pauseGeneration) {
                    return;
                }
                // Count every node the branch passes through. The target is counted by advanceTo.
                if (item.node != null) {
                    master.increment(item.node.getId());
                }
            } else {
                targetEntryPin = item.inputPin;
            }
        }

        // Persist the sticky speaker and entry pin resolved along the committed path.
        currentSpeaker = speaker;
        currentEntryPin = targetEntryPin;
        advanceTo(target, true);
    }

    /**
     * Commits the current paused node's output-pin script(s) (index 0 if present, plus any
     * unconnected output pins) and walks up any direct parent container exit-pin chain against
     * committed state without moving the cursor.
     */
    public void finishCurrentPausedObject() {
        FlowObject node = currentPausedObject;
        if (node == null) {
            return;
        }
        SeenCounterStore master = seenStore();
        ArticyObject speaker = currentSpeaker;
        List<Pin> outs = node.getOutputPins();
        for (int i = 0; i < outs.size(); i++) {
            Pin out = outs.get(i);
            if ((i == 0 || out.getConnections().isEmpty()) && hasScript(out)) {
                ScriptContext ctx = buildContext(node, false, master, speaker, false);
                engine.executeInstruction(out.getScript(), masterVars, methodProvider, ctx);
            }
        }
        if (outs.isEmpty()) {
            return;
        }
        // Walk up any enclosing container exit-pin chain (bounded and cycle-safe).
        Set<Long> visitedPins = new HashSet<>();
        Deque<PinSpeaker> queue = new ArrayDeque<>();
        queue.add(new PinSpeaker(outs.get(0), speaker));
        visitedPins.add(outs.get(0).getId());
        int stepBound = Math.max(1, exploreLimit);
        int steps = 0;
        while (!queue.isEmpty() && steps < stepBound) {
            PinSpeaker cur = queue.poll();
            for (Connection conn : cur.pin.getConnections()) {
                if (steps >= stepBound) {
                    break;
                }
                ArticyObject targetObj = database.getObject(conn.getTargetNodeId(), ArticyObject.class);
                if (!(targetObj instanceof FlowObject)) {
                    continue;
                }
                FlowObject targetNode = (FlowObject) targetObj;
                Pin exitPin = findOutputPinById(targetNode, conn.getTargetPinId());
                if (exitPin == null || !visitedPins.add(exitPin.getId())) {
                    continue;
                }
                steps++;
                ArticyObject containerSpeaker = resolveSpeaker(targetNode, cur.speaker);
                if (hasScript(exitPin)) {
                    ScriptContext ctx = buildContext(targetNode, false, master, containerSpeaker, false);
                    engine.executeInstruction(exitPin.getScript(), masterVars, methodProvider, ctx);
                }
                queue.add(new PinSpeaker(exitPin, containerSpeaker));
            }
        }
    }

    private static final class PinSpeaker {
        final Pin pin;
        final ArticyObject speaker;

        PinSpeaker(Pin pin, ArticyObject speaker) {
            this.pin = pin;
            this.speaker = speaker;
        }
    }

    /**
     * Passively re-forecasts branches from the current paused node without incrementing seen
     * counters or running committed instructions, updates {@link #getAllBranches()}, and notifies
     * {@link IArticyFlowPlayerCallbacks#onBranchesUpdated(List)}. No-op when not paused.
     */
    public void recalculateBranches() {
        FlowObject node = currentPausedObject;
        if (node == null) {
            return;
        }
        long gen = pauseGeneration;
        List<Branch> all = explore(node, hasInternalFlow(node));
        if (gen != pauseGeneration) {
            return;
        }
        lastAllBranches = all;
        if (callbacks != null) {
            callbacks.onBranchesUpdated(presentation(lastAllBranches));
        }
    }

    public FlowObject getCurrentPausedObject() {
        return currentPausedObject;
    }

    /** Returns the input pin through which the current paused node was entered, or {@code null}. */
    public Pin getCurrentEntryPin() {
        return currentEntryPin;
    }

    /** Returns the id of {@link #getCurrentEntryPin()}, or {@code null} when none is set. */
    public Long getCurrentEntryPinId() {
        return currentEntryPin != null ? Long.valueOf(currentEntryPin.getId()) : null;
    }

    /**
     * The sticky speaker at the current cursor: the speaker of the most recent
     * {@link DialogueFragment} on the committed path, persisted across intervening non-speaker
     * nodes. May be {@code null} before any speaking node has been reached.
     */
    public ArticyObject getCurrentSpeaker() {
        return currentSpeaker;
    }

    public long getCurrentPausedObjectId() {
        return currentPausedObject != null ? currentPausedObject.getId() : -1L;
    }

    /**
     * Restores the flow player to a specific node state, usually for save/load.
     *
     * <p>This is a purely passive cursor restore: it never increments a seen counter, never
     * executes an instruction against master state, and never auto-advances — even when the
     * restored node is non-pausable and currently has exactly one valid branch. Only forecasting
     * (which runs against a shadow clone) is performed, so the callbacks can repopulate the UI.
     */
    public void restoreState(long nodeId) {
        restoreState(nodeId, null, null);
    }

    /**
     * Restores the flow player to a specific node state, additionally reinstating the sticky
     * speaker verbatim.
     */
    public void restoreState(long nodeId, Long speakerId) {
        restoreState(nodeId, speakerId, null);
    }

    /**
     * Restores the flow player to a specific node state, additionally reinstating the sticky
     * speaker and entry pin verbatim.
     *
     * @param nodeId     the node to place the cursor on, or {@code -1} to clear it.
     * @param speakerId  the saved speaker's id, or {@code null} to re-derive from {@code nodeId}.
     * @param entryPinId the saved entry input pin id for container nodes, or {@code null}.
     */
    public void restoreState(long nodeId, Long speakerId, Long entryPinId) {
        long gen = ++pauseGeneration;
        if (nodeId == -1L) {
            currentPausedObject = null;
            currentSpeaker = null;
            currentEntryPin = null;
            lastAllBranches = new ArrayList<>();
            return;
        }
        ArticyObject obj = database.getObject(nodeId, ArticyObject.class);
        if (!(obj instanceof FlowObject)) {
            currentPausedObject = null;
            currentSpeaker = null;
            currentEntryPin = null;
            lastAllBranches = new ArrayList<>();
            LOG.warning("restoreState: node 0x" + Long.toHexString(nodeId)
                    + " not found in database; cursor cleared.");
            return;
        }
        FlowObject node = (FlowObject) obj;
        currentPausedObject = node;
        currentEntryPin = entryPinId != null ? findInputPinById(node, entryPinId.longValue()) : null;
        if (speakerId != null) {
            currentSpeaker = database.getObject(speakerId, ArticyObject.class);
        } else {
            // No speaker in the save: re-derive from the restored node itself. A non-speaking node
            // restores to a null speaker; a dialogue fragment restores to its own speaker.
            currentSpeaker = resolveSpeaker(node, null);
        }
        List<Branch> all = explore(node, hasInternalFlow(node));
        if (gen != pauseGeneration) {
            return;
        }
        lastAllBranches = all;
        if (callbacks != null) {
            callbacks.onFlowPlayerPaused(node);
            if (gen == pauseGeneration) {
                callbacks.onBranchesUpdated(presentation(lastAllBranches));
            }
        }
    }

    // ------------------------------------------------------------------
    // Commit / pause handling
    // ------------------------------------------------------------------

    private void advanceTo(FlowObject node, boolean incrementSeen) {
        long gen = ++pauseGeneration;
        currentPausedObject = node;
        // The committed node becomes the current node: its speaker (if any) sticks and is inherited
        // by the forecast that follows. Idempotent when advance() already resolved it.
        currentSpeaker = resolveSpeaker(node, currentSpeaker);

        boolean useInputs = hasInternalFlow(node);

        // Execute Instruction bodies for both pausable and non-pausable start nodes once on entry
        // (transparent Instructions passed along a branch are handled in advance()).
        if (node instanceof Instruction) {
            ScriptContext ctx = buildContext(node, false, seenStore(), currentSpeaker, false);
            engine.executeInstruction(((Instruction) node).getExpression(), masterVars, methodProvider, ctx);
            if (gen != pauseGeneration) {
                return;
            }
        }

        // Increment seen counter BEFORE exploring outgoing branches so once()/unseen see the
        // node's own committed visit immediately.
        if (incrementSeen) {
            seenStore().increment(node.getId());
        }

        List<Branch> all = explore(node, useInputs);
        if (gen != pauseGeneration) {
            return;
        }

        if (isPausable(node)) {
            commitPause(node, false, all);
        } else {
            List<Branch> valid = validOnly(all);
            if (valid.size() == 1) {
                lastAllBranches = all;
                advance(valid.get(0));
            } else {
                commitPause(node, false, all);
            }
        }
    }

    private void commitPause(FlowObject node, boolean incrementSeen, List<Branch> all) {
        long gen = ++pauseGeneration;
        currentPausedObject = node;
        lastAllBranches = all;
        if (incrementSeen) {
            seenStore().increment(node.getId());
        }
        if (callbacks != null && gen == pauseGeneration) {
            callbacks.onFlowPlayerPaused(node);
            if (gen == pauseGeneration) {
                callbacks.onBranchesUpdated(presentation(all));
            }
        }
    }

    /**
     * Presents the branches from a container start node: auto-advance when exactly one valid
     * branch exists, otherwise pause on the container and surface the branches.
     */
    private void present(FlowObject node, List<Branch> all, boolean incrementSeen) {
        List<Branch> valid = validOnly(all);
        if (valid.size() == 1) {
            if (incrementSeen) {
                seenStore().increment(node.getId());
            }
            lastAllBranches = all;
            advance(valid.get(0));
        } else {
            commitPause(node, incrementSeen, all);
        }
    }

    // ------------------------------------------------------------------
    // Forecasting
    // ------------------------------------------------------------------

    /**
     * Explores from a node and returns the full sorted, indexed branch list. Runs a normal pass
     * first; if it yields no valid branch, re-explores in fallback mode.
     *
     * @param useInputs when {@code true}, explore the node's input-pin connections (tunnel-in);
     *                  otherwise explore its output pins (forward flow).
     */
    private List<Branch> explore(FlowObject node, boolean useInputs) {
        branchLimitWarned = false;
        exploreStepCount = 0;
        exploreStepLimitWarned = false;
        List<Branch> raw = rawExplore(node, useInputs, false, masterVars, seenStore());
        if (!hasValid(raw)) {
            List<Branch> fb = rawExplore(node, useInputs, true, masterVars, seenStore());
            if (hasValid(fb)) {
                raw = fb;
            }
        }
        sortAndIndex(raw);
        return raw;
    }

    private List<Branch> rawExplore(FlowObject node, boolean useInputs, boolean fallbackMode,
                                    ArticyVariableManager baseVars, SeenCounterStore baseSeen) {
        List<Branch> out = new ArrayList<>();
        FlowObject previousBranchingPoint = currentBranchingPoint;
        currentBranchingPoint = node;
        ObjectPropertyShadow previousObjectShadow = activeObjectShadow;
        ObjectPropertyShadow objectShadow = previousObjectShadow != null
                ? previousObjectShadow
                : new ObjectPropertyShadow();
        int outerSavepoint = objectShadow.mark();
        activeObjectShadow = objectShadow;
        ArticyVariableManager prevShadowVars = activeShadowVars;
        SeenCounterStore prevShadowSeen = activeShadowSeen;
        try {
            if (!useInputs && node instanceof Jump) {
                ArticyVariableManager shadow = baseVars.createShadowState();
                SeenCounterStore shadowSeen = baseSeen.createShadowState();
                int savepoint = objectShadow.mark();
                try {
                    handleJump((Jump) node, shadow, shadowSeen, out,
                            new ArrayList<Branch.PathItem>(), new HashSet<Long>(),
                            0, fallbackMode, true, false, currentSpeaker);
                } finally {
                    objectShadow.rollbackTo(savepoint);
                }
                return out;
            }
            if (!useInputs && node instanceof Condition) {
                ArticyVariableManager shadow = baseVars.createShadowState();
                SeenCounterStore shadowSeen = baseSeen.createShadowState();
                int savepoint = objectShadow.mark();
                try {
                    Condition cond = (Condition) node;
                    activeShadowVars = shadow;
                    activeShadowSeen = shadowSeen;
                    ScriptContext ctx = buildContext(cond, fallbackMode, shadowSeen, currentSpeaker, true);
                    boolean result = engine.evaluateCondition(cond.getExpression(), shadow, methodProvider, ctx);
                    boolean condFallback = ctx.isFallbackRequested();
                    exploreConditionOutputs(cond, result, true, condFallback, shadow, shadowSeen,
                            out, new ArrayList<Branch.PathItem>(), new HashSet<Long>(),
                            0, fallbackMode, currentSpeaker);
                } finally {
                    objectShadow.rollbackTo(savepoint);
                }
                return out;
            }

            List<Pin> pins;
            if (useInputs) {
                if (node == currentPausedObject && currentEntryPin != null
                        && !currentEntryPin.getConnections().isEmpty()
                        && node.getInputPins().contains(currentEntryPin)) {
                    pins = Collections.singletonList(currentEntryPin);
                } else {
                    pins = node.getInputPins();
                }
            } else {
                pins = node.getOutputPins();
            }

            for (Pin pin : pins) {
                if (useInputs && pin.getConnections().isEmpty()) {
                    continue;
                }
                ArticyVariableManager shadow = baseVars.createShadowState();
                SeenCounterStore shadowSeen = baseSeen.createShadowState();
                int savepoint = objectShadow.mark();
                try {
                    exploreFrom(pin, useInputs, false, shadow, shadowSeen, out,
                            new ArrayList<Branch.PathItem>(), new HashSet<Long>(),
                            0, fallbackMode, true, false, currentSpeaker);
                } finally {
                    objectShadow.rollbackTo(savepoint);
                }
            }
        } finally {
            objectShadow.rollbackTo(outerSavepoint);
            activeObjectShadow = previousObjectShadow;
            activeShadowVars = prevShadowVars;
            activeShadowSeen = prevShadowSeen;
            currentBranchingPoint = previousBranchingPoint;
        }
        return out;
    }

    /**
     * Backs {@code fallback(branchingPointRef)} for a branching point other than the one currently
     * being explored: re-explores {@code branchingPoint} in normal (non-fallback) mode and reports
     * whether anything valid came out of it.
     *
     * <p>Re-entrant calls for a node already being resolved answer {@code false}, which makes the
     * referencing fallback branch available rather than looping.
     */
    private boolean resolveHasValidNonFallbackBranch(ArticyObject branchingPoint) {
        if (!(branchingPoint instanceof FlowObject)) {
            return false;
        }
        FlowObject bpFlow = (FlowObject) branchingPoint;
        boolean addedCurrentBp = false;
        if (currentBranchingPoint != null) {
            addedCurrentBp = fallbackResolutionInProgress.add(currentBranchingPoint.getId());
        }
        if (!fallbackResolutionInProgress.add(bpFlow.getId())) {
            if (addedCurrentBp) {
                fallbackResolutionInProgress.remove(currentBranchingPoint.getId());
            }
            return false;
        }
        try {
            ArticyVariableManager baseVars = activeShadowVars != null ? activeShadowVars : masterVars;
            SeenCounterStore baseSeen = activeShadowSeen != null ? activeShadowSeen : seenStore();
            return hasValid(rawExplore(bpFlow, hasInternalFlow(bpFlow), false, baseVars, baseSeen));
        } catch (RuntimeException e) {
            LOG.warning("fallback(ref) could not evaluate branching point 0x"
                    + Long.toHexString(bpFlow.getId()) + ": " + e);
            return false;
        } finally {
            fallbackResolutionInProgress.remove(bpFlow.getId());
            if (addedCurrentBp) {
                fallbackResolutionInProgress.remove(currentBranchingPoint.getId());
            }
        }
    }

    /**
     * Recursively explores forward from {@code sourcePin}. Each connection (each sibling branch)
     * receives its own shadow clone so siblings cannot contaminate one another.
     */
    private void exploreFrom(Pin sourcePin, boolean sourcePinIsInput,
                             boolean sourceScriptAlreadyEvaluated,
                             ArticyVariableManager shadowVars, SeenCounterStore shadowSeen,
                             List<Branch> branches, List<Branch.PathItem> currentPath,
                             Set<Long> pathPins, int depth, boolean fallbackMode,
                             boolean pathValid, boolean pathFallback, ArticyObject speaker) {
        if (sourcePin == null) {
            return;
        }
        if (depth > exploreLimit) {
            LOG.warning("ExploreLimit (" + exploreLimit + ") exceeded at pin 0x"
                    + Long.toHexString(sourcePin.getId()) + "; aborting this descent.");
            return;
        }
        if (branchLimitReached(branches) || exploreStepLimitReached()) {
            return;
        }
        // Per-path cycle detection: a pin already on the current DFS path closes the loop.
        if (!pathPins.add(sourcePin.getId())) {
            return;
        }
        ArticyVariableManager prevShadowVars = activeShadowVars;
        SeenCounterStore prevShadowSeen = activeShadowSeen;
        activeShadowVars = shadowVars;
        activeShadowSeen = shadowSeen;
        try {
            boolean curValid = pathValid;
            boolean curFallback = pathFallback;
            if (sourcePinIsInput) {
                // InputPin script is a gating condition, never an instruction. Skip if already
                // evaluated during transparent container tunnel-in.
                if (!sourceScriptAlreadyEvaluated && hasScript(sourcePin)) {
                    ScriptContext ctx = buildContext(ownerOf(sourcePin), fallbackMode, shadowSeen, speaker, true);
                    boolean ok = engine.evaluateCondition(sourcePin.getScript(), shadowVars, methodProvider, ctx);
                    if (ctx.isFallbackRequested()) {
                        curFallback = true;
                    }
                    if (!ok) {
                        curValid = false;
                    }
                }
            } else {
                // Output-pin instruction (side effect) applies to this shadow before siblings fork.
                if (hasScript(sourcePin)) {
                    ScriptContext ctx = buildContext(ownerOf(sourcePin), fallbackMode, shadowSeen, speaker, true);
                    engine.executeInstruction(sourcePin.getScript(), shadowVars, methodProvider, ctx);
                }
            }

            for (Connection conn : sourcePin.getConnections()) {
                if (branchLimitReached(branches)) {
                    return;
                }
                // Fresh clone per branch — sibling isolation for both variables and seen counters.
                ArticyVariableManager connVars = shadowVars.createShadowState();
                SeenCounterStore connSeen = shadowSeen.createShadowState();
                // Object properties are shared, so isolate siblings with a savepoint instead.
                int savepoint = activeObjectShadow != null ? activeObjectShadow.mark() : 0;
                try {
                    handleConnection(sourcePin, sourcePinIsInput, conn, connVars, connSeen,
                            branches, currentPath, pathPins, depth, fallbackMode,
                            curValid, curFallback, speaker);
                } finally {
                    if (activeObjectShadow != null) {
                        activeObjectShadow.rollbackTo(savepoint);
                    }
                }
            }
        } finally {
            activeShadowVars = prevShadowVars;
            activeShadowSeen = prevShadowSeen;
            pathPins.remove(sourcePin.getId());
        }
    }

    private void handleConnection(Pin sourcePin, boolean sourcePinIsInput, Connection conn,
                                  ArticyVariableManager shadowVars, SeenCounterStore shadowSeen,
                                  List<Branch> branches, List<Branch.PathItem> currentPath,
                                  Set<Long> pathPins, int depth, boolean fallbackMode,
                                  boolean pathValid, boolean pathFallback, ArticyObject speaker) {
        ArticyObject targetObj = database.getObject(conn.getTargetNodeId(), ArticyObject.class);
        if (!(targetObj instanceof FlowObject)) {
            return;
        }
        FlowObject targetNode = (FlowObject) targetObj;

        Pin inputPin = findInputPinById(targetNode, conn.getTargetPinId());
        Pin exitPin = inputPin == null ? findOutputPinById(targetNode, conn.getTargetPinId()) : null;

        enterNode(targetNode, sourcePin, inputPin, exitPin, conn, sourcePinIsInput,
                shadowVars, shadowSeen, branches, currentPath, pathPins,
                depth, fallbackMode, pathValid, pathFallback, speaker);
    }

    private void enterNode(FlowObject targetNode, Pin sourcePin, Pin inputPin, Pin exitPin,
                           Connection conn, boolean sourcePinIsInput,
                           ArticyVariableManager shadowVars, SeenCounterStore shadowSeen,
                           List<Branch> branches, List<Branch.PathItem> currentPath,
                           Set<Long> pathPins, int depth, boolean fallbackMode,
                           boolean pathValid, boolean pathFallback, ArticyObject speaker) {
        if (depth > exploreLimit) {
            LOG.warning("ExploreLimit (" + exploreLimit + ") exceeded entering "
                    + describe(targetNode) + "; aborting this descent.");
            return;
        }

        // Entering targetNode: the speaker sticks unless this node defines its own. This resolved
        // speaker is what downstream (transparent) nodes inherit.
        ArticyObject nodeSpeaker = resolveSpeaker(targetNode, speaker);

        boolean branchValid = pathValid;
        boolean branchFallback = pathFallback;

        // Check container exit BEFORE isPausable so leaving a pausable container via one of its
        // OutputPins never pauses on the container itself and never treats exitPin as an inputPin.
        if (exitPin != null) {
            List<Branch.PathItem> nextPath = new ArrayList<>(currentPath);
            nextPath.add(new Branch.PathItem(targetNode, sourcePin, null, conn, sourcePinIsInput));
            shadowSeen.increment(targetNode.getId());
            exploreFrom(exitPin, false, false, shadowVars, shadowSeen, branches, nextPath,
                    pathPins, depth + 1, fallbackMode, branchValid, branchFallback, nodeSpeaker);
            return;
        }

        ArticyVariableManager prevShadowVars = activeShadowVars;
        SeenCounterStore prevShadowSeen = activeShadowSeen;
        activeShadowVars = shadowVars;
        activeShadowSeen = shadowSeen;
        try {
            // Evaluate the input-pin condition (gating entry). A failure marks the path invalid but
            // exploration continues, so a UI can still see (and grey out) the unavailable option.
            if (inputPin != null && hasScript(inputPin)) {
                ScriptContext ctx = buildContext(targetNode, fallbackMode, shadowSeen, speaker, true);
                boolean ok = engine.evaluateCondition(inputPin.getScript(), shadowVars, methodProvider, ctx);
                if (ctx.isFallbackRequested()) {
                    branchFallback = true;
                }
                if (!ok) {
                    branchValid = false;
                }
            }

            if (isPausable(targetNode)) {
                List<Branch.PathItem> finalPath = new ArrayList<>(currentPath);
                finalPath.add(new Branch.PathItem(targetNode, sourcePin, inputPin, conn, sourcePinIsInput));
                Branch b = new Branch(targetNode, finalPath);
                b.setValid(branchValid);
                b.setFallback(branchFallback);
                branches.add(b);
                return;
            }

            // Transparent node: propagate accumulated validity and fallback flags. Evaluate
            // Condition/Instruction expressions BEFORE incrementing shadowSeen so once()/unseen
            // inside this node see its pre-visit count (matching advance() commit order).
            List<Branch.PathItem> nextPath = new ArrayList<>(currentPath);
            nextPath.add(new Branch.PathItem(targetNode, sourcePin, inputPin, conn, sourcePinIsInput));

            if (inputPin != null && !inputPin.getConnections().isEmpty()) {
                // Tunnelling IN to a transparent container via its input pin; script already evaluated.
                shadowSeen.increment(targetNode.getId());
                exploreFrom(inputPin, true, true, shadowVars, shadowSeen, branches, nextPath,
                        pathPins, depth + 1, fallbackMode, branchValid, branchFallback, nodeSpeaker);

            } else if (targetNode instanceof Jump) {
                shadowSeen.increment(targetNode.getId());
                handleJump((Jump) targetNode, shadowVars, shadowSeen, branches, nextPath,
                        pathPins, depth, fallbackMode, branchValid, branchFallback, nodeSpeaker);

            } else if (targetNode instanceof Condition) {
                Condition cond = (Condition) targetNode;
                ScriptContext ctx = buildContext(cond, fallbackMode, shadowSeen, speaker, true);
                boolean result = engine.evaluateCondition(cond.getExpression(), shadowVars, methodProvider, ctx);
                boolean condFallback = branchFallback || ctx.isFallbackRequested();
                shadowSeen.increment(targetNode.getId());
                exploreConditionOutputs(cond, result, branchValid, condFallback, shadowVars, shadowSeen,
                        branches, nextPath, pathPins, depth + 1, fallbackMode, nodeSpeaker);

            } else if (targetNode instanceof Instruction) {
                Instruction instr = (Instruction) targetNode;
                ScriptContext ctx = buildContext(instr, fallbackMode, shadowSeen, speaker, true);
                engine.executeInstruction(instr.getExpression(), shadowVars, methodProvider, ctx);
                shadowSeen.increment(targetNode.getId());
                for (Pin out : targetNode.getOutputPins()) {
                    exploreOutputPinIsolated(out, shadowVars, shadowSeen, branches, nextPath,
                            pathPins, depth + 1, fallbackMode, branchValid, branchFallback, nodeSpeaker);
                }

            } else {
                // Hub, or any other transparent node: explore all output pins with sibling isolation.
                shadowSeen.increment(targetNode.getId());
                for (Pin out : targetNode.getOutputPins()) {
                    exploreOutputPinIsolated(out, shadowVars, shadowSeen, branches, nextPath,
                            pathPins, depth + 1, fallbackMode, branchValid, branchFallback, nodeSpeaker);
                }
            }
        } finally {
            activeShadowVars = prevShadowVars;
            activeShadowSeen = prevShadowSeen;
        }
    }

    private void exploreConditionOutputs(Condition cond, boolean result, boolean branchValid,
                                         boolean condFallback, ArticyVariableManager shadowVars,
                                         SeenCounterStore shadowSeen, List<Branch> branches,
                                         List<Branch.PathItem> nextPath, Set<Long> pathPins,
                                         int depth, boolean fallbackMode, ArticyObject nodeSpeaker) {
        List<Pin> outs = cond.getOutputPins();
        if (keepInvalidBranches) {
            if (outs.size() > 0) {
                exploreOutputPinIsolated(outs.get(0), shadowVars, shadowSeen, branches, nextPath,
                        pathPins, depth, fallbackMode, branchValid && result, condFallback, nodeSpeaker);
            }
            if (outs.size() > 1) {
                exploreOutputPinIsolated(outs.get(1), shadowVars, shadowSeen, branches, nextPath,
                        pathPins, depth, fallbackMode, branchValid && !result, condFallback, nodeSpeaker);
            }
        } else {
            int pinIndex = result ? 0 : 1;
            if (outs.size() > pinIndex) {
                exploreOutputPinIsolated(outs.get(pinIndex), shadowVars, shadowSeen, branches, nextPath,
                        pathPins, depth, fallbackMode, branchValid, condFallback, nodeSpeaker);
            }
        }
    }

    private void exploreOutputPinIsolated(Pin outPin, ArticyVariableManager shadowVars,
                                          SeenCounterStore shadowSeen, List<Branch> branches,
                                          List<Branch.PathItem> nextPath, Set<Long> pathPins,
                                          int depth, boolean fallbackMode, boolean branchValid,
                                          boolean branchFallback, ArticyObject nodeSpeaker) {
        ArticyVariableManager outVars = shadowVars.createShadowState();
        SeenCounterStore outSeen = shadowSeen.createShadowState();
        int savepoint = activeObjectShadow != null ? activeObjectShadow.mark() : 0;
        try {
            exploreFrom(outPin, false, false, outVars, outSeen, branches, nextPath,
                    pathPins, depth, fallbackMode, branchValid, branchFallback, nodeSpeaker);
        } finally {
            if (activeObjectShadow != null) {
                activeObjectShadow.rollbackTo(savepoint);
            }
        }
    }

    private void handleJump(Jump jump, ArticyVariableManager shadowVars, SeenCounterStore shadowSeen,
                            List<Branch> branches, List<Branch.PathItem> nextPath,
                            Set<Long> pathPins, int depth, boolean fallbackMode,
                            boolean pathValid, boolean pathFallback, ArticyObject speaker) {
        ArticyObject jumpTarget = database.getObject(jump.getTargetId(), ArticyObject.class);
        if (!(jumpTarget instanceof FlowObject)) {
            return;
        }
        FlowObject jumpFlowTarget = (FlowObject) jumpTarget;
        long targetPinId = jump.getTargetPinId();
        Pin targetInputPin = null;
        Pin targetExitPin = null;
        if (targetPinId == 0L) {
            if (!jumpFlowTarget.getInputPins().isEmpty()) {
                targetInputPin = jumpFlowTarget.getInputPins().get(0);
            }
        } else {
            targetInputPin = findInputPinById(jumpFlowTarget, targetPinId);
            if (targetInputPin == null) {
                targetExitPin = findOutputPinById(jumpFlowTarget, targetPinId);
            }
        }

        enterNode(jumpFlowTarget, null, targetInputPin, targetExitPin, null, false,
                shadowVars, shadowSeen, branches, nextPath, pathPins,
                depth + 1, fallbackMode, pathValid, pathFallback, speaker);
    }

    // ------------------------------------------------------------------
    // Helpers
    // ------------------------------------------------------------------

    private boolean isPausable(FlowObject node) {
        for (Class<? extends FlowObject> type : pauseOnTypes) {
            if (type.isInstance(node)) {
                return true;
            }
        }
        return false;
    }

    /** A node has internal flow (is a container to tunnel into) when an input pin has connections. */
    private boolean hasInternalFlow(FlowObject node) {
        for (Pin inPin : node.getInputPins()) {
            if (!inPin.getConnections().isEmpty()) {
                return true;
            }
        }
        return false;
    }

    private void executeNodeInstructions(FlowObject node, ArticyVariableManager vars, ArticyObject speaker) {
        if (node instanceof Instruction) {
            ScriptContext ctx = buildContext(node, false, seenStore(), speaker, false);
            engine.executeInstruction(((Instruction) node).getExpression(), vars, methodProvider, ctx);
        }
    }

    private Pin findInputPinById(FlowObject node, long pinId) {
        for (Pin p : node.getInputPins()) {
            if (p.getId() == pinId) return p;
        }
        return null;
    }

    private Pin findOutputPinById(FlowObject node, long pinId) {
        for (Pin p : node.getOutputPins()) {
            if (p.getId() == pinId) return p;
        }
        return null;
    }

    private boolean hasScript(Pin pin) {
        return pin != null && pin.getScript() != null && !pin.getScript().trim().isEmpty();
    }

    private FlowObject ownerOf(Pin pin) {
        if (pin == null) return null;
        ArticyObject owner = database.getObject(pin.getOwnerId(), ArticyObject.class);
        return owner instanceof FlowObject ? (FlowObject) owner : null;
    }

    /**
     * Builds a per-evaluation {@link ScriptContext} carrying self, a sticky speaker, unseen and
     * fallback mode, backed by the supplied seen-counter {@code store}.
     *
     * @param isExploration {@code true} during forecasting (attaches {@code fallbackResolver});
     *                      {@code false} during commit (no speculative re-exploration).
     */
    private ScriptContext buildContext(FlowObject self, boolean fallbackMode,
                                       SeenCounterStore store, ArticyObject inheritedSpeaker,
                                       boolean isExploration) {
        ScriptContext ctx = new ScriptContext(database, store);
        ctx.setSelf(self);
        ctx.setSpeaker(resolveSpeaker(self, inheritedSpeaker));
        if (self != null) {
            ctx.setUnseen(store.get(self.getId()) == 0);
        }
        ctx.setFallbackMode(fallbackMode);
        ctx.setBranchingPoint(currentBranchingPoint);
        ctx.setObjectShadow(activeObjectShadow);
        if (isExploration) {
            ctx.setFallbackResolver(new ScriptContext.IFallbackResolver() {
                @Override
                public boolean hasValidNonFallbackBranch(ArticyObject branchingPoint) {
                    return resolveHasValidNonFallbackBranch(branchingPoint);
                }
            });
        }
        return ctx;
    }

    /**
     * Resolves the effective speaker for {@code node}: a {@link DialogueFragment} defines its own
     * speaker (which may be {@code null} when unassigned); every other node type inherits the
     * speaker already in effect. Mirrors the official runtime, where {@code speaker} is only
     * overwritten by nodes that implement a speaker and otherwise persists unchanged.
     */
    private ArticyObject resolveSpeaker(FlowObject node, ArticyObject inheritedSpeaker) {
        if (node instanceof DialogueFragment) {
            return database.getObject(((DialogueFragment) node).getSpeakerId(), ArticyObject.class);
        }
        return inheritedSpeaker;
    }

    private boolean hasValid(List<Branch> branches) {
        for (Branch b : branches) {
            if (b.isValid()) {
                return true;
            }
        }
        return false;
    }

    private List<Branch> validOnly(List<Branch> branches) {
        List<Branch> out = new ArrayList<>();
        for (Branch b : branches) {
            if (b.isValid()) {
                out.add(b);
            }
        }
        return out;
    }

    private List<Branch> presentation(List<Branch> all) {
        return keepInvalidBranches ? new ArrayList<>(all) : validOnly(all);
    }

    /**
     * Sorts branches according to {@link #getBranchOrdering()} and assigns each branch its
     * presentation index.
     */
    private void sortAndIndex(List<Branch> branches) {
        if (branchOrdering != BranchOrdering.PIN_AND_CONNECTION_ORDER) {
            final boolean yFirst = (branchOrdering == BranchOrdering.POSITION_YX);
            Collections.sort(branches, new Comparator<Branch>() {
                @Override
                public int compare(Branch a, Branch b) {
                    FlowObject ta = a.getTargetNode();
                    FlowObject tb = b.getTargetNode();
                    if (ta == tb) return 0;
                    if (ta == null) return 1;
                    if (tb == null) return -1;
                    int cmp = yFirst
                            ? Double.compare(ta.getPositionY(), tb.getPositionY())
                            : Double.compare(ta.getPositionX(), tb.getPositionX());
                    if (cmp != 0) return cmp;
                    cmp = yFirst
                            ? Double.compare(ta.getPositionX(), tb.getPositionX())
                            : Double.compare(ta.getPositionY(), tb.getPositionY());
                    if (cmp != 0) return cmp;
                    return Long.compare(ta.getId(), tb.getId());
                }
            });
        }
        for (int i = 0; i < branches.size(); i++) {
            branches.get(i).setIndex(i);
        }
    }

    private String describe(FlowObject node) {
        if (node == null) return "null";
        String name = node.getTechnicalName();
        return (name != null ? name : node.getClass().getSimpleName()) + " (0x" + Long.toHexString(node.getId()) + ")";
    }
}
