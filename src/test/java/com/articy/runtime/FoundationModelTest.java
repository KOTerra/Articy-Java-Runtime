package com.articy.runtime;

import com.articy.runtime.core.*;
import com.articy.runtime.logic.ArticyVariableManager;
import com.articy.runtime.logic.IScriptMethodProvider;
import com.articy.runtime.model.*;
import org.junit.jupiter.api.Test;

import java.util.Arrays;
import java.util.Collections;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Foundation coverage for the model-level contract: property resolution order, typed getters,
 * SeenCounterStore semantics, Branch shape, the localization hook and the new core value types.
 */
public class FoundationModelTest {

    @Test
    public void getPropertyResolutionOrder() {
        Entity e = new Entity();
        e.setTechnicalName("Chr_Test");
        e.setDisplayName("Chr_Test.DisplayName");
        e.putFeatureProperty("Morale", "MoraleValue", 5);
        e.putFeatureProperty("Character", "Age", 30);

        // (1) exact Feature.Property
        assertEquals(5, e.getProperty("Morale.MoraleValue"));
        // (2) bare name searched across features in insertion order
        assertEquals(30, e.getProperty("Age"));
        // (3) built-in universal property by name
        assertEquals("Chr_Test", e.getProperty("TechnicalName"));
        assertEquals("Chr_Test.DisplayName", e.getProperty("DisplayName"));
        // unresolvable
        assertNull(e.getProperty("Nope.Missing"));
        assertNull(e.getProperty("MissingBare"));
    }

    @Test
    public void setPropertyResolutionOrder() {
        Entity e = new Entity();
        e.putFeatureProperty("Morale", "MoraleValue", 5);

        assertTrue(e.setProperty("Morale.MoraleValue", 9));
        assertEquals(9, e.getProperty("Morale.MoraleValue"));

        // bare name writes into the matching feature
        assertTrue(e.setProperty("MoraleValue", 12));
        assertEquals(12, e.getProperty("Morale.MoraleValue"));

        // universal property write
        assertTrue(e.setProperty("DisplayName", "New.Key"));
        assertEquals("New.Key", e.getDisplayNameKey());

        // unknown -> false
        assertFalse(e.setProperty("Does.NotExist", 1));
        assertFalse(e.setProperty("UnknownBare", 1));
    }

    @Test
    public void typedPropertyGetters() {
        Entity e = new Entity();
        e.putFeatureProperty("F", "d", 3.5);
        e.putFeatureProperty("F", "i", 7);
        e.putFeatureProperty("F", "b", true);
        e.putFeatureProperty("F", "s", "hello");
        e.putFeatureProperty("F", "numStr", "42");

        assertEquals(3.5, e.getPropertyAsDouble("F.d", 0.0), 0.0001);
        assertEquals(7, e.getPropertyAsInt("F.i", -1));
        assertTrue(e.getPropertyAsBoolean("F.b", false));
        assertEquals("hello", e.getPropertyAsString("F.s", "def"));
        // string coercions
        assertEquals(42, e.getPropertyAsInt("F.numStr", -1));
        // double -> int truncation
        assertEquals(3, e.getPropertyAsInt("F.d", -1));
        // defaults on miss
        assertEquals(-1, e.getPropertyAsInt("F.missing", -1));
        assertEquals("def", e.getPropertyAsString("F.missing", "def"));
    }

    @Test
    public void featuresMapIsNeverNullAndOrderPreserving() {
        Entity e = new Entity();
        assertNotNull(e.getFeatures());
        assertTrue(e.getFeatures().isEmpty());
        assertFalse(e.hasFeature("X"));
        assertNull(e.getFeature("X"));

        e.putFeatureProperty("First", "a", 1);
        e.putFeatureProperty("Second", "b", 2);
        assertTrue(e.hasFeature("First"));
        assertEquals(Arrays.asList("First", "Second"),
                new java.util.ArrayList<>(e.getFeatures().keySet()));
    }

    @Test
    public void dialogueFragmentKeyAndLocalizedAccessors() {
        DialogueFragment df = new DialogueFragment();
        df.setText("DFr_1.Text");
        df.setMenuText("DFr_1.MenuText");
        df.setStageDirections("DFr_1.Stage");

        // No localization attached -> keys pass through unchanged.
        assertEquals("DFr_1.Text", df.getTextKey());
        assertEquals("DFr_1.Text", df.getText());
        assertEquals("DFr_1.MenuText", df.getMenuTextKey());
        assertEquals("DFr_1.MenuText", df.getMenuText());
        assertEquals("DFr_1.Stage", df.getStageDirectionsKey());
        assertEquals("DFr_1.Stage", df.getStageDirections());

        // Universal property view reflects the raw keys.
        assertEquals("DFr_1.Text", df.getProperty("Text"));
        assertEquals("DFr_1.MenuText", df.getProperty("MenuText"));
        assertEquals("DFr_1.Stage", df.getProperty("StageDirections"));
    }

