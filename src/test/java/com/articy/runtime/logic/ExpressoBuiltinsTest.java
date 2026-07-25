package com.articy.runtime.logic;

import com.articy.runtime.core.ArticyDatabase;
import com.articy.runtime.core.ArticyLoader;
import com.articy.runtime.core.SeenCounterStore;
import com.articy.runtime.model.ArticyObject;
import com.articy.runtime.model.Entity;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.Random;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Verifies the Expresso built-in library (audit 3.3) against the ManicManfred sample: object
 * lookup, template property access, ranges, randomness, and seen counters.
 */
public class ExpressoBuiltinsTest {

    private static final String EXPORT_DIR = "exports/Articy-ManicManfred-Export-json";

    private ArticyDatabase db;
    private ArticyVariableManager vm;
    private ExpressoEngine engine;
    private final Prov provider = new Prov();

    static class Prov implements IScriptMethodProvider {
        private ArticyVariableManager ctx;
        public Object invokeCustomMethod(String name, Object... args) { return null; }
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

    private boolean cond(String s) {
        return engine.evaluateCondition(s, vm, provider);
    }

    private long manfredId() {
        ArticyObject man = db.getObjectByTechnicalName("Chr_Manfred", ArticyObject.class);
        assertNotNull(man, "Chr_Manfred must load");
        return man.getId();
    }

    @Test
    public void getObjByTechnicalName() {
        assertTrue(cond("getObj(\"Chr_Manfred\") != null"));
    }

    @Test
    public void getObjByHexId() {
        String hex = "0x" + Long.toHexString(manfredId());
        assertTrue(cond("getObj(\"" + hex + "\") != null"));
    }

    @Test
    public void getObjByNumericId() {
        assertTrue(cond("getObj(\"" + manfredId() + "\") != null"));
    }

    @Test
    public void getObjUnresolvableReturnsNullWithoutThrowing() {
        assertTrue(cond("getObj(\"No_Such_Object\") == null"));
    }

    @Test
    public void getPropAndSetPropOnTemplateFeature() {
        engine.executeInstruction(
                "setProp(getObj(\"Chr_Manfred\"), \"Morale.MoraleValue\", 7)", vm, provider);
        assertTrue(cond("getProp(getObj(\"Chr_Manfred\"), \"Morale.MoraleValue\") == 7"));
    }

    @Test
    public void moraleThresholdComparisonEvaluates() {
        engine.executeInstruction(
                "setProp(getObj(\"Chr_Manfred\"), \"Morale.MoraleValue\", 5)", vm, provider);
        assertFalse(cond("getProp(getObj(\"Chr_Manfred\"), \"Morale.MoraleValue\") >= 10"));
        engine.executeInstruction(
                "setProp(getObj(\"Chr_Manfred\"), \"Morale.MoraleValue\", 12)", vm, provider);
        assertTrue(cond("getProp(getObj(\"Chr_Manfred\"), \"Morale.MoraleValue\") >= 10"));
    }

    @Test
    public void incrementAndDecrementProp() {
        engine.executeInstruction(
                "setProp(getObj(\"Chr_Manfred\"), \"Morale.MoraleValue\", 0)", vm, provider);
        engine.executeInstruction(
                "incrementProp(getObj(\"Chr_Manfred\"), \"Morale.MoraleValue\", 4)", vm, provider);
        assertTrue(cond("getProp(getObj(\"Chr_Manfred\"), \"Morale.MoraleValue\") == 4"));
        engine.executeInstruction(
                "decrementProp(getObj(\"Chr_Manfred\"), \"Morale.MoraleValue\")", vm, provider);
        assertTrue(cond("getProp(getObj(\"Chr_Manfred\"), \"Morale.MoraleValue\") == 3"));
    }

    @Test
    public void isInRangeBoundariesInclusive() {
        assertTrue(cond("isInRange(1, 1, 5)"));
        assertTrue(cond("isInRange(5, 1, 5)"));
        assertFalse(cond("isInRange(0, 1, 5)"));
        assertFalse(cond("isInRange(6, 1, 5)"));
    }

    @Test
    public void isPropInRange() {
        engine.executeInstruction(
                "setProp(getObj(\"Chr_Manfred\"), \"Morale.MoraleValue\", 3)", vm, provider);
        assertTrue(cond("isPropInRange(getObj(\"Chr_Manfred\"), \"Morale.MoraleValue\", 0, 10)"));
        assertFalse(cond("isPropInRange(getObj(\"Chr_Manfred\"), \"Morale.MoraleValue\", 5, 10)"));
    }

