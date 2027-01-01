package com.articy.runtime;

import com.articy.runtime.core.ArticyDatabase;
import com.articy.runtime.core.ArticyLoader;
import com.articy.runtime.logic.ArticyVariableManager;
import com.articy.runtime.logic.ExpressoEngine;
import com.articy.runtime.logic.IScriptMethodProvider;
import com.articy.runtime.model.ArticyObject;
import com.articy.runtime.model.DialogueFragment;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Exercises the runtime object cloning / instance-id subsystem against the ManicManfred sample.
 *
 * <p>Clone 0 is always the authored base; positive instance ids are independent deep copies. The
 * property used throughout ({@code Morale.MoraleValue} on the {@code Chr_Manfred} Player_Character)
 * is a real template feature value, so these tests exercise the actual feature map rather than a
 * synthetic field.
 */
public class CloningTest {

    private static final String EXPORT_DIR = "exports/Articy-ManicManfred-Export-json";
    private static final String CHR = "Chr_Manfred";
    private static final String PROP = "Morale.MoraleValue";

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

    private ArticyObject base() {
        ArticyObject o = db.getObjectByTechnicalName(CHR, ArticyObject.class);
        assertNotNull(o, CHR + " must load");
        return o;
    }

    private long baseId() {
        return base().getId();
    }

    // --- base identity ---

    @Test
    public void baseObjectIsAlwaysInstanceZero() {
        assertEquals(0, base().getInstanceId());
    }

    @Test
    public void getObjectStillReturnsTheBase() {
        ArticyObject base = base();
        // Existing overloads keep returning the base.
        assertSame(base, db.getObject(base.getId(), ArticyObject.class));
        assertSame(base, db.getObjectByTechnicalName(CHR, ArticyObject.class));
        // Instance-aware overload with 0 also returns the base.
        assertSame(base, db.getObject(base.getId(), 0, ArticyObject.class));
    }

    // --- independence of clones ---

    @Test
    public void cloneIsIndependentOfBaseAndSiblings() {
        ArticyObject clone1 = db.cloneFrom(CHR, 1);
        ArticyObject clone2 = db.cloneFrom(CHR, 2);
        assertNotNull(clone1);
        assertNotNull(clone2);
        assertEquals(1, clone1.getInstanceId());
        assertEquals(2, clone2.getInstanceId());

        double baseStart = base().getPropertyAsDouble(PROP, Double.NaN);
        assertFalse(Double.isNaN(baseStart), PROP + " must exist on the base feature map");

        clone1.setProperty(PROP, 42.0);

        // Clone 1 diverged; base and clone 2 are untouched.
        assertEquals(42.0, clone1.getPropertyAsDouble(PROP, Double.NaN), 0.0001);
        assertEquals(baseStart, base().getPropertyAsDouble(PROP, Double.NaN), 0.0001);
        assertEquals(baseStart, clone2.getPropertyAsDouble(PROP, Double.NaN), 0.0001);

        // Mutating the base must not leak into an existing clone.
        base().setProperty(PROP, 7.0);
        assertEquals(42.0, clone1.getPropertyAsDouble(PROP, Double.NaN), 0.0001);
    }

    @Test
    public void cloneFeatureMapIsADistinctInstance() {
        ArticyObject clone = db.cloneFrom(CHR, 1);
        assertNotNull(clone);
        assertNotSame(base().getFeatures(), clone.getFeatures());
        assertNotSame(base().getFeature("Morale"), clone.getFeature("Morale"));
    }

    // --- cloneFrom / getOrClone semantics ---

    @Test
    public void cloneFromExistingInstanceReturnsNull() {
        assertNotNull(db.cloneFrom(CHR, 1));
        assertNull(db.cloneFrom(CHR, 1), "cloning over an existing instance id returns null");
    }

    @Test
    public void cloneFromUnknownObjectReturnsNull() {
        assertNull(db.cloneFrom("No_Such_Object", 1));
        assertNull(db.cloneFrom(999999999L, 1));
    }

    @Test
    public void cloneFromInstanceZeroReturnsNull() {
        assertNull(db.cloneFrom(CHR, 0), "instance 0 is the base and cannot be cloned into");
    }

    @Test
    public void getOrCloneReturnsExistingInstance() {
        ArticyObject first = db.getOrClone(CHR, 1);
        ArticyObject again = db.getOrClone(CHR, 1);
        assertNotNull(first);
        assertSame(first, again, "getOrClone returns the existing clone");
    }

    @Test
    public void getOrCloneZeroReturnsBase() {
        assertSame(base(), db.getOrClone(CHR, 0));
    }

    // --- consecutive id allocation ---

    @Test
    public void consecutiveIdAllocationYields123() {
        ArticyObject c1 = db.cloneWithConsecutiveInstanceId(CHR);
        ArticyObject c2 = db.cloneWithConsecutiveInstanceId(CHR);
        ArticyObject c3 = db.cloneWithConsecutiveInstanceId(CHR);
        assertEquals(1, c1.getInstanceId());
        assertEquals(2, c2.getInstanceId());
        assertEquals(3, c3.getInstanceId());
    }

    @Test
    public void consecutiveIdSkipsAlreadyUsedIds() {
        assertNotNull(db.cloneFrom(CHR, 1));
        assertNotNull(db.cloneFrom(CHR, 2));
        ArticyObject next = db.cloneWithConsecutiveInstanceId(CHR);
        assertEquals(3, next.getInstanceId());
    }

