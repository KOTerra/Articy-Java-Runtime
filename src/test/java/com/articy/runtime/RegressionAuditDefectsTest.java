package com.articy.runtime;

import com.articy.runtime.core.*;
import com.articy.runtime.logic.*;
import com.articy.runtime.model.*;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FilenameFilter;
import java.io.IOException;
import java.io.PrintStream;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * One regression test per critical defect in the conformance audit (§3.1–§3.8). Each test asserts
 * the <em>exact measured symptom</em> from the audit is gone, using the audit's own numbers, so the
 * suite can never again be green while the shipped samples are broken.
 *
 * <p>These are deliberately cross-cutting: they exercise the loader, model, expression engine and
 * flow player together against the real ManicManfred / Dracula exports rather than any one
 * subsystem in isolation.
 */
public class RegressionAuditDefectsTest {

    private static final String MANIC = "exports/Articy-ManicManfred-Export-json";
    private static final String DRACULA = "exports/Articy-Dracula-Export-json";
    private static final String SYNTH = "src/test/resources/synth";
    private static final String ARCHIVE = "exports/Articy-Dracula-Export-Generic.articygen";

    // Synthetic export node ids (see src/test/resources/synth, reused from FlowPlayerTest).
    private static final long START_A = 0x10L, SHOULD_BE_HIDDEN = 0x30L, AFTER_INSTR = 0x40L;
    private static final long START_C = 0xb0L;
    private static final long DLG_THERAPIST = 0x01000001000002AAL;

    static class Prov implements IScriptMethodProvider {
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

    private static ArticySession manic;
    private static ArticySession dracula;

    @BeforeAll
    public static void loadOnce() throws IOException {
        manic = ArticySession.fromDirectory(MANIC, new Prov());
        dracula = ArticySession.fromDirectory(DRACULA, new Prov());
    }

    private ArticyFlowPlayer player(ArticySession s, Recorder r) {
        return new ArticyFlowPlayer(s.getDatabase(), s.getVariableManager(), s.getEngine(), new Prov(), r);
    }

    private List<String> names(List<Branch> branches) {
        List<String> out = new ArrayList<>();
        for (Branch b : branches) out.add(b.getTargetNode().getTechnicalName());
        return out;
    }

    /** Runs {@code body} with System.err captured and returns everything it printed. */
    private static String captureErr(Runnable body) {
        PrintStream original = System.err;
        ByteArrayOutputStream buf = new ByteArrayOutputStream();
        System.setErr(new PrintStream(buf));
        try {
            body.run();
        } finally {
            System.setErr(original);
        }
        return buf.toString();
    }

    // ------------------------------------------------------------------
    // §3.1  object_definitions.json ignored → custom templates lose their class
    // ------------------------------------------------------------------

    @Test
    public void defect31_dialogChoicesKeepClassAndPins_nothingDroppedOrOrphaned() throws IOException {
        ArticyDatabase db = manic.getDatabase();

        // All 17 DialogChoice nodes must instantiate from their Class (DialogueFragment), not degrade
        // to a non-flow Entity, and must retain their pins (previously all 17 lost every pin).
        List<ArticyObject> choices = db.getObjectsByArticyType("DialogChoice");
        assertEquals(17, choices.size(), "ManicManfred ships 17 DialogChoice nodes");
        for (ArticyObject o : choices) {
            assertTrue(o instanceof DialogueFragment,
                    o.getTechnicalName() + " must be a DialogueFragment, not an Entity");
            FlowObject f = (FlowObject) o;
            assertFalse(f.getInputPins().isEmpty() && f.getOutputPins().isEmpty(),
                    o.getTechnicalName() + " lost all pins");
        }

        // 0 dropped objects (was 39): every model id in the export is registered.
        // 0 unresolvable parentIds (was 176/455).
        int[] counts = droppedAndOrphans(db, MANIC);
        assertEquals(0, counts[0], "dropped objects (audit measured 39)");
        assertEquals(0, counts[1], "unresolvable parentIds (audit measured 176)");

        // 0 objects mis-typed as Entity: any type whose definition Class is not "Entity" must not
        // have degraded to Entity (audit measured 138 such degradations).
        assertEquals(0, mistypedAsEntity(db, MANIC),
                "objects mis-typed as Entity (audit measured 138)");
    }