    @Test
    public void localizationHookReturnsKeyWhenAbsentOrUnknown() {
        Entity e = new Entity();
        e.setDisplayName("Some.Key");
        // No manager -> key unchanged.
        assertEquals("Some.Key", e.getDisplayName());
        assertNull(e.getLocalization());

        // Manager attached but key unknown -> pass-through (manager returns the key).
        LocalizationManager loc = new LocalizationManager();
        e.setLocalization(loc);
        assertSame(loc, e.getLocalization());
        assertEquals("Some.Key", e.getDisplayName());
    }

    @Test
    public void localizationHookResolvesKnownKeysFromExport() throws Exception {
        IScriptMethodProvider provider = new IScriptMethodProvider() {
            @Override public Object invokeCustomMethod(String name, Object... args) { return null; }
            @Override public void setVariableContext(ArticyVariableManager vars) { }
            @Override public boolean isShadowState() { return false; }
        };
        ArticyDatabase db = ArticyRuntime.initialize("exports/Articy-ManicManfred-Export-json", provider);
        LocalizationManager loc = ArticyRuntime.getLocalization();

        DialogueFragment df = db.getObjectByTechnicalName("DFr_0444F69A", DialogueFragment.class);
        df.setLocalization(loc);
        // getText() delegates through the manager exactly.
        assertEquals(loc.localize(df.getTextKey()), df.getText());
        // The manager should actually resolve this key to real text (not the raw key).
        assertNotEquals(df.getTextKey(), df.getText());
    }

    @Test
    public void seenCounterStoreSemantics() {
        SeenCounterStore store = new SeenCounterStore();
        assertEquals(0, store.get(100L));
        assertEquals(1, store.increment(100L));
        assertEquals(2, store.increment(100L));
        store.set(200L, 5);
        assertEquals(5, store.get(200L));

        Map<Long, Integer> snap = store.snapshot();
        assertEquals(Integer.valueOf(2), snap.get(100L));
        assertEquals(Integer.valueOf(5), snap.get(200L));
        // snapshot is a defensive copy
        snap.put(100L, 999);
        assertEquals(2, store.get(100L));

        store.resetAll();
        assertEquals(0, store.get(100L));
        assertEquals(0, store.get(200L));

        store.restore(snap);
        assertEquals(999, store.get(100L));
        assertEquals(5, store.get(200L));
    }

    @Test
    public void branchShapeDefaults() {
        Branch b = new Branch(null, Collections.<Branch.PathItem>emptyList());
        assertTrue(b.isValid(), "default valid == true");
        assertEquals(-1, b.getIndex(), "default index == -1");
        assertFalse(b.isFallback(), "default fallback == false");

        b.setValid(false);
        b.setIndex(3);
        b.setFallback(true);
        assertFalse(b.isValid());
        assertEquals(3, b.getIndex());
        assertTrue(b.isFallback());
    }

    @Test
    public void objectDefinitionShape() {
        ObjectDefinition def = new ObjectDefinition();
        def.setType("DialogChoice");
        def.setBaseClass("DialogueFragment");
        def.setInheritsFrom("DialogueFragment");
        def.addFeature("DialogChoice", Arrays.asList("RequiredItem", "MoraleChange"));

        assertEquals("DialogChoice", def.getType());
        assertEquals("DialogueFragment", def.getBaseClass());
        assertEquals("DialogueFragment", def.getInheritsFrom());
        assertTrue(def.isTemplate());
        assertEquals(Arrays.asList("DialogChoice"), def.getFeatureNames());
        assertEquals(Arrays.asList("RequiredItem", "MoraleChange"),
                def.getFeatureProperties().get("DialogChoice"));

        ObjectDefinition plain = new ObjectDefinition();
        plain.setType("Entity");
        plain.setBaseClass("Entity");
        assertFalse(plain.isTemplate());
    }

    @Test
    public void scriptMethodDefShape() {
        ScriptMethodDef m = new ScriptMethodDef();
        m.setName("cameraPan");
        m.setReturnType("void");
        m.setParameterTypes(Arrays.asList("System.Single", "System.Single", "System.Single"));
        assertEquals("cameraPan", m.getName());
        assertEquals("void", m.getReturnType());
        assertEquals(3, m.getParameterCount());
        assertEquals("System.Single", m.getParameterTypes().get(0));

        ScriptMethodDef noParams = new ScriptMethodDef();
        noParams.setName("restart");
        assertEquals(0, noParams.getParameterCount());
        assertNotNull(noParams.getParameterTypes());
    }

    @Test
    public void databaseIterationAndTypeQueries() {
        ArticyDatabase db = new ArticyDatabase();
        DialogueFragment df = new DialogueFragment();
        df.setId(1L);
        df.setArticyType("DialogChoice");
        Entity ent = new Entity();
        ent.setId(2L);
        ent.setArticyType("Item");
        db.registerObject(df);
        db.registerObject(ent);

        assertEquals(2, db.size());
        assertEquals(2, db.getAllObjects().size());
        assertEquals(1, db.getObjectsOfType(DialogueFragment.class).size());
        assertEquals(1, db.getObjectsByArticyType("DialogChoice").size());
        assertEquals(1, db.getObjectsByArticyType("Item").size());
        assertTrue(db.getObjectsByArticyType("Nonexistent").isEmpty());
        assertNotNull(db.getSeenCounters());
    }
}
