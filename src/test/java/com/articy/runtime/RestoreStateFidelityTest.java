package com.articy.runtime;

import com.articy.runtime.core.*;
import com.articy.runtime.logic.*;
import com.articy.runtime.model.*;
import org.junit.jupiter.api.Test;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Pins {@link ArticyFlowPlayer#restoreState(long)} as a <em>passive cursor restore</em>.
 *
 * <p>Loading a save must put the player back exactly where it was: same paused node, same branch
 * list, same validity flags — and it must do so <em>without</em> re-executing instructions,
 * bumping seen counters, or auto-advancing. An earlier implementation delegated to the internal
 * advance path, which could silently walk past the restored node whenever that node was
 * non-pausable with exactly one valid branch, committing instruction side effects to master state
 * in the process.
 *
 * <p>The test exhaustively walks the ManicManfred therapist dialogue, records every distinct
 * (node, variables, seen-counters) state it can reach, then re-derives each one through
 * {@code restoreState} and demands an exact match.
 */
public class RestoreStateFidelityTest {

    private static final String MANIC = "exports/Articy-ManicManfred-Export-json";
    private static final String DLG_THERAPIST = "Dlg_TheTherapist";

    /** Depth cap for the replay walk; the therapist dialogue closes out well inside this. */
    private static final int MAX_DEPTH = 24;

    static class Recorder implements IArticyFlowPlayerCallbacks {
        FlowObject paused;
        List<Branch> branches = new ArrayList<>();
        @Override public void onFlowPlayerPaused(FlowObject object) { paused = object; }
        @Override public void onBranchesUpdated(List<Branch> b) { branches = new ArrayList<>(b); }
    }

    private static Map<String, Map<String, Object>> deepCopy(Map<String, Map<String, Object>> in) {
        Map<String, Map<String, Object>> out = new TreeMap<>();
        for (Map.Entry<String, Map<String, Object>> e : in.entrySet()) {
            out.put(e.getKey(), new TreeMap<>(e.getValue()));
        }
        return out;
    }

    /** Branch list rendered as a comparable string: target id, runtime type and validity, in order. */
    private static String branchSignature(List<Branch> branches) {
        StringBuilder sb = new StringBuilder();
        for (Branch b : branches) {
            FlowObject n = b.getTargetNode();
            sb.append(n == null ? "null" : n.getId() + ":" + n.getClass().getSimpleName())
              .append(':').append(b.isValid())
              .append(':').append(b.isFallback())
              .append('|');
        }
        return sb.toString();
    }

    private static String stateKey(long node,
                                   Long entryPinId,
                                   Map<String, Map<String, Object>> vars,
                                   Map<Long, Integer> seen) {
        return node + ":" + entryPinId + "#" + deepCopy(vars) + "#" + new TreeMap<>(seen);
    }

    /** One reachable position in the dialogue, captured well enough to be recreated from a save. */
    private static class Snapshot {
        long nodeId;
        Long entryPinId;
        String branchSignature;
        Map<String, Map<String, Object>> variables;
        Map<Long, Integer> seenCounters;
    }

    @Test
    public void restoreStateReproducesEveryReachableStateExactly() throws Exception {
        ArticySession session = ArticySession.fromDirectory(MANIC, null);
        Recorder rec = new Recorder();
        ArticyFlowPlayer player = new ArticyFlowPlayer(session.getDatabase(),
                session.getVariableManager(), session.getEngine(), null, rec);
        session.setFlowPlayer(player);

        ArticyObject start = session.getDatabase()
                .getObjectByTechnicalName(DLG_THERAPIST, ArticyObject.class);
        assertNotNull(start, DLG_THERAPIST + " must exist in the ManicManfred sample");

        // Breadth-first over branch-index paths. Each path is replayed from a clean session so the
        // walk itself never depends on restoreState — otherwise the test would validate nothing.
        Map<String, Snapshot> states = new LinkedHashMap<>();
        Deque<List<Integer>> queue = new ArrayDeque<>();
        queue.add(new ArrayList<Integer>());

        while (!queue.isEmpty()) {
            List<Integer> path = queue.poll();

            session.getVariableManager().restoreState(new HashMap<String, Map<String, Object>>());
            session.getSeenCounters().resetAll();
            rec.paused = null;
            player.startOn(start.getId());

            boolean replayed = true;
            for (Integer idx : path) {
                if (idx >= rec.branches.size()) { replayed = false; break; }
                player.advance(rec.branches.get(idx));
            }
            if (!replayed || rec.paused == null) continue;

            String key = stateKey(rec.paused.getId(),
                    player.getCurrentEntryPinId(),
                    session.getVariableManager().getVariableSets(),
                    session.getSeenCounters().snapshot());
            if (states.containsKey(key)) continue;

            Snapshot snap = new Snapshot();
            snap.nodeId = rec.paused.getId();
            snap.entryPinId = player.getCurrentEntryPinId();
            snap.branchSignature = branchSignature(rec.branches);
            snap.variables = deepCopy(session.getVariableManager().getVariableSets());
            snap.seenCounters = new HashMap<>(session.getSeenCounters().snapshot());
            states.put(key, snap);

            if (path.size() < MAX_DEPTH) {
                for (int i = 0; i < rec.branches.size(); i++) {
                    List<Integer> next = new ArrayList<>(path);
                    next.add(i);
                    queue.add(next);
                }
            }
        }

        // The walk must actually have gone somewhere, otherwise the assertions below are vacuous.
        assertTrue(states.size() >= 20,
                "expected the therapist dialogue to expose many reachable states, got " + states.size());

        List<String> failures = new ArrayList<>();
        for (Snapshot snap : states.values()) {
            session.getVariableManager().restoreState(deepCopy(snap.variables));
            session.getSeenCounters().restore(new HashMap<>(snap.seenCounters));
            rec.paused = null;
            rec.branches = new ArrayList<>();

            player.restoreState(snap.nodeId, null, snap.entryPinId);

            if (rec.paused == null || rec.paused.getId() != snap.nodeId) {
                failures.add("node " + snap.nodeId + ": restored cursor landed on "
                        + (rec.paused == null ? "nothing" : String.valueOf(rec.paused.getId())));
                continue;
            }
            String got = branchSignature(rec.branches);
            if (!got.equals(snap.branchSignature)) {
                failures.add("node " + snap.nodeId + ": branches differ\n  expected "
                        + snap.branchSignature + "\n  actual   " + got);
            }
            // restoreState must be side-effect free: it explores in shadow only.
            assertEquals(new TreeMap<>(snap.seenCounters),
                    new TreeMap<>(session.getSeenCounters().snapshot()),
                    "restoreState must not touch seen counters (node " + snap.nodeId + ")");
            assertEquals(deepCopy(snap.variables),
                    deepCopy(session.getVariableManager().getVariableSets()),
                    "restoreState must not commit variable writes (node " + snap.nodeId + ")");
        }

        assertTrue(failures.isEmpty(),
                failures.size() + "/" + states.size() + " states not reproduced by restoreState:\n"
                        + String.join("\n", failures));
    }

    /**
     * The narrower, direct statement of the bug that was fixed: restoring onto a node must leave the
     * cursor on that exact node, never auto-advance past it.
     */
    @Test
    public void restoreStateDoesNotAutoAdvance() throws Exception {
        ArticySession session = ArticySession.fromDirectory(MANIC, null);
        Recorder rec = new Recorder();
        ArticyFlowPlayer player = new ArticyFlowPlayer(session.getDatabase(),
                session.getVariableManager(), session.getEngine(), null, rec);
        session.setFlowPlayer(player);

        ArticyObject start = session.getDatabase()
                .getObjectByTechnicalName(DLG_THERAPIST, ArticyObject.class);
        assertNotNull(start);

        player.startOn(start.getId());
        // Walk a few steps so we land somewhere with committed state behind us.
        for (int i = 0; i < 3 && !rec.branches.isEmpty(); i++) {
            player.advance(rec.branches.get(0));
        }
        long cursor = player.getCurrentPausedObjectId();
        assertTrue(cursor != 0, "walk should have paused somewhere");

        Map<Long, Integer> seenBefore = new HashMap<>(session.getSeenCounters().snapshot());

        player.restoreState(cursor);

        assertEquals(cursor, player.getCurrentPausedObjectId(),
                "restoreState must leave the cursor exactly where it was told to");
        assertEquals(new TreeMap<>(seenBefore), new TreeMap<>(session.getSeenCounters().snapshot()),
                "restoreState must not increment seen counters");
    }
}
