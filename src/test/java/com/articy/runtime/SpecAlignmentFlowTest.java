package com.articy.runtime;

import com.articy.runtime.core.*;
import com.articy.runtime.logic.*;
import com.articy.runtime.model.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.File;
import java.io.IOException;
import java.io.PrintWriter;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Tests verifying flow-player spec alignment fixes: container exit/tunnel-in, InputPin vs
 * OutputPin separation, seen-counter increment ordering, sibling OutputPin shadow isolation,
 * Jump unification, Condition invalid branch retention, fallback propagation,
 * finishCurrentPausedObject, recalculateBranches, BranchOrdering modes, explore step budget,
 * ObjectPropertyShadow overlay/mutatedProperties cleanliness, live applyObjectState revert,
 * and unsigned 64-bit / -1L save-load cursor handling.
 */
public class SpecAlignmentFlowTest {

    static class Provider implements IScriptMethodProvider {
        private ArticyVariableManager ctx;
        @Override public Object invokeCustomMethod(String name, Object... args) { return null; }
        @Override public void setVariableContext(ArticyVariableManager vars) { this.ctx = vars; }
        @Override public boolean isShadowState() { return ctx != null && ctx.isInShadowState(); }
    }

    static class Recorder implements IArticyFlowPlayerCallbacks {
        FlowObject paused;
        List<Branch> branches = new ArrayList<>();
        int pauseCount = 0;
        int branchUpdateCount = 0;
        @Override public void onFlowPlayerPaused(FlowObject object) {
            paused = object;
            pauseCount++;
        }
        @Override public void onBranchesUpdated(List<Branch> b) {
            branches = new ArrayList<>(b);
            branchUpdateCount++;
        }
    }

    private static class Graph {
        final ArticyDatabase db = new ArticyDatabase();
        final ArticyVariableManager vm = new ArticyVariableManager();
        final Provider provider = new Provider();
        final ExpressoEngine engine = new ExpressoEngine(provider, db);
        final Recorder rec = new Recorder();

        Graph() {
            engine.setLoggingEnabled(false);
            vm.declareVariable("GS", "flag", "Boolean", false);
            vm.declareVariable("GS", "n", "Integer", 0);
            vm.declareVariable("GS", "m", "Integer", 0);
        }

        ArticyFlowPlayer player() {
            return new ArticyFlowPlayer(db, vm, engine, provider, rec);
        }

        <T extends FlowObject> T add(T node, long id, String name) {
            node.setId(id);
            node.setTechnicalName(name);
            db.registerObject(node);
            return node;
        }

        Pin addIn(FlowObject owner, long pinId, String script) {
            Pin p = new Pin();
            p.setId(pinId);
            p.setOwnerId(owner.getId());
            p.setScript(script);
            owner.getInputPins().add(p);
            db.registerPin(p);
            return p;
        }

        Pin addOut(FlowObject owner, long pinId, String script) {
            Pin p = new Pin();
            p.setId(pinId);
            p.setOwnerId(owner.getId());
            p.setScript(script);
            owner.getOutputPins().add(p);
            db.registerPin(p);
            return p;
        }

        Connection connect(Pin from, FlowObject toNode, Pin toPin) {
            Connection c = new Connection(toPin.getId(), toNode.getId());
            from.getConnections().add(c);
            return c;
        }

        List<String> names(List<Branch> branches) {
            List<String> out = new ArrayList<>();
            for (Branch b : branches) {
                out.add(b.getTargetNode().getTechnicalName());
            }
            return out;
        }

        Branch byName(List<Branch> branches, String name) {
            for (Branch b : branches) {
                if (name.equals(b.getTargetNode().getTechnicalName())) {
                    return b;
                }
            }
            return null;
        }
    }

    // ------------------------------------------------------------------
    // 1. Container exit does not pause on container; OutputPin runs ONCE
    // ------------------------------------------------------------------

