package com.articy.runtime;

import com.articy.runtime.core.*;
import com.articy.runtime.logic.ArticyVariableManager;
import com.articy.runtime.logic.IScriptMethodProvider;
import com.articy.runtime.model.*;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Foundation coverage for the loader-level fixes: object_definitions typing, template/feature
 * parsing, asset metadata, manifest metadata and the "nothing dropped / no orphan parents" goal.
 */
public class FoundationLoaderTest {

    private static final String MANIC = "exports/Articy-ManicManfred-Export-json";
    private static final String DRACULA = "exports/Articy-Dracula-Export-json";
    private static final String TEST_PROJECT = "exports/Articy-Test-Project-json";

    private static final IScriptMethodProvider PROVIDER = new IScriptMethodProvider() {
        @Override public Object invokeCustomMethod(String name, Object... args) { return null; }
        @Override public void setVariableContext(ArticyVariableManager vars) { }
        @Override public boolean isShadowState() { return false; }
    };

    private ArticyDatabase load(String dir) throws Exception {
        return ArticyRuntime.initialize(dir, PROVIDER);
    }

    @Test
    public void objectDefinitionsAreLoaded() throws Exception {
        ArticyDatabase db = load(MANIC);
        assertFalse(db.getDefinitions().isEmpty(), "object_definitions.json must be parsed");

        ObjectDefinition dc = db.getDefinition("DialogChoice");
        assertNotNull(dc, "DialogChoice definition must exist");
        assertEquals("DialogueFragment", dc.getBaseClass());
        assertEquals("DialogueFragment", dc.getInheritsFrom());
        assertTrue(dc.isTemplate());
        assertTrue(dc.getFeatureNames().contains("DialogChoice"));
        assertTrue(dc.getFeatureNames().contains("Soundfile"));
        assertTrue(dc.getFeatureProperties().get("DialogChoice").contains("MoraleChange"));
    }

    @Test
    public void dialogChoiceInstantiatesAsDialogueFragmentWithPins() throws Exception {
        ArticyDatabase db = load(MANIC);
        List<ArticyObject> choices = db.getObjectsByArticyType("DialogChoice");
        assertEquals(17, choices.size(), "ManicManfred ships 17 DialogChoice nodes");
        for (ArticyObject o : choices) {
            assertTrue(o instanceof DialogueFragment,
                    "DialogChoice must instantiate from its Class (DialogueFragment), not Entity");
            FlowObject f = (FlowObject) o;
            assertFalse(f.getInputPins().isEmpty() && f.getOutputPins().isEmpty(),
                    "DialogChoice must retain its pins: " + o.getTechnicalName());
        }
    }

    @Test
    public void noObjectHasAnUnresolvableParentAcrossAllExports() throws Exception {
        for (String dir : new String[] { MANIC, DRACULA, TEST_PROJECT }) {
            ArticyDatabase db = load(dir);
            int unresolvable = 0;
            for (ArticyObject o : db.getAllObjects()) {
                long pid = o.getParentId();
                if (pid != 0L && db.getObject(pid, ArticyObject.class) == null) {
                    unresolvable++;
                }
            }
            assertEquals(0, unresolvable, "Unresolvable parentIds in " + dir);
        }
    }

    @Test
    public void flowObjectsRetainTheirPins() throws Exception {
        for (String dir : new String[] { MANIC, DRACULA }) {
            ArticyDatabase db = load(dir);
            int zeroPinFlow = 0;
            for (FlowObject f : db.getObjectsOfType(FlowObject.class)) {
                if (f.getInputPins().isEmpty() && f.getOutputPins().isEmpty()) {
                    zeroPinFlow++;
                }
            }
            assertEquals(0, zeroPinFlow, "Flow objects with 0 pins in " + dir);
        }
    }

    @Test
    public void assetsResolveRefCategoryAndFilename() throws Exception {
        ArticyDatabase manic = load(MANIC);
        List<AssetObject> manicAssets = manic.getObjectsOfType(AssetObject.class);
        assertEquals(84, manicAssets.size());
        for (AssetObject a : manicAssets) {
            assertNotNull(a.getAssetRef(), "AssetRef must resolve");
            assertFalse(a.getAssetRef().isEmpty());
            assertNotNull(a.getCategory(), "Category must resolve from the ROOT key");
            assertNotNull(a.getFilename(), "Filename must resolve from Properties");
        }

        ArticyDatabase dracula = load(DRACULA);
        List<AssetObject> draculaAssets = dracula.getObjectsOfType(AssetObject.class);
        assertEquals(24, draculaAssets.size());
        for (AssetObject a : draculaAssets) {
            assertNotNull(a.getAssetRef());
            assertNotNull(a.getCategory());
            assertNotNull(a.getFilename());
        }
    }

