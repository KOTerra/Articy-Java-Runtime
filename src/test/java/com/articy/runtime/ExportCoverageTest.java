package com.articy.runtime;

import com.articy.runtime.core.ArticyDatabase;
import com.articy.runtime.core.ArticyLoader;
import com.articy.runtime.core.ObjectDefinition;
import com.articy.runtime.core.ScriptMethodDef;
import com.articy.runtime.logic.ArticyVariableManager;
import com.articy.runtime.model.ArticyObject;
import com.articy.runtime.model.Connection;
import com.articy.runtime.model.LocationImage;
import com.articy.runtime.model.LocationText;
import com.articy.runtime.model.Pin;
import com.articy.runtime.model.Vertex;
import com.articy.runtime.model.Zone;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Verifies that the newly retained export data is reachable through the public API against the
 * REAL exports (not synthetic fixtures), with concrete asserted values. Each loader instance is
 * constructed directly so both the {@link ArticyDatabase} and the {@link ArticyVariableManager}
 * are available without touching the shared static session.
 */
public class ExportCoverageTest {

    private static final String MANIC = "exports/Articy-ManicManfred-Export-json";
    private static final String DRACULA = "exports/Articy-Dracula-Export-json";
    private static final String TEST_PROJECT = "exports/Articy-Test-Project-json";

    /**
     * The Strafe-Overdead export lives outside this repository, so its location is resolved at
     * runtime instead of being hard-coded to one developer's machine. Set {@code -Dstrafe.export=...}
     * or the {@code STRAFE_EXPORT} environment variable to point at it; otherwise a few conventional
     * checkout locations are probed. Tests that need it are skipped when it cannot be found.
     */
    private static final String STRAFE = resolveStrafeExport();

    private static String resolveStrafeExport() {
        String configured = System.getProperty("strafe.export", System.getenv("STRAFE_EXPORT"));
        if (configured != null && !configured.isEmpty()) {
            return configured;
        }
        String suffix = "/StrafeOverdead/assets/articy/Strafe-Overdead-test";
        String[] roots = {
            "../Strafe-Overdead",
            "../../Strafe-Overdead",
            System.getProperty("user.home") + "/REPOSITORIES/Strafe-Overdead",
            "C:/Strafe-Overdead",
        };
        for (String root : roots) {
            String candidate = root + suffix;
            if (new java.io.File(candidate, "manifest.json").isFile()) {
                return candidate;
            }
        }
        return null;
    }

    /** Skips the calling test when the external Strafe-Overdead export is not available. */
    private static void requireStrafeExport() {
        org.junit.jupiter.api.Assumptions.assumeTrue(STRAFE != null,
                "Strafe-Overdead export not found; set -Dstrafe.export=<dir> to run this test");
    }

    /** Holds a loaded database + its variable manager. */
    private static final class Loaded {
        final ArticyDatabase db;
        final ArticyVariableManager vars;
        Loaded(ArticyDatabase db, ArticyVariableManager vars) { this.db = db; this.vars = vars; }
    }

    private Loaded load(String dir) throws Exception {
        ArticyDatabase db = new ArticyDatabase();
        ArticyVariableManager vars = new ArticyVariableManager();
        new ArticyLoader(db, vars).loadFromDirectory(dir);
        return new Loaded(db, vars);
    }

    // --- TASK 1: enum definitions -------------------------------------------------------------

    @Test
    public void enumDefinitionResolvesBothDirections() throws Exception {
        ArticyDatabase db = load(DRACULA).db;

        ObjectDefinition cam = db.getDefinition("CameraAngle");
        assertNotNull(cam, "CameraAngle definition must exist");
        assertTrue(cam.isEnum(), "CameraAngle must be flagged as an enum");

        // name -> int
        assertEquals(Integer.valueOf(0), cam.getEnumValue("camMedium"));
        assertEquals(Integer.valueOf(3), cam.getEnumValue("camShoulder"));

        // int -> name
        assertEquals("camMedium", cam.getEnumName(0));
        assertEquals("camCloseUp", cam.getEnumName(2));

        // int -> display name
        assertEquals("Medium", cam.getEnumDisplayName(0));
        assertEquals("Close Up", cam.getEnumDisplayName(2));

        // convenient database-level resolution
        assertEquals("camTotal", db.resolveEnumName("CameraAngle", 1));
        assertEquals("Shoulder", db.resolveEnumDisplayName("CameraAngle", 3));
        assertNotNull(db.getEnumDefinition("CameraAngle"));
        assertNull(db.getEnumDefinition("Zone"), "non-enum types must not resolve as enums");
    }