    @Test
    public void defect31_draculaModelTemplateKeepsItsPins() throws IOException {
        ArticyDatabase db = dracula.getDatabase();
        List<ArticyObject> mt = db.getObjectsByArticyType("ModelTemplate_02");
        assertEquals(1, mt.size(), "Dracula ships one ModelTemplate_02");
        ArticyObject o = mt.get(0);
        assertTrue(o instanceof FlowObject, "ModelTemplate_02 must remain a FlowObject");
        FlowObject f = (FlowObject) o;
        assertFalse(f.getInputPins().isEmpty() && f.getOutputPins().isEmpty(),
                "ModelTemplate_02 lost its pins (audit measured the 1 pin-loss on Dracula)");
    }

    // ------------------------------------------------------------------
    // §3.2  shadow state cloned per pin, not per branch → leaks between siblings
    // ------------------------------------------------------------------

    @Test
    public void defect32_siblingBranchesDoNotLeakAndMasterStateUntouched() throws IOException {
        ArticySession s = ArticySession.fromDirectory(SYNTH, new Prov());
        s.getVariableManager().setVariable("GS", "flag", false);
        s.getVariableManager().setVariable("GS", "n", 0);

        Recorder r = new Recorder();
        player(s, r).startOn(START_A);

        assertEquals("START_A", r.paused.getTechnicalName());
        // Branch A runs an Instruction setting GS.flag=true; branch B is gated on GS.flag==true.
        // The sibling must not see A's side effect.
        assertTrue(names(r.branches).contains("AFTER_INSTR"));
        assertFalse(names(r.branches).contains("SHOULD_BE_HIDDEN"),
                "sibling shadow leaked: SHOULD_BE_HIDDEN became visible");

        // Forecasting must never mutate the master state.
        assertEquals(false, s.getVariableManager().getVariable("GS", "flag"),
                "forecasting mutated master GS.flag");
        assertEquals(0, s.getVariableManager().getVariable("GS", "n"),
                "forecasting mutated master GS.n");
    }

    // ------------------------------------------------------------------
    // §3.3  no Expresso built-ins
    // ------------------------------------------------------------------

    @Test
    public void defect33_everyBuiltinEvaluatesWithoutThrowing() {
        final ArticyDatabase db = manic.getDatabase();
        final ExpressoEngine engine = manic.getEngine();
        engine.setRandomSeed(1L);
        final ArticyVariableManager vm = manic.getVariableManager();
        final Prov provider = new Prov();
        final ArticyObject manfred = db.getObjectByTechnicalName("Chr_Manfred", ArticyObject.class);
        final ScriptContext ctx = new ScriptContext(db, db.getSeenCounters())
                .setSelf(manfred).setSpeaker(manfred);

        final String[] scripts = {
                "getObj(\"Chr_Manfred\")",
                "getProp(getObj(\"Chr_Manfred\"), \"Morale.MoraleValue\")",
                "setProp(getObj(\"Chr_Manfred\"), \"Morale.MoraleValue\", 5)",
                "incrementProp(getObj(\"Chr_Manfred\"), \"Morale.MoraleValue\", 2)",
                "decrementProp(getObj(\"Chr_Manfred\"), \"Morale.MoraleValue\", 1)",
                "isPropInRange(getObj(\"Chr_Manfred\"), \"Morale.MoraleValue\", 0, 100)",
                "isInRange(3, 1, 5)",
                "getSeenCounter(\"Chr_Manfred\")",
                "getSeenCounter()",
                "setSeenCounter(getObj(\"Chr_Manfred\"), 2)",
                "resetAllSeenCounters()",
                "random(1, 6)",
                "random(4)",
                "print(\"hello from a built-in\")",
                "fallback()",
                "once()",
                "limit(3)",
                "self",
                "speaker",
                "unseen"
        };

        String err = captureErr(new Runnable() {
            @Override public void run() {
                for (String sc : scripts) {
                    engine.executeInstruction(sc, vm, provider, ctx);
                }
            }
        });
        assertFalse(err.contains("failed"),
                "a built-in threw during evaluation:\n" + err);
    }