    @Test
    public void containerExitSkipsContainerAndRunsOutputPinScriptOnce() {
        Graph g = new Graph();
        FlowFragment container = g.add(new FlowFragment(), 0x10L, "CONTAINER");
        Pin cIn = g.addIn(container, 0x11L, "");
        Pin cOut = g.addOut(container, 0x12L, "GS.n += 1;");

        DialogueFragment inner = g.add(new DialogueFragment(), 0x20L, "INNER");
        Pin iIn = g.addIn(inner, 0x21L, "");
        Pin iOut = g.addOut(inner, 0x22L, "");

        DialogueFragment after = g.add(new DialogueFragment(), 0x30L, "AFTER");
        Pin aIn = g.addIn(after, 0x31L, "");
        g.addOut(after, 0x32L, "");

        g.connect(cIn, inner, iIn);
        g.connect(iOut, container, cOut);
        g.connect(cOut, after, aIn);

        ArticyFlowPlayer p = g.player();
        p.startOn(inner);
        assertEquals("INNER", g.rec.paused.getTechnicalName());
        assertEquals(Collections.singletonList("AFTER"), g.names(g.rec.branches),
                "exiting a pausable container must NOT pause on the container itself");
        assertEquals(0, g.vm.getVariable("GS", "n"),
                "forecasting container exit must not mutate master state");

        p.advance(g.rec.branches.get(0));
        assertEquals("AFTER", g.rec.paused.getTechnicalName());
        assertEquals(1, g.vm.getVariable("GS", "n"),
                "container OutputPin instruction must execute ONCE, never twice");
    }

    // ------------------------------------------------------------------
    // 2. InputPin script is NOT executed as an instruction
    // ------------------------------------------------------------------

    @Test
    public void containerInputPinScriptEvaluatedAsConditionNotInstruction() {
        Graph g = new Graph();
        FlowFragment start = g.add(new FlowFragment(), 0x10L, "START_CONT");
        Pin sIn = g.addIn(start, 0x11L, "GS.n = 7;");
        g.addOut(start, 0x12L, "");

        DialogueFragment f1 = g.add(new DialogueFragment(), 0x20L, "F1");
        Pin f1In = g.addIn(f1, 0x21L, "");
        g.addOut(f1, 0x22L, "");

        g.connect(sIn, f1, f1In);

        ArticyFlowPlayer p = g.player();
        p.startOn(start);
        assertEquals("F1", g.rec.paused.getTechnicalName());
        // If InputPin script had been executed as instruction on commit, GS.n would be 7.
        // Because sourcePinIsInput == true, advance() skips executeInstruction on item.outputPin.
        assertEquals(0, g.vm.getVariable("GS", "n"),
                "container InputPin script must never be executed as an OutputPin instruction");
    }

    // ------------------------------------------------------------------
    // 3. seenCounter incremented BEFORE explore()
    // ------------------------------------------------------------------

    @Test
    public void seenCounterIncrementedBeforeExplore() {
        Graph g = new Graph();
        DialogueFragment start = g.add(new DialogueFragment(), 0x10L, "START");
        g.addIn(start, 0x11L, "");
        Pin sOut = g.addOut(start, 0x12L, "");

        DialogueFragment ifSeen = g.add(new DialogueFragment(), 0x20L, "IF_SEEN");
        Pin seenIn = g.addIn(ifSeen, 0x21L, "getSeenCounter(getObj(\"START\")) >= 1");
        g.addOut(ifSeen, 0x22L, "");

        g.connect(sOut, ifSeen, seenIn);

        ArticyFlowPlayer p = g.player();
        p.startOn(start);
        assertEquals(1, g.db.getSeenCounters().get(0x10L));
        assertEquals(Collections.singletonList("IF_SEEN"), g.names(g.rec.branches),
                "outgoing branch condition must see START's own committed visit (count == 1)");
    }

