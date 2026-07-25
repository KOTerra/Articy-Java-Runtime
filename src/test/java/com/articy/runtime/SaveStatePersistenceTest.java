package com.articy.runtime;

import com.articy.runtime.core.ArticyDatabase;
import com.articy.runtime.core.ArticyFlowPlayer;
import com.articy.runtime.core.ArticySaveState;
import com.articy.runtime.core.ArticySession;
import com.articy.runtime.core.IArticyFlowPlayerCallbacks;
import com.articy.runtime.model.ArticyObject;
import com.articy.runtime.model.Branch;
import com.articy.runtime.model.FlowObject;
import com.articy.runtime.model.Hub;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Pins the two save/load data-loss defects fixed together:
 *
 * <ol>
 *   <li><b>Sticky speaker not saved.</b> A pause on a non-{@code DialogueFragment} node (Hub,
 *       Dialogue, FlowFragment) keeps the speaker of the last spoken fragment; re-deriving it from
 *       the restored node alone yields {@code null}. The save now carries {@code speakerId} and
 *       load restores it verbatim.</li>
 *   <li><b>Object property / clone state not saved.</b> Runtime {@code setProp}/{@code setProperty}
 *       writes and every live clone were dropped on save. The save now carries a compact diff that
 *       round-trips through JSON without numeric-type coercion.</li>
 * </ol>
 *
 * <p>Uses a small deterministic crafted export at {@code src/test/resources/savestate} so the
 * scenarios are stable and independent of the large sample project.
 */
public class SaveStatePersistenceTest {

    private static final String DIR = "src/test/resources/savestate";

    /** Captures the paused node / branch list without side effects. */
    private static final class Recorder implements IArticyFlowPlayerCallbacks {
        FlowObject paused;
        List<Branch> branches = new ArrayList<>();
        @Override public void onFlowPlayerPaused(FlowObject object) { paused = object; }
        @Override public void onBranchesUpdated(List<Branch> b) { branches = new ArrayList<>(b); }
    }

    private static ArticyFlowPlayer newPlayer(ArticySession session, Recorder rec) {
        ArticyFlowPlayer player = new ArticyFlowPlayer(session.getDatabase(),
                session.getVariableManager(), session.getEngine(), null, rec);
        // The crafted flow pauses on a Hub between two fragments; Hub is not a default pause type.
        player.addPauseOnType(Hub.class);
        session.setFlowPlayer(player);
        return player;
    }

    private static long id(ArticySession s, String technicalName) {
        ArticyObject o = s.getDatabase().getObjectByTechnicalName(technicalName, ArticyObject.class);
        assertNotNull(o, technicalName + " must exist in the crafted export");
        return o.getId();
    }

    // ---------------------------------------------------------------------------------------------
    // Defect 1: sticky speaker
    // ---------------------------------------------------------------------------------------------

    /**
     * Pause on the Hub (a non-DialogueFragment node) after the intro fragment set the speaker, then
     * save → toJson → fromJson → load into a fresh session and assert the speaker survives.
     */
    @Test
    public void speakerSurvivesSaveLoadWhenPausedOnNonDialogueFragment() throws Exception {
        ArticySession live = ArticySession.fromDirectory(DIR, null);
        Recorder rec = new Recorder();
        ArticyFlowPlayer player = newPlayer(live, rec);

        long chrA = id(live, "CHR_A");
        long hub = id(live, "HUB_MID");

        player.startOn(id(live, "FRAG_INTRO"));
        assertNotNull(player.getCurrentSpeaker());
        assertEquals(chrA, player.getCurrentSpeaker().getId(), "intro fragment sets speaker CHR_A");

        // Advance onto the Hub; the speaker sticks across the non-speaking node.
        assertFalse(rec.branches.isEmpty(), "intro must offer a branch to the hub");
        player.advance(rec.branches.get(0));
        assertEquals(hub, player.getCurrentPausedObjectId(), "cursor now paused on the Hub");
        assertNotNull(player.getCurrentSpeaker(), "speaker sticks across the Hub");
        assertEquals(chrA, player.getCurrentSpeaker().getId());

        // Round-trip through JSON, then load into a brand new session.
        String json = live.save().toJson();
        ArticySaveState state = ArticySaveState.fromJson(json);
        assertEquals(Long.valueOf(chrA), state.getSpeakerId(), "speaker id is persisted");

        ArticySession reloaded = ArticySession.fromDirectory(DIR, null);
        Recorder rec2 = new Recorder();
        ArticyFlowPlayer player2 = newPlayer(reloaded, rec2);
        reloaded.load(state);

        assertEquals(hub, player2.getCurrentPausedObjectId(), "cursor restored to the Hub");
        assertNotNull(player2.getCurrentSpeaker(), "reloaded speaker must NOT be null");
        assertEquals(chrA, player2.getCurrentSpeaker().getId(), "reloaded speaker equals live speaker");
    }

    // ---------------------------------------------------------------------------------------------
    // Defect 2: object property diff, with numeric-type fidelity
    // ---------------------------------------------------------------------------------------------