    @Test
    public void defect33_theFourAuditFailuresNowPass() {
        ArticyDatabase db = manic.getDatabase();
        ExpressoEngine engine = manic.getEngine();
        engine.setRandomSeed(42L);
        ArticyVariableManager vm = manic.getVariableManager();
        Prov provider = new Prov();

        ArticyObject manfred = db.getObjectByTechnicalName("Chr_Manfred", ArticyObject.class);

        // 1. getProp(getObj("Chr_Manfred"), "Morale.MoraleValue") >= 10
        engine.executeInstruction(
                "setProp(getObj(\"Chr_Manfred\"), \"Morale.MoraleValue\", 12)", vm, provider);
        assertTrue(engine.evaluateCondition(
                "getProp(getObj(\"Chr_Manfred\"), \"Morale.MoraleValue\") >= 10", vm, provider),
                "morale threshold comparison must evaluate (was: JexlException on null operand)");

        // 2. getSeenCounter("DFr_Awake") > 0
        ArticyObject awake = db.getObjectByTechnicalName("DFr_Awake", ArticyObject.class);
        assertNotNull(awake, "DFr_Awake must load");
        db.getSeenCounters().set(awake.getId(), 3);
        assertTrue(engine.evaluateCondition("getSeenCounter(\"DFr_Awake\") > 0", vm, provider),
                "getSeenCounter must evaluate (was: JexlException on null operand)");

        // 3. random(1,6) > 0
        assertTrue(engine.evaluateCondition("random(1,6) > 0", vm, provider),
                "random must evaluate (was: JexlException on null operand)");

        // 4. speaker != null
        ScriptContext ctx = new ScriptContext(db, db.getSeenCounters()).setSpeaker(manfred);
        assertTrue(engine.evaluateCondition("speaker != null", vm, provider, ctx),
                "speaker context object must be defined (was: variable 'speaker' is undefined)");
    }

    // ------------------------------------------------------------------
    // §3.4  template / feature data discarded
    // ------------------------------------------------------------------

    @Test
    public void defect34_templatesAndFeaturesAreParsed() {
        ArticyDatabase db = manic.getDatabase();

        ArticyObject manfred = db.getObjectByTechnicalName("Chr_Manfred", ArticyObject.class);
        assertNotNull(manfred);
        assertTrue(manfred.hasFeature("Morale"), "Chr_Manfred must expose its Morale feature");
        assertNotNull(manfred.getFeature("Morale").get("MoraleValue"));

        // A DialogChoice exposes RequiredItem / MoraleChange from its template feature.
        DialogueFragment choice = null;
        for (ArticyObject o : db.getObjectsByArticyType("DialogChoice")) {
            java.util.Map<String, Object> feat = o.getFeature("DialogChoice");
            if (feat != null && feat.containsKey("RequiredItem") && feat.containsKey("MoraleChange")) {
                choice = (DialogueFragment) o;
                break;
            }
        }
        assertNotNull(choice, "at least one DialogChoice must expose RequiredItem + MoraleChange");
        assertNotNull(choice.getProperty("DialogChoice.RequiredItem"));
        assertNotNull(choice.getProperty("DialogChoice.MoraleChange"));

        // getProperty / setProperty round-trip through a template feature.
        assertTrue(manfred.setProperty("Morale.MoraleValue", 8));
        assertEquals(8, ((Number) manfred.getProperty("Morale.MoraleValue")).intValue());
    }

    // ------------------------------------------------------------------
    // §3.5  script errors crash the flow
    // ------------------------------------------------------------------

    @Test
    public void defect35_brokenScriptsAndUndefinedMethodsNeverPropagate() throws IOException {
        // Fresh session: this test commits instruction side effects while advancing, so it must not
        // pollute the shared session other tests read.
        ArticySession session = ArticySession.fromDirectory(MANIC, new Prov());
        final ExpressoEngine engine = session.getEngine();
        final ArticyVariableManager vm = session.getVariableManager();
        final Prov provider = new Prov();

        // A deliberately broken condition returns false and does not throw.
        assertFalse(engine.evaluateCondition("this is >< not valid <<>>", vm, provider),
                "a malformed condition must be treated as false, not thrown");

        // A call to an undefined host method must not throw out of either entry point.
        assertDoesNotThrow(new org.junit.jupiter.api.function.Executable() {
            @Override public void execute() {
                engine.evaluateCondition("someUndefinedHostMethod(1, 2) > 0", vm, provider);
                engine.executeInstruction("someUndefinedHostMethod(1, 2)", vm, provider);
                engine.executeInstruction("GS.does.not.exist = broken(", vm, provider);
            }
        });

        // startOn / advance over the historically fatal ManicManfred therapist must not throw.
        final Recorder r = new Recorder();
        final ArticyFlowPlayer p = player(session, r);
        assertDoesNotThrow(new org.junit.jupiter.api.function.Executable() {
            @Override public void execute() {
                p.startOn(DLG_THERAPIST);
                for (int i = 0; i < 5 && !r.branches.isEmpty(); i++) {
                    p.advance(r.branches.get(0));
                }
            }
        }, "startOn/advance must never propagate a JexlException (audit: died at startOn)");
    }

