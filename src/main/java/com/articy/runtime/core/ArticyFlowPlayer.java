package com.articy.runtime.core;

import com.articy.runtime.logic.ArticyVariableManager;
import com.articy.runtime.logic.ExpressoEngine;
import com.articy.runtime.logic.IScriptMethodProvider;
import com.articy.runtime.model.*;

import java.util.*;

/**
 * Manages the traversal of the Articy flow (dialogues, stories, etc.).
 * Handles condition evaluation, instruction execution, and branch forecasting.
 *
 * <h2>Key design invariants</h2>
 * <ul>
 *   <li><b>Shadow state isolation</b>: each output pin in a forecasting pass gets its own
 *       independent shadow-state clone so that instruction side effects on one branch cannot
 *       affect condition evaluation on another branch.</li>
 *   <li><b>Advance does not re-evaluate conditions</b>: input-pin scripts are conditions
 *       that were already validated during forecasting. {@link #advance(Branch)} only executes
 *       output-pin instruction scripts and transparent-node instruction bodies.</li>
 *   <li><b>Jump resolution</b>: a Jump node uses its stored {@code targetPinId} to enter the
 *       jump target at the correct specific pin, respecting any condition on that pin.</li>
 * </ul>
 */
public class ArticyFlowPlayer {
    private final ArticyDatabase database;
    private final ExpressoEngine engine;
    private final ArticyVariableManager masterVars;
    private final IArticyFlowPlayerCallbacks callbacks;
    private final IScriptMethodProvider methodProvider;

    private Set<Class<? extends FlowObject>> pauseOnTypes = new HashSet<>();
    private FlowObject currentPausedObject;

    public ArticyFlowPlayer(ArticyDatabase database, ArticyVariableManager variableManager,
                            ExpressoEngine engine, IScriptMethodProvider methodProvider,
                            IArticyFlowPlayerCallbacks callbacks) {
        this.database = database;
        this.masterVars = variableManager;
        this.engine = engine;
        this.methodProvider = methodProvider;
        this.callbacks = callbacks;

        // Default pause types: Only Dialogue Fragments
        this.pauseOnTypes.add(DialogueFragment.class);
    }

    /**
     * Defines which node types should cause the flow player to pause.
     */
    public void setPauseOn(Set<Class<? extends FlowObject>> types) {
        this.pauseOnTypes = types;
    }

    /**
     * Starts flow traversal at the specified node.
     */
    public void startOn(long id) {
        ArticyObject obj = database.getObject(id, ArticyObject.class);
        if (obj == null) {
            return;
        }
        if (obj instanceof FlowObject) {
            FlowObject flowObj = (FlowObject) obj;

            if (isPausable(flowObj)) {
                advanceTo(flowObj);
            } else {
                // For transparent/container nodes: prefer tunnel-in via input pin connections
                // (articy stores forward connections on the input pin of container nodes),
                // otherwise fall through to standard forward traversal from output pins.
                List<Branch> branches = new ArrayList<>();
                boolean hasInternalFlow = false;

                for (Pin inPin : flowObj.getInputPins()) {
                    if (!inPin.getConnections().isEmpty()) {
                        ArticyVariableManager shadowVars = masterVars.createShadowState();
                        evaluateForecasting(inPin, shadowVars, branches, new ArrayList<>(), new HashSet<>());
                        hasInternalFlow = true;
                    }
                }

                if (hasInternalFlow) {
                    if (branches.size() == 1) {
                        advance(branches.get(0));
                    } else {
                        callbacks.onFlowPlayerPaused(flowObj);
                        callbacks.onBranchesUpdated(branches);
                    }
                } else {
                    advanceTo(flowObj);
                }
            }
        }
    }

    /**
     * Advances the flow along the specified branch, committing all side effects to the
     * master variable state.
     *
     * <p>Both output-pin and input-pin scripts are executed here. In Articy, input-pin
     * scripts serve a <em>dual purpose</em>:
     * <ul>
     *   <li>During <b>forecasting</b> (shadow state): evaluated as a condition to determine
     *       whether a branch is reachable. A {@code null} return means "unconditional pass".</li>
     *   <li>During <b>advance</b> (real state): executed as side-effect instructions to commit
     *       the branch's actions (e.g. {@code spawnNPC(...)}, {@code cameraRotate(...)}).</li>
     * </ul>
     */
    public void advance(Branch branch) {
        for (Branch.PathItem item : branch.getPath()) {
            // Execute output-pin instruction scripts (variable mutations, custom calls, etc.)
            if (item.outputPin != null && item.outputPin.getScript() != null && !item.outputPin.getScript().isEmpty()) {
                engine.executeInstruction(item.outputPin.getScript(), masterVars, methodProvider);
            }
            // Execute input-pin scripts as instructions to commit their side effects.
            // These were evaluated as conditions during forecasting (shadow state);
            // they must also fire here against the real state to apply their side effects.
            if (item.inputPin != null && item.inputPin.getScript() != null && !item.inputPin.getScript().isEmpty()) {
                engine.executeInstruction(item.inputPin.getScript(), masterVars, methodProvider);
            }
            executeNodeInstructions(item.node, masterVars);
        }
        advanceTo(branch.getTargetNode());
    }