    @Test
    public void objectStoresRawEnumIntResolvableViaDefinition() throws Exception {
        ArticyDatabase db = load(DRACULA).db;
        // A Dracula DialogueLine's CameraAngle property is the raw int 0.
        ArticyObject line = db.getObject("0x0100000000004156", ArticyObject.class);
        assertNotNull(line, "DialogueLine 0x0100000000004156 must exist");
        int raw = line.getPropertyAsInt("CameraAngle", -1);
        assertEquals(0, raw, "CameraAngle is stored as the raw int 0");
        assertEquals("camMedium", db.resolveEnumName("CameraAngle", raw));
    }

    @Test
    public void propertyTypeMetadataIsRetained() throws Exception {
        ArticyDatabase db = load(MANIC).db;
        ObjectDefinition zone = db.getDefinition("Zone");
        assertNotNull(zone);

        // Array + ItemType lets a host tell an object-reference array from a plain value.
        assertEquals("Array", zone.getPropertyType("Vertices"));
        assertEquals("Point", zone.getPropertyItemType("Vertices"));
        // ShapeType's declared type is an enum type name, and that enum resolves.
        assertEquals("ShapeType", zone.getPropertyType("ShapeType"));
        assertNotNull(db.getEnumDefinition("ShapeType"),
                "ShapeType property type points at a real enum definition");

        // Feature property types are retained too (Soundfile.Sound is an Id reference).
        ObjectDefinition dc = db.getDefinition("DialogChoice");
        assertEquals("Id", dc.getPropertyType("Sound"));
    }

    // --- TASK 2: spatial data -----------------------------------------------------------------

    @Test
    public void zoneRetainsVerticesTransformAndShape() throws Exception {
        ArticyDatabase db = load(DRACULA).db;
        Zone zone = db.getObject("0x01000000000013D4", Zone.class);
        assertNotNull(zone, "Dracula Zone 0x01000000000013D4 must exist");

        List<Vertex> verts = zone.getVertices();
        assertEquals(19, verts.size(), "this zone is a 19-point polygon");
        assertEquals(10.909092903137207, verts.get(0).getX(), 1e-6);
        assertEquals(104.2424087524414, verts.get(0).getY(), 1e-6);

        assertEquals(5, zone.getShapeType());
        assertNotNull(zone.getTransformPivot());
        assertEquals(123.8287124633789, zone.getTransformPivot().getX(), 1e-6);
        assertNotNull(zone.getTransformTranslation());
        assertEquals(0.0, zone.getTransformRotation(), 1e-9);
        assertEquals(9, zone.getTransformMatrix().length, "3x3 matrix flattened to 9 elements");
    }

    @Test
    public void locationImageRetainsImageAssetAndMetadata() throws Exception {
        ArticyDatabase db = load(DRACULA).db;
        LocationImage img = db.getObject("0x0100000000003719", LocationImage.class);
        assertNotNull(img, "Dracula LocationImage 0x0100000000003719 must exist");

        assertEquals(ArticyDatabase.parseHexId("0x0100000000003709"), img.getImageAssetId());
        assertEquals(1094, img.getCachedImageWidth());
        assertEquals(668, img.getCachedImageHeight());
        assertEquals(1.0, img.getImageOpacity(), 1e-9);
        assertTrue(img.hasClipRect());
        assertEquals(1.0, img.getClipRectW(), 1e-9);
        assertEquals(3, img.getShapeType());
        assertFalse(img.getVertices().isEmpty());
    }

    @Test
    public void locationTextRetainsForcedSize() throws Exception {
        ArticyDatabase db = load(DRACULA).db;
        LocationText text = db.getObject("0x0100000000004140", LocationText.class);
        assertNotNull(text, "Dracula LocationText 0x0100000000004140 must exist");

        assertEquals(273.333254664145, text.getForcedWidth(), 1e-6);
        assertEquals(108.00000115081592, text.getForcedHeight(), 1e-6);
        assertFalse(text.getVertices().isEmpty());
        assertEquals(3, text.getShapeType());
    }

