package com.articy.runtime.core;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.File;
import java.io.IOException;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Manages localized text for Articy objects.
 * Supports multiple languages and fallbacks.
 * Thread-safe: uses ConcurrentHashMap and a volatile language field.
 */
public class LocalizationManager {
    /**
     * Shared ObjectMapper instance. Jackson ObjectMapper is thread-safe after construction,
     * so it is safe to share across all loadFromStream calls.
     */
    private static final ObjectMapper MAPPER = new ObjectMapper();

    private final Map<String, Map<String, String>> localizations = new ConcurrentHashMap<>();
    private volatile String currentLanguage = "en";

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
                languages.fields().forEachRemaining(langEntry -> {
                    String lang = langEntry.getKey();
                    JsonNode langNode = langEntry.getValue();
                    if (langNode.isObject() && langNode.has("Text")) {
                        String text = langNode.get("Text").asText();
                        langMap.put(lang, text);
                    }
                });
                if (!langMap.isEmpty()) {
                    localizations.put(key, langMap);
                }
            });
        }
    }

    /**
     * Returns the localized string for the given key in the current language.
     * Falls back to any available language if the current one is missing.
     */
    public String localize(String key) {
        if (key == null) return "";
        Map<String, String> langMap = localizations.get(key);
        if (langMap != null) {
            String text = langMap.get(currentLanguage);
            if (text != null) return text;
            // Fallback to first available
            return langMap.values().stream().findFirst().orElse(key);
        }
        return key;
    }

    public void setLanguage(String language) {
        this.currentLanguage = language;
    }
}
