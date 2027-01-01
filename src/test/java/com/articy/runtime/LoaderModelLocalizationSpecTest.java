package com.articy.runtime;

import com.articy.runtime.core.ArticyDatabase;
import com.articy.runtime.core.ArticyLoader;
import com.articy.runtime.core.ArticyResourceProvider;
import com.articy.runtime.core.ArticySession;
import com.articy.runtime.core.LocalizationManager;
import com.articy.runtime.core.ObjectDefinition;
import com.articy.runtime.logic.ArticyVariableManager;
import com.articy.runtime.logic.IScriptMethodProvider;
import com.articy.runtime.model.ArticyObject;
import com.articy.runtime.model.Dialogue;
import com.articy.runtime.model.DialogueFragment;
import com.articy.runtime.model.Entity;
import com.articy.runtime.model.FlowFragment;
import com.articy.runtime.model.LocationText;
import com.articy.runtime.model.Path;
import com.articy.runtime.model.TextObject;
import com.articy.runtime.model.Vertex;
import com.articy.runtime.model.Zone;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Tests for Subagent C spec alignment: ArticyResourceProvider, loader preservation/robustness,
 * localization empty-key &amp; merge/VOAsset fixes, qualified ObjectDefinition types,
 * ArticyObject text/deepCopy/mutation-rollback, DialogueFragment Speaker/VOAsset, and Path.
 */
public class LoaderModelLocalizationSpecTest {

    private static final String MANIC = "exports/Articy-ManicManfred-Export-json";
    private static final String DRACULA = "exports/Articy-Dracula-Export-json";
    private static final String DRACULA_ARCHIVE = "exports/Articy-Dracula-Export-Generic.articygen";

    private static final IScriptMethodProvider NOOP_PROVIDER = new IScriptMethodProvider() {
        @Override public Object invokeCustomMethod(String name, Object... args) { return null; }
        @Override public void setVariableContext(ArticyVariableManager vars) { }
    };

    // --- LocalizationManager ---

    @Test
    public void emptyLanguageLocaKeyReturnsEmptyStringInManicManfred() throws IOException {
        ArticySession s = ArticySession.fromDirectory(MANIC, NOOP_PROVIDER);
        LocalizationManager loc = s.getLocalization();

        assertTrue(loc.hasKey("DFr_Awake.MenuText"), "empty-language key must be reported by hasKey");
        assertEquals("", loc.localize("DFr_Awake.MenuText"), "empty-language key must localize to empty string, not raw key");
        assertEquals("", loc.localize("DFr_Awake.MenuText", "de"));
        assertEquals("", loc.localize("DFr_Awake.MenuText", "en"));

        DialogueFragment awake = s.getDatabase().getObjectByTechnicalName("DFr_Awake", DialogueFragment.class);
        if (awake != null) {
            assertEquals("DFr_Awake.MenuText", awake.getMenuTextKey());
            assertEquals("", awake.getMenuText());
        }
    }

    @Test
    public void localizationMergesSplitLanguageFilesInsteadOfOverwriting() throws IOException {
        LocalizationManager loc = new LocalizationManager();
        String deJson = "{\"K.Text\":{\"de\":{\"Text\":\"Hallo\",\"VOAsset\":\"0x0100000000000001\"}}}";
        String enJson = "{\"K.Text\":{\"en\":{\"Text\":\"Hello\",\"VOAsset\":\"0x0100000000000002\"}}}";

        loc.loadFromStream(new ByteArrayInputStream(deJson.getBytes(StandardCharsets.UTF_8)));
        loc.loadFromStream(new ByteArrayInputStream(enJson.getBytes(StandardCharsets.UTF_8)));

        assertEquals("Hallo", loc.localize("K.Text", "de"));
        assertEquals("Hello", loc.localize("K.Text", "en"));
        assertEquals("0x0100000000000001", loc.getVoAsset("K.Text", "de"));
        assertEquals("0x0100000000000002", loc.getVoAsset("K.Text", "en"));
    }

    @Test
    public void voAssetIgnoresNullHexIdAndWorksWithoutText() throws IOException {
        LocalizationManager loc = new LocalizationManager();
        String json = "{"
                + "\"A.Text\":{\"en\":{\"Text\":\"Hi\",\"VOAsset\":\"0x0000000000000000\"}},"
                + "\"B.Text\":{\"en\":{\"VOAsset\":\"0x01000000000000AA\"}},"
                + "\"Empty.Text\":{\"Context\":\"No languages\"}"
                + "}";
        loc.loadFromStream(new ByteArrayInputStream(json.getBytes(StandardCharsets.UTF_8)));

        assertEquals("Hi", loc.localize("A.Text", "en"));
        assertNull(loc.getVoAsset("A.Text", "en"), "null hex id must be ignored");

        assertEquals("0x01000000000000AA", loc.getVoAsset("B.Text", "en"), "VOAsset must parse without Text");
        assertTrue(loc.hasKey("Empty.Text"));
        assertEquals("", loc.localize("Empty.Text", "en"));
    }