    // ------------------------------------------------------------------
    // 4. Sibling OutputPin shadow isolation
    // ------------------------------------------------------------------

    @Test
    public void siblingOutputPinsAreShadowIsolated() {
        Graph g = new Graph();
        DialogueFragment start = g.add(new DialogueFragment(), 0x10L, "START");
        g.addIn(start, 0x11L, "");
        Pin sOut = g.addOut(start, 0x12L, "");

        Hub hub = g.add(new Hub(), 0x20L, "HUB");
        Pin hIn = g.addIn(hub, 0x21L, "");
        Pin hOut0 = g.addOut(hub, 0x22L, "GS.flag = true;");
        Pin hOut1 = g.addOut(hub, 0x23L, "");

        DialogueFragment a = g.add(new DialogueFragment(), 0x30L, "A");
        Pin aIn = g.addIn(a, 0x31L, "");
        g.addOut(a, 0x32L, "");

        DialogueFragment b = g.add(new DialogueFragment(), 0x40L, "B");
        Pin bIn = g.addIn(b, 0x41L, "GS.flag == true");
        g.addOut(b, 0x42L, "");

        g.connect(sOut, hub, hIn);
        g.connect(hOut0, a, aIn);
        g.connect(hOut1, b, bIn);

        ArticyFlowPlayer p = g.player();
        p.startOn(start);
        assertEquals(Collections.singletonList("A"), g.names(g.rec.branches),
                "Hub OutputPin 0 instruction must not leak into sibling OutputPin 1");
        assertEquals(Boolean.FALSE, g.vm.getVariable("GS", "flag"));
    }

    // ------------------------------------------------------------------
    // 5. Jump unification
    // ------------------------------------------------------------------

    @Test
    public void jumpUnifiesWithContainerConditionInstructionChainedJumpAndHub() {
        Graph g = new Graph();
        DialogueFragment start = g.add(new DialogueFragment(), 0x10L, "START");
        g.addIn(start, 0x11L, "");
        Pin sOut = g.addOut(start, 0x12L, "");

        // Jump -> container (targetPinId == 0 defaults to first input pin, pauses on FlowFragment)
        Jump jCont = g.add(new Jump(), 0x20L, "J_CONT");
        Pin jcIn = g.addIn(jCont, 0x21L, "");
        FlowFragment ff = g.add(new FlowFragment(), 0x30L, "TARGET_FF");
        Pin ffIn = g.addIn(ff, 0x31L, "");
        g.addOut(ff, 0x32L, "");
        jCont.setTargetId(ff.getId());
        jCont.setTargetPinId(0L);
        g.connect(sOut, jCont, jcIn);

        // Jump -> Instruction -> Jump -> Condition -> Hub -> END
        Jump jInstr = g.add(new Jump(), 0x40L, "J_INSTR");
        Pin jiIn = g.addIn(jInstr, 0x41L, "");
        Instruction instr = g.add(new Instruction(), 0x50L, "INS");
        Pin insIn = g.addIn(instr, 0x51L, "");
        Pin insOut = g.addOut(instr, 0x52L, "");
        instr.setExpression("GS.n = 5;");

        Jump jCond = g.add(new Jump(), 0x60L, "J_COND");
        Pin jcdIn = g.addIn(jCond, 0x61L, "");
        Condition cond = g.add(new Condition(), 0x70L, "CND");
        Pin cndIn = g.addIn(cond, 0x71L, "");
        Pin cndTrue = g.addOut(cond, 0x72L, "");
        g.addOut(cond, 0x73L, "");
        cond.setExpression("GS.n == 5");

        Hub hub = g.add(new Hub(), 0x80L, "HUB");
        Pin hubIn = g.addIn(hub, 0x81L, "");
        Pin hubOut = g.addOut(hub, 0x82L, "");

        DialogueFragment end = g.add(new DialogueFragment(), 0x90L, "END");
        Pin endIn = g.addIn(end, 0x91L, "");
        g.addOut(end, 0x92L, "");

        jInstr.setTargetId(instr.getId());
        jInstr.setTargetPinId(insIn.getId());
        g.connect(insOut, jCond, jcdIn);
        jCond.setTargetId(cond.getId());
        jCond.setTargetPinId(cndIn.getId());
        g.connect(cndTrue, hub, hubIn);
        g.connect(hubOut, end, endIn);
        g.connect(sOut, jInstr, jiIn);

        ArticyFlowPlayer p = g.player();
        p.startOn(start);

        List<String> names = g.names(g.rec.branches);
        assertTrue(names.contains("TARGET_FF"), "Jump to FlowFragment should pause on FlowFragment");
        assertTrue(names.contains("END"), "Jump->Instruction->Jump->Condition->Hub->END must resolve");
        assertEquals(0, g.vm.getVariable("GS", "n"), "forecast must not commit Instruction behind Jump");

        p.advance(g.byName(g.rec.branches, "END"));
        assertEquals("END", g.rec.paused.getTechnicalName());
        assertEquals(5, g.vm.getVariable("GS", "n"), "commit must execute Instruction behind Jump");
    }

