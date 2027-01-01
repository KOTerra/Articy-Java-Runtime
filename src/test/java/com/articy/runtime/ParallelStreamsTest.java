package com.articy.runtime;

import com.articy.runtime.core.*;
import com.articy.runtime.logic.*;
import com.articy.runtime.model.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.File;
import java.io.IOException;
import java.io.PrintWriter;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Tests for parallel flow streams, isolated vs shared stream state, re-entrant {@code startOn},
 * {@link ArticySaveState} v2 stream persistence, and v1 backward compatibility.
 */
public class ParallelStreamsTest {

    static class Provider implements IScriptMethodProvider {
        private ArticyVariableManager ctx;
        @Override public Object invokeCustomMethod(String name, Object... args) { return null; }
        @Override public void setVariableContext(ArticyVariableManager vars) { this.ctx = vars; }
        @Override public boolean isShadowState() { return ctx != null && ctx.isInShadowState(); }
    }

    static class Recorder implements IArticyFlowPlayerCallbacks {
        FlowObject paused;
        List<Branch> branches = new ArrayList<>();
        int pauseCount = 0;
        int branchUpdateCount = 0;
        @Override public void onFlowPlayerPaused(FlowObject object) {
            paused = object;
            pauseCount++;
        }
        @Override public void onBranchesUpdated(List<Branch> b) {
            branches = new ArrayList<>(b);
            branchUpdateCount++;
        }
    }

    private ArticySession createSession(Path tmp) throws IOException {
        File dir = tmp.toFile();
        String objects = "{\"Objects\":["
                + "{\"Type\":\"Entity\",\"Properties\":{\"Id\":\"0x200\",\"TechnicalName\":\"CHR_A\",\"DisplayName\":\"Alice\"}},"
                + "{\"Type\":\"Entity\",\"Properties\":{\"Id\":\"0x201\",\"TechnicalName\":\"CHR_B\",\"DisplayName\":\"Bob\"}},"
                + "{\"Type\":\"DialogueFragment\",\"Properties\":{\"Id\":\"0x10\",\"TechnicalName\":\"A_START\",\"Text\":\"a1\",\"Speaker\":\"0x200\","
                + "\"InputPins\":[{\"Id\":\"0x11\",\"Text\":\"\"}],"
                + "\"OutputPins\":[{\"Id\":\"0x12\",\"Text\":\"GS.flag = true;\",\"Connections\":[{\"TargetPin\":\"0x21\",\"Target\":\"0x20\",\"Label\":\"\"}]}]}},"
                + "{\"Type\":\"DialogueFragment\",\"Properties\":{\"Id\":\"0x20\",\"TechnicalName\":\"A_NEXT\",\"Text\":\"a2\",\"Speaker\":\"0x200\","
                + "\"InputPins\":[{\"Id\":\"0x21\",\"Text\":\"\"}],"
                + "\"OutputPins\":[{\"Id\":\"0x22\",\"Text\":\"\"}]}},"
                + "{\"Type\":\"DialogueFragment\",\"Properties\":{\"Id\":\"0x30\",\"TechnicalName\":\"B_START\",\"Text\":\"b1\",\"Speaker\":\"0x201\","
                + "\"InputPins\":[{\"Id\":\"0x31\",\"Text\":\"\"}],"
                + "\"OutputPins\":[{\"Id\":\"0x32\",\"Text\":\"\",\"Connections\":[{\"TargetPin\":\"0x41\",\"Target\":\"0x40\",\"Label\":\"\"}]}]}},"
                + "{\"Type\":\"DialogueFragment\",\"Properties\":{\"Id\":\"0x40\",\"TechnicalName\":\"B_GATED\",\"Text\":\"b2\",\"Speaker\":\"0x201\","
                + "\"InputPins\":[{\"Id\":\"0x41\",\"Text\":\"GS.flag == true\"}],"
                + "\"OutputPins\":[{\"Id\":\"0x42\",\"Text\":\"\"}]}},"
                + "{\"Type\":\"FlowFragment\",\"Properties\":{\"Id\":\"0x50\",\"TechnicalName\":\"FF_PAUSE\",\"Text\":\"ff\","
                + "\"InputPins\":[{\"Id\":\"0x51\",\"Text\":\"\",\"Connections\":[{\"TargetPin\":\"0x61\",\"Target\":\"0x60\",\"Label\":\"\"}]}"
                + ",{\"Id\":\"0x52\",\"Text\":\"\",\"Connections\":[{\"TargetPin\":\"0x71\",\"Target\":\"0x70\",\"Label\":\"\"}]}],"
                + "\"OutputPins\":[{\"Id\":\"0x53\",\"Text\":\"\"}]}},"
                + "{\"Type\":\"DialogueFragment\",\"Properties\":{\"Id\":\"0x60\",\"TechnicalName\":\"FF_OPT1\",\"Text\":\"o1\","
                + "\"InputPins\":[{\"Id\":\"0x61\",\"Text\":\"\"}],\"OutputPins\":[{\"Id\":\"0x62\",\"Text\":\"\"}]}},"
                + "{\"Type\":\"DialogueFragment\",\"Properties\":{\"Id\":\"0x70\",\"TechnicalName\":\"FF_OPT2\",\"Text\":\"o2\","
                + "\"InputPins\":[{\"Id\":\"0x71\",\"Text\":\"\"}],\"OutputPins\":[{\"Id\":\"0x72\",\"Text\":\"\"}]}},"
                + "{\"Type\":\"DialogueFragment\",\"Properties\":{\"Id\":\"0x80\",\"TechnicalName\":\"ENTER_FF\",\"Text\":\"enter\","
                + "\"InputPins\":[{\"Id\":\"0x81\",\"Text\":\"\"}],"
                + "\"OutputPins\":[{\"Id\":\"0x82\",\"Text\":\"\",\"Connections\":[{\"TargetPin\":\"0x52\",\"Target\":\"0x50\",\"Label\":\"\"}]}]}}"
                + "]}";
        write(new File(dir, "package_1_objects.json"), objects);
        write(new File(dir, "manifest.json"),
                "{\"Packages\":[{\"Files\":{\"Objects\":{\"FileName\":\"package_1_objects.json\"}}}],"
                        + "\"GlobalVariables\":{\"FileName\":\"global_variables.json\"},"
                        + "\"Hierarchy\":{\"FileName\":\"hierarchy.json\"}}");
        write(new File(dir, "global_variables.json"),
                "{\"GlobalVariables\":[{\"Namespace\":\"GS\",\"Variables\":["
                        + "{\"Variable\":\"flag\",\"Type\":\"Boolean\",\"Value\":\"false\"},"
                        + "{\"Variable\":\"n\",\"Type\":\"Integer\",\"Value\":\"0\"}]}]}");
        write(new File(dir, "hierarchy.json"),
                "{\"Hierarchy\":{\"Id\":\"0x1\",\"Type\":\"Project\",\"Children\":[]}}");

        return ArticySession.fromDirectory(dir.getAbsolutePath(), new Provider());
    }