    @Test
    public void laterSplitFilePromotesEmptyKeyToTranslatedKey() throws IOException {
        LocalizationManager loc = new LocalizationManager();
        loc.loadFromStream(new ByteArrayInputStream(
                "{\"P.Text\":{\"Context\":\"placeholder\"}}".getBytes(StandardCharsets.UTF_8)));
        assertEquals("", loc.localize("P.Text", "en"));

        loc.loadFromStream(new ByteArrayInputStream(
                "{\"P.Text\":{\"en\":{\"Text\":\"Now translated\"}}}".getBytes(StandardCharsets.UTF_8)));
        assertEquals("Now translated", loc.localize("P.Text", "en"));
    }

    // --- Loader Text preservation & hierarchy ordering ---

    @Test
    public void loaderPreservesTextOnNonDialogueObjects() throws IOException {
        ArticySession manic = ArticySession.fromDirectory(MANIC, NOOP_PROVIDER);
        assertAnyNonNullRawText(manic.getDatabase().getObjectsOfType(TextObject.class), "ManicManfred TextObject");
        assertAnyNonNullRawText(manic.getDatabase().getObjectsOfType(Dialogue.class), "ManicManfred Dialogue");
        assertAnyNonNullRawText(manic.getDatabase().getObjectsOfType(FlowFragment.class), "ManicManfred FlowFragment");

        ArticySession dracula = ArticySession.fromDirectory(DRACULA, NOOP_PROVIDER);
        assertAnyNonNullRawText(dracula.getDatabase().getObjectsOfType(LocationText.class), "Dracula LocationText");
        assertAnyNonNullRawText(dracula.getDatabase().getObjectsOfType(Dialogue.class), "Dracula Dialogue");
        assertAnyNonNullRawText(dracula.getDatabase().getObjectsOfType(FlowFragment.class), "Dracula FlowFragment");
    }

    private void assertAnyNonNullRawText(List<? extends ArticyObject> objects, String label) {
        assertFalse(objects.isEmpty(), "expected objects for " + label);
        boolean found = false;
        for (ArticyObject o : objects) {
            if (o.getRawText() != null && !o.getRawText().isEmpty()) {
                found = true;
                assertEquals(o.getRawText(), o.getProperty("Text"));
                break;
            }
        }
        assertTrue(found, "expected non-empty Text preserved for " + label);
    }

    @Test
    public void hierarchySiblingOrderMatchesHierarchyJson(@TempDir java.nio.file.Path tmp) throws IOException {
        Files.write(tmp.resolve("manifest.json"), (
                "{"
                        + "\"Packages\":[{\"IsIncluded\":true,\"Files\":{\"Objects\":{\"FileName\":\"objs.json\"}}}],"
                        + "\"Hierarchy\":{\"FileName\":\"hierarchy.json\"}"
                        + "}"
        ).getBytes(StandardCharsets.UTF_8));

        // Register objects in deliberately scrambled order.
        Files.write(tmp.resolve("objs.json"), (
                "{\"Objects\":["
                        + "{\"Type\":\"Entity\",\"Properties\":{\"Id\":\"0x10\",\"TechnicalName\":\"Parent\",\"Color\":{\"r\":1,\"g\":0,\"b\":0,\"a\":0.5}}},"
                        + "{\"Type\":\"Entity\",\"Properties\":{\"Id\":\"0x30\",\"TechnicalName\":\"Child_Third\"}},"
                        + "{\"Type\":\"Entity\",\"Properties\":{\"Id\":\"0x11\",\"TechnicalName\":\"Child_First\"}},"
                        + "{\"Type\":\"Entity\",\"Properties\":{\"Id\":\"0x22\",\"TechnicalName\":\"Child_Second\"}}"
                        + "]}"
        ).getBytes(StandardCharsets.UTF_8));

        // Authoritative sibling order in hierarchy.json.
        Files.write(tmp.resolve("hierarchy.json"), (
                "{\"Hierarchy\":{\"Id\":\"0x1\",\"Type\":\"Project\",\"Children\":["
                        + "{\"Id\":\"0x10\",\"Type\":\"Entity\",\"Children\":["
                        + "{\"Id\":\"0x30\",\"Type\":\"Entity\"},"
                        + "{\"Id\":\"0x11\",\"Type\":\"Entity\"},"
                        + "{\"Id\":\"0x22\",\"Type\":\"Entity\"}"
                        + "]}"
                        + "]}}"
        ).getBytes(StandardCharsets.UTF_8));

        ArticyDatabase db = new ArticyDatabase();
        new ArticyLoader(db, new ArticyVariableManager()).loadFromDirectory(tmp.toString());

        ArticyObject parent = db.getObjectByTechnicalName("Parent", ArticyObject.class);
        assertNotNull(parent);
        assertEquals("#FF000080", parent.getColor(), "alpha < 1 should serialize as #RRGGBBAA");
        assertEquals(Arrays.asList("Child_Third", "Child_First", "Child_Second"),
                Arrays.asList(
                        parent.getChildren().get(0).getTechnicalName(),
                        parent.getChildren().get(1).getTechnicalName(),
                        parent.getChildren().get(2).getTechnicalName()
                ));
    }