    // ------------------------------------------------------------------
    // 6. Condition keeps invalid branch when keepInvalidBranches == true
    // ------------------------------------------------------------------

    @Test
    public void conditionRetainsInvalidBranchWhenKeepInvalidEnabled() {
        Graph g = new Graph();
        DialogueFragment start = g.add(new DialogueFragment(), 0x10L, "START");
        g.addIn(start, 0x11L, "");
        Pin sOut = g.addOut(start, 0x12L, "");

        Condition cond = g.add(new Condition(), 0x20L, "COND");
        Pin cIn = g.addIn(cond, 0x21L, "");
        Pin cTrue = g.addOut(cond, 0x22L, "");
        Pin cFalse = g.addOut(cond, 0x23L, "");
        cond.setExpression("GS.flag == true");

        DialogueFragment yesNode = g.add(new DialogueFragment(), 0x30L, "YES");
        Pin yIn = g.addIn(yesNode, 0x31L, "");
        g.addOut(yesNode, 0x32L, "");
        DialogueFragment noNode = g.add(new DialogueFragment(), 0x40L, "NO");
        Pin nIn = g.addIn(noNode, 0x41L, "");
        g.addOut(noNode, 0x42L, "");

        g.connect(sOut, cond, cIn);
        g.connect(cTrue, yesNode, yIn);
        g.connect(cFalse, noNode, nIn);

        ArticyFlowPlayer p = g.player();
        p.setKeepInvalidBranches(true);
        p.startOn(start);

        Branch yes = g.byName(g.rec.branches, "YES");
        Branch no = g.byName(g.rec.branches, "NO");
        assertNotNull(yes);
        assertNotNull(no);
        assertFalse(yes.isValid());
        assertTrue(no.isValid());
    }

    // ------------------------------------------------------------------
    // 7. fallback() propagates through transparent nodes
    // ------------------------------------------------------------------

