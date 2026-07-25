package com.articy.runtime;

import com.articy.runtime.core.*;
import com.articy.runtime.logic.*;
import com.articy.runtime.model.*;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Flow-traversal regression tests for {@link ArticyFlowPlayer}, covering sibling shadow isolation,
 * invalid-branch retention, branch ordering, diamond convergence, cycle/ExploreLimit safety, seen
 * counters, fallback re-exploration, and playability of the Manic Manfred therapist dialogue.
 */
public class FlowPlayerTest {

    // Synthetic export node ids (see src/test/resources/synth).
    private static final long START_A = 0x10L, INS_SETS_FLAG = 0x20L, SHOULD_BE_HIDDEN = 0x30L, AFTER_INSTR = 0x40L;
    private static final long START_B = 0x50L, END_1 = 0x90L, END_2 = 0xa0L;
    private static final long START_C = 0xb0L;
    private static final long START_D = 0xe0L, END_D = 0xf0L;

    private static final String SYNTH = "src/test/resources/synth";
    private static final String ORDER = "src/test/resources/floworder";
    private static final String LOOP = "src/test/resources/flowloop";
    private static final String MANIC = "exports/Articy-ManicManfred-Export-json";

    // ------------------------------------------------------------------
    // Test scaffolding
    // ------------------------------------------------------------------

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
        @Override public void onFlowPlayerPaused(FlowObject object) { paused = object; pauseCount++; }
        @Override public void onBranchesUpdated(List<Branch> b) { branches = new ArrayList<>(b); }
    }

    private static class Loaded {
        ArticyDatabase db;
        ArticyVariableManager vm;
        ExpressoEngine engine;
        Provider provider;
    }

    private Loaded load(String dir) throws IOException {
        Loaded l = new Loaded();
        l.provider = new Provider();
        l.db = ArticyRuntime.initialize(dir, l.provider);
        l.vm = ArticyRuntime.getVariableManager();
        l.engine = ArticyRuntime.getEngine();
        return l;
    }

    private ArticyFlowPlayer player(Loaded l, Recorder r) {
        return new ArticyFlowPlayer(l.db, l.vm, l.engine, l.provider, r);
    }

    private List<String> names(List<Branch> branches) {
        List<String> out = new ArrayList<>();
        for (Branch b : branches) out.add(b.getTargetNode().getTechnicalName());
        return out;
    }

    private Branch byName(List<Branch> branches, String name) {
        for (Branch b : branches) {
            if (name.equals(b.getTargetNode().getTechnicalName())) return b;
        }
        return null;
    }

    // ------------------------------------------------------------------
    // 1. Sibling shadow isolation
    // ------------------------------------------------------------------

    @Test
    public void siblingBranchesAreShadowIsolated() throws IOException {
        Loaded l = load(SYNTH);
        l.vm.setVariable("GS", "flag", false);
        Recorder r = new Recorder();
        player(l, r).startOn(START_A);

        assertEquals("START_A", r.paused.getTechnicalName());
        // Branch A's instruction (GS.flag=true) must NOT leak into sibling branch B's condition.
        assertTrue(names(r.branches).contains("AFTER_INSTR"));
        assertFalse(names(r.branches).contains("SHOULD_BE_HIDDEN"),
                "sibling shadow leaked: SHOULD_BE_HIDDEN became visible");
    }

    @Test
    public void forecastingNeverMutatesMasterState() throws IOException {
        Loaded l = load(SYNTH);
        l.vm.setVariable("GS", "flag", false);
        l.vm.setVariable("GS", "n", 0);
        Recorder r = new Recorder();
        ArticyFlowPlayer p = player(l, r);

        p.startOn(START_D); // output pin carries "GS.n += 1;"
        assertEquals(false, l.vm.getVariable("GS", "flag"));
        assertEquals(0, l.vm.getVariable("GS", "n"), "forecast mutated master state");

        // Committing the branch applies the output-pin instruction exactly once.
        p.advance(byName(r.branches, "END_D"));
        assertEquals(1, l.vm.getVariable("GS", "n"));
    }

    // ------------------------------------------------------------------
    // 2. Invalid branch retention
    // ------------------------------------------------------------------

    @Test
    public void invalidBranchesFilteredByDefault() throws IOException {
        Loaded l = load(SYNTH);
        l.vm.setVariable("GS", "flag", false);
        Recorder r = new Recorder();
        ArticyFlowPlayer p = player(l, r);
        p.startOn(START_A);

        assertFalse(names(r.branches).contains("SHOULD_BE_HIDDEN"));
        // getAllBranches always exposes the unfiltered list.
        Branch hidden = byName(p.getAllBranches(), "SHOULD_BE_HIDDEN");
        assertNotNull(hidden);
        assertFalse(hidden.isValid());
    }

    @Test
    public void invalidBranchesKeptWhenEnabled() throws IOException {
        Loaded l = load(SYNTH);
        l.vm.setVariable("GS", "flag", false);
        Recorder r = new Recorder();
        ArticyFlowPlayer p = player(l, r);
        p.setKeepInvalidBranches(true);
        p.startOn(START_A);

        Branch hidden = byName(r.branches, "SHOULD_BE_HIDDEN");
        assertNotNull(hidden, "invalid branch should be present when keepInvalidBranches=true");
        assertFalse(hidden.isValid());
        assertTrue(byName(r.branches, "AFTER_INSTR").isValid());
    }

    // ------------------------------------------------------------------
    // 3. Branch ordering
    // ------------------------------------------------------------------

    @Test
    public void branchesOrderedByTargetPosition() throws IOException {
        Loaded l = load(ORDER);
        Recorder r = new Recorder();
        player(l, r).startOn(0x10L);

        // JSON order is RIGHT(300), LEFT(100), MIDDLE(200); expect sort by X: LEFT, MIDDLE, RIGHT.
        assertEquals(java.util.Arrays.asList("LEFT", "MIDDLE", "RIGHT"), names(r.branches));
        for (int i = 0; i < r.branches.size(); i++) {
            assertEquals(i, r.branches.get(i).getIndex());
        }
    }

    // ------------------------------------------------------------------
    // 4. Diamond convergence
    // ------------------------------------------------------------------

    @Test
    public void diamondConvergencePreservesBothPaths() throws IOException {
        Loaded l = load(SYNTH);
        Recorder r = new Recorder();
        player(l, r).startOn(START_B);

        List<String> n = names(r.branches);
        // Two conditions both reconverge on the hub, then two ends: both ends reachable via both.
        assertTrue(n.contains("END_1"));
        assertTrue(n.contains("END_2"));
        assertEquals(2, java.util.Collections.frequency(n, "END_1"), "END_1 should be reachable via both conditions");
        assertEquals(2, java.util.Collections.frequency(n, "END_2"), "END_2 should be reachable via both conditions");
    }

    // ------------------------------------------------------------------
    // 5. Cycle safety + ExploreLimit
    // ------------------------------------------------------------------

    @Test
    public void genuineLoopTerminatesAndReachesExit() throws IOException {
        Loaded l = load(LOOP);
        Recorder r = new Recorder();
        // Must not StackOverflow; must still find the legitimate exit branch.
        player(l, r).startOn(0x10L);
        assertEquals("START", r.paused.getTechnicalName());
        assertTrue(names(r.branches).contains("END"), "legitimate exit past the loop was dropped");
    }

    @Test
    public void exploreLimitGuardFires() throws IOException {
        Loaded l = load(LOOP);
        Recorder r = new Recorder();
        ArticyFlowPlayer p = player(l, r);
        p.setExploreLimit(1); // too shallow to reach END through the hub chain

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
            p.startOn(0x10L);
        } finally {
            log.removeHandler(h);
        }

        assertFalse(names(r.branches).contains("END"), "ExploreLimit should have cut the descent short");
        boolean fired = false;
        for (String w : warnings) {
            if (w != null && w.contains("ExploreLimit")) { fired = true; break; }
        }
        assertTrue(fired, "expected an ExploreLimit warning");
    }

    // ------------------------------------------------------------------
    // 6. Seen counters
    // ------------------------------------------------------------------

    @Test
    public void seenCountersIncrementOnCommitOnlyOnce() throws IOException {
        Loaded l = load(SYNTH);
        l.vm.setVariable("GS", "flag", false);
        SeenCounterStore seen = l.db.getSeenCounters();
        Recorder r = new Recorder();
        ArticyFlowPlayer p = player(l, r);

        assertEquals(0, seen.get(START_A));
        p.startOn(START_A);
        assertEquals(1, seen.get(START_A), "committed node should be counted once");
        assertEquals(0, seen.get(AFTER_INSTR), "forecasting must not increment seen counters");

        p.advance(byName(r.branches, "AFTER_INSTR"));
        assertEquals(1, seen.get(AFTER_INSTR));
        assertEquals(1, seen.get(START_A), "already-committed node must not be re-counted");
    }

    // ------------------------------------------------------------------
    // 7. fallback()
    // ------------------------------------------------------------------

    @Test
    public void fallbackPresentedWhenNoOtherBranchValid() throws IOException {
        Loaded l = load(SYNTH);
        l.vm.setVariable("GS", "flag", false); // OPT_GATED (flag==true) is invalid
        Recorder r = new Recorder();
        player(l, r).startOn(START_C);

        assertEquals(java.util.Collections.singletonList("OPT_FALLBACK"), names(r.branches));
        assertTrue(byName(r.branches, "OPT_FALLBACK").isFallback());
    }

    @Test
    public void fallbackSuppressedWhenAnotherBranchValid() throws IOException {
        Loaded l = load(SYNTH);
        l.vm.setVariable("GS", "flag", true); // OPT_GATED now valid
        Recorder r = new Recorder();
        ArticyFlowPlayer p = player(l, r);
        p.startOn(START_C);

        assertEquals(java.util.Collections.singletonList("OPT_GATED"), names(r.branches));
        // The fallback option is retained but invalid/suppressed.
        Branch fb = byName(p.getAllBranches(), "OPT_FALLBACK");
        assertNotNull(fb);
        assertFalse(fb.isValid());
    }

    // ------------------------------------------------------------------
    // 8. PauseOn configuration
    // ------------------------------------------------------------------

    @Test
    public void defaultPauseOnIncludesDialogueAndFlowFragment() throws IOException {
        Loaded l = load(SYNTH);
        Set<Class<? extends FlowObject>> pauseOn = player(l, new Recorder()).getPauseOn();
        assertTrue(pauseOn.contains(DialogueFragment.class));
        assertTrue(pauseOn.contains(Dialogue.class));
        assertTrue(pauseOn.contains(FlowFragment.class));
    }

    @Test
    public void oldSingleTypeBehaviourRestorable() throws IOException {
        Loaded l = load(SYNTH);
        ArticyFlowPlayer p = player(l, new Recorder());
        p.setPauseOnDialogueFragmentsOnly();
        Set<Class<? extends FlowObject>> pauseOn = p.getPauseOn();
        assertEquals(1, pauseOn.size());
        assertTrue(pauseOn.contains(DialogueFragment.class));
    }

    // ------------------------------------------------------------------
    // 9. Non-singleton
    // ------------------------------------------------------------------

    @Test
    public void twoPlayersOverOneDatabaseAreIndependent() throws IOException {
        Loaded l = load(SYNTH);
        Recorder r1 = new Recorder();
        Recorder r2 = new Recorder();
        ArticyFlowPlayer p1 = player(l, r1);
        ArticyFlowPlayer p2 = player(l, r2);

        p1.startOn(START_A);
        p2.startOn(START_B);

        assertEquals(START_A, p1.getCurrentPausedObjectId());
        assertEquals(START_B, p2.getCurrentPausedObjectId());
        assertNotEquals(p1.getCurrentPausedObjectId(), p2.getCurrentPausedObjectId());
    }

    // ------------------------------------------------------------------
    // 10. Manic Manfred playability
    // ------------------------------------------------------------------

    @Test
    public void manicManfredTherapistDialogueIsPlayable() throws IOException {
        Loaded l = load(MANIC);
        Recorder r = new Recorder();
        ArticyFlowPlayer p = player(l, r);

        p.startOn(0x01000001000002AAL); // Dlg_TheTherapist
        assertEquals("DFr_Awake", r.paused.getTechnicalName(), "should tunnel into the first fragment");

        Set<String> distinctPaused = new LinkedHashSet<>();
        List<Set<String>> branchSets = new ArrayList<>();
        distinctPaused.add(r.paused.getTechnicalName());

        for (int step = 0; step < 25; step++) {
            if (r.branches.isEmpty()) break; // dialogue exited
            branchSets.add(new LinkedHashSet<>(names(r.branches)));
            p.advance(r.branches.get(0));
            distinctPaused.add(r.paused.getTechnicalName());
        }

        // Previously the therapist looped the identical 3 options forever. Now the flow visits many
        // distinct fragments and the presented options change as we advance.
        assertTrue(distinctPaused.size() >= 6,
                "expected the dialogue to progress through many fragments, got " + distinctPaused);
        boolean branchSetChanged = false;
        for (int i = 1; i < branchSets.size(); i++) {
            if (!branchSets.get(i).equals(branchSets.get(0))) { branchSetChanged = true; break; }
        }
        assertTrue(branchSetChanged, "branch set never changed — dialogue is stuck in a loop");
    }
}
