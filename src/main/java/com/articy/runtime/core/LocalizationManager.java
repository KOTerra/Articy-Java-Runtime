package com.articy.runtime.core;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.File;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Manages localized text for Articy objects.
 * Supports multiple languages, deterministic fallback resolution and voice-over asset lookup.
 * Thread-safe: uses ConcurrentHashMap and volatile language fields.
 */
public class LocalizationManager {
    /**
     * Shared ObjectMapper instance. Jackson ObjectMapper is thread-safe after construction,
     * so it is safe to share across all loadFromStream calls.
     */
    private static final ObjectMapper MAPPER = new ObjectMapper();

    private static final String NULL_HEX_ID = "0x0000000000000000";

    /** key -> (language -> text) */
    private final Map<String, Map<String, String>> localizations = new ConcurrentHashMap<>();
    /** key -> (language -> voice-over asset id) */
    private final Map<String, Map<String, String>> voAssets = new ConcurrentHashMap<>();
    /** LocaKeys present in JSON with zero language sub-objects (e.g. {"Context": "..."}). */
    private final Set<String> knownEmptyKeys = ConcurrentHashMap.newKeySet();
    /** Languages declared by the manifest (may differ from what the loc files actually contain). */
    private final Set<String> declaredLanguages = ConcurrentHashMap.newKeySet();

    private volatile String currentLanguage = "en";
    private volatile String fallbackLanguage = "en";

    /**
     * Loads localization data from an Articy localization JSON file.
     */
    public void loadFromFile(File file) throws IOException {
        try (java.io.InputStream is = new java.io.FileInputStream(file)) {
            loadFromStream(is);
        }
    }

    /**
     * Loads localization data from an Articy localization JSON input stream.
     */
    public void loadFromStream(java.io.InputStream stream) throws IOException {
        JsonNode root = MAPPER.readTree(stream);

        // Handle both root-level entries and wrapped in "L10n"
        JsonNode l10n = root.has("L10n") ? root.get("L10n") : root;

        if (l10n != null && l10n.isObject()) {
            l10n.fields().forEachRemaining(entry -> {
                String key = entry.getKey();
                JsonNode languages = entry.getValue();
                if (!languages.isObject()) return;

                Map<String, String> langMap = new ConcurrentHashMap<>();
                Map<String, String> voMap = new ConcurrentHashMap<>();
                languages.fields().forEachRemaining(langEntry -> {
                    String lang = langEntry.getKey();
                    JsonNode langNode = langEntry.getValue();
                    // Non-language metadata like "Context" is a plain string, not a JSON object.
                    if (langNode != null && langNode.isObject()) {
                        if (langNode.has("Text") && !langNode.get("Text").isNull()) {
                            langMap.put(lang, langNode.get("Text").asText());
                        }
                        if (langNode.has("VOAsset") && !langNode.get("VOAsset").isNull()) {
                            String vo = langNode.get("VOAsset").asText();
                            if (vo != null && !vo.isEmpty() && !NULL_HEX_ID.equalsIgnoreCase(vo)) {
                                voMap.put(lang, vo);
                            }
                        }
                    }
                });
                if (!langMap.isEmpty()) {
                    localizations.computeIfAbsent(key, k -> new ConcurrentHashMap<>()).putAll(langMap);
                    knownEmptyKeys.remove(key);
                } else if (!localizations.containsKey(key)) {
                    knownEmptyKeys.add(key);
                }
                if (!voMap.isEmpty()) {
                    voAssets.computeIfAbsent(key, k -> new ConcurrentHashMap<>()).putAll(voMap);
                }
            });
        }
    }

    /**
     * Returns the localized string for the given key in the current language, applying the
     * deterministic fallback chain. Unknown keys and literal (non-key) values pass through
     * unchanged.
     */
    public String localize(String key) {
        return localize(key, null);
    }

