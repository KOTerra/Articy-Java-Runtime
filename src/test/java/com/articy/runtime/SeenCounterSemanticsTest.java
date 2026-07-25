package com.articy.runtime;

import com.articy.runtime.core.*;
import com.articy.runtime.logic.*;
import com.articy.runtime.model.*;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Semantics of seen counters and the sticky speaker as flow is played, exercised end-to-end through
 * {@link ArticyFlowPlayer} over the hand-written {@code src/test/resources/seencount} export.
 *
 * <p>Covers the three conformance fixes:
 * <ol>
 *   <li><b>Seen counters accrue for every node on the played path</b> (not just pause targets), so a
 *       pass-through {@code Condition} using {@code once()} correctly turns false on the second pass
 *       (matching the official Unreal/JS runtimes, which increment the counter for every node in a
 *       committed branch path).</li>
 *   <li><b>Shadow isolation of seen-counter writes</b>: {@code setSeenCounter}/{@code
 *       resetAllSeenCounters} on a branch that is only explored (never advanced) must not touch the
 *       master store.</li>
 *   <li><b>Sticky speaker</b>: {@code speaker} persists onto following non-dialogue nodes and does
 *       not leak out of a discarded exploration.</li>
 * </ol>
 */
public class SeenCounterSemanticsTest {

    private static final String SEENCOUNT = "src/test/resources/seencount";

    // Flow ONE — once()/pass-through counting.
    private static final long ROOM = 0x100L, GATE_ONCE = 0x110L, FIRST = 0x120L, AGAIN = 0x130L;
    // Flow TWO — shadow isolation.
    private static final long START2 = 0x300L, GOOD_END = 0x310L, EVIL_END = 0x330L, MARK = 0x340L;
    // Flow THREE — sticky speaker.
    private static final long SP_START = 0x400L, SP_HUB = 0x410L, SP_OTHER = 0x430L;
    private static final long CHR_A = 0x200L, CHR_B = 0x210L;

    static class Provider implements IScriptMethodProvider {
        private ArticyVariableManager ctx;
        @Override public Object invokeCustomMethod(String name, Object... args) { return null; }
        @Override public void setVariableContext(ArticyVariableManager vars) { this.ctx = vars; }
        @Override public boolean isShadowState() { return ctx != null && ctx.isInShadowState(); }
    }

    static class Recorder implements IArticyFlowPlayerCallbacks {
        FlowObject paused;
        List<Branch> branches = new ArrayList<>();
        @Override public void onFlowPlayerPaused(FlowObject object) { paused = object; }
        @Override public void onBranchesUpdated(List<Branch> b) { branches = new ArrayList<>(b); }
    }

    private static class Loaded {
        ArticyDatabase db;
        ArticyVariableManager vm;
        ExpressoEngine engine;
        Provider provider;
    }