    @Test
    public void randomIsDeterministicUnderFixedSeed() {
        engine.setRandomSeed(12345L);
        StringBuilder a = new StringBuilder();
        for (int i = 0; i < 20; i++) {
            a.append(engine.evaluateCondition("random(1, 100) <= 50", vm, provider) ? '1' : '0');
        }
        engine.setRandomSeed(12345L);
        StringBuilder b = new StringBuilder();
        for (int i = 0; i < 20; i++) {
            b.append(engine.evaluateCondition("random(1, 100) <= 50", vm, provider) ? '1' : '0');
        }
        assertEquals(a.toString(), b.toString());
    }

    @Test
    public void randomStaysWithinInclusiveRange() {
        engine.setRandomSeed(7L);
        for (int i = 0; i < 50; i++) {
            assertTrue(engine.evaluateCondition("random(1, 6) >= 1 && random(1, 6) <= 6", vm, provider));
        }
    }

    @Test
    public void randomSingleArgIsZeroToN() {
        // GAP 3: the 1-arg form is 0..max inclusive (matches the official Unreal runtime),
        // not 1..max as it was previously.
        engine.setRandomSeed(3L);
        boolean sawZero = false;
        boolean sawSix = false;
        for (int i = 0; i < 500; i++) {
            int v = roll("random(6)");
            assertTrue(v >= 0 && v <= 6, "random(6) out of range: " + v);
            if (v == 0) sawZero = true;
            if (v == 6) sawSix = true;
        }
        assertTrue(sawZero, "random(6) must be able to yield 0");
        assertTrue(sawSix, "random(6) must be able to yield 6");
    }

    @Test
    public void randomTwoArgStaysWithinBothBoundsInclusive() {
        // GAP 3: the 2-arg form remains inclusive on both bounds; random(2,4) only ever yields 2,3,4.
        engine.setRandomSeed(11L);
        boolean saw2 = false, saw3 = false, saw4 = false;
        for (int i = 0; i < 500; i++) {
            int v = roll("random(2, 4)");
            assertTrue(v >= 2 && v <= 4, "random(2,4) out of range: " + v);
            if (v == 2) saw2 = true;
            if (v == 3) saw3 = true;
            if (v == 4) saw4 = true;
        }
        assertTrue(saw2 && saw3 && saw4, "random(2,4) must produce each of 2, 3 and 4");
    }

    /** Reads back the concrete value of a random() expression via a variable write. */
    private int roll(String expr) {
        engine.executeInstruction("GameState.lock_number = " + expr, vm, provider);
        return (Integer) vm.getVariable("GameState", "lock_number");
    }

    @Test
    public void seenCountersGetSetAndReset() {
        SeenCounterStore store = db.getSeenCounters();
        store.resetAll();
        assertTrue(cond("getSeenCounter(\"Chr_Manfred\") == 0"));
        engine.executeInstruction("setSeenCounter(getObj(\"Chr_Manfred\"), 4)", vm, provider);
        assertTrue(cond("getSeenCounter(\"Chr_Manfred\") == 4"));
        engine.executeInstruction("resetAllSeenCounters()", vm, provider);
        assertTrue(cond("getSeenCounter(\"Chr_Manfred\") == 0"));
    }

    @Test
    public void seenCounterKeywordReadsSelfCounter() {
        // GAP 2: bare `seenCounter` reads getSeenCounter(self).
        ArticyObject man = db.getObjectByTechnicalName("Chr_Manfred", ArticyObject.class);
        db.getSeenCounters().set(man.getId(), 7);
        ScriptContext ctx = new ScriptContext(db, db.getSeenCounters()).setSelf(man);
        assertTrue(engine.evaluateCondition("seenCounter == 7", vm, provider, ctx));
        assertFalse(engine.evaluateCondition("seenCounter == 6", vm, provider, ctx));
    }

    @Test
    public void seenCounterKeywordAssignmentWritesSelfCounter() {
        // GAP 2: `seenCounter = N` is equivalent to setSeenCounter(self, N).
        ArticyObject man = db.getObjectByTechnicalName("Chr_Manfred", ArticyObject.class);
        db.getSeenCounters().set(man.getId(), 0);
        ScriptContext ctx = new ScriptContext(db, db.getSeenCounters()).setSelf(man);
        engine.executeInstruction("seenCounter = 42", vm, provider, ctx);
        assertEquals(42, db.getSeenCounters().get(man.getId()));
    }

    @Test
    public void seenCounterKeywordCompoundAssignment() {
        // GAP 2: compound forms (seenCounter += N, ++) route through set/getSeenCounter.
        ArticyObject man = db.getObjectByTechnicalName("Chr_Manfred", ArticyObject.class);
        db.getSeenCounters().set(man.getId(), 10);
        ScriptContext ctx = new ScriptContext(db, db.getSeenCounters()).setSelf(man);
        engine.executeInstruction("seenCounter += 5", vm, provider, ctx);
        assertEquals(15, db.getSeenCounters().get(man.getId()));
        engine.executeInstruction("seenCounter++", vm, provider, ctx);
        assertEquals(16, db.getSeenCounters().get(man.getId()));
        engine.executeInstruction("seenCounter--", vm, provider, ctx);
        assertEquals(15, db.getSeenCounters().get(man.getId()));
    }