    // --- removal ---

    @Test
    public void removeCloneWorks() {
        assertNotNull(db.cloneFrom(CHR, 1));
        assertTrue(db.hasClone(baseId(), 1));
        assertTrue(db.removeClone(CHR, 1));
        assertFalse(db.hasClone(baseId(), 1));
        assertNull(db.getObject(baseId(), 1, ArticyObject.class));
    }

    @Test
    public void removingInstanceZeroDoesNotRemoveTheBase() {
        assertFalse(db.removeClone(CHR, 0));
        assertSame(base(), db.getObject(baseId(), 0, ArticyObject.class));
        assertSame(base(), db.getObjectByTechnicalName(CHR, ArticyObject.class));
    }

    @Test
    public void removeAllClonesLeavesBaseIntact() {
        db.cloneFrom(CHR, 1);
        db.cloneFrom(CHR, 2);
        db.removeAllClones(CHR);
        assertTrue(db.getClones(baseId()).isEmpty());
        assertSame(base(), db.getObject(baseId(), 0, ArticyObject.class));
    }

    // --- Expresso engine integration ---

    @Test
    public void expressoGetObjWithCloneIdResolvesTheClone() {
        db.cloneFrom(CHR, 1);
        double baseStart = base().getPropertyAsDouble(PROP, Double.NaN);
        assertFalse(Double.isNaN(baseStart));

        // Drive a real script that writes to the clone, then reads it back.
        engine.executeInstruction(
                "setProp(getObj(\"" + CHR + "\", 1), \"" + PROP + "\", 99);", vm, provider);

        boolean cloneChanged = engine.evaluateCondition(
                "getProp(getObj(\"" + CHR + "\", 1), \"" + PROP + "\") == 99", vm, provider);
        assertTrue(cloneChanged, "clone value must be 99 after setProp through the engine");

        boolean baseUnchanged = engine.evaluateCondition(
                "getProp(getObj(\"" + CHR + "\"), \"" + PROP + "\") == " + baseStart, vm, provider);
        assertTrue(baseUnchanged, "base value must be untouched by the clone write");

        // The clone genuinely diverges from the base at the model layer too.
        ArticyObject clone = db.getObject(baseId(), 1, ArticyObject.class);
        assertEquals(99.0, clone.getPropertyAsDouble(PROP, Double.NaN), 0.0001);
        assertEquals(baseStart, base().getPropertyAsDouble(PROP, Double.NaN), 0.0001);
    }

    @Test
    public void expressoSingleArgGetObjReturnsBase() {
        db.cloneFrom(CHR, 1);
        db.getObject(baseId(), 1, ArticyObject.class).setProperty(PROP, 55.0);
        double baseStart = base().getPropertyAsDouble(PROP, Double.NaN);
        // Single-arg getObj must resolve the base, not the clone.
        boolean readsBase = engine.evaluateCondition(
                "getProp(getObj(\"" + CHR + "\"), \"" + PROP + "\") == " + baseStart, vm, provider);
        assertTrue(readsBase);
    }

    @Test
    public void expressoBadCloneIdDoesNotThrowAndReturnsNull() {
        // Per Articy spec, requesting a positive cloneId that does not exist returns null
        // (and must never fall back to mutating the authored base object).
        assertTrue(engine.evaluateCondition(
                "getObj(\"" + CHR + "\", 7) == null", vm, provider),
                "unknown cloneId must return null");
        assertTrue(engine.evaluateCondition(
                "getProp(getObj(\"" + CHR + "\", 7), \"" + PROP + "\") == null", vm, provider),
                "reading a property on a missing clone must return null without throwing");

        // A non-numeric cloneId must also be tolerated.
        assertDoesNotThrow(() -> engine.evaluateCondition(
                "getObj(\"" + CHR + "\", \"garbage\") != null", vm, provider));
    }

    // --- subclass state survives cloning ---

    @Test
    public void subclassStateSurvivesCloning() {
        DialogueFragment source = null;
        for (DialogueFragment df : db.getObjectsOfType(DialogueFragment.class)) {
            if (df.getTextKey() != null && !df.getTextKey().isEmpty() && df.getSpeakerId() != 0) {
                source = df;
                break;
            }
        }
        assertNotNull(source, "sample must contain a DialogueFragment with text and a speaker");

        String expectedText = source.getTextKey();
        long expectedSpeaker = source.getSpeakerId();

        ArticyObject cloned = db.cloneFrom(source.getId(), 1);
        assertNotNull(cloned);
        assertTrue(cloned instanceof DialogueFragment);
        DialogueFragment clone = (DialogueFragment) cloned;

        assertEquals(expectedText, clone.getTextKey(), "clone keeps its text");
        assertEquals(expectedSpeaker, clone.getSpeakerId(), "clone keeps its speaker");
        assertEquals(source.getTechnicalName(), clone.getTechnicalName());

        // Clone has an empty, non-shared children list (no divergent tree).
        assertNotSame(source.getChildren(), clone.getChildren());
        assertTrue(clone.getChildren().isEmpty());

        // Editing the clone's text does not affect the base fragment.
        clone.setProperty("Text", "OVERRIDDEN");
        assertEquals("OVERRIDDEN", clone.getPropertyAsString("Text", null));
        assertEquals(expectedText, source.getTextKey());
    }
}