    @Test
    public void fallbackPropagatesThroughTransparentConditionAndInputPin() {
        Graph g = new Graph();
        DialogueFragment start = g.add(new DialogueFragment(), 0x10L, "START");
        g.addIn(start, 0x11L, "");
        Pin sOut = g.addOut(start, 0x12L, "");

        Condition cond = g.add(new Condition(), 0x20L, "FB_COND");
        Pin cIn = g.addIn(cond, 0x21L, "");
        Pin cTrue = g.addOut(cond, 0x22L, "");
        g.addOut(cond, 0x23L, "");
        cond.setExpression("fallback()");

        DialogueFragment target = g.add(new DialogueFragment(), 0x30L, "FB_TARGET");
        Pin tIn = g.addIn(target, 0x31L, "");
        g.addOut(target, 0x32L, "");

        Hub hub = g.add(new Hub(), 0x40L, "FB_HUB");
        Pin hIn = g.addIn(hub, 0x41L, "fallback()");
        Pin hOut = g.addOut(hub, 0x42L, "");
        DialogueFragment hubTarget = g.add(new DialogueFragment(), 0x50L, "FB_HUB_TARGET");
        Pin htIn = g.addIn(hubTarget, 0x51L, "");
        g.addOut(hubTarget, 0x52L, "");

        g.connect(sOut, cond, cIn);
        g.connect(cTrue, target, tIn);
        g.connect(sOut, hub, hIn);
        g.connect(hOut, hubTarget, htIn);

        ArticyFlowPlayer p = g.player();
        p.startOn(start);

        Branch b1 = g.byName(g.rec.branches, "FB_TARGET");
        Branch b2 = g.byName(g.rec.branches, "FB_HUB_TARGET");
        assertNotNull(b1);
        assertNotNull(b2);
        assertTrue(b1.isFallback(), "fallback() on transparent Condition must propagate to Branch");
        assertTrue(b2.isFallback(), "fallback() on transparent Hub InputPin must propagate to Branch");
    }

    // ------------------------------------------------------------------
    // 8. finishCurrentPausedObject() & recalculateBranches()
    // ------------------------------------------------------------------

    @Test
    public void finishCurrentPausedObjectCommitsOutputsAndContainerExitWithoutMoving() {
        Graph g = new Graph();
        FlowFragment container = g.add(new FlowFragment(), 0x10L, "CONT");
        g.addIn(container, 0x11L, "");
        Pin cOut = g.addOut(container, 0x12L, "GS.n += 10;");

        DialogueFragment frag = g.add(new DialogueFragment(), 0x20L, "FRAG");
        g.addIn(frag, 0x21L, "");
        Pin fOut0 = g.addOut(frag, 0x22L, "GS.n += 1;");
        g.addOut(frag, 0x23L, "GS.m += 5;"); // unconnected output pin

        g.connect(fOut0, container, cOut);

        ArticyFlowPlayer p = g.player();
        p.startOn(frag);
        assertEquals("FRAG", p.getCurrentPausedObject().getTechnicalName());
        assertEquals(0, g.vm.getVariable("GS", "n"));
        assertEquals(0, g.vm.getVariable("GS", "m"));

        p.finishCurrentPausedObject();
        assertEquals("FRAG", p.getCurrentPausedObject().getTechnicalName(),
                "finishCurrentPausedObject must not move the cursor");
        assertEquals(11, g.vm.getVariable("GS", "n"),
                "must execute output pin 0 and walk container exit pin chain");
        assertEquals(5, g.vm.getVariable("GS", "m"),
                "must execute unconnected extra output pins");
    }

    @Test
    public void recalculateBranchesReForecastsWithoutSideEffects() {
        Graph g = new Graph();
        DialogueFragment start = g.add(new DialogueFragment(), 0x10L, "START");
        g.addIn(start, 0x11L, "");
        Pin sOut = g.addOut(start, 0x12L, "GS.n += 1;");

        DialogueFragment gated = g.add(new DialogueFragment(), 0x20L, "GATED");
        Pin gIn = g.addIn(gated, 0x21L, "GS.flag == true");
        g.addOut(gated, 0x22L, "");

        g.connect(sOut, gated, gIn);

        ArticyFlowPlayer p = g.player();
        p.startOn(start);
        assertTrue(g.rec.branches.isEmpty());
        assertEquals(1, g.db.getSeenCounters().get(0x10L));
        assertEquals(0, g.vm.getVariable("GS", "n"));

        g.vm.setVariable("GS", "flag", true);
        int beforeUpdates = g.rec.branchUpdateCount;
        p.recalculateBranches();

        assertEquals(beforeUpdates + 1, g.rec.branchUpdateCount);
        assertEquals(Collections.singletonList("GATED"), g.names(g.rec.branches));
        assertEquals(1, g.db.getSeenCounters().get(0x10L), "recalculateBranches must not bump seen counters");
        assertEquals(0, g.vm.getVariable("GS", "n"), "recalculateBranches must not commit instructions");
    }

