package com.articy.runtime;

import com.articy.runtime.core.*;
import com.articy.runtime.logic.*;
import com.articy.runtime.model.*;
import org.junit.jupiter.api.Test;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Verifies that localization is wired into the model and that language resolution is deterministic.
 */
public class LocalizationManagerTest {

    private static final String DRACULA = "exports/Articy-Dracula-Export-json";
    private static final String MANIC = "exports/Articy-ManicManfred-Export-json";
    private static final String ARCHIVE = "exports/Articy-Dracula-Export-Generic.articygen";

    static class NoopProvider implements IScriptMethodProvider {
        public Object invokeCustomMethod(String name, Object... args) { return null; }
        public void setVariableContext(ArticyVariableManager vars) { }
    }

    private ArticySession load(String dir) throws IOException {
        return ArticySession.fromDirectory(dir, new NoopProvider());
    }

    private DialogueFragment firstLocalizedFragment(ArticySession s) {
        for (ArticyObject o : s.getDatabase().getAllObjects()) {
            if (o instanceof DialogueFragment) {
                DialogueFragment d = (DialogueFragment) o;
                String key = d.getTextKey();
                if (key != null && s.getLocalization().hasKey(key)) {
                    return d;
                }
            }
        }
        return null;
    }

    @Test
    public void getTextReturnsRealDialogueOnDracula() throws IOException {
        ArticySession s = load(DRACULA);
        DialogueFragment df = firstLocalizedFragment(s);
        assertNotNull(df, "expected a localized DialogueFragment in Dracula");
        assertTrue(df.getTextKey().endsWith(".Text"), "getTextKey should be the raw key");
        assertNotEquals(df.getTextKey(), df.getText(), "getText should resolve, not echo the key");
        assertFalse(df.getText().contains(".Text"), "getText should not contain a raw key pattern");
    }

    @Test
    public void getTextReturnsRealDialogueOnManicManfred() throws IOException {
        ArticySession s = load(MANIC);
        DialogueFragment df = firstLocalizedFragment(s);
        assertNotNull(df, "expected a localized DialogueFragment in ManicManfred");
        assertNotEquals(df.getTextKey(), df.getText());
        // getTextKey still returns the raw key.
        assertTrue(df.getTextKey().contains("."));
    }

    @Test
    public void nonKeyLiteralPassesThroughUnchanged() throws IOException {
        ArticySession s = load(MANIC);
        // "Greeting" is a literal value some exports use for MenuText; it must not be altered.
        assertEquals("Greeting", s.getLocalization().localize("Greeting"));
        assertFalse(s.getLocalization().hasKey("Greeting"));
    }

    @Test
    public void languageResolutionIsDeterministicAndFrNeverReturnsGerman() throws IOException {
        ArticySession s = load(MANIC);
        LocalizationManager loc = s.getLocalization();
        String key = firstLocalizedFragment(s).getTextKey();

        String en = loc.localize(key, "en");
        String de = loc.localize(key, "de");
        assertNotEquals(en, de, "sanity: en and de differ for this key");

        // Requesting an absent language ("fr") must be stable and fall back to English, not German.
        String fr1 = loc.localize(key, "fr");
        String fr2 = loc.localize(key, "fr");
        assertEquals(fr1, fr2, "fr resolution must be deterministic");
        assertEquals(en, fr1, "fr should fall back to English (the primary/fallback), never German");
        assertNotEquals(de, fr1);
    }

    @Test
    public void enMatchesEnUsWhenNoExactEntry() {
        LocalizationManager loc = new LocalizationManager();
        // An entry that has both German and US English, but no bare "en".
        String json = "{\"K.Text\":{\"de\":{\"Text\":\"Deutsch\"},\"en-US\":{\"Text\":\"English\"}}}";
        try {
            loc.loadFromStream(new ByteArrayInputStream(json.getBytes(StandardCharsets.UTF_8)));
        } catch (IOException e) {
            fail(e.getMessage());
        }
        // "en" must tolerant-match "en-US" and must NOT leak into the unrelated "de" culture.
        assertEquals("English", loc.localize("K.Text", "en"));
        // Exact culture still resolves precisely.
        assertEquals("Deutsch", loc.localize("K.Text", "de"));
        // A single-language en-US entry also resolves for a bare "en" request.
        LocalizationManager solo = new LocalizationManager();
        try {
            solo.loadFromStream(new ByteArrayInputStream(
                    "{\"S.Text\":{\"en-US\":{\"Text\":\"Hi\"}}}".getBytes(StandardCharsets.UTF_8)));
        } catch (IOException e) {
            fail(e.getMessage());
        }
        assertEquals("Hi", solo.localize("S.Text", "en"));
    }

    @Test
    public void availableLanguagesAreSortedAndMatchExport() throws IOException {
        ArticySession manic = load(MANIC);
        List<String> langs = manic.getLocalization().getAvailableLanguages();
        assertEquals(java.util.Arrays.asList("de", "en"), langs);
    }

    @Test
    public void voAssetIsRetrievable() throws IOException {
        ArticySession s = load(DRACULA);
        // Dracula stores a German VOAsset for this line.
        String vo = s.getLocalization().getVoAsset("DFr_A09EA63E.Text", "de");
        assertEquals("0x0100000000004102", vo);
        // No VOAsset for a language that has none -> null (never the key).
        assertNull(s.getLocalization().getVoAsset("DFr_A09EA63E.Text", "en"));
    }

    @Test
    public void archivePathLocalizesToo() throws IOException {
        ArticySession s = ArticySession.fromArchive(ARCHIVE, new NoopProvider());
        DialogueFragment df = firstLocalizedFragment(s);
        assertNotNull(df, "expected a localized DialogueFragment from the archive");
        assertNotEquals(df.getTextKey(), df.getText());
        assertEquals(java.util.Arrays.asList("de", "en"), s.getLocalization().getAvailableLanguages());
    }

    @Test
    public void nullKeyIsSafeAndUnknownKeyPassesThrough() {
        LocalizationManager loc = new LocalizationManager();
        assertEquals("", loc.localize(null));
        assertEquals("Unknown.Text", loc.localize("Unknown.Text"));
        assertNull(loc.getVoAsset(null));
    }
}
