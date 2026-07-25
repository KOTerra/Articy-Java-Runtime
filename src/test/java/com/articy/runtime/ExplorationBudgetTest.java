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
 * Guards exploration against exponential blow-up on reconverging (diamond) flows.
 *
 * <p>{@link ArticyFlowPlayer#getExploreLimit()} bounds how deep a single path may go, but not how
 * many paths there are. A chain of K binary reconvergence points — a hub that funnels choices
 * together and immediately re-splits, which articy authors use constantly — produces 2^K distinct
 * paths, each allocating its own variable and seen-counter clone. Forecasting runs on every
 * {@code advance()}, so without a second bound a moderately hub-heavy dialogue makes each player
 * step take seconds and exhausts the heap.
 *
 * <p>Measured before the branch cap existed: K=18 produced 262,144 branches and K=24 produced
 * 16,777,216 branches in ~9s. Unreal declares the same guard as {@code BranchLimit = 32} but leaves
 * the field and its check commented out, so the reference implementation is exposed to this too.
 */
public class ExplorationBudgetTest {

    private static final long FIRST_HUB = 0x1000L;

    static class Provider implements IScriptMethodProvider {
        private ArticyVariableManager ctx;
        @Override public Object invokeCustomMethod(String name, Object... args) { return null; }
        @Override public void setVariableContext(ArticyVariableManager vars) { this.ctx = vars; }
        @Override public boolean isShadowState() { return ctx != null && ctx.isInShadowState(); }
    }

    static class Recorder implements IArticyFlowPlayerCallbacks {
        List<Branch> branches = new ArrayList<>();
        @Override public void onFlowPlayerPaused(FlowObject object) { }
        @Override public void onBranchesUpdated(List<Branch> b) { branches = new ArrayList<>(b); }
    }

    /**
     * Writes an export of {@code hubs} chained hubs. Each hub has two output pins that both connect
     * to the next hub's single input pin, so every pin pair reconverges immediately and the graph
     * has exactly 2^hubs distinct paths to the one terminal dialogue fragment.
     */
    private void writeDiamondChain(File dir, int hubs) throws IOException {
        StringBuilder objects = new StringBuilder();
        for (int i = 0; i < hubs; i++) {
            long hub = FIRST_HUB + i * 0x10L;
            long nextHub = FIRST_HUB + (i + 1) * 0x10L;
            long nextIn = nextHub + 1;
            if (i > 0) {
                objects.append(",\n");
            }
            objects.append(String.format(
                    "{\"Type\":\"Hub\",\"Properties\":{\"Id\":\"0x%x\",\"TechnicalName\":\"HUB_%d\","
                            + "\"InputPins\":[{\"Id\":\"0x%x\",\"Text\":\"\"}],\"OutputPins\":["
                            + "{\"Id\":\"0x%x\",\"Text\":\"\",\"Connections\":[{\"TargetPin\":\"0x%x\",\"Target\":\"0x%x\",\"Label\":\"a\"}]},"
                            + "{\"Id\":\"0x%x\",\"Text\":\"\",\"Connections\":[{\"TargetPin\":\"0x%x\",\"Target\":\"0x%x\",\"Label\":\"b\"}]}]}}",
                    hub, i, hub + 1, hub + 2, nextIn, nextHub, hub + 3, nextIn, nextHub));
        }
        long end = FIRST_HUB + hubs * 0x10L;
        objects.append(String.format(
                ",\n{\"Type\":\"DialogueFragment\",\"Properties\":{\"Id\":\"0x%x\",\"TechnicalName\":\"END\","
                        + "\"Text\":\"done\",\"InputPins\":[{\"Id\":\"0x%x\",\"Text\":\"\"}],"
                        + "\"OutputPins\":[{\"Id\":\"0x%x\",\"Text\":\"\",\"Connections\":[]}]}}",
                end, end + 1, end + 2));

        write(new File(dir, "package_1_objects.json"), "{\"Objects\":[" + objects + "]}");
        write(new File(dir, "manifest.json"),
                "{\"Packages\":[{\"Files\":{\"Objects\":{\"FileName\":\"package_1_objects.json\"}}}],"
                        + "\"GlobalVariables\":{\"FileName\":\"global_variables.json\"},"
                        + "\"Hierarchy\":{\"FileName\":\"hierarchy.json\"}}");
        write(new File(dir, "global_variables.json"),
                "{\"GlobalVariables\":[{\"Namespace\":\"GS\",\"Variables\":"
                        + "[{\"Variable\":\"X\",\"Type\":\"Integer\",\"Value\":\"0\"}]}]}");
        write(new File(dir, "hierarchy.json"),
                "{\"Hierarchy\":{\"Id\":\"0x1\",\"Type\":\"Project\",\"Children\":[]}}");
    }

    private void write(File f, String content) throws IOException {
        try (PrintWriter w = new PrintWriter(f, "UTF-8")) {
            w.print(content);
        }
    }

    private Recorder explore(File dir, Integer branchLimit) throws IOException {
        Provider provider = new Provider();
        ArticyDatabase db = ArticyRuntime.initialize(dir.getAbsolutePath(), provider);
        Recorder r = new Recorder();
        ArticyFlowPlayer player = new ArticyFlowPlayer(db, ArticyRuntime.getVariableManager(),
                ArticyRuntime.getEngine(), provider, r);
        if (branchLimit != null) {
            player.setBranchLimit(branchLimit);
        }
        player.startOn(FIRST_HUB);
        return r;
    }

    @Test
    public void reconvergingChainIsBoundedByTheBranchLimit(@TempDir Path tmp) throws IOException {
        File dir = tmp.toFile();
        // 2^20 == 1,048,576 paths if unbounded.
        writeDiamondChain(dir, 20);

        long start = System.currentTimeMillis();
        Recorder r = explore(dir, null);
        long elapsed = System.currentTimeMillis() - start;

        assertEquals(ArticyFlowPlayer.DEFAULT_BRANCH_LIMIT, r.branches.size(),
                "exploration must stop at the branch cap instead of enumerating 2^20 paths");
        assertTrue(elapsed < 5000, "bounded exploration should be fast, took " + elapsed + "ms");
    }

    @Test
    public void branchLimitIsConfigurable(@TempDir Path tmp) throws IOException {
        File dir = tmp.toFile();
        writeDiamondChain(dir, 12);

        assertEquals(16, explore(dir, 16).branches.size());
        assertEquals(64, explore(dir, 64).branches.size());
    }

    @Test
    public void aFlowNarrowerThanTheLimitIsUnaffected(@TempDir Path tmp) throws IOException {
        File dir = tmp.toFile();
        // 2^5 == 32 paths, comfortably under the default cap, so every one must still be reported.
        writeDiamondChain(dir, 5);

        Recorder r = explore(dir, null);
        assertEquals(32, r.branches.size(), "the cap must not truncate a flow that fits within it");
    }

    @Test
    public void nonPositiveLimitDisablesTheCap(@TempDir Path tmp) throws IOException {
        File dir = tmp.toFile();
        writeDiamondChain(dir, 10);

        Recorder r = explore(dir, 0);
        assertEquals(1024, r.branches.size(), "a limit of 0 restores unbounded exploration");
    }

    @Test
    public void realExportsStayWellUnderTheDefaultLimit() throws IOException {
        Provider provider = new Provider();
        ArticyDatabase db = ArticyRuntime.initialize("exports/Articy-ManicManfred-Export-json", provider);

        int max = 0;
        for (ArticyObject o : db.getAllObjects()) {
            if (!(o instanceof FlowObject)) {
                continue;
            }
            Recorder r = new Recorder();
            ArticyFlowPlayer player = new ArticyFlowPlayer(db, ArticyRuntime.getVariableManager(),
                    ArticyRuntime.getEngine(), provider, r);
            player.startOn(o.getId());
            max = Math.max(max, r.branches.size());
        }

        assertTrue(max > 0, "sanity: the export should produce branches somewhere");
        assertTrue(max < ArticyFlowPlayer.DEFAULT_BRANCH_LIMIT,
                "a real project must never approach the cap, but peaked at " + max);
    }
}