    @Test
    public void seenCounterKeywordNotEqualsIsNotRewrittenAsAssignment() {
        // The `==` comparison must not be mistaken for an assignment.
        ArticyObject man = db.getObjectByTechnicalName("Chr_Manfred", ArticyObject.class);
        db.getSeenCounters().set(man.getId(), 3);
        ScriptContext ctx = new ScriptContext(db, db.getSeenCounters()).setSelf(man);
        assertTrue(engine.evaluateCondition("seenCounter >= 3 && seenCounter != 4", vm, provider, ctx));
        assertEquals(3, db.getSeenCounters().get(man.getId()), "comparison must not mutate the counter");
    }

    @Test
    public void onceAndLimitUseSelfCounter() {
        ArticyObject man = db.getObjectByTechnicalName("Chr_Manfred", ArticyObject.class);
        db.getSeenCounters().resetAll();
        ScriptContext ctx = new ScriptContext(db, db.getSeenCounters()).setSelf(man);
        assertTrue(engine.evaluateCondition("once()", vm, provider, ctx));
        assertTrue(engine.evaluateCondition("limit(2)", vm, provider, ctx));
        db.getSeenCounters().set(man.getId(), 2);
        assertFalse(engine.evaluateCondition("once()", vm, provider, ctx));
        assertFalse(engine.evaluateCondition("limit(2)", vm, provider, ctx));
    }

    @Test
    public void getSeenCounterNoArgUsesSelf() {
        ArticyObject man = db.getObjectByTechnicalName("Chr_Manfred", ArticyObject.class);
        db.getSeenCounters().set(man.getId(), 9);
        ScriptContext ctx = new ScriptContext(db, db.getSeenCounters()).setSelf(man);
        assertTrue(engine.evaluateCondition("getSeenCounter() == 9", vm, provider, ctx));
    }

    @Test
    public void overridesBuiltinRoutesToHost() {
        final boolean[] called = {false};
        IScriptMethodProvider override = new IScriptMethodProvider() {
            public Object invokeCustomMethod(String name, Object... args) {
                if ("random".equals(name)) { called[0] = true; return 99; }
                return null;
            }
            public void setVariableContext(ArticyVariableManager v) { }
            public boolean overridesBuiltin(String name) { return "random".equals(name); }
        };
        assertTrue(engine.evaluateCondition("random(1, 6) == 99", vm, override));
        assertTrue(called[0], "host override should have been invoked");
    }

    // -----------------------------------------------------------------------
    // Numeric-coercion regression tests (adjustProp type-preservation fix)
    // -----------------------------------------------------------------------

    /** Creates a standalone Entity with one feature property seeded to {@code init}. */
    private static Entity craftedEntity(String featureName, String propName, Object init) {
        Entity e = new Entity();
        e.setId(88888888L + System.nanoTime() % 1_000_000L);
        e.putFeatureProperty(featureName, propName, init);
        return e;
    }

    /** Returns a fresh ExpressoBuiltins wired to the shared vm / db. */
    private ExpressoBuiltins builtins() {
        return new ExpressoBuiltins(vm, provider, null, db, null, new Random());
    }

    // 1. incrementProp on a Double property by a whole amount must keep it a Double.
    @Test
    public void incrementPropOnDoublePropertyKeepsDouble() {
        Entity e = craftedEntity("Stats", "Morale", Double.valueOf(0.0));
        builtins().incrementProp(e, "Stats.Morale", 3);
        Object val = e.getProperty("Stats.Morale");
        assertInstanceOf(Double.class, val,
                "Double property must remain Double after a whole-number increment");
        assertEquals(3.0, (Double) val, 0.0);
    }

    // 2. incrementProp on an Integer property keeps it integral.
    @Test
    public void incrementPropOnIntegerPropertyKeepsInteger() {
        Entity e = craftedEntity("Stats", "Gold", Integer.valueOf(10));
        builtins().incrementProp(e, "Stats.Gold", 5);
        Object val = e.getProperty("Stats.Gold");
        assertInstanceOf(Integer.class, val,
                "Integer property must remain Integer after increment");
        assertEquals(15, (Integer) val);
    }

    // 3a. decrementProp mirrors: Double stays Double.
    @Test
    public void decrementPropOnDoublePropertyKeepsDouble() {
        Entity e = craftedEntity("Stats", "Morale", Double.valueOf(5.0));
        builtins().decrementProp(e, "Stats.Morale", 2);
        Object val = e.getProperty("Stats.Morale");
        assertInstanceOf(Double.class, val,
                "Double property must remain Double after a whole-number decrement");
        assertEquals(3.0, (Double) val, 0.0);
    }