    @Test
    public void hierarchySiblingOrderMatchesManicManfredJson() throws IOException {
        ArticySession s = ArticySession.fromDirectory(MANIC, NOOP_PROVIDER);
        JsonNode root = new ObjectMapper().readTree(new File(MANIC, "hierarchy.json"));
        JsonNode top = root.has("Hierarchy") ? root.get("Hierarchy") : root;

        // Find the first hierarchy node that has >= 3 registered children in the DB.
        boolean verified = verifyFirstMultiChildNode(top, s.getDatabase());
        assertTrue(verified, "expected to verify sibling ordering on a multi-child node in ManicManfred");
    }

    private boolean verifyFirstMultiChildNode(JsonNode node, ArticyDatabase db) {
        if (node == null || !node.has("Id")) return false;
        long id = ArticyDatabase.parseHexId(node.get("Id").asText());
        ArticyObject parent = db.getObject(id, ArticyObject.class);
        JsonNode children = node.get("Children");
        if (parent != null && children != null && children.isArray()) {
            List<Long> expected = new ArrayList<>();
            for (JsonNode c : children) {
                long cid = ArticyDatabase.parseHexId(c.get("Id").asText());
                if (db.getObject(cid, ArticyObject.class) != null) {
                    expected.add(cid);
                }
            }
            if (expected.size() >= 3) {
                List<Long> actual = new ArrayList<>();
                for (ArticyObject child : parent.getChildren()) {
                    actual.add(child.getId());
                }
                assertEquals(expected, actual, "children order must match hierarchy.json exactly");
                return true;
            }
        }
        if (children != null && children.isArray()) {
            for (JsonNode c : children) {
                if (verifyFirstMultiChildNode(c, db)) return true;
            }
        }
        return false;
    }

