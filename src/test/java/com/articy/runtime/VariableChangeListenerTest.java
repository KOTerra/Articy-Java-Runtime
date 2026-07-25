package com.articy.runtime;

import com.articy.runtime.core.ArticyFlowPlayer;
import com.articy.runtime.core.ArticySession;
import com.articy.runtime.core.IArticyFlowPlayerCallbacks;
import com.articy.runtime.model.Branch;
import com.articy.runtime.model.FlowObject;
import com.articy.runtime.logic.ArticyVariableManager;
import com.articy.runtime.logic.IScriptMethodProvider;
import com.articy.runtime.logic.IVariableChangeListener;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Tests for global-variable change notifications on {@link ArticyVariableManager}.
 *
 * <p>Mirrors the semantics of the official runtimes: notifications fire only for committed writes
 * that actually change a value, and never for speculative writes made in a shadow state during branch
 * forecasting (Unreal's {@code storeLevel == 0} guard).
 */
public class VariableChangeListenerTest {

    private static final String MANIC = "exports/Articy-ManicManfred-Export-json";

    /** Records every change it is told about. */
    private static final class RecordingListener implements IVariableChangeListener {
        final List<String> events = new ArrayList<>();
        String lastSet, lastVar;
        Object lastOld, lastNew;
        int restoreCount = 0;

        @Override
        public void onVariableChanged(String set, String variable, Object oldValue, Object newValue) {
            lastSet = set;
            lastVar = variable;
            lastOld = oldValue;
            lastNew = newValue;
            events.add(set + "." + variable + ":" + oldValue + "->" + newValue);
        }

        @Override
        public void onStateRestored(ArticyVariableManager manager) {
            restoreCount++;
        }
    }

    private static ArticyVariableManager freshManager() {
        ArticyVariableManager vm = new ArticyVariableManager();
        vm.declareVariable("GameState", "level", "Integer", 0);
        vm.declareVariable("GameState", "name", "String", "");
        vm.declareVariable("GameState", "flag", "Boolean", false);
        return vm;
    }

    // ------------------------------------------------------------------
    // Global listener basics
    // ------------------------------------------------------------------

    @Test
    public void globalListenerFiresWithSetNameOldAndNewValue() {
        ArticyVariableManager vm = freshManager();
        RecordingListener l = new RecordingListener();
        vm.addVariableChangeListener(l);

        vm.setVariable("GameState", "level", 5);

        assertEquals(1, l.events.size(), "one change should have fired");
        assertEquals("GameState", l.lastSet);
        assertEquals("level", l.lastVar);
        assertEquals(0, l.lastOld, "old value should be the declared default");
        assertEquals(5, l.lastNew, "new value should be the written value");
    }

    @Test
    public void globalListenerFiresForAnyVariable() {
        ArticyVariableManager vm = freshManager();
        RecordingListener l = new RecordingListener();
        vm.addVariableChangeListener(l);

        vm.setVariable("GameState", "level", 1);
        vm.setVariable("GameState", "name", "hero");
        vm.setVariable("GameState", "flag", true);

        assertEquals(3, l.events.size());
    }

    // ------------------------------------------------------------------
    // Targeted listeners
    // ------------------------------------------------------------------

    @Test
    public void targetedListenerFiresOnlyForItsOwnVariable() {
        ArticyVariableManager vm = freshManager();
        RecordingListener onLevel = new RecordingListener();
        vm.addVariableChangeListener("GameState", "level", onLevel);

        vm.setVariable("GameState", "name", "ignored");
        assertEquals(0, onLevel.events.size(), "must not fire for a different variable");

        vm.setVariable("GameState", "level", 9);
        assertEquals(1, onLevel.events.size(), "must fire for its own variable");
        assertEquals(9, onLevel.lastNew);
    }

    @Test
    public void targetedListenerSupportsUnityStyleDottedKey() {
        ArticyVariableManager vm = freshManager();
        RecordingListener l = new RecordingListener();
        vm.addVariableChangeListener("GameState.level", l);

        vm.setVariable("GameState", "name", "x");
        assertEquals(0, l.events.size());

        vm.setVariable("GameState", "level", 3);
        assertEquals(1, l.events.size());
        assertEquals(3, l.lastNew);
    }

    // ------------------------------------------------------------------
    // No-op writes
    // ------------------------------------------------------------------

    @Test
    public void noOpWriteDoesNotFire() {
        ArticyVariableManager vm = freshManager();
        vm.setVariable("GameState", "level", 7);

        RecordingListener l = new RecordingListener();
        vm.addVariableChangeListener(l);

        vm.setVariable("GameState", "level", 7); // same value
        assertEquals(0, l.events.size(), "writing the same value must not notify");

        vm.setVariable("GameState", "level", 8); // actual change
        assertEquals(1, l.events.size());
    }

    // ------------------------------------------------------------------
    // THE key test: shadow-state writes are silent
    // ------------------------------------------------------------------

    @Test
    public void writesInsideShadowStateDoNotFireOnParentListeners() {
        ArticyVariableManager vm = freshManager();
        RecordingListener l = new RecordingListener();
        vm.addVariableChangeListener(l);
        RecordingListener targeted = new RecordingListener();
        vm.addVariableChangeListener("GameState", "level", targeted);

        ArticyVariableManager shadow = vm.createShadowState();
        assertTrue(shadow.isInShadowState(), "createShadowState must produce a shadow manager");

        // Speculative writes into the shadow — as branch forecasting would do.
        shadow.setVariable("GameState", "level", 42);
        shadow.setVariable("GameState", "name", "speculative");
        shadow.setVariable("GameState", "flag", true);

        assertEquals(0, l.events.size(), "shadow writes must never reach the parent's global listener");
        assertEquals(0, targeted.events.size(), "shadow writes must never reach targeted listeners");

        // Parent is untouched by the shadow's writes.
        assertEquals(0, vm.getVariable("GameState", "level"));

        // And the shadow itself does not fire even for a listener registered directly on it
        // (a shadow is never a live store), and it did not inherit the parent's listeners.
        RecordingListener onShadow = new RecordingListener();
        shadow.addVariableChangeListener(onShadow);
        shadow.setVariable("GameState", "level", 99);
        assertEquals(0, onShadow.events.size(), "a shadow manager must never fire notifications");

        // A real committed write on the parent still fires normally.
        vm.setVariable("GameState", "level", 1);
        assertEquals(1, l.events.size());
    }

    // ------------------------------------------------------------------
    // Removal
    // ------------------------------------------------------------------

    @Test
    public void removingListenerStopsNotifications() {
        ArticyVariableManager vm = freshManager();
        RecordingListener global = new RecordingListener();
        RecordingListener targeted = new RecordingListener();
        vm.addVariableChangeListener(global);
        vm.addVariableChangeListener("GameState", "level", targeted);

        vm.setVariable("GameState", "level", 1);
        assertEquals(1, global.events.size());
        assertEquals(1, targeted.events.size());

        assertTrue(vm.removeVariableChangeListener(global));
        assertTrue(vm.removeVariableChangeListener("GameState", "level", targeted));

        vm.setVariable("GameState", "level", 2);
        assertEquals(1, global.events.size(), "removed global listener must not fire again");
        assertEquals(1, targeted.events.size(), "removed targeted listener must not fire again");
    }

    // ------------------------------------------------------------------
    // Throwing listener must not break variable setting
    // ------------------------------------------------------------------

    @Test
    public void throwingListenerDoesNotBreakVariableSetting() {
        ArticyVariableManager vm = freshManager();
        AtomicInteger goodCalls = new AtomicInteger();

        vm.addVariableChangeListener((set, var, oldV, newV) -> {
            throw new RuntimeException("boom");
        });
        vm.addVariableChangeListener((set, var, oldV, newV) -> goodCalls.incrementAndGet());

        assertDoesNotThrow(() -> vm.setVariable("GameState", "level", 5));
        assertEquals(5, vm.getVariable("GameState", "level"),
                "the write must still commit despite a throwing listener");
        assertEquals(1, goodCalls.get(),
                "a throwing listener must not prevent other listeners from running");
    }

    // ------------------------------------------------------------------
    // restoreState notification policy
    // ------------------------------------------------------------------

    @Test
    public void restoreStateFiresSingleRefreshHookNotPerVariableEvents() {
        ArticyVariableManager vm = freshManager();
        RecordingListener l = new RecordingListener();
        vm.addVariableChangeListener(l);

        Map<String, Map<String, Object>> snapshot = new HashMap<>();
        Map<String, Object> gs = new HashMap<>();
        gs.put("level", 10);
        gs.put("name", "loaded");
        gs.put("flag", true);
        snapshot.put("GameState", gs);

        vm.restoreState(snapshot);

        assertEquals(0, l.events.size(),
                "restoreState must not emit per-variable change events");
        assertEquals(1, l.restoreCount,
                "restoreState must emit a single onStateRestored refresh hook");
    }

    @Test
    public void dirtyFlagBehaviourIsUnchanged() {
        ArticyVariableManager vm = freshManager();
        assertFalse(vm.isDirty());
        vm.setVariable("GameState", "level", 1);
        assertTrue(vm.isDirty());
        vm.clearDirty();
        assertFalse(vm.isDirty());
    }

    // ------------------------------------------------------------------
    // End-to-end: only committed branch writes reach listeners
    // ------------------------------------------------------------------

    static final class Prov implements IScriptMethodProvider {
        private ArticyVariableManager ctx;
        @Override public Object invokeCustomMethod(String name, Object... args) { return null; }
        @Override public void setVariableContext(ArticyVariableManager vars) { this.ctx = vars; }
        @Override public boolean isShadowState() { return ctx != null && ctx.isInShadowState(); }
    }

    static final class Recorder implements IArticyFlowPlayerCallbacks {
        FlowObject paused;
        List<Branch> branches = new ArrayList<>();
        @Override public void onFlowPlayerPaused(FlowObject object) { paused = object; }
        @Override public void onBranchesUpdated(List<Branch> b) { branches = new ArrayList<>(b); }
    }

    /**
     * Drives a real ManicManfred playthrough. Branch forecasting evaluates instructions in shadow
     * clones; only the branch we {@code advance()} into is committed to the live variable manager.
     *
     * <p>Assertion: every value the listener was ever notified about must equal the value actually
     * committed to the live manager. If speculative (shadow) writes leaked to the listener, it would
     * have observed values that were never committed — this catches that.
     */
    @Test
    public void endToEndListenerSeesOnlyCommittedBranchWrites() throws IOException {
        java.io.File dir = new java.io.File(MANIC);
        org.junit.jupiter.api.Assumptions.assumeTrue(dir.isDirectory(),
                "ManicManfred export missing — skipping end-to-end test");

        ArticySession session = ArticySession.fromDirectory(MANIC, new Prov());
        ArticyVariableManager vm = session.getVariableManager();

        // Record the last value the listener was told for each variable, plus every write.
        Map<String, Object> lastNotified = new ConcurrentHashMap<>();
        List<Object[]> allNotifications = new ArrayList<>();
        vm.addVariableChangeListener((set, var, oldV, newV) -> {
            lastNotified.put(set + "." + var, newV == null ? "__null__" : newV);
            allNotifications.add(new Object[]{set + "." + var, oldV, newV});
        });

        Recorder r = new Recorder();
        ArticyFlowPlayer player =
                new ArticyFlowPlayer(session.getDatabase(), vm, session.getEngine(), new Prov(), r);

        final long DLG_THERAPIST = 0x01000001000002AAL;
        player.startOn(DLG_THERAPIST);

        // Walk the graph deterministically, committing one branch per step.
        Set<String> visitedStates = new LinkedHashSet<>();
        Set<Long> visitedNodes = new LinkedHashSet<>();
        for (int step = 0; step < 120 && r.paused != null; step++) {
            visitedNodes.add(r.paused.getId());
            if (r.branches.isEmpty()) {
                break;
            }
            List<String> names = new ArrayList<>();
            for (Branch b : r.branches) {
                names.add(b.getTargetNode().getTechnicalName());
            }
            String state = r.paused.getId() + "#" + new java.util.TreeSet<>(names);
            if (!visitedStates.add(state)) {
                break;
            }
            Branch next = r.branches.get(0);
            for (Branch b : r.branches) {
                if (!visitedNodes.contains(b.getTargetNode().getId())) {
                    next = b;
                    break;
                }
            }
            player.advance(next);
        }

        // Core invariant: every value the listener observed must match the live committed state.
        // A shadow (explored-but-untaken) write would have surfaced a value that is NOT in the
        // committed manager, breaking this equality.
        for (Map.Entry<String, Object> e : lastNotified.entrySet()) {
            int dot = e.getKey().indexOf('.');
            String set = e.getKey().substring(0, dot);
            String var = e.getKey().substring(dot + 1);
            Object committed = vm.getVariable(set, var);
            Object committedKey = committed == null ? "__null__" : committed;
            assertEquals(committedKey, e.getValue(),
                    "listener observed a value for " + e.getKey()
                            + " that does not match the committed state — a shadow write leaked");
        }

        // Sanity: none of the notifications were no-ops (old == new).
        for (Object[] n : allNotifications) {
            assertNotEquals(n[1], n[2],
                    "a no-op change was notified for " + n[0]);
        }
    }
}