    private void write(File f, String content) throws IOException {
        try (PrintWriter w = new PrintWriter(f, "UTF-8")) {
            w.print(content);
        }
    }

    @Test
    public void sharedStreamsCoexistAndSeeEachOthersMutationsViaRecalculate(@TempDir Path tmp) throws IOException {
        ArticySession session = createSession(tmp);
        Recorder ra = new Recorder();
        Recorder rb = new Recorder();
        ArticyFlowPlayer streamA = session.createStream("streamA", ra);
        ArticyFlowPlayer streamB = session.createStream("streamB", rb);

        assertEquals("streamA", streamA.getStreamId());
        assertEquals("streamB", streamB.getStreamId());
        assertSame(streamA, session.getStream("streamA"));
        assertThrows(UnsupportedOperationException.class,
                () -> session.getStreams().put("x", streamA));

        streamA.startOn("A_START");
        streamB.startOn("B_START");

        assertEquals("A_START", ra.paused.getTechnicalName());
        assertEquals("B_START", rb.paused.getTechnicalName());
        assertEquals(0x200L, streamA.getCurrentSpeaker().getId());
        assertEquals(0x201L, streamB.getCurrentSpeaker().getId());
        assertTrue(rb.branches.isEmpty(), "GS.flag is initially false");

        // Stream A advances and writes GS.flag = true to shared master variables.
        streamA.advance(ra.branches.get(0));
        assertEquals("A_NEXT", ra.paused.getTechnicalName());
        assertEquals(Boolean.TRUE, session.getVariableManager().getVariable("GS", "flag"));

        // Stream B refreshes and observes the new world state.
        streamB.recalculateBranches();
        assertEquals(1, rb.branches.size());
        assertEquals("B_GATED", rb.branches.get(0).getTargetNode().getTechnicalName());
    }

    @Test
    public void isolatedStreamDoesNotPolluteMainVariablesOrSeenCounters(@TempDir Path tmp) throws IOException {
        ArticySession session = createSession(tmp);
        Recorder rMain = new Recorder();
        Recorder rIso = new Recorder();

        ArticyFlowPlayer main = session.createStream("main", rMain);
        ArticyFlowPlayer iso = session.createIsolatedStream("iso", rIso);

        main.startOn("B_START");
        iso.startOn("A_START");
        iso.advance(rIso.branches.get(0)); // sets GS.flag = true in isolated vars only

        assertEquals(Boolean.TRUE, iso.getVariableManager().getVariable("GS", "flag"));
        assertEquals(Boolean.FALSE, session.getVariableManager().getVariable("GS", "flag"),
                "isolated stream variable writes must not leak to session master state");

        assertEquals(1, iso.getSeenCounters().get(0x10L));
        assertEquals(0, session.getSeenCounters().get(0x10L),
                "isolated stream seen counters must not leak to session master store");

        // Main stream re-forecasting still sees GS.flag == false.
        main.recalculateBranches();
        assertTrue(rMain.branches.isEmpty());
    }