    // ------------------------------------------------------------------
    // 9. BranchOrdering modes
    // ------------------------------------------------------------------

    @Test
    public void branchOrderingModesWorkAsSpecified() {
        Graph g = new Graph();
        DialogueFragment start = g.add(new DialogueFragment(), 0x10L, "START");
        g.addIn(start, 0x11L, "");
        Pin sOut = g.addOut(start, 0x12L, "");

        DialogueFragment a = g.add(new DialogueFragment(), 0x20L, "A");
        a.setPosition(300, 10);
        Pin aIn = g.addIn(a, 0x21L, "");
        g.addOut(a, 0x22L, "");

        DialogueFragment b = g.add(new DialogueFragment(), 0x30L, "B");
        b.setPosition(100, 30);
        Pin bIn = g.addIn(b, 0x31L, "");
        g.addOut(b, 0x32L, "");

        DialogueFragment c = g.add(new DialogueFragment(), 0x40L, "C");
        c.setPosition(200, 20);
        Pin cIn = g.addIn(c, 0x41L, "");
        g.addOut(c, 0x42L, "");

        // Connection order: A, B, C
        g.connect(sOut, a, aIn);
        g.connect(sOut, b, bIn);
        g.connect(sOut, c, cIn);

        ArticyFlowPlayer p = g.player();
        p.setBranchOrdering(ArticyFlowPlayer.BranchOrdering.POSITION_XY);
        p.startOn(start);
        assertEquals(Arrays.asList("B", "C", "A"), g.names(g.rec.branches));

        p.setBranchOrdering(ArticyFlowPlayer.BranchOrdering.POSITION_YX);
        p.recalculateBranches();
        assertEquals(Arrays.asList("A", "C", "B"), g.names(g.rec.branches));

        p.setBranchOrdering(ArticyFlowPlayer.BranchOrdering.PIN_AND_CONNECTION_ORDER);
        p.recalculateBranches();
        assertEquals(Arrays.asList("A", "B", "C"), g.names(g.rec.branches));
    }

    // ------------------------------------------------------------------
    // 10. Dead-end diamond step budget
    // ------------------------------------------------------------------

    @Test
    public void deadEndDiamondRespectsMaxExploreSteps() {
        Graph g = new Graph();
        int hubs = 16; // 2^16 == 65,536 dead-end paths -> branchLimit alone would never fire
        Hub[] nodes = new Hub[hubs];
        for (int i = 0; i < hubs; i++) {
            nodes[i] = g.add(new Hub(), 0x100L + i * 0x10L, "H_" + i);
            g.addIn(nodes[i], 0x101L + i * 0x10L, "");
            g.addOut(nodes[i], 0x102L + i * 0x10L, "");
            g.addOut(nodes[i], 0x103L + i * 0x10L, "");
        }
        for (int i = 0; i < hubs - 1; i++) {
            g.connect(nodes[i].getOutputPins().get(0), nodes[i + 1], nodes[i + 1].getInputPins().get(0));
            g.connect(nodes[i].getOutputPins().get(1), nodes[i + 1], nodes[i + 1].getInputPins().get(0));
        }

        ArticyFlowPlayer p = g.player();
        p.setMaxExploreSteps(200);

        Logger log = Logger.getLogger(ArticyFlowPlayer.class.getName());
        final List<String> warnings = new ArrayList<>();
        Handler h = new Handler() {
            @Override public void publish(LogRecord rec) {
                if (rec.getLevel() == Level.WARNING) warnings.add(rec.getMessage());
            }
            @Override public void flush() {}
            @Override public void close() {}
        };
        log.addHandler(h);
        try {
            p.startOn(nodes[0]);
        } finally {
            log.removeHandler(h);
        }

        boolean fired = false;
        for (String w : warnings) {
            if (w != null && w.contains("MaxExploreSteps")) {
                fired = true;
                break;
            }
        }
        assertTrue(fired, "expected MaxExploreSteps warning on dead-end diamond");
    }