    private Loaded load() throws IOException {
        Loaded l = new Loaded();
        l.provider = new Provider();
        l.db = ArticyRuntime.initialize(SEENCOUNT, l.provider);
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
    // BUG 1 — every node on the played path is counted.
    // ------------------------------------------------------------------

    @Test
    public void passThroughNodesAccrueSeenCounters() throws IOException {
        Loaded l = load();
        SeenCounterStore seen = l.db.getSeenCounters();
        Recorder r = new Recorder();
        ArticyFlowPlayer p = player(l, r);

        p.startOn(ROOM);
        assertEquals(ROOM, r.paused.getId());
        assertEquals(1, seen.get(ROOM), "the committed start node is counted");
        assertEquals(0, seen.get(GATE_ONCE), "forecasting must not increment the pass-through condition");
        assertEquals(java.util.Collections.singletonList("FIRST"), names(r.branches),
                "once() is still true on the first visit, so the GATE routes to FIRST");

        // First traversal of the pass-through GATE condition.
        p.advance(byName(r.branches, "FIRST"));
        assertEquals(FIRST, r.paused.getId());
        assertEquals(1, seen.get(GATE_ONCE), "the pass-through condition is counted on the played path");
        assertEquals(1, seen.get(FIRST), "the target is counted exactly once (no double count)");

        // Second traversal of the same pass-through GATE condition (FIRST loops back through it).
        p.advance(byName(r.branches, "AGAIN"));
        assertEquals(AGAIN, r.paused.getId());
        assertEquals(2, seen.get(GATE_ONCE), "traversing the pass-through node twice yields a count of 2");
        assertEquals(1, seen.get(AGAIN));
    }

    @Test
    public void onceOnPassThroughConditionBecomesFalseOnSecondPass() throws IOException {
        Loaded l = load();
        Recorder r = new Recorder();
        ArticyFlowPlayer p = player(l, r);

        p.startOn(ROOM);
        // once() == true on the first pass through GATE → routes to FIRST.
        assertEquals(java.util.Collections.singletonList("FIRST"), names(r.branches));

        p.advance(byName(r.branches, "FIRST"));
        // FIRST loops back through GATE; once() is now false because GATE has been seen → routes to AGAIN.
        assertEquals(java.util.Collections.singletonList("AGAIN"), names(r.branches),
                "once() on the pass-through condition must flip to false on the second pass");
    }

    // ------------------------------------------------------------------
    // BUG 2 — shadow isolation of seen-counter writes during exploration.
    // ------------------------------------------------------------------

    @Test
    public void exploredButNotTakenBranchDoesNotMutateMasterSeenCounters() throws IOException {
        Loaded l = load();
        SeenCounterStore seen = l.db.getSeenCounters();
        Recorder r = new Recorder();
        ArticyFlowPlayer p = player(l, r);

        // A sentinel master value that a stray resetAllSeenCounters() would wipe.
        seen.set(GOOD_END, 7);
        assertEquals(0, seen.get(MARK));

        // Pausing on START2 forecasts BOTH options; the INS_EVIL option calls setSeenCounter(MARK,5)
        // and resetAllSeenCounters() — but only on a branch that is explored, never advanced.
        p.startOn(START2);
        assertTrue(names(r.branches).contains("GOOD_END"));
        assertTrue(names(r.branches).contains("EVIL_END"),
                "the explored path through INS_EVIL must be reachable for the test to mean anything");

        assertEquals(0, seen.get(MARK),
                "setSeenCounter() on a merely-explored branch must not reach the master store");
        assertEquals(7, seen.get(GOOD_END),
                "resetAllSeenCounters() on a merely-explored branch must not wipe the master store");
        assertEquals(1, seen.get(START2), "the committed node is still counted against master");
    }

    @Test
    public void advancingTheWriteBranchDoesReachMaster() throws IOException {
        Loaded l = load();
        SeenCounterStore seen = l.db.getSeenCounters();
        Recorder r = new Recorder();
        ArticyFlowPlayer p = player(l, r);

        // A sentinel that survives exploration (see the previous test) but must be wiped on commit.
        seen.set(GOOD_END, 7);

        p.startOn(START2);
        // Now actually commit the branch whose transparent Instruction rewrites seen counters:
        // setSeenCounter(MARK,5) then resetAllSeenCounters(), executed against master this time.
        p.advance(byName(r.branches, "EVIL_END"));
        assertEquals(EVIL_END, r.paused.getId());
        assertEquals(0, seen.get(GOOD_END),
                "resetAllSeenCounters() on a committed branch DOES reach master (sentinel wiped)");
        // MARK was set to 5 and then cleared by the following reset, so it ends at 0 — but EVIL_END,
        // counted after the reset, proves the committed path still accrues its own visit.
        assertEquals(1, seen.get(EVIL_END), "the committed target is counted after the reset");
    }

    // ------------------------------------------------------------------
    // BUG 1 — restoreState stays side-effect free.
    // ------------------------------------------------------------------

    @Test
    public void restoreStateIncrementsNothing() throws IOException {
        Loaded l = load();
        SeenCounterStore seen = l.db.getSeenCounters();
        Recorder r = new Recorder();
        ArticyFlowPlayer p = player(l, r);

        p.startOn(ROOM);
        p.advance(byName(r.branches, "FIRST"));
        Map<Long, Integer> before = new HashMap<>(seen.snapshot());
        assertFalse(before.isEmpty(), "the walk should have accrued some counters to protect");

        p.restoreState(FIRST);
        assertEquals(before, seen.snapshot(), "restoreState must not touch seen counters");
        p.restoreState(ROOM);
        assertEquals(before, seen.snapshot(), "restoreState must not touch seen counters");
        p.restoreState(GATE_ONCE);
        assertEquals(before, seen.snapshot(), "restoreState must not touch seen counters");
    }

    // ------------------------------------------------------------------
    // BUG 3 — sticky speaker.
    // ------------------------------------------------------------------

    @Test
    public void speakerPersistsOntoFollowingNonDialogueNode() throws IOException {
        Loaded l = load();
        Recorder r = new Recorder();
        ArticyFlowPlayer p = player(l, r);
        // Pause on the Hub so we can observe the speaker while sitting on a non-dialogue node.
        p.addPauseOnType(Hub.class);

        p.startOn(SP_START);
        assertNotNull(p.getCurrentSpeaker());
        assertEquals(CHR_A, p.getCurrentSpeaker().getId());

        p.advance(byName(r.branches, "SP_HUB"));
        assertEquals(SP_HUB, r.paused.getId());
        assertNotNull(p.getCurrentSpeaker(),
                "speaker must persist onto the Hub, which carries no speaker of its own");
        assertEquals(CHR_A, p.getCurrentSpeaker().getId());
    }

    @Test
    public void speakerDoesNotLeakOutOfDiscardedExploration() throws IOException {
        Loaded l = load();
        Recorder r = new Recorder();
        ArticyFlowPlayer p = player(l, r);

        p.startOn(SP_START);
        // Exploration forecast the SP_OTHER branch, whose fragment speaks as CHR_B, but that branch
        // was never taken: the master sticky speaker must remain CHR_A.
        assertEquals(CHR_A, p.getCurrentSpeaker().getId(),
                "a speaker picked up on an explored-but-not-taken branch must not leak into master");

        // Committing to SP_OTHER, by contrast, must update the master speaker to CHR_B.
        p.advance(byName(r.branches, "SP_OTHER"));
        assertEquals(SP_OTHER, r.paused.getId());
        assertEquals(CHR_B, p.getCurrentSpeaker().getId());
    }
}
