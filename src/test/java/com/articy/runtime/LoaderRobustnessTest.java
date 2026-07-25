package com.articy.runtime;

import com.articy.runtime.core.ArticyDatabase;
import com.articy.runtime.core.ArticyLoader;
import com.articy.runtime.logic.ArticyVariableManager;
import com.articy.runtime.logic.IVariableChangeListener;
import com.articy.runtime.model.ArticyObject;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Robustness of {@link ArticyLoader} and {@link ArticyVariableManager} against malformed input.
 *
 * <p>Guards two verified defects:
 * <ol>
 *   <li>The loader must degrade gracefully: malformed <em>content</em> (missing {@code Type}/{@code
 *       Id}, an absent {@code Objects} array, an unparseable numeric default) must be skipped with a
 *       warning while the valid objects from the same package still load — never an undeclared
 *       {@link NullPointerException}/{@link NumberFormatException} escaping past a host's
 *       {@code catch (IOException)}. Genuinely unreadable input still surfaces as {@link IOException}.</li>
 *   <li>{@link ArticyVariableManager} must never propagate an NPE for a {@code null} value, whether
 *       via {@code setVariable}, {@code declareVariable} or {@code restoreState}.</li>
 * </ol>
 *
 * <p>Malformed exports live under {@code src/test/resources/malformed/*}; each mixes a broken object
 * with valid ones so the key assertion — that the bad entry was skipped rather than aborting the
 * whole load — can be proven.
 */
public class LoaderRobustnessTest {

    private static final String BASE = "src/test/resources/malformed/";

    private ArticyDatabase load(String dir) throws IOException {
        ArticyDatabase db = new ArticyDatabase();
        ArticyVariableManager vm = new ArticyVariableManager();
        new ArticyLoader(db, vm).loadFromDirectory(BASE + dir);
        return db;
    }

    private ArticyDatabase load(String dir, ArticyVariableManager vm) throws IOException {
        ArticyDatabase db = new ArticyDatabase();
        new ArticyLoader(db, vm).loadFromDirectory(BASE + dir);
        return db;
    }

    // ------------------------------------------------------------------
    // Defect 1 — loader degrades gracefully on malformed content.
    // ------------------------------------------------------------------

    @Test
    public void objectMissingTypeIsSkippedRestOfPackageLoads() throws IOException {
        ArticyDatabase db = assertDoesNotThrow(() -> load("notype"),
                "a missing \"Type\" must not throw a runtime exception");

        // The two valid entities either side of the broken object survived.
        ArticyObject a = db.getObjectByTechnicalName("CHR_A", ArticyObject.class);
        ArticyObject b = db.getObjectByTechnicalName("CHR_B", ArticyObject.class);
        assertNotNull(a, "the valid object before the broken one must load");
        assertNotNull(b, "the valid object after the broken one must load (proves it was skipped, not aborted)");
        assertEquals("Character A", a.getDisplayName());
        assertEquals("Character B", b.getDisplayName());
        // The broken object itself was skipped.
        assertNull(db.getObjectByTechnicalName("NO_TYPE", ArticyObject.class));
    }

    @Test
    public void objectMissingIdIsSkippedRestOfPackageLoads() throws IOException {
        ArticyDatabase db = assertDoesNotThrow(() -> load("noid"),
                "a missing \"Id\" must not throw a runtime exception");

        assertNotNull(db.getObjectByTechnicalName("CHR_A", ArticyObject.class));
        ArticyObject b = db.getObjectByTechnicalName("CHR_B", ArticyObject.class);
        assertNotNull(b, "the valid object after the id-less one must load");
        assertEquals("Character B", b.getDisplayName());
        assertNull(db.getObjectByTechnicalName("NO_ID", ArticyObject.class),
                "the object with no Id must be skipped, not registered under id 0");
    }

    @Test
    public void packageMissingObjectsKeyIsSkippedOtherPackagesLoad() throws IOException {
        ArticyDatabase db = assertDoesNotThrow(() -> load("noobjects"),
                "a package file with no \"Objects\" array must not throw");

        // First package lacked "Objects"; second (valid) package still loaded.
        ArticyObject a = db.getObjectByTechnicalName("CHR_A", ArticyObject.class);
        ArticyObject b = db.getObjectByTechnicalName("CHR_B", ArticyObject.class);
        assertNotNull(a, "objects from a sibling well-formed package must still load");
        assertNotNull(b);
        assertEquals("Character A", a.getDisplayName());
    }

    @Test
    public void unparseableIntegerDefaultFallsBackToZero() throws IOException {
        ArticyVariableManager vm = new ArticyVariableManager();
        ArticyDatabase db = assertDoesNotThrow(() -> load("badint", vm),
                "an Integer variable with a non-numeric Value must not throw NumberFormatException");

        assertEquals(0, vm.getVariable("GS", "n"), "the unparseable Integer falls back to 0");
        assertEquals(7, vm.getVariable("GS", "m"), "well-formed Integer siblings still parse");
        assertEquals(true, vm.getVariable("GS", "flag"), "well-formed Boolean siblings still parse");
        assertNotNull(db.getObjectByTechnicalName("CHR_A", ArticyObject.class),
                "objects still load after a bad variable default");
    }

    @Test
    public void alreadyGracefulCasesStillLoadCleanly() throws IOException {
        ArticyDatabase db = assertDoesNotThrow(() -> load("graceful"),
                "unknown type, dead pin, Jump 0x0, duplicate ids and a huge ShortId must load cleanly");

        // Unknown type is tolerated: it falls back to a generic entity so nothing is dropped.
        assertNotNull(db.getObjectByTechnicalName("UNKNOWN_TYPE", ArticyObject.class),
                "an unknown type loads as a generic object rather than aborting or being lost");

        // Duplicate id: last writer wins, object present and resolvable by id.
        assertNotNull(db.getObject(0x200L, ArticyObject.class), "duplicate-id object still resolves");

        // Valid neighbours present.
        ArticyObject b = db.getObjectByTechnicalName("CHR_B", ArticyObject.class);
        assertNotNull(b);
        assertEquals("Character B", b.getDisplayName());

        // Jump with target 0x0 loaded (dead target is tolerated, not rejected).
        assertNotNull(db.getObjectByTechnicalName("DEAD_JUMP", ArticyObject.class));

        // Huge ShortId parsed as a long without overflow, connection to a deleted pin tolerated.
        ArticyObject room = db.getObjectByTechnicalName("ROOM", ArticyObject.class);
        assertNotNull(room);
        assertEquals(Long.valueOf(999999999999L), room.getShortId(), "a huge ShortId is preserved as a long");
    }

    @Test
    public void truncatedJsonStillRaisesIOException(@TempDir Path tmp) throws IOException {
        Files.write(tmp.resolve("manifest.json"),
                ("{\"Packages\":[{\"Files\":{\"Objects\":{\"FileName\":\"package_objects.json\"}}}]}")
                        .getBytes(StandardCharsets.UTF_8));
        // Deliberately truncated JSON — a genuine syntax error, not merely malformed content.
        Files.write(tmp.resolve("package_objects.json"),
                "{ \"Objects\": [ { \"Type\": \"Entity\", ".getBytes(StandardCharsets.UTF_8));

        ArticyDatabase db = new ArticyDatabase();
        ArticyLoader loader = new ArticyLoader(db, new ArticyVariableManager());
        assertThrows(IOException.class, () -> loader.loadFromDirectory(tmp.toString()),
                "unreadable JSON must still surface as IOException, not be swallowed");
    }

    @Test
    public void missingManifestRaisesIOException(@TempDir Path tmp) {
        ArticyDatabase db = new ArticyDatabase();
        ArticyLoader loader = new ArticyLoader(db, new ArticyVariableManager());
        assertThrows(IOException.class, () -> loader.loadFromDirectory(tmp.toString()),
                "a missing manifest.json is unreadable input and must raise IOException");
    }

    // ------------------------------------------------------------------
    // Defect 2 — null variable values never throw; null == reset to default.
    // ------------------------------------------------------------------

    @Test
    public void setVariableNullResetsDeclaredVariableToDefault() {
        ArticyVariableManager vm = new ArticyVariableManager();
        vm.declareVariable("GS", "score", "Integer", 5);
        vm.setVariable("GS", "score", 42);
        assertEquals(42, vm.getVariable("GS", "score"));

        assertDoesNotThrow(() -> vm.setVariable("GS", "score", null),
                "clearing a variable with null must not throw");
        assertEquals(5, vm.getVariable("GS", "score"), "null resets to the declared default");
    }

    @Test
    public void setVariableNullOnUndeclaredVariableIsIgnored() {
        ArticyVariableManager vm = new ArticyVariableManager();
        assertDoesNotThrow(() -> vm.setVariable("GS", "ghost", null),
                "a null write to an undeclared variable must not throw");
        assertNull(vm.getVariable("GS", "ghost"), "an unknown null write is ignored, not stored");
    }

    @Test
    public void declareVariableNullDefaultCoercedToTypeNeutral() {
        ArticyVariableManager vm = new ArticyVariableManager();
        assertDoesNotThrow(() -> {
            vm.declareVariable("GS", "i", "Integer", null);
            vm.declareVariable("GS", "b", "Boolean", null);
            vm.declareVariable("GS", "s", "String", null);
        }, "declaring a variable with a null default must not throw");

        assertEquals(0, vm.getVariable("GS", "i"), "null Integer default becomes 0");
        assertEquals(false, vm.getVariable("GS", "b"), "null Boolean default becomes false");
        assertEquals("", vm.getVariable("GS", "s"), "null String default becomes empty string");
    }

    @Test
    public void restoreStateWithNullValueResolvesToDefault() {
        ArticyVariableManager vm = new ArticyVariableManager();
        vm.declareVariable("GS", "score", "Integer", 7);
        vm.declareVariable("GS", "hp", "Integer", 100);

        Map<String, Map<String, Object>> state = new HashMap<>();
        Map<String, Object> gs = new HashMap<>();
        gs.put("score", null);   // hand-edited/foreign save with a JSON null
        gs.put("hp", 30);
        gs.put("ghost", null);   // undeclared + null -> omitted
        state.put("GS", gs);

        assertDoesNotThrow(() -> vm.restoreState(state),
                "restoring a state containing a null must not throw");
        assertEquals(7, vm.getVariable("GS", "score"), "null in a restored state resets to declared default");
        assertEquals(30, vm.getVariable("GS", "hp"), "well-formed restored values are preserved");
        assertNull(vm.getVariable("GS", "ghost"), "an undeclared null is omitted from the restored state");
    }

    @Test
    public void nullResetFiresChangeEventOnlyWhenValueActuallyChanges() {
        ArticyVariableManager vm = new ArticyVariableManager();
        vm.declareVariable("GS", "score", "Integer", 5);

        AtomicInteger events = new AtomicInteger();
        final Object[] lastNewValue = { new Object() };
        IVariableChangeListener listener = (set, var, oldV, newV) -> {
            events.incrementAndGet();
            lastNewValue[0] = newV;
        };
        vm.addVariableChangeListener(listener);

        // Value is already the default -> resetting to default via null is a no-op: no event.
        vm.setVariable("GS", "score", null);
        assertEquals(0, events.get(), "a null reset that does not change the value must not fire an event");

        // Genuine change, then null resets it back to the default -> two real changes, no null leaks.
        vm.setVariable("GS", "score", 9);
        vm.setVariable("GS", "score", null);
        assertEquals(2, events.get(), "the change to 9 and the reset back to 5 each fire once");
        assertEquals(5, lastNewValue[0], "listeners receive the resolved default, never a null new-value");
    }
}