    /**
     * Returns the localized string for {@code key}, preferring {@code language}.
     * Resolution order: requested language -&gt; current language -&gt; fallback language -&gt;
     * first available language (deterministic, sorted) -&gt; the key itself.
     * Never returns null for a non-null key.
     */
    public String localize(String key, String language) {
        if (key == null) return "";
        Map<String, String> langMap = localizations.get(key);
        if (langMap == null || langMap.isEmpty()) {
            return knownEmptyKeys.contains(key) ? "" : key;
        }
        String text = match(langMap, language);
        if (text != null) return text;
        text = match(langMap, currentLanguage);
        if (text != null) return text;
        text = match(langMap, fallbackLanguage);
        if (text != null) return text;
        // Deterministic last resort: first available language in sorted order.
        for (String lang : new TreeSet<String>(langMap.keySet())) {
            String t = langMap.get(lang);
            if (t != null) return t;
        }
        return key;
    }

    /**
     * Finds the value for {@code language} in {@code map} with tolerant, case-insensitive
     * culture-name matching (e.g. "en" matches "en-US"). Returns null when absent.
     */
    private String match(Map<String, String> map, String language) {
        if (language == null || language.isEmpty()) return null;
        // 1. exact, case-insensitive
        for (Map.Entry<String, String> e : map.entrySet()) {
            if (e.getKey().equalsIgnoreCase(language)) {
                return e.getValue();
            }
        }
        // 2. tolerant prefix on culture-name boundaries ("en" <-> "en-US"), never "en" -> "de"
        String lower = language.toLowerCase();
        for (Map.Entry<String, String> e : map.entrySet()) {
            String candidate = e.getKey().toLowerCase();
            if (candidate.startsWith(lower + "-") || lower.startsWith(candidate + "-")) {
                return e.getValue();
            }
        }
        return null;
    }

    public boolean hasKey(String key) {
        return key != null && (localizations.containsKey(key) || knownEmptyKeys.contains(key));
    }

    /**
     * Returns the voice-over asset id for {@code key} in the current language, or null when none.
     */
    public String getVoAsset(String key) {
        return getVoAsset(key, null);
    }

    /**
     * Returns the voice-over asset id for {@code key} preferring {@code language}. Unlike text,
     * voice-over does NOT fall back to another language's audio (playing the wrong language's clip
     * would be a bug); it only tolerant-matches the requested language, or the current language when
     * {@code language} is null. Returns null when none is defined for that language.
     */
    public String getVoAsset(String key, String language) {
        if (key == null) return null;
        Map<String, String> map = voAssets.get(key);
        if (map == null || map.isEmpty()) return null;
        String lang = (language != null && !language.isEmpty()) ? language : currentLanguage;
        return match(map, lang);
    }

    /**
     * Returns all languages known to this manager, sorted deterministically. Includes both the
     * languages actually present in the loaded localization files and any declared via
     * {@link #setAvailableLanguages(List)} (e.g. from the manifest).
     */
    public List<String> getAvailableLanguages() {
        Set<String> langs = new TreeSet<String>();
        for (Map<String, String> langMap : localizations.values()) {
            langs.addAll(langMap.keySet());
        }
        langs.addAll(declaredLanguages);
        return new ArrayList<String>(langs);
    }

    /**
     * Declares the set of languages advertised by the manifest. Additive: these are merged with
     * languages discovered in the localization files when {@link #getAvailableLanguages()} is read.
     */
    public void setAvailableLanguages(List<String> langs) {
        if (langs == null) return;
        for (String l : langs) {
            if (l != null && !l.isEmpty()) {
                declaredLanguages.add(l);
            }
        }
    }

    public void setCurrentLanguage(String lang) {
        if (lang != null && !lang.isEmpty()) {
            this.currentLanguage = lang;
        }
    }

    public String getCurrentLanguage() {
        return currentLanguage;
    }

    public void setFallbackLanguage(String lang) {
        if (lang != null && !lang.isEmpty()) {
            this.fallbackLanguage = lang;
        }
    }

    public String getFallbackLanguage() {
        return fallbackLanguage;
    }

    /**
     * Backward-compatible alias for {@link #setCurrentLanguage(String)}.
     */
    public void setLanguage(String language) {
        setCurrentLanguage(language);
    }
}