    public FlowObject getCurrentPausedObject() {
        return currentPausedObject;
    }

    public long getCurrentPausedObjectId() {
        return currentPausedObject != null ? currentPausedObject.getId() : -1L;
    }

    /**
     * Restores the flow player to a specific node state, usually for save/load.
     */
    public void restoreState(long nodeId) {
        if (nodeId == -1L) {
            currentPausedObject = null;
            return;
        }
        ArticyObject obj = database.getObject(nodeId, ArticyObject.class);
        if (obj instanceof FlowObject) {
            advanceTo((FlowObject) obj);
        }
    }

    private void advanceTo(FlowObject node) {
        currentPausedObject = node;

        if (isPausable(node)) {
            // Execute instruction body only for Instruction nodes configured as pausable.
            // For standard pausable nodes (DialogueFragment etc.) this is a no-op.
            // This avoids the double-execution issue when Instruction is in pauseOnTypes:
            // the body is run here once, and advance() will not re-run it (it checks
            // executeNodeInstructions which only fires for Instruction).
            if (node instanceof Instruction) {
                engine.executeInstruction(((Instruction) node).getExpression(), masterVars, methodProvider);
            }
            callbacks.onFlowPlayerPaused(node);
            List<Branch> branches = forecastBranches(node);
            callbacks.onBranchesUpdated(branches);
        } else {
            List<Branch> branches = forecastBranches(node);
            if (branches.size() == 1) {
                advance(branches.get(0));
            } else {
                callbacks.onFlowPlayerPaused(node);
                callbacks.onBranchesUpdated(branches);
            }
        }
    }

    /**
     * Forecasts all valid branches reachable from the given node's output pins.
     *
     * <p><b>Critical:</b> each output pin receives its own independent shadow-state clone.
     * This prevents instruction side effects on one branch path from altering the variable
     * state seen when evaluating conditions on a different branch path.
     */
    private List<Branch> forecastBranches(FlowObject node) {
        List<Branch> branches = new ArrayList<>();
        for (Pin outPin : node.getOutputPins()) {
            // Fresh shadow per output pin — prevents cross-branch state contamination.
            ArticyVariableManager shadowVars = masterVars.createShadowState();
            evaluateForecasting(outPin, shadowVars, branches, new ArrayList<>(), new HashSet<>());
        }
        return branches;
    }