    @Test
    public void assetUniversalPropertyLookupWorks() throws Exception {
        ArticyDatabase db = load(DRACULA);
        AssetObject a = db.getObjectsOfType(AssetObject.class).get(0);
        assertEquals(a.getAssetRef(), a.getProperty("AssetRef"));
        assertEquals(a.getCategory(), a.getProperty("Category"));
        assertEquals(a.getFilename(), a.getProperty("Filename"));
    }

    @Test
    public void manifestLanguagesAndExportVersionAreParsed() throws Exception {
        ArticyDatabase db = load(MANIC);
        assertEquals(java.util.Arrays.asList("de", "en"), db.getAvailableLanguages());
        assertEquals("2.1", db.getExportVersion());

        // Older/synthetic export without Languages/ExportVersion must not blow up.
        ArticyDatabase test = load(TEST_PROJECT);
        assertNotNull(test.getAvailableLanguages());
        assertTrue(test.getAvailableLanguages().isEmpty());
    }

    @Test
    public void scriptMethodsAreRegistered() throws Exception {
        ArticyDatabase manic = load(MANIC);
        ScriptMethodDef restart = manic.getScriptMethod("restart");
        assertNotNull(restart);
        assertEquals("void", restart.getReturnType());
        assertEquals(0, restart.getParameterCount());

        ArticyDatabase test = load(TEST_PROJECT);
        ScriptMethodDef print = test.getScriptMethod("print");
        assertNotNull(print);
        assertEquals(1, print.getParameterCount());
        assertEquals("System.String", print.getParameterTypes().get(0));
    }

    @Test
    public void positionParsingProducesRealCoordinates() throws Exception {
        ArticyDatabase db = load(MANIC);
        DialogueFragment df = db.getObjectByTechnicalName("DFr_0444F69A", DialogueFragment.class);
        assertNotNull(df);
        assertTrue(df.getPositionX() > 3000.0, "X should be the authored coordinate, not 0");
        assertTrue(df.getPositionY() > 300.0, "Y should be the authored coordinate, not 0");
        assertEquals(256.0, df.getWidth(), 0.001);
        assertEquals(225.0, df.getHeight(), 0.001);
        assertEquals(40.0, df.getZIndex(), 0.001);
        assertEquals("#D89594", df.getColor());
    }

    @Test
    public void templateFeaturesAreParsedFromRealExport() throws Exception {
        ArticyDatabase db = load(MANIC);
        ArticyObject manfred = db.getObjectByTechnicalName("Chr_Manfred", ArticyObject.class);
        assertNotNull(manfred);
        assertTrue(manfred.hasFeature("Morale"));
        assertEquals(0.0, ((Number) manfred.getProperty("Morale.MoraleValue")).doubleValue(), 0.001);
        // bare-name lookup crosses features in insertion order
        assertNotNull(manfred.getProperty("MoraleValue"));
        // DialogChoice template outcome script survives as a raw string value
        DialogueFragment choice = db.getObjectByTechnicalName("DFr_0444F69A", DialogueFragment.class);
        Object moraleChange = choice.getProperty("DialogChoice.MoraleChange");
        assertTrue(moraleChange instanceof String);
        assertTrue(((String) moraleChange).contains("setProp"));
    }

    @Test
    public void previewImageIdAndAttachmentsAreParsed() throws Exception {
        ArticyDatabase db = load(MANIC);
        boolean sawPreview = false;
        boolean sawAttachment = false;
        for (ArticyObject o : db.getAllObjects()) {
            if (o.getPreviewImageId() != 0L) sawPreview = true;
            if (!o.getAttachments().isEmpty()) sawAttachment = true;
        }
        assertTrue(sawPreview, "At least one object should resolve a PreviewImage asset id");
        assertTrue(sawAttachment, "At least one object should resolve Attachments");
    }

    @Test
    public void commentAndLinkAccessorsArePopulated() throws Exception {
        ArticyDatabase db = load(MANIC);
        List<Comment> comments = db.getObjectsOfType(Comment.class);
        assertFalse(comments.isEmpty());
        Comment c = comments.get(0);
        assertNotNull(c.getCreatedBy());
        assertNotNull(c.getCreatedOn());
        assertNotNull(c.getCommentText());

        List<Link> links = db.getObjectsOfType(Link.class);
        assertFalse(links.isEmpty());
        assertNotEquals(0L, links.get(0).getTargetId());
    }

    @Test
    public void newModelClassesAreRegisteredNotDroppedAsEntity() throws Exception {
        ArticyDatabase db = load(MANIC);
        assertFalse(db.getObjectsOfType(Zone.class).isEmpty());
        assertFalse(db.getObjectsOfType(Location.class).isEmpty());
        assertFalse(db.getObjectsOfType(LocationImage.class).isEmpty());
        assertFalse(db.getObjectsOfType(Document.class).isEmpty());
        assertFalse(db.getObjectsOfType(TextObject.class).isEmpty());
        assertFalse(db.getObjectsOfType(UserFolder.class).isEmpty());
    }
}
