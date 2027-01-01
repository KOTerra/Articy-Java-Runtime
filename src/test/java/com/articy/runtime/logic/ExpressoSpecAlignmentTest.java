package com.articy.runtime.logic;

import com.articy.runtime.core.ArticyDatabase;
import com.articy.runtime.core.ObjectDefinition;
import com.articy.runtime.core.ObjectPropertyShadow;
import com.articy.runtime.core.SeenCounterStore;
import com.articy.runtime.model.ArticyObject;
import com.articy.runtime.model.Entity;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Tests for the Expresso spec-alignment, safety, re-entrancy, and variable-manager improvements.
 */
public class ExpressoSpecAlignmentTest {

    private ArticyDatabase db;
    private ArticyVariableManager vm;
    private ExpressoEngine engine;
    private Entity nodeA;
    private Entity nodeB;

    static class RecordingProvider implements IScriptMethodProvider {
        final List<Boolean> seenShadowStates = new ArrayList<Boolean>();
        final List<String> calledMethods = new ArrayList<String>();
        private ArticyVariableManager lastCtx;
        private Runnable onCall;

        @Override
        public Object invokeCustomMethod(String name, Object... args) {
            calledMethods.add(name);
            seenShadowStates.add(isShadowState());
            if (onCall != null) {
                Runnable r = onCall;
                onCall = null;
                r.run();
            }
            return name;
        }

        @Override
        public void setVariableContext(ArticyVariableManager vars) {
            this.lastCtx = vars;
        }

        ArticyVariableManager getLastCtx() {
            return lastCtx;
        }
    }

    private RecordingProvider provider;

    @BeforeEach
    public void setup() {
        db = new ArticyDatabase();
        vm = new ArticyVariableManager();
        vm.declareVariable("GS", "n", "Integer", 0);
        vm.declareVariable("GS", "a", "Integer", 0);
        vm.declareVariable("GS", "b", "Integer", 0);
        vm.declareVariable("GS", "x", "Integer", 0);
        vm.declareVariable("GS", "flag", "Boolean", false);
        vm.declareVariable("GS", "seenFlag", "Boolean", false);
        vm.declareVariable("GS", "unseenFlag", "Boolean", false);
        vm.declareVariable("GS", "msg", "String", "");

        nodeA = new Entity();
        nodeA.setId(0x100L);
        nodeA.setTechnicalName("NodeA");
        nodeA.putFeatureProperty("Stats", "HP", 10);
        db.registerObject(nodeA);

        nodeB = new Entity();
        nodeB.setId(0x200L);
        nodeB.setTechnicalName("NodeB");
        db.registerObject(nodeB);

        provider = new RecordingProvider();
        engine = new ExpressoEngine(provider, db);
        engine.setLoggingEnabled(false);
    }

    // --- Boolean / truthy / XOR / NOT ---

    @Test
    public void xorOperatorCoercesNumericResultToBoolean() {
        assertFalse(engine.evaluateCondition("true ^ true", vm, provider));
        assertTrue(engine.evaluateCondition("true ^ false", vm, provider));
        assertTrue(engine.evaluateCondition("false ^ true", vm, provider));
        assertFalse(engine.evaluateCondition("false ^ false", vm, provider));
    }

    @Test
    public void xorAndNotKeywordsEvaluateCorrectly() {
        assertFalse(engine.evaluateCondition("true XOR true", vm, provider));
        assertTrue(engine.evaluateCondition("true XOR false", vm, provider));
        assertTrue(engine.evaluateCondition("NOT false", vm, provider));
        assertFalse(engine.evaluateCondition("NOT true", vm, provider));
        vm.setVariable("GS", "flag", false);
        assertTrue(engine.evaluateCondition("not(GS.flag)", vm, provider));
        vm.setVariable("GS", "flag", true);
        assertFalse(engine.evaluateCondition("not(GS.flag)", vm, provider));
    }

    @Test
    public void truthyNumberAndStringCoercion() {
        assertFalse(engine.evaluateCondition("0", vm, provider));
        assertFalse(engine.evaluateCondition("0.0", vm, provider));
        assertTrue(engine.evaluateCondition("42", vm, provider));
        assertFalse(engine.evaluateCondition("\"\"", vm, provider));
        assertTrue(engine.evaluateCondition("\"ok\"", vm, provider));
    }