    private void evaluateForecasting(Pin currentPin, ArticyVariableManager shadowVars,
                                     List<Branch> branches, List<Branch.PathItem> currentPath,
                                     Set<Long> visitedNodes) {

        // Execute any instruction script attached to this pin (output-pin mutations)
        if (currentPin.getScript() != null && !currentPin.getScript().isEmpty()) {
            engine.executeInstruction(currentPin.getScript(), shadowVars, methodProvider);
        }

        for (Connection conn : currentPin.getConnections()) {
            ArticyObject targetObj = database.getObject(conn.getTargetNodeId(), ArticyObject.class);
            if (!(targetObj instanceof FlowObject)) {
                continue;
            }

            FlowObject targetNode = (FlowObject) targetObj;

            Pin inputPin = null;
            Pin exitPin = null;

            // 1. Check Input Pins (Tunneling IN to a container or entering a node)
            for (Pin p : targetNode.getInputPins()) {
                if (p.getId() == conn.getTargetPinId()) {
                    inputPin = p;
                    break;
                }
            }

            // 2. Check Output Pins (Tunneling OUT of a container)
            if (inputPin == null) {
                for (Pin p : targetNode.getOutputPins()) {
                    if (p.getId() == conn.getTargetPinId()) {
                        exitPin = p;
                        break;
                    }
                }
            }

            // Evaluate input pin condition script; if it fails, this path is closed.
            if (inputPin != null && inputPin.getScript() != null && !inputPin.getScript().isEmpty()) {
                if (!engine.evaluateCondition(inputPin.getScript(), shadowVars, methodProvider)) {
                    continue;
                }
            }

            // Cycle detection: prevent infinite loops through transparent nodes.
            // Allow re-visiting a container IF we are explicitly exiting it (exitPin != null).
            if (targetNode instanceof TransparentNode && visitedNodes.contains(targetNode.getId()) && exitPin == null) {
                continue;
            }

            if (targetNode instanceof TransparentNode) {
                visitedNodes.add(targetNode.getId());
            }

            if (isPausable(targetNode)) {
                List<Branch.PathItem> finalPath = new ArrayList<>(currentPath);
                finalPath.add(new Branch.PathItem(targetNode, currentPin, inputPin));
                branches.add(new Branch(targetNode, finalPath));
            } else {
                List<Branch.PathItem> nextPath = new ArrayList<>(currentPath);
                nextPath.add(new Branch.PathItem(targetNode, currentPin, inputPin != null ? inputPin : exitPin));

                if (exitPin != null) {
                    // Tunneling OUT of a container node
                    evaluateForecasting(exitPin, shadowVars, branches, nextPath, visitedNodes);

                } else if (inputPin != null && !inputPin.getConnections().isEmpty()) {
                    // Tunneling IN to a container node
                    evaluateForecasting(inputPin, shadowVars, branches, nextPath, visitedNodes);

                } else if (targetNode instanceof Jump) {
                    // Jump: teleport to the target via the specific configured target pin.
                    // The targetPinId was set by the designer and must be respected so that
                    // any condition on that input pin is evaluated correctly.
                    Jump jump = (Jump) targetNode;
                    ArticyObject jumpTarget = database.getObject(jump.getTargetId(), ArticyObject.class);
                    if (jumpTarget instanceof FlowObject) {
                        FlowObject jumpFlowTarget = (FlowObject) jumpTarget;
                        Pin targetPin = findPinById(jumpFlowTarget, jump.getTargetPinId());

                        if (targetPin != null && !targetPin.getConnections().isEmpty()) {
                            // Target pin has forward connections (e.g. Dialogue container tunnel-in):
                            // follow them directly.
                            evaluateForecasting(targetPin, shadowVars, branches, nextPath, visitedNodes);
                        } else {
                            // Target pin is an entry-point input pin with no forward connections
                            // (standard case: Hub, FlowFragment, DialogueFragment input pins).
                            // Evaluate the pin's condition script if present, then continue through
                            // the target node's output pins.
                            if (targetPin != null && targetPin.getScript() != null && !targetPin.getScript().isEmpty()) {
                                if (!engine.evaluateCondition(targetPin.getScript(), shadowVars, methodProvider)) {
                                    // Jump blocked by a condition on the target's input pin.
                                    continue;
                                }
                            }
                            // Continue traversal into the jump target node.
                            if (isPausable(jumpFlowTarget)) {
                                List<Branch.PathItem> finalPath = new ArrayList<>(nextPath);
                                finalPath.add(new Branch.PathItem(jumpFlowTarget, null, targetPin));
                                branches.add(new Branch(jumpFlowTarget, finalPath));
                            } else {
                                for (Pin out : jumpFlowTarget.getOutputPins()) {
                                    evaluateForecasting(out, shadowVars, branches, nextPath, visitedNodes);
                                }
                            }
                        }
                    }

                } else if (targetNode instanceof Condition) {
                    Condition cond = (Condition) targetNode;
                    boolean result = engine.evaluateCondition(cond.getExpression(), shadowVars, methodProvider);
                    int pinIndex = result ? 0 : 1;
                    if (targetNode.getOutputPins().size() > pinIndex) {
                        evaluateForecasting(targetNode.getOutputPins().get(pinIndex), shadowVars, branches, nextPath, visitedNodes);
                    }

                } else if (targetNode instanceof Instruction) {
                    Instruction instr = (Instruction) targetNode;
                    engine.executeInstruction(instr.getExpression(), shadowVars, methodProvider);
                    for (Pin out : targetNode.getOutputPins()) {
                        evaluateForecasting(out, shadowVars, branches, nextPath, visitedNodes);
                    }

                } else {
                    // Hub, FlowFragment, Dialogue, or other transparent nodes: explore all output pins.
                    for (Pin out : targetNode.getOutputPins()) {
                        evaluateForecasting(out, shadowVars, branches, nextPath, visitedNodes);
                    }
                }
            }
        }
    }

    private boolean isPausable(FlowObject node) {
        for (Class<? extends FlowObject> type : pauseOnTypes) {
            if (type.isInstance(node)) {
                return true;
            }
        }
        return false;
    }

    /**
     * Executes the instruction body of an Instruction node during committed traversal.
     * This is a no-op for all other node types.
     */
    private void executeNodeInstructions(FlowObject node, ArticyVariableManager vars) {
        if (node instanceof Instruction) {
            engine.executeInstruction(((Instruction) node).getExpression(), vars, methodProvider);
        }
    }

    /**
     * Finds a pin by ID within a FlowObject, checking both input and output pins.
     * Used by Jump resolution to locate the designer-configured target pin.
     */
    private Pin findPinById(FlowObject node, long pinId) {
        for (Pin p : node.getInputPins()) {
            if (p.getId() == pinId) return p;
        }
        for (Pin p : node.getOutputPins()) {
            if (p.getId() == pinId) return p;
        }
        return null;
    }
}
