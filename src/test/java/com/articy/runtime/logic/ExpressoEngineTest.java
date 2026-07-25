package com.articy.runtime.logic;

import com.articy.runtime.core.ArticyDatabase;
import com.articy.runtime.core.ArticyLoader;
import com.articy.runtime.core.SeenCounterStore;
import com.articy.runtime.model.ArticyObject;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Verifies crash isolation (audit 3.5), the {@code fallback()}/{@code unseen} semantics
 * (audit 3.7), script-driven type enforcement (audit 4.6), namespace-aware increments (audit 3.6),
 * and backward-compatible 3-arg overloads.
 */
public class ExpressoEngineTest {

    private static final String EXPORT_DIR = "exports/Articy-ManicManfred-Export-json";

    private ArticyDatabase db;
    private ArticyVariableManager vm;
    private ExpressoEngine engine;
    private final Prov provider = new Prov();

    static class Prov implements IScriptMethodProvider {
        private ArticyVariableManager ctx;
        public Object invokeCustomMethod(String name, Object... args) {
            if ("boom".equals(name)) {
                throw new RuntimeException("host method exploded");
            }
            return null;
        }
        public void setVariableContext(ArticyVariableManager v) { this.ctx = v; }
        public boolean isShadowState() { return ctx != null && ctx.isInShadowState(); }
    }

    @BeforeEach
    public void setup() throws Exception {
        db = new ArticyDatabase();
        vm = new ArticyVariableManager();
        new ArticyLoader(db, vm).loadFromDirectory(EXPORT_DIR);
        engine = new ExpressoEngine(provider, db);
        engine.setLoggingEnabled(false);
    }

    // --- crash isolation ---

    @Test
    public void malformedConditionReturnsFalseAndDoesNotThrow() {
        assertFalse(engine.evaluateCondition("GameState.doesNotExist >", vm, provider));
    }

    @Test
    public void conditionCallingThrowingHostMethodReturnsFalse() {
        assertFalse(engine.evaluateCondition("boom() == true", vm, provider));
    }

    @Test
    public void instructionCallingUndefinedHostMethodDoesNotThrow() {
        assertDoesNotThrow(() -> engine.executeInstruction("undefinedThing(1, 2)", vm, provider));
    }

    @Test
    public void instructionCallingThrowingHostMethodDoesNotThrow() {
        assertDoesNotThrow(() -> engine.executeInstruction("boom()", vm, provider));
    }

    @Test
    public void nullAndBlankConditionsAreUnconditionalPass() {
        assertTrue(engine.evaluateCondition(null, vm, provider));
        assertTrue(engine.evaluateCondition("   ", vm, provider));
        assertTrue(engine.evaluateCondition("// just a comment", vm, provider));
    }

    @Test
    public void sideEffectOnlyScriptPassesAsTrue() {
        assertTrue(engine.evaluateCondition("GameState.lock_number = 1", vm, provider));
    }

    // --- fallback ---

    @Test
    public void fallbackIsFalseInNormalModeAndSetsRequested() {
        ScriptContext ctx = new ScriptContext(db, db.getSeenCounters());
        assertFalse(engine.evaluateCondition("fallback()", vm, provider, ctx));
        assertTrue(ctx.isFallbackRequested());
    }

    @Test
    public void fallbackIsTrueInFallbackMode() {
        ScriptContext ctx = new ScriptContext(db, db.getSeenCounters()).setFallbackMode(true);
        assertTrue(engine.evaluateCondition("fallback()", vm, provider, ctx));
        assertTrue(ctx.isFallbackRequested());
    }

    @Test
    public void fallbackRequestedResetsEachEvaluation() {
        ScriptContext ctx = new ScriptContext(db, db.getSeenCounters());
        engine.evaluateCondition("fallback()", vm, provider, ctx);
        assertTrue(ctx.isFallbackRequested());
        engine.evaluateCondition("true", vm, provider, ctx);
        assertFalse(ctx.isFallbackRequested());
    }

    // --- unseen ---

    @Test
    public void unseenReflectsScriptContext() {
        ScriptContext unseenCtx = new ScriptContext(db, db.getSeenCounters()).setUnseen(true);
        ScriptContext seenCtx = new ScriptContext(db, db.getSeenCounters()).setUnseen(false);
        assertTrue(engine.evaluateCondition("unseen", vm, provider, unseenCtx));
        assertFalse(engine.evaluateCondition("unseen", vm, provider, seenCtx));
    }