    // --- Segment-boundary preprocessing ---

    @Test
    public void seenCounterAssignedFromBuiltinCallWithStringArg() {
        db.getSeenCounters().set(nodeA.getId(), 6);
        ScriptContext ctx = new ScriptContext(db, db.getSeenCounters()).setSelf(nodeB);
        engine.executeInstruction("seenCounter = getSeenCounter(\"NodeA\")", vm, provider, ctx);
        assertEquals(6, db.getSeenCounters().get(nodeB.getId()));
    }

    @Test
    public void seenCounterAssignedWithInlineBlockComment() {
        ScriptContext ctx = new ScriptContext(db, db.getSeenCounters()).setSelf(nodeA);
        engine.executeInstruction("seenCounter = /* c */ 5", vm, provider, ctx);
        assertEquals(5, db.getSeenCounters().get(nodeA.getId()));
    }

    @Test
    public void seenCounterModuloCompoundAssignment() {
        db.getSeenCounters().set(nodeA.getId(), 7);
        ScriptContext ctx = new ScriptContext(db, db.getSeenCounters()).setSelf(nodeA);
        engine.executeInstruction("seenCounter %= 4", vm, provider, ctx);
        assertEquals(3, db.getSeenCounters().get(nodeA.getId()));
    }

    @Test
    public void seenCounterAndSeenLiveReadInMultiStatementScript() {
        db.getSeenCounters().set(nodeA.getId(), 0);
        ScriptContext ctx = new ScriptContext(db, db.getSeenCounters()).setSelf(nodeA).setUnseen(true);
        engine.executeInstruction(
                "seenCounter = 5; GS.x = seenCounter; GS.seenFlag = seen; GS.unseenFlag = unseen;",
                vm, provider, ctx);
        assertEquals(5, vm.getVariable("GS", "x"));
        assertEquals(true, vm.getVariable("GS", "seenFlag"));
        assertEquals(false, vm.getVariable("GS", "unseenFlag"));
    }

    @Test
    public void zeroArgCustomCallWithCommentOnlyInvokesWithNoExtraArg() {
        engine.executeInstruction("MyFunc(/* c */)", vm, provider);
        assertTrue(provider.calledMethods.contains("MyFunc"));
    }

    // --- Prefix vs postfix ++ / -- and precedence ---

    @Test
    public void prefixAndPostfixIncrementPrecedence() {
        vm.setVariable("GS", "n", 5);
        engine.executeInstruction("GS.a = GS.n++", vm, provider);
        assertEquals(5, vm.getVariable("GS", "a"));
        assertEquals(6, vm.getVariable("GS", "n"));

        vm.setVariable("GS", "n", 5);
        engine.executeInstruction("GS.a = GS.n++ + 1", vm, provider);
        assertEquals(6, vm.getVariable("GS", "a"));
        assertEquals(6, vm.getVariable("GS", "n"));

        vm.setVariable("GS", "n", 5);
        engine.executeInstruction("GS.a = ++GS.n * 2", vm, provider);
        assertEquals(12, vm.getVariable("GS", "a"));
        assertEquals(6, vm.getVariable("GS", "n"));

        vm.setVariable("GS", "a", 5);
        vm.setVariable("GS", "b", 2);
        engine.executeInstruction("GS.x = GS.a--GS.b", vm, provider);
        assertEquals(7, vm.getVariable("GS", "x"));
    }

    // --- Built-in bug fixes ---

    @Test
    public void getObjMissingCloneReturnsNullAndHandlesHexCloneId() {
        assertNull(ExpressoBuiltinsHelper.getObj(db, "NodeA", 99));
        ArticyObject clone2 = db.cloneFrom("NodeA", 2);
        assertNotNull(clone2);
        assertSame(clone2, ExpressoBuiltinsHelper.getObj(db, "NodeA", "0x2"));
    }

    private static final class ExpressoBuiltinsHelper {
        static ArticyObject getObj(ArticyDatabase db, Object ref, Object cloneId) {
            return new ExpressoBuiltins(null, null, null, db, db.getSeenCounters(), null)
                    .getObj(ref, cloneId);
        }
    }

    @Test
    public void isInRangeNullReturnsFalse() {
        assertFalse(engine.evaluateCondition("isInRange(null, \"\", \"z\")", vm, provider));
    }