    /**
     * A {@code Double} property and an {@code Integer} property mutated via {@code setProperty}
     * survive save → toJson → fromJson → load with their exact runtime types intact.
     */
    @Test
    public void mutatedPropertiesSurviveSaveLoadWithNumericTypesIntact() throws Exception {
        ArticySession live = ArticySession.fromDirectory(DIR, null);
        long chrA = id(live, "CHR_A");
        ArticyObject entity = live.getDatabase().getObject(chrA, ArticyObject.class);

        entity.setProperty("Stats.Morale", Double.valueOf(42.0)); // Double
        entity.setProperty("Stats.Level", Integer.valueOf(7));    // Integer

        String json = live.save().toJson();
        ArticySaveState state = ArticySaveState.fromJson(json);

        // The diff must carry the base object's id as a long, not a narrowed Integer.
        assertEquals(1, state.getObjectStates().size(), "exactly one mutated base object");
        ArticySaveState.ObjectStateEntry entry = state.getObjectStates().get(0);
        assertEquals(chrA, entry.getObjectId(), "object id preserved as long");
        assertEquals(0, entry.getInstanceId(), "base object is instance 0");

        ArticySession reloaded = ArticySession.fromDirectory(DIR, null);
        reloaded.load(state);
        ArticyObject reEntity = reloaded.getDatabase().getObject(chrA, ArticyObject.class);

        Object morale = reEntity.getProperty("Stats.Morale");
        Object level = reEntity.getProperty("Stats.Level");
        assertTrue(morale instanceof Double, "Morale must stay a Double, was " + typeOf(morale));
        assertEquals(42.0, (Double) morale, 0.0);
        assertTrue(level instanceof Integer, "Level must stay an Integer, was " + typeOf(level));
        assertEquals(7, ((Integer) level).intValue());
    }

    /**
     * Clones survive save → toJson → fromJson → load: their instance ids, per-clone property values
     * and clone lookup ({@code getClones}/{@code hasClone}) all work on the reloaded database.
     */
    @Test
    public void clonesSurviveSaveLoadIncludingPerCloneProperties() throws Exception {
        ArticySession live = ArticySession.fromDirectory(DIR, null);
        long chrA = id(live, "CHR_A");

        ArticyObject clone = live.getDatabase().cloneWithConsecutiveInstanceId(chrA);
        assertNotNull(clone);
        int instanceId = clone.getInstanceId();
        assertTrue(instanceId > 0);
        clone.setProperty("Stats.Morale", Integer.valueOf(55));

        String json = live.save().toJson();
        ArticySaveState state = ArticySaveState.fromJson(json);

        ArticySession reloaded = ArticySession.fromDirectory(DIR, null);
        ArticyDatabase db2 = reloaded.getDatabase();
        assertFalse(db2.hasClone(chrA, instanceId), "clone absent before load");
        reloaded.load(state);

        assertTrue(db2.hasClone(chrA, instanceId), "clone recreated on load");
        assertEquals(1, db2.getClones(chrA).size(), "exactly one clone after load");
        ArticyObject reClone = db2.getObject(chrA, instanceId, ArticyObject.class);
        assertNotNull(reClone);
        assertEquals(instanceId, reClone.getInstanceId());
        Object morale = reClone.getProperty("Stats.Morale");
        assertEquals(Integer.valueOf(55), morale, "per-clone property restored");
        // The base object was never mutated, so it keeps its authored Morale.
        ArticyObject base2 = db2.getObject(chrA, ArticyObject.class);
        assertEquals(10, base2.getPropertyAsInt("Stats.Morale", -1), "base untouched by clone");
    }

    /**
     * An unmodified database produces an empty object-state diff — proving the snapshot is a diff,
     * not a full dump of every object.
     */
    @Test
    public void unmodifiedDatabaseProducesEmptyObjectStateDiff() throws Exception {
        ArticySession live = ArticySession.fromDirectory(DIR, null);
        assertTrue(live.getDatabase().size() > 0, "export has objects");

        assertTrue(live.getDatabase().collectObjectState().isEmpty(),
                "no mutations, no clones => empty diff directly from the database");

        ArticySaveState state = live.save();
        assertNotNull(state.getObjectStates());
        assertEquals(0, state.getObjectStates().size(),
                "save of an unmodified database carries no object state");

        // And it survives the JSON round-trip empty (not null).
        ArticySaveState round = ArticySaveState.fromJson(state.toJson());
        assertNotNull(round.getObjectStates());
        assertTrue(round.getObjectStates().isEmpty());
    }

    // ---------------------------------------------------------------------------------------------
    // Backward compatibility
    // ---------------------------------------------------------------------------------------------

    /**
     * A save written before the new fields existed (no {@code speakerId}, no {@code objectStates})
     * must still load cleanly: the new fields simply come back absent/empty and nothing throws.
     */
    @Test
    public void preExistingSaveWithoutNewFieldsStillLoads() throws Exception {
        String legacyJson = "{"
                + "\"version\":1,"
                + "\"variables\":{\"GS\":{\"Progress\":3}},"
                + "\"currentNodeId\":-1,"
                + "\"seenCounters\":{},"
                + "\"language\":\"en\""
                + "}";

        ArticySaveState state = ArticySaveState.fromJson(legacyJson);
        assertNull(state.getSpeakerId(), "absent speakerId => null");
        assertNotNull(state.getObjectStates(), "absent objectStates => empty, not null");
        assertTrue(state.getObjectStates().isEmpty());

        ArticySession session = ArticySession.fromDirectory(DIR, null);
        newPlayer(session, new Recorder());
        assertDoesNotThrow(() -> session.load(state), "legacy save must load without throwing");

        // The legacy payload it DID carry still applies.
        Object progress = session.getVariableManager().getVariableSets().get("GS").get("Progress");
        assertEquals(3, ((Number) progress).intValue());
    }

    private static String typeOf(Object o) {
        return o == null ? "null" : o.getClass().getSimpleName();
    }
}