    @Test
    public void unseenCompoundConditionHonoursBothHalves() {
        vm.setVariable("GameState", "therapist_knockedOut", true);
        ScriptContext seenCtx = new ScriptContext(db, db.getSeenCounters()).setUnseen(false);
        assertFalse(engine.evaluateCondition(
                "unseen && GameState.therapist_knockedOut == true", vm, provider, seenCtx));
    }

    @Test
    public void seenIsExactInverseOfUnseen() {
        // GAP 1: `seen` must be bound as the exact inverse of `unseen`.
        ScriptContext unseenCtx = new ScriptContext(db, db.getSeenCounters()).setUnseen(true);
        ScriptContext seenCtx = new ScriptContext(db, db.getSeenCounters()).setUnseen(false);
        assertFalse(engine.evaluateCondition("seen", vm, provider, unseenCtx));
        assertTrue(engine.evaluateCondition("seen", vm, provider, seenCtx));
        // seen == !unseen in both directions
        assertTrue(engine.evaluateCondition("seen == !unseen", vm, provider, unseenCtx));
        assertTrue(engine.evaluateCondition("seen == !unseen", vm, provider, seenCtx));
    }

    @Test
    public void seenUsableInCompoundCondition() {
        vm.setVariable("GameState", "therapist_knockedOut", true);
        ScriptContext seenCtx = new ScriptContext(db, db.getSeenCounters()).setUnseen(false);
        assertTrue(engine.evaluateCondition(
                "seen && GameState.therapist_knockedOut == true", vm, provider, seenCtx));
    }

    // --- uppercase AND / OR synonyms (GAP 4) ---

    @Test
    public void uppercaseAndOrEvaluateLikeLogicalOperators() {
        vm.setVariable("GameState", "a", 3);
        vm.setVariable("GameState", "b", 5);
        assertTrue(engine.evaluateCondition("GameState.a > 1 AND GameState.b > 2", vm, provider));
        assertFalse(engine.evaluateCondition("GameState.a > 10 AND GameState.b > 2", vm, provider));
        assertTrue(engine.evaluateCondition("GameState.a > 10 OR GameState.b > 2", vm, provider));
        assertFalse(engine.evaluateCondition("GameState.a > 10 OR GameState.b > 20", vm, provider));
    }

    @Test
    public void uppercaseAndOrDoNotCorruptIdentifiers() {
        vm.setVariable("GameState", "ANDROID_flag", true);
        vm.setVariable("GameState", "MyOR", 4);
        vm.setVariable("GameState", "SWORD_count", 2);
        assertTrue(engine.evaluateCondition(
                "GameState.ANDROID_flag == true AND GameState.MyOR == 4 AND GameState.SWORD_count == 2",
                vm, provider));
    }

    @Test
    public void postIncrementUpdatesNamespacedVariable() {
        vm.setVariable("GameState", "lock_number", 0);
        engine.executeInstruction("GameState.lock_number++", vm, provider);
        assertEquals(1, vm.getVariable("GameState", "lock_number"));
    }

    @Test
    public void preDecrementUpdatesNamespacedVariable() {
        vm.setVariable("GameState", "lock_number", 5);
        engine.executeInstruction("--GameState.lock_number", vm, provider);
        assertEquals(4, vm.getVariable("GameState", "lock_number"));
    }

    @Test
    public void compoundAssignmentStaysInteger() {
        vm.setVariable("GameState", "lock_number", 0);
        engine.executeInstruction("GameState.lock_number += 1", vm, provider);
        assertEquals(1, vm.getVariable("GameState", "lock_number"));
        assertTrue(vm.getVariable("GameState", "lock_number") instanceof Integer);
    }

    // --- type enforcement ---

    @Test
    public void assigningStringToIntegerVariableFromScriptIsRejected() {
        vm.setVariable("GameState", "lock_number", 0);
        engine.executeInstruction("GameState.lock_number = \"oops\"", vm, provider);
        Object v = vm.getVariable("GameState", "lock_number");
        assertTrue(v instanceof Integer, "type must be preserved, got " + v);
        assertEquals(0, v);
    }