    @Test
    public void loaderSkipsExcludedPackagesAndHandlesMalformedNestedNulls(@TempDir java.nio.file.Path tmp) throws IOException {
        Files.write(tmp.resolve("manifest.json"), (
                "{"
                        + "\"GlobalVariables\":{\"FileName\":\"vars.json\"},"
                        + "\"ObjectDefinitions\":{\"FileName\":\"defs.json\"},"
                        + "\"Packages\":["
                        + "{\"IsIncluded\":false,\"Files\":{\"Objects\":{\"FileName\":\"missing_excluded.json\"}}},"
                        + "{\"IsIncluded\":true,\"Files\":{\"Objects\":{\"FileName\":\"objs.json\"}}}"
                        + "]"
                        + "}"
        ).getBytes(StandardCharsets.UTF_8));

        Files.write(tmp.resolve("vars.json"), (
                "{\"GlobalVariables\":["
                        + "{\"Namespace\":null,\"Variables\":[]},"
                        + "{\"Namespace\":\"GS\",\"Variables\":["
                        + "{\"Variable\":\"broken\",\"Type\":null,\"Value\":\"1\"},"
                        + "{\"Variable\":\"ok\",\"Type\":\"Integer\",\"Value\":\"42\"}"
                        + "]}"
                        + "]}"
        ).getBytes(StandardCharsets.UTF_8));

        Files.write(tmp.resolve("defs.json"), (
                "{\"ObjectDefinitions\":[{"
                        + "\"Type\":\"DualFeature\",\"Class\":\"Entity\",\"InheritsFrom\":\"Entity\","
                        + "\"Template\":{\"Features\":["
                        + "{\"TechnicalName\":\"F1\",\"Properties\":[{\"Property\":\"Value\",\"Type\":\"Integer\"}]},"
                        + "{\"TechnicalName\":\"F2\",\"Properties\":[{\"Property\":\"Value\",\"Type\":\"String\"}]}"
                        + "]}"
                        + "}]}"
        ).getBytes(StandardCharsets.UTF_8));

        Files.write(tmp.resolve("objs.json"), (
                "{\"Objects\":[{"
                        + "\"Type\":\"Path\",\"Properties\":{"
                        + "\"Id\":\"0x50\",\"TechnicalName\":\"P_Trail\","
                        + "\"Color\":{\"r\":1,\"g\":1,\"b\":1,\"a\":1},"
                        + "\"Vertices\":[{\"x\":1.5,\"y\":2.5},{\"x\":10.0,\"y\":20.0}],"
                        + "\"Transform\":{\"Pivot\":{\"x\":0,\"y\":0},\"Rotation\":45,\"Translation\":{\"x\":3,\"y\":4},\"Matrix\":[1,0,0,0,1,0,3,4,1]},"
                        + "\"StartCap\":\"Arrow\",\"EndCap\":\"Round\",\"LineWidth\":3.25"
                        + "}},"
                        + "{\"Type\":\"DialogueFragment\",\"Properties\":{"
                        + "\"Id\":\"0x60\",\"TechnicalName\":\"DF_BrokenPin\","
                        + "\"OutputPins\":[{\"Id\":null},{\"Id\":\"0x61\",\"Connections\":[{\"Target\":null,\"TargetPin\":\"0x62\"},{\"Target\":\"0x50\",\"TargetPin\":\"0x51\"}]}]"
                        + "}}]}"
        ).getBytes(StandardCharsets.UTF_8));

        ArticyDatabase db = new ArticyDatabase();
        ArticyVariableManager vm = new ArticyVariableManager();
        assertDoesNotThrow(() -> new ArticyLoader(db, vm).loadFromDirectory(tmp.toString()));

        assertEquals(42, vm.getVariable("GS", "ok"));
        ObjectDefinition def = db.getDefinition("DualFeature");
        assertNotNull(def);
        assertEquals("Integer", def.getPropertyType("F1", "Value"));
        assertEquals("String", def.getPropertyType("F2", "Value"));

        Path p = db.getObjectByTechnicalName("P_Trail", Path.class);
        assertNotNull(p);
        assertEquals("#FFFFFF", p.getColor(), "alpha == 1 should stay #RRGGBB");
        assertEquals(2, p.getVertices().size());
        assertEquals(new Vertex(1.5, 2.5), p.getVertices().get(0));
        assertEquals(45.0, p.getTransformRotation(), 0.0001);
        assertEquals(9, p.getTransformMatrix().length);
        assertEquals("Arrow", p.getStartCap());
        assertEquals("Round", p.getEndCap());
        assertEquals(3.25, p.getLineWidth(), 0.0001);

        DialogueFragment df = db.getObjectByTechnicalName("DF_BrokenPin", DialogueFragment.class);
        assertNotNull(df);
        assertEquals(1, df.getOutputPins().size());
        assertEquals(1, df.getOutputPins().get(0).getConnections().size());
    }

    // --- ArticyObject deepCopy, mutation rollback, localized property ---

    @Test
    @SuppressWarnings("unchecked")
    public void deepCopyIsolatesNestedListsMapsAndDoubleArrays() {
        Zone zone = new Zone();
        zone.setId(1L);
        zone.setTransformMatrix(new double[]{1, 0, 0, 0, 1, 0, 0, 0, 1});
        List<String> tags = new ArrayList<>(Arrays.asList("a", "b"));
        Map<String, Object> nested = new LinkedHashMap<>();
        nested.put("score", 10);
        nested.put("list", new ArrayList<>(Arrays.asList(1, 2)));
        zone.putFeatureProperty("Meta", "Tags", tags);
        zone.putFeatureProperty("Meta", "Nested", nested);
        zone.setProperty("DisplayName", "Dirty");

        Zone copy = (Zone) zone.deepCopy(1);
        assertTrue(copy.getMutatedPropertiesView().isEmpty(), "fresh clone starts with no mutated properties");

        // Mutate clone nested collections and matrix.
        ((List<String>) copy.getProperty("Meta.Tags")).add("c");
        Map<String, Object> copyNested = (Map<String, Object>) copy.getProperty("Meta.Nested");
        copyNested.put("score", 99);
        ((List<Integer>) copyNested.get("list")).add(3);
        copy.getTransformMatrix()[0] = 42.0;

        // Base remains completely untouched.
        assertEquals(Arrays.asList("a", "b"), zone.getProperty("Meta.Tags"));
        assertEquals(10, ((Map<String, Object>) zone.getProperty("Meta.Nested")).get("score"));
        assertEquals(Arrays.asList(1, 2), ((Map<String, Object>) zone.getProperty("Meta.Nested")).get("list"));
        assertEquals(1.0, zone.getTransformMatrix()[0], 0.0001);
    }