    // ------------------------------------------------------------------
    // 11. ObjectPropertyShadow overlay + mutatedProperties cleanliness
    // ------------------------------------------------------------------

    @Test
    public void objectPropertyShadowOverlayIsNonMutatingAndSupportsNullAndNestedSavepoints() {
        ObjectPropertyShadow shadow = new ObjectPropertyShadow();
        Entity entity = new Entity();
        entity.setId(0x99L);
        entity.setDisplayName("orig");

        // Legacy record must restore mutatedProperties cleanliness.
        int m0 = shadow.mark();
        shadow.record(entity, "DisplayName");
        entity.setProperty("DisplayName", "temp");
        assertTrue(entity.hasMutatedProperties());
        shadow.rollbackTo(m0);
        assertEquals("orig", entity.getProperty("DisplayName"));
        assertFalse(entity.hasMutatedProperties(),
                "rollback must restore mutatedProperties to unmutated state");

        // Overlay must never mutate the live entity or its mutatedProperties.
        shadow.setOverlay(entity, "DisplayName", "overlay1");
        assertEquals("orig", entity.getProperty("DisplayName"));
        assertFalse(entity.hasMutatedProperties());
        assertTrue(shadow.hasOverlay(entity, "DisplayName"));
        assertEquals("overlay1", shadow.getOverlay(entity, "DisplayName"));
        assertEquals("overlay1", shadow.getProperty(entity, "DisplayName"));

        int m1 = shadow.mark();
        shadow.setOverlay(entity, "DisplayName", null);
        assertTrue(shadow.hasOverlay(entity, "DisplayName"));
        assertNull(shadow.getOverlay(entity, "DisplayName"));
        assertNull(shadow.getProperty(entity, "DisplayName"));

        shadow.rollbackTo(m1);
        assertEquals("overlay1", shadow.getProperty(entity, "DisplayName"));

        shadow.rollbackAll();
        assertFalse(shadow.hasOverlay(entity, "DisplayName"));
        assertEquals("orig", shadow.getProperty(entity, "DisplayName"));
    }

    // ------------------------------------------------------------------
    // 12. applyObjectState() reverts live mutations & clears stale clones
    // ------------------------------------------------------------------

    @Test
    public void applyObjectStateRevertsLiveMutationsAndClearsStaleClones() {
        ArticyDatabase db = new ArticyDatabase();
        Entity e = new Entity();
        e.setId(0x50L);
        e.setDisplayName("authored");
        db.registerObject(e);

        List<ArticySaveState.ObjectStateEntry> saved = db.collectObjectState();
        assertTrue(saved.isEmpty());

        e.setProperty("DisplayName", "dirty");
        ArticyObject clone = db.cloneFrom(0x50L, 1);
        assertNotNull(clone);
        assertTrue(db.hasClone(0x50L, 1));

        db.applyObjectState(saved);
        assertEquals("authored", e.getProperty("DisplayName"),
                "applyObjectState must revert live base mutations");
        assertFalse(e.hasMutatedProperties());
        assertFalse(db.hasClone(0x50L, 1), "applyObjectState must clear stale clones");
    }

    // ------------------------------------------------------------------
    // 13. Unsigned 64-bit node ID & -1L restore via ArticySession.load()
    // ------------------------------------------------------------------