    @Test
    public void randomFullIntRangeDoesNotOverflow() {
        for (int i = 0; i < 50; i++) {
            assertTrue(engine.evaluateCondition("random(0, " + Integer.MAX_VALUE + ") >= 0", vm, provider));
        }
    }

    @Test
    public void printFormatsCSharpPlaceholders() {
        assertEquals("HP: 10/20", ExpressoBuiltins.formatPrintArgs("HP: {0}/{1}", 10, 20));
        assertEquals("ab", ExpressoBuiltins.formatPrintArgs("a", "b"));
    }

    @Test
    public void fallbackMissingObjectReturnsFalseEvenInFallbackMode() {
        ScriptContext ctx = new ScriptContext(db, db.getSeenCounters())
                .setBranchingPoint(nodeA)
                .setFallbackMode(true);
        assertFalse(engine.evaluateCondition("fallback(\"Missing\")", vm, provider, ctx));
    }

    @Test
    public void setSeenCounterClampsNegativeToZero() {
        ScriptContext ctx = new ScriptContext(db, db.getSeenCounters()).setSelf(nodeA);
        engine.executeInstruction("setSeenCounter(-5)", vm, provider, ctx);
        assertEquals(0, db.getSeenCounters().get(nodeA.getId()));
    }

    // --- Strict condition mode ---

    @Test
    public void strictConditionsBlocksMutations() {
        engine.setStrictConditions(true);
        assertFalse(engine.evaluateCondition("GS.n = 42", vm, provider));
        assertEquals(0, vm.getVariable("GS", "n"));
        assertFalse(engine.evaluateCondition("setProp(getObj(\"NodeA\"), \"Stats.HP\", 99)", vm, provider));
        assertEquals(10, nodeA.getProperty("Stats.HP"));
        db.getSeenCounters().set(nodeA.getId(), 3);
        ScriptContext ctx = new ScriptContext(db, db.getSeenCounters()).setSelf(nodeA);
        assertFalse(engine.evaluateCondition("setSeenCounter(0)", vm, provider, ctx));
        assertEquals(3, db.getSeenCounters().get(nodeA.getId()));
        assertFalse(engine.evaluateCondition("resetAllSeenCounters()", vm, provider, ctx));
        assertEquals(3, db.getSeenCounters().get(nodeA.getId()));
        // Pure read still works.
        assertTrue(engine.evaluateCondition("GS.n == 0", vm, provider));
    }

    // --- JexlPermissions sandbox ---

    @Test
    public void sandboxBlocksClassForNameRuntimeAccess() {
        assertFalse(engine.evaluateCondition("\"\".class.forName(\"java.lang.Runtime\") != null", vm, provider));
        assertTrue(engine.evaluateCondition("getBuiltInNamesCheck()", vm, new IScriptMethodProvider() {
            @Override
            public Object invokeCustomMethod(String name, Object... args) {
                return ExpressoEngine.getBuiltInNames().contains("getProp");
            }
            @Override
            public void setVariableContext(ArticyVariableManager vars) { }
        }));
    }

    // --- Enum binding ---

    @Test
    public void enumDefinitionsAreBoundIntoScriptContext() {
        ObjectDefinition enumDef = new ObjectDefinition();
        enumDef.setType("CameraAngle");
        enumDef.setEnum(true);
        enumDef.addEnumValue("Wide", 0, "Wide Shot");
        enumDef.addEnumValue("CloseUp", 1, "Close Up");
        db.registerDefinition(enumDef);

        assertTrue(engine.evaluateCondition("CameraAngle.CloseUp == 1", vm, provider));
        assertTrue(engine.evaluateCondition("CameraAngle.Wide == 0", vm, provider));
    }

    // --- ObjectPropertyShadow overlay ---

    @Test
    public void objectPropertyShadowOverlayIsolatesReadsAndWrites() {
        ObjectPropertyShadow shadow = new ObjectPropertyShadow();
        ScriptContext ctx = new ScriptContext(db, db.getSeenCounters());
        ctx.setObjectShadow(shadow);

        engine.executeInstruction("setProp(getObj(\"NodeA\"), \"Stats.HP\", 77)", vm, provider, ctx);
        assertEquals(10, nodeA.getProperty("Stats.HP"), "live object must remain untouched");
        assertTrue(engine.evaluateCondition("getProp(getObj(\"NodeA\"), \"Stats.HP\") == 77", vm, provider, ctx));
    }