    // 3b. decrementProp mirrors: Integer stays Integer.
    @Test
    public void decrementPropOnIntegerPropertyKeepsInteger() {
        Entity e = craftedEntity("Stats", "Gold", Integer.valueOf(10));
        builtins().decrementProp(e, "Stats.Gold", 3);
        Object val = e.getProperty("Stats.Gold");
        assertInstanceOf(Integer.class, val,
                "Integer property must remain Integer after decrement");
        assertEquals(7, (Integer) val);
    }

    // 4. Fractional increment on a Double retains the fraction.
    @Test
    public void fractionalIncrementOnDoubleRetainsFraction() {
        Entity e = craftedEntity("Stats", "Speed", Double.valueOf(0.0));
        builtins().incrementProp(e, "Stats.Speed", 1.5);
        Object val = e.getProperty("Stats.Speed");
        assertInstanceOf(Double.class, val,
                "Double property after fractional increment must be Double");
        assertEquals(1.5, (Double) val, 1e-9);
    }

    // 5. Division after a whole increment behaves with float semantics on a float property.
    //    This reproduces the original defect: incrementProp 3 on a Double 0.0 used to
    //    write Integer 3; then getProp / 2 would yield 1 (int division) instead of 1.5.
    @Test
    public void divisionAfterIncrementHasFloatSemanticsOnDoubleProperty() {
        Entity e = new Entity();
        e.setId(77777777L);
        e.setTechnicalName("_TestDivFloat_");
        e.putFeatureProperty("Stats", "Morale", Double.valueOf(0.0));
        db.registerObject(e);

        engine.executeInstruction(
                "incrementProp(getObj(\"_TestDivFloat_\"), \"Stats.Morale\", 3)", vm, provider);

        Object stored = e.getProperty("Stats.Morale");
        assertInstanceOf(Double.class, stored,
                "After incrementProp(3) on a Double property the stored value must be Double");

        // Via the script engine: 3.0 / 2 must be 1.5, not 1
        assertTrue(engine.evaluateCondition(
                "getProp(getObj(\"_TestDivFloat_\"), \"Stats.Morale\") / 2 == 1.5",
                vm, provider),
                "Float division 3.0/2 must yield 1.5, not 1 (integer semantics)");
    }

    // 6a. Absent (null) current value: whole-number result yields Integer.
    @Test
    public void incrementPropOnNullCurrentWholeResultYieldsInteger() {
        Entity e = craftedEntity("Stats", "Absent", null);
        builtins().incrementProp(e, "Stats.Absent", 4);
        Object val = e.getProperty("Stats.Absent");
        assertInstanceOf(Integer.class, val,
                "Null property incremented by a whole amount should yield Integer");
        assertEquals(4, (Integer) val);
    }

    // 6b. Absent (null) current value: fractional result yields Double.
    @Test
    public void incrementPropOnNullCurrentFractionalResultYieldsDouble() {
        Entity e = craftedEntity("Stats", "Absent", null);
        builtins().incrementProp(e, "Stats.Absent", 1.5);
        Object val = e.getProperty("Stats.Absent");
        assertInstanceOf(Double.class, val,
                "Null property incremented by a fractional amount should yield Double");
        assertEquals(1.5, (Double) val, 1e-9);
    }

    // 6c. Non-numeric (String) current value: falls back to whole-number detection.
    @Test
    public void incrementPropOnStringCurrentFallsBackToWholeDetection() {
        // "hello" converts to 0.0 via toDouble; increment by 3 -> whole -> Integer
        Entity e = craftedEntity("Stats", "BadProp", "hello");
        builtins().incrementProp(e, "Stats.BadProp", 3);
        Object val = e.getProperty("Stats.BadProp");
        assertInstanceOf(Integer.class, val,
                "Non-numeric String current should fall back to whole-number detection");
        assertEquals(3, (Integer) val);
    }

    // 7. Long property is not silently narrowed to Integer or overflowed.
    @Test
    public void incrementPropOnLongPropertyKeepsLongWithoutOverflow() {
        // Integer.MAX_VALUE + 1 does not fit in int; must be preserved as Long.
        long initial = (long) Integer.MAX_VALUE + 1L;  // 2_147_483_648
        Entity e = craftedEntity("Stats", "BigCounter", Long.valueOf(initial));
        builtins().incrementProp(e, "Stats.BigCounter", 5);
        Object val = e.getProperty("Stats.BigCounter");
        assertInstanceOf(Long.class, val,
                "Long property must remain Long after increment (not silently narrowed to int)");
        assertEquals(initial + 5L, (Long) val);
    }
}