    @Test
    public void sessionLoadHandlesUnsignedHighBitNodeIdAndClearCursor(@TempDir Path tmp) throws IOException {
        File dir = tmp.toFile();
        long highId = Long.parseUnsignedLong("8000000000000010", 16); // negative signed long
        long highIn = Long.parseUnsignedLong("8000000000000011", 16);
        long highOut = Long.parseUnsignedLong("8000000000000012", 16);

        write(new File(dir, "package_1_objects.json"),
                "{\"Objects\":[{\"Type\":\"DialogueFragment\",\"Properties\":{"
                        + "\"Id\":\"0x8000000000000010\",\"TechnicalName\":\"HIGH_NODE\",\"Text\":\"hi\","
                        + "\"InputPins\":[{\"Id\":\"0x8000000000000011\",\"Text\":\"\"}],"
                        + "\"OutputPins\":[{\"Id\":\"0x8000000000000012\",\"Text\":\"\"}]}}]}");
        write(new File(dir, "manifest.json"),
                "{\"Packages\":[{\"Files\":{\"Objects\":{\"FileName\":\"package_1_objects.json\"}}}],"
                        + "\"GlobalVariables\":{\"FileName\":\"global_variables.json\"},"
                        + "\"Hierarchy\":{\"FileName\":\"hierarchy.json\"}}");
        write(new File(dir, "global_variables.json"), "{\"GlobalVariables\":[]}");
        write(new File(dir, "hierarchy.json"),
                "{\"Hierarchy\":{\"Id\":\"0x1\",\"Type\":\"Project\",\"Children\":[]}}");

        ArticySession session = ArticySession.fromDirectory(dir.getAbsolutePath(), new Provider());
        Recorder rec = new Recorder();
        ArticyFlowPlayer player = new ArticyFlowPlayer(session.getDatabase(),
                session.getVariableManager(), session.getEngine(), null, rec);
        session.setFlowPlayer(player);

        // Save with cleared cursor (-1L) and verify load clears a live cursor.
        ArticySaveState emptySave = session.save();
        assertEquals(-1L, emptySave.getCurrentNodeId());

        player.startOn(highId);
        assertEquals(highId, player.getCurrentPausedObjectId());
        assertTrue(player.getCurrentPausedObjectId() < 0L);

        ArticySaveState highSave = session.save();
        session.load(emptySave);
        assertEquals(-1L, player.getCurrentPausedObjectId(), "loading -1L must clear live cursor");

        session.load(highSave);
        assertEquals(highId, player.getCurrentPausedObjectId(),
                "loading unsigned 64-bit node id (negative signed long) must restore cursor");
    }

    // ------------------------------------------------------------------
    // 14. Branch.getPath() unmodifiable, stale branch rejected, missing restore clears
    // ------------------------------------------------------------------

    @Test
    public void branchPathUnmodifiableStaleRejectedAndMissingRestoreClears() {
        Graph g = new Graph();
        DialogueFragment start = g.add(new DialogueFragment(), 0x10L, "START");
        g.addIn(start, 0x11L, "");
        Pin sOut = g.addOut(start, 0x12L, "");
        DialogueFragment next = g.add(new DialogueFragment(), 0x20L, "NEXT");
        Pin nIn = g.addIn(next, 0x21L, "");
        g.addOut(next, 0x22L, "");
        g.connect(sOut, next, nIn);

        ArticyFlowPlayer p = g.player();
        p.startOn(start);
        Branch first = g.rec.branches.get(0);
        assertThrows(UnsupportedOperationException.class, () -> first.getPath().clear());

        p.recalculateBranches(); // refreshes lastAllBranches with new Branch instance
        p.advance(first); // stale!
        assertEquals("START", p.getCurrentPausedObject().getTechnicalName(),
                "stale branch must not advance");

        p.restoreState(0xDEADL);
        assertNull(p.getCurrentPausedObject(), "restoreState with missing id must clear cursor");
        assertNull(p.getCurrentSpeaker());
        assertTrue(p.getAllBranches().isEmpty());
    }

    private void write(File f, String content) throws IOException {
        try (PrintWriter w = new PrintWriter(f, "UTF-8")) {
            w.print(content);
        }
    }
}
