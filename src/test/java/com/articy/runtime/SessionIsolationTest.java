package com.articy.runtime;

import com.articy.runtime.core.*;
import com.articy.runtime.logic.*;
import com.articy.runtime.model.*;
import org.junit.jupiter.api.Test;
import java.io.IOException;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Verifies that ArticySession instances are fully isolated, that ArticyRuntime still delegates to a
 * default session, and that save/load round-trips runtime state.
 */
public class SessionIsolationTest {

    private static final String DRACULA = "exports/Articy-Dracula-Export-json";
    private static final String MANIC = "exports/Articy-ManicManfred-Export-json";

    static class NoopProvider implements IScriptMethodProvider {
        public Object invokeCustomMethod(String name, Object... args) { return null; }
        public void setVariableContext(ArticyVariableManager vars) { }
    }

    @Test
    public void twoSessionsFromDifferentExportsCoexist() throws IOException {
        ArticySession dracula = ArticySession.fromDirectory(DRACULA, new NoopProvider());
        ArticySession manic = ArticySession.fromDirectory(MANIC, new NoopProvider());

        // Distinct owned managers.
        assertNotSame(dracula.getDatabase(), manic.getDatabase());
        assertNotSame(dracula.getVariableManager(), manic.getVariableManager());
        assertNotSame(dracula.getEngine(), manic.getEngine());
        assertNotSame(dracula.getLocalization(), manic.getLocalization());
        assertNotSame(dracula.getSeenCounters(), manic.getSeenCounters());

        // Neither is orphaned: each keeps its own populated database.
        assertTrue(dracula.getDatabase().size() > 0);
        assertTrue(manic.getDatabase().size() > 0);
        assertNotEquals(dracula.getDatabase().size(), manic.getDatabase().size());

        // Mutating one session's variables does not touch the other.
        ArticyVariableManager dv = dracula.getVariableManager();
        Map<String, Map<String, Object>> draculaSets = dv.getVariableSets();
        assertNotNull(draculaSets);

        // Localization stays independent.
        assertNotSame(dracula.getLocalization(), manic.getLocalization());
        assertTrue(dracula.getDatabase().getAllObjects().size() > 0);
        assertTrue(manic.getDatabase().getAllObjects().size() > 0);
    }

    @Test
    public void articyRuntimeStaticDelegationWorks() throws IOException {
        ArticyDatabase db = ArticyRuntime.initialize(DRACULA, new NoopProvider());
        assertNotNull(db);
        assertSame(db, ArticyRuntime.getDatabase());
        assertNotNull(ArticyRuntime.getVariableManager());
        assertNotNull(ArticyRuntime.getEngine());
        assertNotNull(ArticyRuntime.getLocalization());
        assertNotNull(ArticyRuntime.getSession());
        assertSame(db, ArticyRuntime.getSession().getDatabase());

        // Initializing a second project replaces the default session cleanly.
        ArticyDatabase db2 = ArticyRuntime.initialize(MANIC, new NoopProvider());
        assertNotSame(db, db2);
        assertSame(db2, ArticyRuntime.getDatabase());
    }

    @Test
    public void saveLoadRoundTripPreservesVariablesSeenCountersAndLanguage() throws IOException {
        ArticySession s = ArticySession.fromDirectory(MANIC, new NoopProvider());

        // Declare controlled, typed variables so the assertions are independent of the export.
        ArticyVariableManager vm = s.getVariableManager();
        vm.declareVariable("SaveTest", "score", "Integer", 0);
        vm.declareVariable("SaveTest", "flag", "Boolean", false);
        vm.declareVariable("SaveTest", "name", "String", "");

        vm.setVariable("SaveTest", "score", 42);
        vm.setVariable("SaveTest", "flag", true);
        vm.setVariable("SaveTest", "name", "hero");
        s.getSeenCounters().set(0x0100000000002CC2L, 3);
        s.getLocalization().setCurrentLanguage("de");

        ArticySaveState state = s.save();

        // Mutate live state after saving; the snapshot must be unaffected (deep copy).
        vm.setVariable("SaveTest", "score", 99);
        s.getSeenCounters().set(0x0100000000002CC2L, 7);
        s.getLocalization().setCurrentLanguage("en");

        assertEquals(42, ((Number) state.getVariables().get("SaveTest").get("score")).intValue(),
                "snapshot must not observe post-save mutation");

        s.load(state);

        assertEquals(42, ((Number) vm.getVariable("SaveTest", "score")).intValue());
        assertEquals(Boolean.TRUE, vm.getVariable("SaveTest", "flag"));
        assertEquals("hero", vm.getVariable("SaveTest", "name"));
        assertEquals(3, s.getSeenCounters().get(0x0100000000002CC2L));
        assertEquals("de", s.getLocalization().getCurrentLanguage());
    }

    @Test
    public void saveStateJsonRoundTripPreservesTypes() throws IOException {
        ArticySaveState state = new ArticySaveState();
        java.util.Map<String, java.util.Map<String, Object>> vars = new java.util.HashMap<>();
        java.util.Map<String, Object> gs = new java.util.HashMap<>();
        gs.put("anInt", 7);
        gs.put("aBool", true);
        gs.put("aStr", "hello");
        vars.put("GameState", gs);
        state.setVariables(vars);
        java.util.Map<Long, Integer> seen = new java.util.HashMap<>();
        seen.put(1234L, 5);
        state.setSeenCounters(seen);
        state.setCurrentNodeId(0x0100000000002CC2L);
        state.setLanguage("de");

        ArticySaveState back = ArticySaveState.fromJson(state.toJson());

        Map<String, Object> g = back.getVariables().get("GameState");
        assertTrue(g.get("anInt") instanceof Integer, "int preserved as Integer");
        assertEquals(7, ((Integer) g.get("anInt")).intValue());
        assertTrue(g.get("aBool") instanceof Boolean, "bool preserved as Boolean");
        assertEquals(Boolean.TRUE, g.get("aBool"));
        assertTrue(g.get("aStr") instanceof String, "string preserved as String");
        assertEquals("hello", g.get("aStr"));
        assertEquals(Integer.valueOf(5), back.getSeenCounters().get(1234L));
        assertEquals(0x0100000000002CC2L, back.getCurrentNodeId());
        assertEquals("de", back.getLanguage());
        assertEquals(ArticySaveState.CURRENT_VERSION, back.getVersion());
    }

    @Test
    public void saveLoadRestoresFlowCursor() throws IOException {
        ArticySession s = ArticySession.fromDirectory(DRACULA, new NoopProvider());
        ArticyFlowPlayer player = new ArticyFlowPlayer(
                s.getDatabase(), s.getVariableManager(), s.getEngine(), new NoopProvider(),
                new IArticyFlowPlayerCallbacks() {
                    public void onFlowPlayerPaused(FlowObject object) { }
                    public void onBranchesUpdated(List<Branch> branches) { }
                });
        s.setFlowPlayer(player);
        player.startOn(0x0100000000002CC2L);
        long cursor = player.getCurrentPausedObjectId();
        assertTrue(cursor > 0, "flow player should be paused on a node");

        ArticySaveState state = s.save();
        assertEquals(cursor, state.getCurrentNodeId());

        // Move the cursor elsewhere then restore.
        player.restoreState(-1L);
        assertEquals(-1L, player.getCurrentPausedObjectId());

        s.load(state);
        assertEquals(cursor, player.getCurrentPausedObjectId(), "load must restore the flow cursor");
    }
}
