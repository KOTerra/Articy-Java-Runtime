package com.articy.runtime.logic;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Verifies the literal- and comment-aware preprocessing that replaced the old regex pipeline
 * (audit 3.6): namespace-aware {@code ++}/{@code --} and no rewriting inside string literals.
 */
public class ExpressoTokenizerTest {

    private final ExpressoEngine engine = new ExpressoEngine(null);

    @Test
    public void postIncrementOnNamespacedVariable() {
        assertEquals("articy.postInc(GS, 'n')", engine.preprocess("GS.n++").trim());
    }

    @Test
    public void postDecrementOnNamespacedVariable() {
        assertEquals("articy.postDec(GS, 'n')", engine.preprocess("GS.n--").trim());
    }

    @Test
    public void preIncrementOnNamespacedVariable() {
        assertEquals("articy.preInc(GS, 'n')", engine.preprocess("++GS.n").trim());
    }

    @Test
    public void preDecrementOnNamespacedVariable() {
        assertEquals("articy.preDec(GS, 'n')", engine.preprocess("--GS.n").trim());
    }

    @Test
    public void compoundAssignmentUntouched() {
        assertEquals("GS.n += 1", engine.preprocess("GS.n += 1"));
    }

    @Test
    public void stringLiteralIsNotRewritten() {
        String out = engine.preprocess("GS.s = \"press start(now) to play\"");
        assertTrue(out.contains("\"press start(now) to play\""), out);
        assertFalse(out.contains("invokeCustomMethod"), out);
    }

    @Test
    public void apostropheInsideDoubleQuotedStringSurvives() {
        String out = engine.preprocess("print(\"don't stop\")");
        assertTrue(out.contains("\"don't stop\""), out);
    }

    @Test
    public void escapedQuotesInsideStringSurvive() {
        String out = engine.preprocess("GS.s = \"he said \\\"hi\\\"\"");
        assertTrue(out.contains("he said \\\"hi\\\""), out);
        assertFalse(out.contains("invokeCustomMethod"), out);
    }

    @Test
    public void lineCommentIsPreservedNotRewritten() {
        String out = engine.preprocess("// call start(x) here\nunseen");
        assertTrue(out.contains("// call start(x) here"), out);
        assertFalse(out.contains("invokeCustomMethod"), out);
    }

    @Test
    public void blockCommentIsPreservedNotRewritten() {
        String out = engine.preprocess("/* start(x) */ GS.n++");
        assertTrue(out.contains("/* start(x) */"), out);
        assertTrue(out.contains("articy.postInc(GS, 'n')"), out);
    }

    @Test
    public void builtinCallsAreLeftIntactForFunctorResolution() {
        String out = engine.preprocess("getProp(getObj(\"X\"), \"F.P\")");
        assertTrue(out.startsWith("getProp(getObj("), out);
        assertFalse(out.contains("invokeCustomMethod"), out);
    }

    @Test
    public void unknownHostCallIsRoutedToInvokeCustomMethod() {
        String out = engine.preprocess("GrantItem(5)");
        assertTrue(out.contains("articy.invokeCustomMethod('GrantItem', 5)"), out);
    }

    @Test
    public void unknownZeroArgHostCallHasNoTrailingComma() {
        String out = engine.preprocess("DoThing()");
        assertTrue(out.contains("articy.invokeCustomMethod('DoThing')"), out);
        assertFalse(out.contains("'DoThing', )"), out);
    }

    // --- GAP 2: seenCounter l-value rewriting ---

    @Test
    public void seenCounterAssignmentIsRewrittenToSetter() {
        String out = engine.preprocess("seenCounter = 42");
        assertTrue(out.contains("setSeenCounter(42)"), out);
    }

    @Test
    public void seenCounterCompoundIsRewrittenViaGetter() {
        String out = engine.preprocess("seenCounter += 5");
        assertTrue(out.contains("setSeenCounter(getSeenCounter() + (5))"), out);
    }

    @Test
    public void seenCounterIncrementIsRewritten() {
        String out = engine.preprocess("seenCounter++");
        assertTrue(out.contains("articy.postIncSeen()"), out);
        assertFalse(out.contains("seenCounter = seenCounter + 1"), out);
    }

    @Test
    public void seenCounterReadIsRewrittenToLiveGetter() {
        String out = engine.preprocess("print(seenCounter)");
        assertTrue(out.contains("print(articy.getSeenCounter())"), out);
        assertFalse(out.contains("setSeenCounter"), out);
    }

    @Test
    public void seenCounterInsideStringLiteralIsNotRewritten() {
        String out = engine.preprocess("print(\"seenCounter = 5\")");
        assertTrue(out.contains("\"seenCounter = 5\""), out);
        assertFalse(out.contains("setSeenCounter"), out);
    }

    @Test
    public void seenCounterInsideCommentIsNotRewritten() {
        String out = engine.preprocess("// seenCounter = 5\nunseen");
        assertTrue(out.contains("// seenCounter = 5"), out);
        assertFalse(out.contains("setSeenCounter"), out);
    }

    // --- GAP 4: uppercase AND / OR synonyms ---

    @Test
    public void uppercaseAndOrAreNormalised() {
        String out = engine.preprocess("A > 1 AND B > 2 OR C > 3");
        assertTrue(out.contains("&&"), out);
        assertTrue(out.contains("||"), out);
        assertFalse(out.matches(".*\\bAND\\b.*"), out);
        assertFalse(out.matches(".*\\bOR\\b.*"), out);
    }

    @Test
    public void andOrDoNotCorruptIdentifiers() {
        String out = engine.preprocess("ANDROID_flag == MyOR && Inventory.SWORD > 0");
        assertTrue(out.contains("ANDROID_flag"), out);
        assertTrue(out.contains("MyOR"), out);
        assertTrue(out.contains("Inventory.SWORD"), out);
    }

    @Test
    public void andOrInsideStringLiteralAreNotNormalised() {
        String out = engine.preprocess("print(\"A AND B OR C\")");
        assertTrue(out.contains("\"A AND B OR C\""), out);
    }
}