    @Test
    public void integerArithmeticResultStaysInteger() {
        vm.setVariable("GameState", "lock_number", 2);
        engine.executeInstruction("GameState.lock_number = GameState.lock_number * 3", vm, provider);
        Object v = vm.getVariable("GameState", "lock_number");
        assertTrue(v instanceof Integer, "expected Integer, got " + (v == null ? "null" : v.getClass()));
        assertEquals(6, v);
    }

    // --- backward compatibility ---

    @Test
    public void threeArgOverloadsStillWork() {
        assertTrue(engine.evaluateCondition("1 == 1", vm, provider));
        assertDoesNotThrow(() -> engine.executeInstruction("GameState.lock_number = 3", vm, provider));
        assertEquals(3, vm.getVariable("GameState", "lock_number"));
    }

    // --- seen-counter store routing through ScriptContext (Feature 2) ---

    // A ScriptContext that carries its own seen-counter store (store A) must be used for every
    // seen-counter built-in, even when the engine's own mutable field points at a different store B.
    @Test
    public void scriptContextSeenStoreWinsOverEngineField() {
        ArticyObject node = db.getObjectByTechnicalName("FFr_Cell", ArticyObject.class);
        assertNotNull(node, "fixture object FFr_Cell must exist");
        long id = node.getId();

        SeenCounterStore storeA = new SeenCounterStore();
        SeenCounterStore storeB = new SeenCounterStore();
        storeA.set(id, 3);
        storeB.set(id, 99);
        engine.setSeenCounters(storeB); // engine's own field points at B

        ScriptContext ctx = new ScriptContext(db, storeA).setSelf(node).setUnseen(false);

        // Reads route through store A, not the engine field (B).
        assertTrue(engine.evaluateCondition("getSeenCounter() == 3", vm, provider, ctx),
                "getSeenCounter() must read the ScriptContext store (A=3), not the engine field (B=99)");
        assertFalse(engine.evaluateCondition("once()", vm, provider, ctx),
                "once() reads store A (count 3) → not first-seen");
        assertTrue(engine.evaluateCondition("limit(5)", vm, provider, ctx),
                "limit(5) reads store A (3 < 5)");
        assertFalse(engine.evaluateCondition("limit(2)", vm, provider, ctx),
                "limit(2) reads store A (3 is not < 2)");

        // setSeenCounter writes to store A only.
        engine.executeInstruction("setSeenCounter(7)", vm, provider, ctx);
        assertEquals(7, storeA.get(id), "setSeenCounter must write the ScriptContext store A");
        assertEquals(99, storeB.get(id), "the engine field store B must be untouched by a ctx-scoped write");

        // resetAllSeenCounters clears store A only.
        storeA.set(id, 7);
        storeB.set(0xDEADL, 55);
        engine.executeInstruction("resetAllSeenCounters()", vm, provider, ctx);
        assertEquals(0, storeA.get(id), "resetAllSeenCounters must clear the ScriptContext store A");
        assertEquals(55, storeB.get(0xDEADL),
                "the engine field store B must survive a ctx-scoped resetAllSeenCounters()");
    }

    // With no ScriptContext, the engine falls back to its own store, then the database's — so direct,
    // non-flow-player evaluation is unbroken.
    @Test
    public void withoutScriptContextEngineFieldThenDatabaseStoreIsUsed() {
        ArticyObject node = db.getObjectByTechnicalName("FFr_Cell", ArticyObject.class);
        assertNotNull(node);
        long id = node.getId();
        final String read = "getSeenCounter(getObj('FFr_Cell'))";

        // (a) The engine's own field is used when set and no ctx is supplied.
        SeenCounterStore field = new SeenCounterStore();
        field.set(id, 42);
        engine.setSeenCounters(field);
        assertTrue(engine.evaluateCondition(read + " == 42", vm, provider),
                "with no ScriptContext, the engine's own store is used");

        // (b) With no field, the database's store is used.
        engine.setSeenCounters(null);
        db.getSeenCounters().set(id, 7);
        assertTrue(engine.evaluateCondition(read + " == 7", vm, provider),
                "with neither ctx nor engine field, the database store is used");
    }
}