    @Test
    public void spatialDataDegradesGracefullyWhenAbsent() throws Exception {
        requireStrafeExport();
        // Strafe carries no location objects at all — loading must not throw and there are no zones.
        ArticyDatabase db = load(STRAFE).db;
        assertTrue(db.getObjectsOfType(Zone.class).isEmpty());
        assertTrue(db.getObjectsOfType(LocationImage.class).isEmpty());
    }

    // --- TASK 3: connection colour, variable description, manifest ----------------------------

    @Test
    public void connectionColourIsRetained() throws Exception {
        ArticyDatabase db = load(DRACULA).db;
        Pin pin = db.getPin(ArticyDatabase.parseHexId("0x0100000000004151"));
        assertNotNull(pin, "output pin 0x0100000000004151 must exist");
        assertFalse(pin.getConnections().isEmpty());
        Connection conn = pin.getConnections().get(0);
        // r=0.78431374 g=0.8862745 b=0.90588236 -> #C8E2E7
        assertEquals("#C8E2E7", conn.getColor());
    }

    @Test
    public void variableDescriptionIsRetained() throws Exception {
        ArticyVariableManager vars = load(MANIC).vars;
        assertEquals("True after knocking down the therapist in the cell.",
                vars.getVariableDescription("GameState", "therapist_knockedOut"));
        assertEquals("True after talking about that topic with the therapist.",
                vars.getVariableDescription("GameState", "memory"));
        // Value + type still work as before.
        assertNotNull(vars.getVariable("GameState", "therapist_knockedOut"));
    }

    @Test
    public void manifestMetadataIsRetained() throws Exception {
        ArticyDatabase db = load(DRACULA).db;
        assertEquals("Dracula ", db.getProjectName());
        assertEquals("fa4ff0cf-e346-4035-ac89-1195f0654062", db.getProjectGuid());

        assertTrue(db.getAvailableLanguages().contains("en"));
        assertTrue(db.isVoiceOverLanguage("en"));
        assertEquals(Integer.valueOf(127), db.getArticyLanguageId("en"));
        assertEquals(Integer.valueOf(128), db.getArticyLanguageId("de"));
    }

    // --- ALREADY DONE: script method parameters in both schemas -------------------------------

    @Test
    public void legacyScriptMethodParametersAreParsed() throws Exception {
        ArticyDatabase db = load(TEST_PROJECT).db;

        ScriptMethodDef print = db.getScriptMethod("print");
        assertNotNull(print, "legacy 'print' method must be loaded");
        assertEquals(1, print.getParameterCount());
        assertEquals("System.String", print.getParameterTypes().get(0));

        ScriptMethodDef pan = db.getScriptMethod("cameraPan");
        assertNotNull(pan);
        assertEquals(3, pan.getParameterCount(), "cameraPan has 3 params in the legacy schema");
    }

    @Test
    public void modernScriptMethodParametersAreParsed() throws Exception {
        requireStrafeExport();
        ArticyDatabase db = load(STRAFE).db;

        ScriptMethodDef spawn = db.getScriptMethod("spawnNPC");
        assertNotNull(spawn, "modern 'spawnNPC' method must be loaded");
        assertEquals(3, spawn.getParameterCount(),
                "modern Parameters schema must yield 3 params (was 0 before the fix)");
        assertEquals("string", spawn.getParameterTypes().get(0));
        assertEquals("float", spawn.getParameterTypes().get(1));
        assertEquals("float", spawn.getParameterTypes().get(2));
        assertEquals("bool", spawn.getReturnType());
        assertEquals(3, spawn.getParameterNames().size(), "modern schema carries parameter names");

        ScriptMethodDef rot = db.getScriptMethod("cameraRotate");
        assertNotNull(rot);
        assertEquals(2, rot.getParameterCount());
        assertEquals("float", rot.getParameterTypes().get(0));
        assertEquals("float", rot.getParameterTypes().get(1));
        assertEquals("bool", rot.getReturnType());
    }
}