    @Test
    public void revertMutatedPropertiesAndRestorePropertyState() {
        Entity e = new Entity();
        e.putFeatureProperty("Stats", "Hp", 100);
        e.putFeatureProperty("Stats", "Note", null);

        e.setProperty("Stats.Hp", 80);
        e.setProperty("Stats.Hp", 50);
        e.setProperty("Stats.Note", "hurt");
        assertTrue(e.getMutatedPropertiesView().contains("Stats.Hp"));
        assertTrue(e.getMutatedPropertiesView().contains("Stats.Note"));

        // Revert restores original authored defaults (including null!).
        e.revertMutatedProperties();
        assertEquals(100, e.getProperty("Stats.Hp"));
        assertNull(e.getProperty("Stats.Note"));
        assertTrue(e.getMutatedPropertiesView().isEmpty());

        // restorePropertyState with wasMutated = false clears dirty flag.
        e.setProperty("Stats.Hp", 60);
        assertTrue(e.hasMutatedProperties());
        e.restorePropertyState("Stats.Hp", 100, false);
        assertEquals(100, e.getProperty("Stats.Hp"));
        assertFalse(e.hasMutatedProperties());

        // restorePropertyState with wasMutated = true keeps dirty flag.
        e.restorePropertyState("Stats.Hp", 75, true);
        assertEquals(75, e.getProperty("Stats.Hp"));
        assertTrue(e.getMutatedPropertiesView().contains("Stats.Hp"));
    }

    @Test
    public void localizedPropertyAndDialogueFragmentSpeakerAndVoAsset() throws IOException {
        LocalizationManager loc = new LocalizationManager();
        loc.loadFromStream(new ByteArrayInputStream(
                ("{\"Greeting.Text\":{\"en\":{\"Text\":\"Hello!\",\"VOAsset\":\"0x0100000000009999\"}}}")
                        .getBytes(StandardCharsets.UTF_8)));

        DialogueFragment df = new DialogueFragment();
        df.setLocalization(loc);
        df.setText("Greeting.Text");
        df.putFeatureProperty("Custom", "Line", "Greeting.Text");

        assertEquals("Hello!", df.getText());
        assertEquals("Greeting.Text", df.getTextKey());
        assertEquals("Greeting.Text", df.getRawText());
        assertEquals("0x0100000000009999", df.getTextVoAsset());
        assertEquals("Hello!", df.getLocalizedProperty("Custom.Line"));

        // Speaker setProperty accepts Number, ArticyObject, and hex String.
        assertTrue(df.setProperty("Speaker", 123L));
        assertEquals(123L, df.getSpeakerId());
        Entity speaker = new Entity();
        speaker.setId(456L);
        assertTrue(df.setProperty("Speaker", speaker));
        assertEquals(456L, df.getSpeakerId());
        assertTrue(df.setProperty("Speaker", "0x010000000000000A"));
        assertEquals(0x010000000000000AL, df.getSpeakerId());
    }

    // --- ArticyResourceProvider.forZipStream ---

    @Test
    public void zipStreamProviderLoadsDraculaArchiveWithoutFileAccess() throws IOException {
        ArticyDatabase db = new ArticyDatabase();
        ArticyVariableManager vm = new ArticyVariableManager();

        try (InputStream in = new FileInputStream(DRACULA_ARCHIVE);
             ArticyResourceProvider provider = ArticyResourceProvider.forZipStream(in)) {
            assertTrue(provider.exists("manifest.json"));
            assertTrue(provider.exists("Assets/Images/Stake.png"), "Windows backslashes must be normalized to /");
            assertFalse(provider.exists("../secret.txt"));
            assertThrows(IOException.class, () -> provider.open("../secret.txt"));
            assertFalse(provider.listEntries().isEmpty());

            new ArticyLoader(db, vm).load(provider);
        }

        assertTrue(db.size() > 100, "Dracula archive loaded from InputStream should populate full database");
        assertNotNull(db.getObjectByTechnicalName("Ntt_0D0E25AA", ArticyObject.class));
        assertNotNull(db.getObjectByTechnicalName("DFr_A09EA63E", DialogueFragment.class));
    }
}
