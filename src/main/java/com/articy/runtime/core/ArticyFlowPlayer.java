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

    /** Articy's default maximum exploration depth (branch path length) before aborting a descent. */
    public static final int DEFAULT_EXPLORE_LIMIT = 128;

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

    private Set<Class<? extends FlowObject>> pauseOnTypes = new LinkedHashSet<>();
    private FlowObject currentPausedObject;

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
    private boolean keepInvalidBranches = false;
    private boolean branchLimitWarned = false;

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
     * Undo journal for object property writes, non-null only while branches are being explored.
     * Speculative writes are rolled back so a branch the player never takes cannot mutate the
     * database, mirroring how variables and seen counters are shadowed.
     */
    private ObjectPropertyShadow activeObjectShadow;

    /** The full, unfiltered, sorted+indexed branch list from the last exploration. */
    private List<Branch> lastAllBranches = new ArrayList<>();

    public ArticyFlowPlayer(ArticyDatabase database, ArticyVariableManager variableManager,
                            ExpressoEngine engine, IScriptMethodProvider methodProvider,
                            IArticyFlowPlayerCallbacks callbacks) {
        this.database = database;
        this.masterVars = variableManager;
        this.engine = engine;
        this.methodProvider = methodProvider;
        this.callbacks = callbacks;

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
     * Starts flow traversal at the specified node. The start node itself is never a pause target
     * (matching articy's cursor exemption): a container is tunnelled into, a leaf is committed to.
     */
    public void startOn(long id) {
        ArticyObject obj = database.getObject(id, ArticyObject.class);
        if (!(obj instanceof FlowObject)) {
            return;
        }
        FlowObject flowObj = (FlowObject) obj;

        // A fresh traversal has no inherited speaker; it is established by the first node that
        // carries one (matching articy-js, which resets speaker at the start of a flow).
        currentSpeaker = null;

        // A container carries forward flow on its input pins (tunnel-in). Explore into it
        // regardless of whether the container type is itself a pause type.
        if (hasInternalFlow(flowObj)) {
            List<Branch> all = explore(flowObj, true);
            present(flowObj, all, true);
        } else {
            advanceTo(flowObj, true);
        }
    }

    /**
     * Advances the flow along the specified branch, committing all side effects to the master
     * variable state. Refuses to traverse an invalid branch (logs and no-ops).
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

        List<Branch.PathItem> path = branch.getPath();
        FlowObject target = branch.getTargetNode();
        SeenCounterStore master = database.getSeenCounters();
        ArticyObject speaker = currentSpeaker;

        for (Branch.PathItem item : path) {
            // Output-pin instruction: side effect on exit of the previous node. It still carries
            // the previous node's speaker, so resolve it before entering item.node.
            if (item.outputPin != null && hasScript(item.outputPin)) {
                ScriptContext ctx = buildContext(ownerOf(item.outputPin), false, master, speaker);
                engine.executeInstruction(item.outputPin.getScript(), masterVars, methodProvider, ctx);
            }
            // Entering item.node: the speaker sticks unless this node defines its own.
            speaker = resolveSpeaker(item.node, speaker);
            // Input-pin condition: gating entry. Evaluated (not executed) to avoid re-applying
            // it as an instruction against the live state.
            if (item.inputPin != null && hasScript(item.inputPin)) {
                ScriptContext ctx = buildContext(item.node, false, master, speaker);
                engine.evaluateCondition(item.inputPin.getScript(), masterVars, methodProvider, ctx);
            }
            // Transparent Instruction bodies fire on commit. The target's own body (if it is a
            // pausable Instruction) is handled once by advanceTo, so skip it here.
            if (item.node != target) {
                executeNodeInstructions(item.node, masterVars, speaker);
                // Count every node the branch passes through. The target is counted by advanceTo.
                if (item.node != null) {
                    master.increment(item.node.getId());
                }
            }
        }

        // Persist the sticky speaker resolved along the committed path before committing on target.
        currentSpeaker = speaker;
        advanceTo(target, true);
    }

    public FlowObject getCurrentPausedObject() {
        return currentPausedObject;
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
        restoreState(nodeId, null);
    }

    /**
     * Restores the flow player to a specific node state, additionally reinstating the sticky
     * speaker verbatim.
     *
     * <p>The speaker is <em>inherited</em> state: a {@link DialogueFragment} defines its own, and
     * every other node keeps whichever speaker was already in effect. That history cannot be
     * re-derived from the restored node alone, so a save that does not carry it loses the speaker
     * for any pause on a Hub, Dialogue or FlowFragment. Passing the saved id here restores it
     * exactly.
     *
     * @param nodeId    the node to place the cursor on, or {@code -1} to clear it.
     * @param speakerId the saved speaker's id, or {@code null} to re-derive from {@code nodeId}
     *                  (the pre-existing behaviour, kept for saves written without a speaker).
     */
    public void restoreState(long nodeId, Long speakerId) {
        if (nodeId == -1L) {
            currentPausedObject = null;
            currentSpeaker = null;
            lastAllBranches = new ArrayList<>();
            return;
        }
        ArticyObject obj = database.getObject(nodeId, ArticyObject.class);
        if (!(obj instanceof FlowObject)) {
            return;
        }
        FlowObject node = (FlowObject) obj;
        currentPausedObject = node;
        if (speakerId != null) {
            currentSpeaker = database.getObject(speakerId, ArticyObject.class);
        } else {
            // No speaker in the save: re-derive from the restored node itself. A non-speaking node
            // restores to a null speaker; a dialogue fragment restores to its own speaker.
            currentSpeaker = resolveSpeaker(node, null);
        }
        lastAllBranches = explore(node, hasInternalFlow(node));
        callbacks.onFlowPlayerPaused(node);
        callbacks.onBranchesUpdated(presentation(lastAllBranches));
    }

    // ------------------------------------------------------------------
    // Commit / pause handling
    // ------------------------------------------------------------------

    private void advanceTo(FlowObject node, boolean incrementSeen) {
        currentPausedObject = node;
        // The committed node becomes the current node: its speaker (if any) sticks and is inherited
        // by the forecast that follows. Idempotent when advance() already resolved it.
        currentSpeaker = resolveSpeaker(node, currentSpeaker);

        boolean useInputs = hasInternalFlow(node);

        if (isPausable(node)) {
            // A pausable Instruction runs its body once here (kept off the advance path).
            if (node instanceof Instruction) {
                ScriptContext ctx = buildContext(node, false, database.getSeenCounters(), currentSpeaker);
                engine.executeInstruction(((Instruction) node).getExpression(), masterVars, methodProvider, ctx);
            }
            commitPause(node, incrementSeen, explore(node, useInputs));
        } else {
            List<Branch> all = explore(node, useInputs);
            List<Branch> valid = validOnly(all);
            if (valid.size() == 1) {
                lastAllBranches = all;
                advance(valid.get(0));
            } else {
                commitPause(node, incrementSeen, all);
            }
        }
    }

    private void commitPause(FlowObject node, boolean incrementSeen, List<Branch> all) {
        currentPausedObject = node;
        lastAllBranches = all;
        if (incrementSeen) {
            database.getSeenCounters().increment(node.getId());
        }
        callbacks.onFlowPlayerPaused(node);
        callbacks.onBranchesUpdated(presentation(all));
    }

    /**
     * Presents the branches from a container start node: auto-advance when exactly one valid
     * branch exists, otherwise pause on the container and surface the branches.
     */
    private void present(FlowObject node, List<Branch> all, boolean incrementSeen) {
        List<Branch> valid = validOnly(all);
        if (valid.size() == 1) {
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
        List<Branch> raw = rawExplore(node, useInputs, false);
        if (!hasValid(raw)) {
            List<Branch> fb = rawExplore(node, useInputs, true);
            if (hasValid(fb)) {
                raw = fb;
            }
        }
        sortAndIndex(raw);
        return raw;
    }

    private List<Branch> rawExplore(FlowObject node, boolean useInputs, boolean fallbackMode) {
        List<Branch> out = new ArrayList<>();
        List<Pin> pins = useInputs ? node.getInputPins() : node.getOutputPins();
        FlowObject previousBranchingPoint = currentBranchingPoint;
        currentBranchingPoint = node;
        ObjectPropertyShadow previousObjectShadow = activeObjectShadow;
        ObjectPropertyShadow objectShadow = new ObjectPropertyShadow();
        activeObjectShadow = objectShadow;
        try {
            for (Pin pin : pins) {
                if (useInputs && pin.getConnections().isEmpty()) {
                    continue;
                }
                ArticyVariableManager shadow = masterVars.createShadowState();
                SeenCounterStore shadowSeen = database.getSeenCounters().createShadowState();
                exploreFrom(pin, shadow, shadowSeen, out, new ArrayList<Branch.PathItem>(),
                        new HashSet<Long>(), 0, fallbackMode, true, currentSpeaker);
            }
        } finally {
            objectShadow.rollbackAll();
            activeObjectShadow = previousObjectShadow;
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
        if (!fallbackResolutionInProgress.add(branchingPoint.getId())) {
            return false;
        }
        try {
            return hasValid(rawExplore((FlowObject) branchingPoint, false, false));
        } catch (RuntimeException e) {
            LOG.warning("fallback(ref) could not evaluate branching point 0x"
                    + Long.toHexString(branchingPoint.getId()) + ": " + e);
            return false;
        } finally {
            fallbackResolutionInProgress.remove(branchingPoint.getId());
        }
    }

    /**
     * Recursively explores forward from {@code sourcePin}. Each connection (each sibling branch)
     * receives its own shadow clone so siblings cannot contaminate one another.
     */
    private void exploreFrom(Pin sourcePin, ArticyVariableManager shadowVars, SeenCounterStore shadowSeen,
                             List<Branch> branches, List<Branch.PathItem> currentPath,
                             Set<Long> pathPins, int depth, boolean fallbackMode, boolean pathValid,
                             ArticyObject speaker) {
        if (sourcePin == null) {
            return;
        }
        if (depth > exploreLimit) {
            LOG.warning("ExploreLimit (" + exploreLimit + ") exceeded at pin 0x"
                    + Long.toHexString(sourcePin.getId()) + "; aborting this descent.");
            return;
        }
        if (branchLimitReached(branches)) {
            return;
        }
        // Per-path cycle detection: a pin already on the current DFS path closes the loop.
        if (!pathPins.add(sourcePin.getId())) {
            return;
        }
        try {
            // Output-pin instruction (side effect) applies to this shadow before siblings fork.
            if (hasScript(sourcePin)) {
                ScriptContext ctx = buildContext(ownerOf(sourcePin), fallbackMode, shadowSeen, speaker);
                engine.executeInstruction(sourcePin.getScript(), shadowVars, methodProvider, ctx);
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
                    handleConnection(sourcePin, conn, connVars, connSeen, branches, currentPath,
                            pathPins, depth, fallbackMode, pathValid, speaker);
                } finally {
                    if (activeObjectShadow != null) {
                        activeObjectShadow.rollbackTo(savepoint);
                    }
                }
            }
        } finally {
            pathPins.remove(sourcePin.getId());
        }
    }

    private void handleConnection(Pin sourcePin, Connection conn, ArticyVariableManager shadowVars,
                                  SeenCounterStore shadowSeen, List<Branch> branches, List<Branch.PathItem> currentPath,
                                  Set<Long> pathPins, int depth, boolean fallbackMode, boolean pathValid,
                                  ArticyObject speaker) {
        ArticyObject targetObj = database.getObject(conn.getTargetNodeId(), ArticyObject.class);
        if (!(targetObj instanceof FlowObject)) {
            return;
        }
        FlowObject targetNode = (FlowObject) targetObj;

        Pin inputPin = null;
        Pin exitPin = null;
        for (Pin p : targetNode.getInputPins()) {
            if (p.getId() == conn.getTargetPinId()) {
                inputPin = p;
                break;
            }
        }
        if (inputPin == null) {
            for (Pin p : targetNode.getOutputPins()) {
                if (p.getId() == conn.getTargetPinId()) {
                    exitPin = p;
                    break;
                }
            }
        }

        // Entering targetNode: the speaker sticks unless this node defines its own. This resolved
        // speaker is what downstream (transparent) nodes inherit.
        ArticyObject nodeSpeaker = resolveSpeaker(targetNode, speaker);

        boolean branchValid = pathValid;
        boolean branchFallback = false;

        // Evaluate the input-pin condition (gating entry). A failure marks the path invalid but
        // exploration continues, so a UI can still see (and grey out) the unavailable option.
        if (inputPin != null && hasScript(inputPin)) {
            ScriptContext ctx = buildContext(targetNode, fallbackMode, shadowSeen, speaker);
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
            finalPath.add(new Branch.PathItem(targetNode, sourcePin, inputPin));
            Branch b = new Branch(targetNode, finalPath);
            b.setValid(branchValid);
            b.setFallback(branchFallback);
            branches.add(b);
            return;
        }

        // Transparent node: keep exploring, propagating the accumulated validity.
        List<Branch.PathItem> nextPath = new ArrayList<>(currentPath);
        nextPath.add(new Branch.PathItem(targetNode, sourcePin, inputPin != null ? inputPin : exitPin));

        if (exitPin != null) {
            // Tunnelling OUT of a container via one of its output pins.
            exploreFrom(exitPin, shadowVars, shadowSeen, branches, nextPath, pathPins, depth + 1, fallbackMode, branchValid, nodeSpeaker);

        } else if (inputPin != null && !inputPin.getConnections().isEmpty()) {
            // Tunnelling IN to a container via its input pin.
            exploreFrom(inputPin, shadowVars, shadowSeen, branches, nextPath, pathPins, depth + 1, fallbackMode, branchValid, nodeSpeaker);

        } else if (targetNode instanceof Jump) {
            handleJump((Jump) targetNode, shadowVars, shadowSeen, branches, nextPath, pathPins, depth, fallbackMode, branchValid, nodeSpeaker);

        } else if (targetNode instanceof Condition) {
            Condition cond = (Condition) targetNode;
            ScriptContext ctx = buildContext(cond, fallbackMode, shadowSeen, speaker);
            boolean result = engine.evaluateCondition(cond.getExpression(), shadowVars, methodProvider, ctx);
            int pinIndex = result ? 0 : 1;
            if (targetNode.getOutputPins().size() > pinIndex) {
                exploreFrom(targetNode.getOutputPins().get(pinIndex), shadowVars, shadowSeen, branches, nextPath,
                        pathPins, depth + 1, fallbackMode, branchValid, nodeSpeaker);
            }

        } else if (targetNode instanceof Instruction) {
            Instruction instr = (Instruction) targetNode;
            ScriptContext ctx = buildContext(instr, fallbackMode, shadowSeen, speaker);
            engine.executeInstruction(instr.getExpression(), shadowVars, methodProvider, ctx);
            for (Pin out : targetNode.getOutputPins()) {
                exploreFrom(out, shadowVars, shadowSeen, branches, nextPath, pathPins, depth + 1, fallbackMode, branchValid, nodeSpeaker);
            }

        } else {
            // Hub, or any other transparent node: explore all output pins.
            for (Pin out : targetNode.getOutputPins()) {
                exploreFrom(out, shadowVars, shadowSeen, branches, nextPath, pathPins, depth + 1, fallbackMode, branchValid, nodeSpeaker);
            }
        }
    }

    private void handleJump(Jump jump, ArticyVariableManager shadowVars, SeenCounterStore shadowSeen, List<Branch> branches,
                            List<Branch.PathItem> nextPath, Set<Long> pathPins, int depth,
                            boolean fallbackMode, boolean pathValid, ArticyObject speaker) {
        ArticyObject jumpTarget = database.getObject(jump.getTargetId(), ArticyObject.class);
        if (!(jumpTarget instanceof FlowObject)) {
            return;
        }
        FlowObject jumpFlowTarget = (FlowObject) jumpTarget;
        Pin targetPin = findPinById(jumpFlowTarget, jump.getTargetPinId());
        ArticyObject nodeSpeaker = resolveSpeaker(jumpFlowTarget, speaker);

        if (targetPin != null && !targetPin.getConnections().isEmpty()) {
            // Target pin has forward connections (e.g. a container tunnel-in): follow them.
            exploreFrom(targetPin, shadowVars, shadowSeen, branches, nextPath, pathPins, depth + 1, fallbackMode, pathValid, nodeSpeaker);
            return;
        }

        boolean branchValid = pathValid;
        if (targetPin != null && hasScript(targetPin)) {
            ScriptContext ctx = buildContext(jumpFlowTarget, fallbackMode, shadowSeen, speaker);
            if (!engine.evaluateCondition(targetPin.getScript(), shadowVars, methodProvider, ctx)) {
                branchValid = false;
            }
        }

        if (isPausable(jumpFlowTarget)) {
            List<Branch.PathItem> finalPath = new ArrayList<>(nextPath);
            finalPath.add(new Branch.PathItem(jumpFlowTarget, null, targetPin));
            Branch b = new Branch(jumpFlowTarget, finalPath);
            b.setValid(branchValid);
            branches.add(b);
        } else {
            for (Pin out : jumpFlowTarget.getOutputPins()) {
                exploreFrom(out, shadowVars, shadowSeen, branches, nextPath, pathPins, depth + 1, fallbackMode, branchValid, nodeSpeaker);
            }
        }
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
            ScriptContext ctx = buildContext(node, false, database.getSeenCounters(), speaker);
            engine.executeInstruction(((Instruction) node).getExpression(), vars, methodProvider, ctx);
        }
    }

    private Pin findPinById(FlowObject node, long pinId) {
        for (Pin p : node.getInputPins()) {
            if (p.getId() == pinId) return p;
        }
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
     * <p>The {@code store} is the master store on a committed evaluation and a per-branch shadow
     * during forecasting, so that {@code unseen}/{@code once()} reads see committed values while
     * {@code setSeenCounter}/{@code resetAllSeenCounters} writes on a merely-explored branch are
     * discarded. The engine reads the store back off this context, so the isolation is scoped to the
     * single evaluation rather than to any shared mutable engine state.
     *
     * <p>{@code inheritedSpeaker} is the speaker in effect at the previous node; it persists onto
     * this node unless {@code self} defines its own (see {@link #resolveSpeaker}).
     */
    private ScriptContext buildContext(FlowObject self, boolean fallbackMode,
                                       SeenCounterStore store, ArticyObject inheritedSpeaker) {
        ScriptContext ctx = new ScriptContext(database, store);
        ctx.setSelf(self);
        ctx.setSpeaker(resolveSpeaker(self, inheritedSpeaker));
        if (self != null) {
            ctx.setUnseen(store.get(self.getId()) == 0);
        }
        ctx.setFallbackMode(fallbackMode);
        ctx.setBranchingPoint(currentBranchingPoint);
        ctx.setObjectShadow(activeObjectShadow);
        ctx.setFallbackResolver(new ScriptContext.IFallbackResolver() {
            @Override
            public boolean hasValidNonFallbackBranch(ArticyObject branchingPoint) {
                return resolveHasValidNonFallbackBranch(branchingPoint);
            }
        });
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
     * Sorts branches by target node canvas position (X then Y, left→right / top→bottom), with a
     * deterministic tie-break on the target id, then assigns each branch its presentation index.
     */
    private void sortAndIndex(List<Branch> branches) {
        Collections.sort(branches, new Comparator<Branch>() {
            @Override
            public int compare(Branch a, Branch b) {
                FlowObject ta = a.getTargetNode();
                FlowObject tb = b.getTargetNode();
                int cmp = Double.compare(ta.getPositionX(), tb.getPositionX());
                if (cmp != 0) return cmp;
                cmp = Double.compare(ta.getPositionY(), tb.getPositionY());
                if (cmp != 0) return cmp;
                return Long.compare(ta.getId(), tb.getId());
            }
        });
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