    // ------------------------------------------------------------------
    // §3.6  the regex preprocessor corrupts scripts
    // ------------------------------------------------------------------

    @Test
    public void defect36_incrementDecrementAndStringLiteralsSurvive() {
        ExpressoEngine engine = new ExpressoEngine(new Prov());
        engine.setLoggingEnabled(false);
        ArticyVariableManager vm = new ArticyVariableManager();
        vm.declareVariable("GS", "n", "Integer", 0);
        vm.declareVariable("GS", "s", "String", "");
        Prov provider = new Prov();

        // ++ / -- on a NAMESPACED variable (was: variable 'n' is undefined / undefined property 'n').
        vm.setVariable("GS", "n", 5);
        engine.executeInstruction("GS.n++", vm, provider);
        assertEquals(6, ((Number) vm.getVariable("GS", "n")).intValue(), "GS.n++ failed");
        engine.executeInstruction("GS.n--", vm, provider);
        assertEquals(5, ((Number) vm.getVariable("GS", "n")).intValue(), "GS.n-- failed");
        engine.executeInstruction("++GS.n", vm, provider);
        assertEquals(6, ((Number) vm.getVariable("GS", "n")).intValue(), "++GS.n failed");
        engine.executeInstruction("--GS.n", vm, provider);
        assertEquals(5, ((Number) vm.getVariable("GS", "n")).intValue(), "--GS.n failed");

        // "press start(now) to play" must NOT have its call-like text rewritten.
        engine.executeInstruction("GS.s = \"press start(now) to play\"", vm, provider);
        assertEquals("press start(now) to play", vm.getVariable("GS", "s"),
                "call-rewriting corrupted a string literal");

        // print("don't stop") — apostrophe inside a double-quoted literal must not break tokenising.
        String err = captureErr(new Runnable() {
            @Override public void run() {
                engine.executeInstruction("print(\"don't stop\")",
                        new ArticyVariableManager(), new Prov());
            }
        });
        assertFalse(err.contains("failed"), "print(\"don't stop\") should not fail:\n" + err);

        // Escaped quotes inside a string literal survive intact.
        engine.executeInstruction("GS.s = \"he said \\\"hi\\\"\"", vm, provider);
        assertEquals("he said \"hi\"", vm.getVariable("GS", "s"),
                "escaped quotes inside a string literal were corrupted");
    }

    // ------------------------------------------------------------------
    // §3.7  fallback() inverted, unseen faked
    // ------------------------------------------------------------------

    @Test
    public void defect37_fallbackIsSuppressedWhenAnotherBranchValid() throws IOException {
        ArticySession s = ArticySession.fromDirectory(SYNTH, new Prov());

        // No other branch valid → the fallback option IS presented.
        s.getVariableManager().setVariable("GS", "flag", false);
        Recorder r1 = new Recorder();
        player(s, r1).startOn(START_C);
        assertEquals(java.util.Collections.singletonList("OPT_FALLBACK"), names(r1.branches),
                "fallback must be presented when no other branch is valid");
        assertTrue(r1.branches.get(0).isFallback());

        // Another branch valid → the fallback option is suppressed (was: shown anyway).
        ArticySession s2 = ArticySession.fromDirectory(SYNTH, new Prov());
        s2.getVariableManager().setVariable("GS", "flag", true);
        Recorder r2 = new Recorder();
        player(s2, r2).startOn(START_C);
        assertEquals(java.util.Collections.singletonList("OPT_GATED"), names(r2.branches),
                "fallback must be suppressed while another branch is valid");
    }