    // --- Re-entrancy and default IScriptMethodProvider.isShadowState() ---

    @Test
    public void reentrantEvaluationRestoresContextAndShadowState() {
        final ArticyVariableManager shadow = vm.createShadowState();
        final boolean[] innerShadow = new boolean[1];
        final boolean[] afterInnerShadow = new boolean[1];

        provider.onCall = new Runnable() {
            @Override
            public void run() {
                engine.evaluateCondition("InnerCheck()", shadow, provider);
                afterInnerShadow[0] = provider.isShadowState();
            }
        };

        assertFalse(provider.isShadowState());
        engine.executeInstruction("OuterCheck()", vm, provider);
        // OuterCheck ran live (false), InnerCheck ran in shadow (true), after InnerCheck restored to live (false).
        assertEquals(2, provider.seenShadowStates.size());
        assertFalse(provider.seenShadowStates.get(0), "outer call must see live state");
        assertTrue(provider.seenShadowStates.get(1), "inner call must see shadow state");
        assertFalse(afterInnerShadow[0], "context must be restored immediately after inner call");
        assertNull(ExpressoEngine.currentVariableContext(), "stack must be empty after unwinding");
        assertNull(provider.getLastCtx(), "provider context must be restored to null");
    }

    // --- ArticyVariableManager enhancements ---

    @Test
    public void resetAllVariablesRestoresDefaultsAndNotifies() {
        vm.setVariable("GS", "n", 99);
        vm.setVariable("GS", "msg", "changed");
        AtomicInteger notifications = new AtomicInteger();
        vm.addVariableChangeListener((set, var, oldV, newV) -> notifications.incrementAndGet());

        vm.resetAllVariables();
        assertEquals(0, vm.getVariable("GS", "n"));
        assertEquals("", vm.getVariable("GS", "msg"));
        assertEquals(2, notifications.get());
    }

    @Test
    public void detachedCopyIsLiveAndIndependent() {
        vm.setVariable("GS", "n", 10);
        ArticyVariableManager copy = vm.createDetachedCopy();
        assertFalse(copy.isInShadowState());

        AtomicInteger parentEvents = new AtomicInteger();
        AtomicInteger copyEvents = new AtomicInteger();
        vm.addVariableChangeListener((set, var, oldV, newV) -> parentEvents.incrementAndGet());
        copy.addVariableChangeListener((set, var, oldV, newV) -> copyEvents.incrementAndGet());

        copy.setVariable("GS", "n", 20);
        assertEquals(10, vm.getVariable("GS", "n"));
        assertEquals(20, copy.getVariable("GS", "n"));
        assertEquals(0, parentEvents.get());
        assertEquals(1, copyEvents.get());
    }

    @Test
    public void restoreStateSeedsMissingDefaultsCoercesNumbersAndNotifiesTargetedListeners() {
        AtomicInteger targetedRestores = new AtomicInteger();
        IVariableChangeListener targeted = new IVariableChangeListener() {
            @Override
            public void onVariableChanged(String set, String variable, Object oldValue, Object newValue) { }
            @Override
            public void onStateRestored(ArticyVariableManager manager) {
                targetedRestores.incrementAndGet();
            }
        };
        vm.addVariableChangeListener("GS.n", targeted);
        vm.declareVariable("GS", "addedLater", "String", "defaultVal");
        vm.setVariable("GS", "n", 42);

        Map<String, Map<String, Object>> save = new HashMap<String, Map<String, Object>>();
        Map<String, Object> gs = new HashMap<String, Object>();
        gs.put("n", Long.valueOf(7L)); // widened number should coerce to Integer
        save.put("GS", gs);

        vm.restoreState(save);
        assertEquals(Integer.valueOf(7), vm.getVariable("GS", "n"));
        assertInstanceOf(Integer.class, vm.getVariable("GS", "n"));
        assertEquals("defaultVal", vm.getVariable("GS", "addedLater"));
        assertEquals(1, targetedRestores.get());

        // Also verify combined-key removeVariableChangeListener overload
        vm.removeVariableChangeListener("GS.n", targeted);
        vm.restoreState(save);
        assertEquals(1, targetedRestores.get());
    }
}
