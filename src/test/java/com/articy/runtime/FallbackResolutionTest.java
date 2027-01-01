package com.articy.runtime;

import com.articy.runtime.core.*;
import com.articy.runtime.logic.*;
import com.articy.runtime.model.*;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Coverage for {@code fallback(branchingPointRef)} — the overload that lets a script ask whether a
 * <em>specific</em> branching point should take its fallback branch, rather than the one currently
 * being explored.
 *
 * <p>Two layers are exercised:
 * <ul>
 *   <li><b>Unit layer</b> — {@link ExpressoBuiltins#fallback(Object)} is driven directly through
 *       {@link ExpressoEngine#evaluateCondition(String, ArticyVariableManager, IScriptMethodProvider, ScriptContext)}
 *       with a hand-built {@link ScriptContext} whose {@link ScriptContext.IFallbackResolver} records
 *       every call. This pins down exactly when the argument is treated as a bare {@code fallback()}
 *       (null/garbage/current branching point) versus answered against another node via the
 *       resolver.</li>
 *   <li><b>Integration layer</b> — a purpose-built export
 *       ({@code src/test/resources/fallbackref}) is played through {@link ArticyFlowPlayer}, whose
 *       real resolver re-explores the referenced node. This covers the cross-node HAS/NO valid
 *       cases, the {@code fallback(ref-to-self)} equivalence, cycle termination, and the guarantee
 *       that re-exploration is side-effect free.</li>
 * </ul>
 *
 * <p>The bare-{@code fallback()} two-pass rule (a fallback branch is only taken when no ordinary
 * branch out of the current node is valid) is <em>not</em> re-tested here; it is already covered by
 * {@code FlowPlayerTest.fallbackPresentedWhenNoOtherBranchValid} /
 * {@code fallbackSuppressedWhenAnotherBranchValid} and
 * {@code RegressionAuditDefectsTest.defect37_*}. The {@code fallback(ref-to-self)} test below builds
 * on that behaviour by proving the referenced-self form reproduces it exactly.
 */
public class FallbackResolutionTest {

    private static final String FALLBACKREF = "src/test/resources/fallbackref";

    // Flow 1 — cross-node HAS/NO valid branch.
    private static final long START_MAIN = 0x10L, OPT_HASVALID = 0x20L, OPT_NOVALID = 0x30L;
    private static final long HAS_VALID = 0x40L, NO_VALID = 0x60L;
    // Flow 2 — fallback(ref-to-self) equivalence with bare fallback().
    private static final long START_SELF = 0x100L, OPT_SELF_GATED = 0x110L, OPT_SELF_FB = 0x120L;
    // Flow 3 — fallback(ref) cycle.
    private static final long START_CYCLE = 0x200L, OPT_CYC = 0x210L;
    // Flow 4 — side-effect freedom of re-exploration.
    private static final long START_SE = 0x300L, OPT_SE = 0x310L;
    private static final long SE_TARGET = 0x330L, SE_GATE = 0x340L, SE_MARK = 0x350L;

    // ------------------------------------------------------------------
    // Scaffolding (mirrors FlowPlayerTest / SeenCounterSemanticsTest).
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

    private Loaded load() throws IOException {
        Loaded l = new Loaded();
        l.provider = new Provider();
        l.db = ArticyRuntime.initialize(FALLBACKREF, l.provider);
        l.vm = ArticyRuntime.getVariableManager();
        l.engine = ArticyRuntime.getEngine();
        l.engine.setLoggingEnabled(false);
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

    /** A resolver that records every branching point it is asked about. */
    static class RecordingResolver implements ScriptContext.IFallbackResolver {
        final List<Long> calls = new ArrayList<>();
        final Set<Long> withValidBranch;
        RecordingResolver(long... valid) {
            this.withValidBranch = new HashSet<>();
            for (long v : valid) this.withValidBranch.add(v);
        }
        @Override public boolean hasValidNonFallbackBranch(ArticyObject branchingPoint) {
            calls.add(branchingPoint.getId());
            return withValidBranch.contains(branchingPoint.getId());
        }
    }

    // ==================================================================
    // UNIT LAYER — ExpressoBuiltins.fallback(Object) via a crafted ScriptContext.
    // ==================================================================

    private ScriptContext ctxOn(Loaded l, long branchingPointId, RecordingResolver resolver,
                                boolean fallbackMode) {
        ArticyObject bp = l.db.getObject(branchingPointId, ArticyObject.class);
        ScriptContext ctx = new ScriptContext(l.db, l.db.getSeenCounters());
        ctx.setSelf(bp);
        ctx.setBranchingPoint(bp);
        ctx.setFallbackResolver(resolver);
        ctx.setFallbackMode(fallbackMode);
        return ctx;
    }

    // Scenario 2 (unit): fallback(self) and fallback(<the current branching point>) are treated as a
    // bare fallback() — the resolver is never consulted and the result equals bare fallback() in both
    // normal and fallback mode.
    @Test
    public void fallbackSelfIsBareAndNeverConsultsResolver() throws IOException {
        Loaded l = load();
        RecordingResolver resolver = new RecordingResolver(HAS_VALID); // would return values if asked

        // Normal mode: bare fallback() == false; fallback(self)/fallback(current bp) match it.
        ScriptContext normal = ctxOn(l, START_MAIN, resolver, false);
        assertFalse(l.engine.evaluateCondition("fallback()", l.vm, l.provider, normal));
        assertFalse(l.engine.evaluateCondition("fallback(self)", l.vm, l.provider, normal),
                "fallback(self) must equal bare fallback() in normal mode");
        assertFalse(l.engine.evaluateCondition("fallback(getObj(\"START_MAIN\"))", l.vm, l.provider, normal),
                "fallback(<current branching point>) must equal bare fallback()");
        assertTrue(normal.isFallbackRequested(), "fallback(self) still marks the branch as a fallback");

        // Fallback mode: bare fallback() == true; the self/current-bp forms match.
        ScriptContext fb = ctxOn(l, START_MAIN, resolver, true);
        assertTrue(l.engine.evaluateCondition("fallback()", l.vm, l.provider, fb));
        assertTrue(l.engine.evaluateCondition("fallback(self)", l.vm, l.provider, fb),
                "fallback(self) must equal bare fallback() in fallback mode");
        assertTrue(l.engine.evaluateCondition("fallback(getObj(\"START_MAIN\"))", l.vm, l.provider, fb));

        assertTrue(resolver.calls.isEmpty(),
                "the resolver must never be consulted when the argument names the current branching point");
    }

    // Scenario 3 & 4 (unit): a DIFFERENT node is answered against that node's resolver result.
    @Test
    public void fallbackDifferentNodeIsAnsweredByResolver() throws IOException {
        Loaded l = load();
        // HAS_VALID reports a valid branch; NO_VALID does not.
        RecordingResolver resolver = new RecordingResolver(HAS_VALID);
        ScriptContext ctx = ctxOn(l, START_MAIN, resolver, false);

        // Node WITH a valid non-fallback branch → fallback does NOT apply → false.
        assertFalse(l.engine.evaluateCondition("fallback(getObj(\"HAS_VALID\"))", l.vm, l.provider, ctx),
                "fallback(node that HAS a valid branch) must be false");
        // Node WITHOUT a valid non-fallback branch → fallback applies → true.
        assertTrue(l.engine.evaluateCondition("fallback(getObj(\"NO_VALID\"))", l.vm, l.provider, ctx),
                "fallback(node that has NO valid branch) must be true");

        assertEquals(java.util.Arrays.asList(HAS_VALID, NO_VALID), resolver.calls,
                "the resolver must be consulted once per distinct referenced node");
    }

    // Scenario 6 (unit): an unresolvable/garbage argument must not throw and behaves like bare
    // fallback() (resolver untouched).
    @Test
    public void fallbackGarbageArgumentDoesNotThrowAndIsBare() throws IOException {
        Loaded l = load();
        RecordingResolver resolver = new RecordingResolver(HAS_VALID);
        ScriptContext normal = ctxOn(l, START_MAIN, resolver, false);

        assertDoesNotThrow(() ->
                l.engine.evaluateCondition("fallback(\"NoSuchObject\")", l.vm, l.provider, normal));
        assertDoesNotThrow(() ->
                l.engine.evaluateCondition("fallback(12345)", l.vm, l.provider, normal));

        // Explicit unknown target returns false (never falls back to bare fallback()).
        assertFalse(l.engine.evaluateCondition("fallback(\"NoSuchObject\")", l.vm, l.provider, normal));
        assertFalse(l.engine.evaluateCondition("fallback(12345)", l.vm, l.provider, normal));
        assertTrue(resolver.calls.isEmpty(),
                "an unresolvable argument must not reach the resolver");

        // ...and still false in fallback mode because the named branching point does not exist.
        ScriptContext fb = ctxOn(l, START_MAIN, resolver, true);
        assertFalse(l.engine.evaluateCondition("fallback(\"NoSuchObject\")", l.vm, l.provider, fb));
        assertFalse(l.engine.evaluateCondition("fallback(12345)", l.vm, l.provider, fb));
        assertTrue(resolver.calls.isEmpty());
    }

    // Robustness: with no resolver wired at all, fallback(ref) degrades to bare fallback() rather
    // than throwing (mirrors ExpressoBuiltins.fallback's null-resolver guard).
    @Test
    public void fallbackDifferentNodeWithoutResolverDegradesToBare() throws IOException {
        Loaded l = load();
        ScriptContext ctx = new ScriptContext(l.db, l.db.getSeenCounters());
        ctx.setBranchingPoint(l.db.getObject(START_MAIN, ArticyObject.class));
        // No resolver set.
        assertDoesNotThrow(() ->
                l.engine.evaluateCondition("fallback(getObj(\"HAS_VALID\"))", l.vm, l.provider, ctx));
        assertFalse(l.engine.evaluateCondition("fallback(getObj(\"HAS_VALID\"))", l.vm, l.provider, ctx),
                "without a resolver, fallback(ref) falls back to bare fallback() (false in normal mode)");
    }

    // ==================================================================
    // INTEGRATION LAYER — real ArticyFlowPlayer resolver over the fixture.
    // ==================================================================

    // Scenario 3 & 4 (integration): the flow player's real resolver re-explores the referenced node.
    @Test
    public void flowPlayerAnswersFallbackRefAgainstReferencedNode() throws IOException {
        Loaded l = load();
        l.vm.setVariable("GS", "flag", false); // GATED_TARGET (NO_VALID's only branch) stays shut
        Recorder r = new Recorder();
        ArticyFlowPlayer p = player(l, r);
        p.startOn(START_MAIN);

        assertEquals(START_MAIN, r.paused.getId());

        // OPT_NOVALID references NO_VALID (no valid branch) → fallback()==true → the option is valid.
        assertTrue(names(r.branches).contains("OPT_NOVALID"),
                "fallback(node with NO valid branch) is true, so OPT_NOVALID must be presented");
        assertTrue(byName(r.branches, "OPT_NOVALID").isValid());

        // OPT_HASVALID references HAS_VALID (has a valid branch) → fallback()==false → invalid/suppressed.
        Branch hv = byName(p.getAllBranches(), "OPT_HASVALID");
        assertNotNull(hv, "the suppressed option is retained in the full branch list");
        assertFalse(hv.isValid(),
                "fallback(node that HAS a valid branch) is false, so OPT_HASVALID must be suppressed");
        assertFalse(names(r.branches).contains("OPT_HASVALID"),
                "the suppressed option must not appear among the presented (valid) branches");
    }

    // Scenario 2 (integration): fallback(<current branching point>) reproduces the bare-fallback
    // two-pass rule — presented only when no ordinary branch is valid, suppressed otherwise.
    @Test
    public void fallbackRefToOwnBranchingPointMatchesBareTwoPassRule() throws IOException {
        // No ordinary branch valid → OPT_SELF_FB (fallback(START_SELF)) IS presented as a fallback.
        Loaded l1 = load();
        l1.vm.setVariable("GS", "flag", false); // OPT_SELF_GATED invalid
        Recorder r1 = new Recorder();
        player(l1, r1).startOn(START_SELF);
        assertEquals(java.util.Collections.singletonList("OPT_SELF_FB"), names(r1.branches),
                "with no ordinary branch valid, fallback(ref-to-self) is taken");
        assertTrue(byName(r1.branches, "OPT_SELF_FB").isFallback(),
                "the taken branch must be flagged as a fallback");

        // An ordinary branch valid → OPT_SELF_FB is suppressed, exactly like bare fallback().
        Loaded l2 = load();
        l2.vm.setVariable("GS", "flag", true); // OPT_SELF_GATED valid
        Recorder r2 = new Recorder();
        ArticyFlowPlayer p2 = player(l2, r2);
        p2.startOn(START_SELF);
        assertEquals(java.util.Collections.singletonList("OPT_SELF_GATED"), names(r2.branches));
        Branch fb = byName(p2.getAllBranches(), "OPT_SELF_FB");
        assertNotNull(fb);
        assertFalse(fb.isValid(), "the fallback(ref-to-self) branch is suppressed while a normal branch is valid");
    }

    // Scenario 5 (integration): a fallback(ref) cycle (A→B, B→A) must terminate — no StackOverflow,
    // no hang. The re-entrancy guard answers false for a node already being resolved.
    @Test
    public void fallbackRefCycleTerminatesWithoutStackOverflowOrHang() throws IOException {
        Loaded l = load();
        Recorder r = new Recorder();
        ArticyFlowPlayer p = player(l, r);

        assertTimeoutPreemptively(Duration.ofSeconds(15), () -> p.startOn(START_CYCLE),
                "fallback(ref) cycle must not hang");

        assertEquals(START_CYCLE, r.paused.getId(), "the cycle resolves and the player pauses");
        // OPT_CYC references CYC_A; the A↔B cycle bottoms out (guard returns false), so CYC_A ends up
        // with no valid branch and fallback(CYC_A) is true → OPT_CYC is presented.
        assertTrue(names(r.branches).contains("OPT_CYC"),
                "the cycle terminates and yields a decidable branch");
        assertTrue(byName(r.branches, "OPT_CYC").isValid());
    }

    // Scenario 7 (integration): resolving fallback(ref) re-explores another node, which here carries
    // an exit-pin instruction that writes a variable and a seen counter. Because re-exploration runs
    // against shadow state, none of it may reach master.
    @Test
    public void fallbackRefResolutionIsSideEffectFree() throws IOException {
        Loaded l = load();
        SeenCounterStore seen = l.db.getSeenCounters();
        l.vm.setVariable("GS", "flag", false);
        l.vm.setVariable("GS", "n", 0);
        seen.set(SE_MARK, 0);

        Recorder r = new Recorder();
        ArticyFlowPlayer p = player(l, r);
        p.startOn(START_SE);

        // OPT_SE references SE_TARGET, whose only branch (SE_GATE) is shut → fallback()==true → valid.
        // This proves the resolver actually re-explored SE_TARGET (executing its exit-pin script).
        assertTrue(names(r.branches).contains("OPT_SE"),
                "fallback(SE_TARGET) must be true because SE_TARGET has no valid branch");
        assertTrue(byName(r.branches, "OPT_SE").isValid());

        // The re-exploration wrote GS.n = 99 and setSeenCounter(SE_MARK, 42) on its shadow only.
        assertEquals(0, l.vm.getVariable("GS", "n"),
                "a variable write during fallback(ref) re-exploration must not reach master state");
        assertEquals(false, l.vm.getVariable("GS", "flag"));
        assertEquals(0, seen.get(SE_MARK),
                "a setSeenCounter during fallback(ref) re-exploration must not reach the master store");
        assertEquals(0, seen.get(SE_TARGET), "the re-explored node must not accrue a master seen count");
        assertEquals(0, seen.get(SE_GATE));
        assertEquals(1, seen.get(START_SE), "only the committed pause node is counted against master");
    }
}