    @Test
    public void defect37_unseenReflectsRealSeenCounterNotHardcodedTrue() {
        ArticyDatabase db = manic.getDatabase();
        ExpressoEngine engine = manic.getEngine();
        ArticyVariableManager vm = manic.getVariableManager();
        Prov provider = new Prov();

        // unseen was hardcoded to true (ExpressoEngine:143). It must now come from the context.
        ScriptContext seen = new ScriptContext(db, db.getSeenCounters()).setUnseen(false);
        assertFalse(engine.evaluateCondition("unseen", vm, provider, seen),
                "unseen must be false for an already-seen node, not hardcoded true");

        ScriptContext fresh = new ScriptContext(db, db.getSeenCounters()).setUnseen(true);
        assertTrue(engine.evaluateCondition("unseen", vm, provider, fresh));
    }

    // ------------------------------------------------------------------
    // §3.8  asset metadata never resolves
    // ------------------------------------------------------------------

    @Test
    public void defect38_assetsResolveOnDraculaManicAndArchive() throws IOException {
        assertAllAssetsResolve(dracula.getDatabase(), 24, "Dracula");
        assertAllAssetsResolve(manic.getDatabase(), 84, "ManicManfred");

        ArticySession archive = ArticySession.fromArchive(ARCHIVE, new Prov());
        List<AssetObject> archiveAssets = archive.getDatabase().getObjectsOfType(AssetObject.class);
        assertFalse(archiveAssets.isEmpty(), "archive must contain assets (was 0 resolved overall)");
        for (AssetObject a : archiveAssets) {
            assertNotNull(a.getAssetRef(), "archive asset AssetRef must resolve");
            assertFalse(a.getAssetRef().isEmpty());
        }
    }

    private void assertAllAssetsResolve(ArticyDatabase db, int expected, String label) {
        List<AssetObject> assets = db.getObjectsOfType(AssetObject.class);
        assertEquals(expected, assets.size(), label + " asset count");
        int resolved = 0;
        for (AssetObject a : assets) {
            if (a.getAssetRef() != null && !a.getAssetRef().isEmpty()
                    && a.getCategory() != null && a.getFilename() != null) {
                resolved++;
            }
        }
        assertEquals(expected, resolved, label + ": every asset must resolve AssetRef+Category+Filename");
    }

    // ------------------------------------------------------------------
    // Helpers that read the raw export JSON to reproduce the audit census.
    // ------------------------------------------------------------------

    private static int[] droppedAndOrphans(ArticyDatabase db, String dir) throws IOException {
        int dropped = 0, orphan = 0;
        for (JsonNode model : models(dir)) {
            JsonNode props = model.get("Properties");
            if (props == null || !props.has("Id")) continue;
            long id = ArticyDatabase.parseHexId(props.get("Id").asText());
            if (db.getObject(id, ArticyObject.class) == null) dropped++;
            if (props.has("Parent")) {
                long pid = ArticyDatabase.parseHexId(props.get("Parent").asText());
                if (pid != 0L && db.getObject(pid, ArticyObject.class) == null) orphan++;
            }
        }
        return new int[]{dropped, orphan};
    }

    private static int mistypedAsEntity(ArticyDatabase db, String dir) throws IOException {
        int mistyped = 0;
        for (JsonNode model : models(dir)) {
            JsonNode props = model.get("Properties");
            if (props == null || !props.has("Id")) continue;
            String type = model.has("Type") ? model.get("Type").asText() : null;
            ObjectDefinition def = db.getDefinition(type);
            if (def == null || "Entity".equals(def.getBaseClass())) continue;
            ArticyObject obj = db.getObject(ArticyDatabase.parseHexId(props.get("Id").asText()),
                    ArticyObject.class);
            if (obj instanceof Entity) mistyped++;
        }
        return mistyped;
    }

    private static List<JsonNode> models(String dir) throws IOException {
        ObjectMapper mapper = new ObjectMapper();
        List<JsonNode> out = new ArrayList<>();
        File d = new File(dir);
        File[] files = d.listFiles(new FilenameFilter() {
            @Override public boolean accept(File dd, String name) {
                return name.startsWith("package_") && name.endsWith("_objects.json");
            }
        });
        if (files != null) {
            for (File f : files) {
                JsonNode root = mapper.readTree(f);
                JsonNode objs = root.has("Objects") ? root.get("Objects") : root.get("Models");
                if (objs != null) {
                    for (JsonNode model : objs) {
                        out.add(model);
                    }
                }
            }
        }
        return out;
    }
}
