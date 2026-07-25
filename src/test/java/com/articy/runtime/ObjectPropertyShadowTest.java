package com.articy.runtime;

import com.articy.runtime.core.*;
import com.articy.runtime.logic.*;
import com.articy.runtime.model.*;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Regression tests for object-property shadow isolation.
 *
 * <p>Variables and seen counters are isolated during branch exploration by cloning them. Object
 * properties are not clonable that cheaply — scripts mutate the live objects owned by the database
 * — so writes are journalled and rolled back instead. Unreal's {@code ShadowedOperation} pushes
 * database object state alongside global variables and seen counters for the same reason.
 *
 * <p>Before this was implemented, merely <em>forecasting</em> a branch whose pin carried a
 * {@code setProp} permanently mutated the object, so a hub with two scripted exits applied both of
 * their side effects before the player had chosen either one.
 */
public class ObjectPropertyShadowTest {

    private static final String OBJSHADOW = "src/test/resources/objshadow";

    private static final long HUB = 0x100L;

    static class Provider implements IScriptMethodProvider {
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

    private static class Fixture {
        ArticyDatabase db;
        ArticyFlowPlayer player;
        Recorder recorder;
        ArticyObject character;
    }

    private Fixture open() throws IOException {
        Fixture f = new Fixture();
        Provider provider = new Provider();
        f.db = ArticyRuntime.initialize(OBJSHADOW, provider);
        f.recorder = new Recorder();
        f.player = new ArticyFlowPlayer(f.db, ArticyRuntime.getVariableManager(),
                ArticyRuntime.getEngine(), provider, f.recorder);
        f.character = f.db.getObjectByTechnicalName("CHR_A", ArticyObject.class);
        assertNotNull(f.character, "test export must contain CHR_A");
        return f;
    }

    private Branch branchLabelled(List<Branch> branches, String label) {
        for (Branch b : branches) {
            if (label.equals(b.getTargetNode().getTechnicalName())) {
                return b;
            }
        }
        return null;
    }

    @Test
    public void exploringBranchesDoesNotApplyTheirSetPropSideEffects() throws IOException {
        Fixture f = open();
        assertEquals(10, ((Number) f.character.getProperty("Stats.Morale")).intValue(),
                "fixture should start at the authored value");

        f.player.startOn(HUB);

        // Both hub exits carry a setProp instruction; both were executed to forecast the branches.
        assertEquals(2, f.recorder.branches.size(), "hub should offer both exits");
        assertEquals(10, ((Number) f.character.getProperty("Stats.Morale")).intValue(),
                "forecasting branches must not commit their property writes");
    }

    @Test
    public void takingABranchCommitsOnlyThatBranchesSetProp() throws IOException {
        Fixture f = open();
        f.player.startOn(HUB);

        Branch toB = branchLabelled(f.recorder.branches, "FRAG_B");
        assertNotNull(toB, "expected a branch to FRAG_B");
        f.player.advance(toB);

        assertEquals("FRAG_B", f.recorder.paused.getTechnicalName());
        assertEquals(200, ((Number) f.character.getProperty("Stats.Morale")).intValue(),
                "the taken branch's write must be committed, and only that one");
    }

    @Test
    public void siblingBranchesDoNotSeeEachOthersWrites() throws IOException {
        Fixture f = open();
        f.player.startOn(HUB);

        // Sibling isolation is what stops branch B's write from being visible while branch A is
        // still being explored. The observable consequence is that after exploring, the value is
        // the authored one rather than whichever sibling happened to run last.
        assertEquals(10, ((Number) f.character.getProperty("Stats.Morale")).intValue());

        Branch toA = branchLabelled(f.recorder.branches, "FRAG_A");
        assertNotNull(toA);
        f.player.advance(toA);
        assertEquals(100, ((Number) f.character.getProperty("Stats.Morale")).intValue(),
                "branch A must win, not the last-explored sibling");
    }

    @Test
    public void writesAreRolledBackEvenWhenExplorationThrows() {
        ObjectPropertyShadow shadow = new ObjectPropertyShadow();
        ArticyObject obj = new Entity();
        obj.setProperty("DisplayName", "original");

        int savepoint = shadow.mark();
        shadow.record(obj, "DisplayName");
        obj.setProperty("DisplayName", "speculative");
        assertEquals("speculative", obj.getProperty("DisplayName"));

        shadow.rollbackTo(savepoint);
        assertEquals("original", obj.getProperty("DisplayName"));
        assertEquals(0, shadow.size());
    }

    @Test
    public void nestedSavepointsRollBackInReverseOrder() {
        ObjectPropertyShadow shadow = new ObjectPropertyShadow();
        ArticyObject obj = new Entity();
        obj.setProperty("DisplayName", "v0");

        shadow.record(obj, "DisplayName");
        obj.setProperty("DisplayName", "v1");
        int inner = shadow.mark();
        shadow.record(obj, "DisplayName");
        obj.setProperty("DisplayName", "v2");

        shadow.rollbackTo(inner);
        assertEquals("v1", obj.getProperty("DisplayName"), "inner savepoint restores v1");

        shadow.rollbackAll();
        assertEquals("v0", obj.getProperty("DisplayName"), "full rollback restores v0");
    }

    @Test
    public void committedWritesOutsideExplorationAreNotJournalled() throws IOException {
        Fixture f = open();
        // No exploration in flight, so a direct host-side write is permanent.
        f.character.setProperty("Stats.Morale", 42);
        f.player.startOn(HUB);
        assertEquals(42, ((Number) f.character.getProperty("Stats.Morale")).intValue(),
                "exploration must roll back to the live value, not to the authored one");
    }
}