    @Test
    public void saveStateV2RoundTripsSharedAndIsolatedStreamsAndEntryPin(@TempDir Path tmp) throws IOException {
        ArticySession live = createSession(tmp);
        Recorder rShared = new Recorder();
        Recorder rIso = new Recorder();

        ArticyFlowPlayer shared = live.createStream("shared", rShared);
        ArticyFlowPlayer iso = live.createIsolatedStream("iso", rIso);

        // Enter FF_PAUSE through InputPin 0x52 so currentEntryPinId is preserved.
        shared.startOn("ENTER_FF");
        shared.advance(rShared.branches.get(0));
        assertEquals("FF_PAUSE", rShared.paused.getTechnicalName());
        assertEquals(Long.valueOf(0x52L), shared.getCurrentEntryPinId());
        assertEquals(1, rShared.branches.size());
        assertEquals("FF_OPT2", rShared.branches.get(0).getTargetNode().getTechnicalName());

        iso.startOn("A_START");
        iso.advance(rIso.branches.get(0));
        iso.getVariableManager().setVariable("GS", "n", 99);

        ArticySaveState saved = live.save();
        assertEquals(2, saved.getVersion());
        assertEquals(ArticySaveState.CURRENT_VERSION, saved.getVersion());
        String json = saved.toJson();
        ArticySaveState parsed = ArticySaveState.fromJson(json);

        ArticySession reloaded = createSession(tmp);
        Recorder rShared2 = new Recorder();
        Recorder rIso2 = new Recorder();
        ArticyFlowPlayer shared2 = reloaded.createStream("shared", rShared2);
        ArticyFlowPlayer iso2 = reloaded.createIsolatedStream("iso", rIso2);

        reloaded.load(parsed);

        assertEquals(0x50L, shared2.getCurrentPausedObjectId());
        assertEquals(Long.valueOf(0x52L), shared2.getCurrentEntryPinId());
        assertEquals(1, rShared2.branches.size());
        assertEquals("FF_OPT2", rShared2.branches.get(0).getTargetNode().getTechnicalName());

        assertEquals(0x20L, iso2.getCurrentPausedObjectId());
        assertEquals(99, iso2.getVariableManager().getVariable("GS", "n"));
        assertEquals(Boolean.TRUE, iso2.getVariableManager().getVariable("GS", "flag"));
        assertEquals(Boolean.FALSE, reloaded.getVariableManager().getVariable("GS", "flag"));
        assertEquals(1, iso2.getSeenCounters().get(0x10L));
        assertEquals(0, reloaded.getSeenCounters().get(0x10L));

        assertSame(shared2, reloaded.removeStream("shared"));
        assertNull(reloaded.getStream("shared"));
    }

    @Test
    public void reEntrantStartOnInsideCallbackSuppressesStaleBranchesUpdated(@TempDir Path tmp) throws IOException {
        ArticySession session = createSession(tmp);
        final List<String> events = new ArrayList<>();
        final ArticyFlowPlayer[] holder = new ArticyFlowPlayer[1];

        IArticyFlowPlayerCallbacks cb = new IArticyFlowPlayerCallbacks() {
            boolean redirected = false;
            @Override
            public void onFlowPlayerPaused(FlowObject object) {
                events.add("pause:" + object.getTechnicalName());
                if (!redirected && "A_START".equals(object.getTechnicalName())) {
                    redirected = true;
                    holder[0].startOn("B_START");
                }
            }

            @Override
            public void onBranchesUpdated(List<Branch> branches) {
                events.add("branches:" + holder[0].getCurrentPausedObject().getTechnicalName());
            }
        };

        ArticyFlowPlayer p = session.createStream("reent", cb);
        holder[0] = p;
        p.startOn("A_START");

        assertEquals("B_START", p.getCurrentPausedObject().getTechnicalName());
        assertFalse(events.contains("branches:A_START"),
                "re-entrant startOn must suppress stale onBranchesUpdated for A_START");
        assertTrue(events.contains("branches:B_START"));
    }

    @Test
    public void v1SaveStillLoadsIntoV2Session(@TempDir Path tmp) throws IOException {
        String v1Json = "{"
                + "\"version\":1,"
                + "\"variables\":{\"GS\":{\"flag\":true,\"n\":4}},"
                + "\"currentNodeId\":-1,"
                + "\"seenCounters\":{},"
                + "\"language\":\"en\""
                + "}";
        ArticySaveState state = ArticySaveState.fromJson(v1Json);
        assertEquals(1, state.getVersion());
        assertNotNull(state.getStreams());
        assertTrue(state.getStreams().isEmpty());

        ArticySession session = createSession(tmp);
        session.createStream("main", null); // also checks null callbacks safety
        assertDoesNotThrow(() -> session.load(state));
        assertEquals(Boolean.TRUE, session.getVariableManager().getVariable("GS", "flag"));
        assertEquals(4, ((Number) session.getVariableManager().getVariable("GS", "n")).intValue());
    }
}
