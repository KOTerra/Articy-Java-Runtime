package com.articy.runtime.core;

import com.articy.runtime.logic.ArticyVariableManager;
import com.articy.runtime.logic.ExpressoEngine;
import com.articy.runtime.logic.IScriptMethodProvider;
import com.articy.runtime.model.ArticyObject;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * Instance-scoped container for a single loaded Articy project. Owns its own database, variable
 * manager, expression engine, localization manager, seen-counter store and (optional) flow player,
 * so multiple projects can be loaded side by side without one silently orphaning another's managers.
 *
 * <p>This is the instance replacement for the historically static {@link ArticyRuntime}, which now
 * delegates to a default session for backward compatibility.
 */
public class ArticySession {

    private ArticyDatabase database;
    private ArticyVariableManager variableManager;
    private ExpressoEngine engine;
    private LocalizationManager localizationManager;
    private SeenCounterStore seenCounters;
    private ArticyFlowPlayer flowPlayer;

    private ArticySession() {
    }

    /**
     * Loads a project from an exploded JSON export directory. Localization files are loaded and
     * wired into the loader <em>before</em> objects are created, so every object can resolve its
     * text keys immediately.
     */
    public static ArticySession fromDirectory(String dir, IScriptMethodProvider provider) throws IOException {
        ArticySession s = new ArticySession();
        s.database = new ArticyDatabase();
        s.variableManager = new ArticyVariableManager();
        s.localizationManager = new LocalizationManager();

        // Load localization FIRST (deterministic file order) so key resolution works during load.
        File d = new File(dir);
        File[] files = d.listFiles(new java.io.FilenameFilter() {
            public boolean accept(File dd, String name) {
                return name.endsWith("localization.json");
            }
        });
        if (files != null) {
            // java.io.File is Comparable on a full JVM, but not in the stripped class library used
            // by the Clearwing/SwitchGDX console and UWP/Xbox builds -- there File.compareTo exists
            // as (File)I without the Comparable interface, so Arrays.sort(Object[]), which casts
            // every element to Comparable, dies with ClassCastException. Sorting by name is
            // portable and gives the same deterministic order within a single directory.
            Arrays.sort(files, new java.util.Comparator<File>() {
                public int compare(File a, File b) {
                    return a.getName().compareTo(b.getName());
                }
            });
            for (File f : files) {
                s.localizationManager.loadFromFile(f);
            }
        }

        ArticyLoader loader = new ArticyLoader(s.database, s.variableManager);
        loader.setLocalizationManager(s.localizationManager);
        loader.loadFromDirectory(dir);

        s.finishInit(provider);
        return s;
    }

    /**
     * Loads a project from a {@code .articygen} archive. Localization entries are read from the
     * archive and wired into the loader before objects are created. The archive is opened once for
     * localization (and closed) before the loader opens it again, so there is no concurrent handle.
     */
    public static ArticySession fromArchive(String archivePath, IScriptMethodProvider provider) throws IOException {
        ArticySession s = new ArticySession();
        s.database = new ArticyDatabase();
        s.variableManager = new ArticyVariableManager();
        s.localizationManager = new LocalizationManager();

        File archiveFile = new File(archivePath);

        // Load localization FIRST from the archive (deterministic entry order).
        try (ZipFile zip = new ZipFile(archiveFile)) {
            List<ZipEntry> locEntries = new ArrayList<ZipEntry>();
            java.util.Enumeration<? extends ZipEntry> entries = zip.entries();
            while (entries.hasMoreElements()) {
                ZipEntry entry = entries.nextElement();
                if (entry.getName().endsWith("localization.json")) {
                    locEntries.add(entry);
                }
            }
            Collections.sort(locEntries, new java.util.Comparator<ZipEntry>() {
                public int compare(ZipEntry a, ZipEntry b) {
                    return a.getName().compareTo(b.getName());
                }
            });
            for (ZipEntry entry : locEntries) {
                try (InputStream is = zip.getInputStream(entry)) {
                    s.localizationManager.loadFromStream(is);
                }
            }
        }

        ArticyLoader loader = new ArticyLoader(s.database, s.variableManager);
        loader.setLocalizationManager(s.localizationManager);
        loader.loadFromArchive(archiveFile);

        s.finishInit(provider);
        return s;
    }

    private void finishInit(IScriptMethodProvider provider) {
        seedLanguages();
        this.seenCounters = database.getSeenCounters();
        this.engine = new ExpressoEngine(provider, database);
        this.engine.setSeenCounters(seenCounters);
    }

    /**
     * Cross-populates the localization manager's language metadata from the manifest (parsed into
     * the database during load), falling back to the languages actually present in the loc files.
     * Picks a deterministic primary language (preferring English) for current/fallback so that
     * unqualified resolution and missing-language fallback are stable.
     */
    private void seedLanguages() {
        List<String> manifestLangs = database.getAvailableLanguages();
        if (manifestLangs != null && !manifestLangs.isEmpty()) {
            localizationManager.setAvailableLanguages(manifestLangs);
        }
        List<String> available = localizationManager.getAvailableLanguages();
        String primary = selectPrimaryLanguage(available);
        if (primary != null) {
            localizationManager.setCurrentLanguage(primary);
            localizationManager.setFallbackLanguage(primary);
        }
    }

    /**
     * Chooses a deterministic primary language: prefer an English culture ("en" or "en-*"),
     * otherwise the first available language in sorted order. Returns null when none are known.
     */
    static String selectPrimaryLanguage(List<String> available) {
        if (available == null || available.isEmpty()) {
            return null;
        }
        for (String lang : available) {
            String lower = lang.toLowerCase();
            if (lower.equals("en") || lower.startsWith("en-")) {
                return lang;
            }
        }
        return available.get(0);
    }

    public ArticyDatabase getDatabase() {
        return database;
    }

    public ArticyVariableManager getVariableManager() {
        return variableManager;
    }

    public ExpressoEngine getEngine() {
        return engine;
    }

    public LocalizationManager getLocalization() {
        return localizationManager;
    }

    public SeenCounterStore getSeenCounters() {
        return seenCounters;
    }

    public ArticyFlowPlayer getFlowPlayer() {
        return flowPlayer;
    }

    public void setFlowPlayer(ArticyFlowPlayer player) {
        this.flowPlayer = player;
    }

    /**
     * Captures a snapshot of all mutable state: variables (deep-copied), the flow cursor,
     * the sticky speaker, seen counters, the active language and the runtime object-property diff.
     */
    public ArticySaveState save() {
        ArticySaveState state = new ArticySaveState();
        state.setVariables(variableManager.getVariableSets());
        state.setSeenCounters(seenCounters.snapshot());
        state.setLanguage(localizationManager.getCurrentLanguage());
        state.setCurrentNodeId(flowPlayer != null ? flowPlayer.getCurrentPausedObjectId() : -1L);
        if (flowPlayer != null) {
            ArticyObject speaker = flowPlayer.getCurrentSpeaker();
            state.setSpeakerId(speaker != null ? speaker.getId() : null);
        }
        state.setObjectStates(database.collectObjectState());
        return state;
    }

    /**
     * Restores variables, seen counters, language, the runtime object-property diff and (when a
     * flow player is attached) the flow cursor plus its sticky speaker from {@code state}.
     */
    public void load(ArticySaveState state) {
        if (state == null) {
            return;
        }
        Map<String, Map<String, Object>> vars = state.getVariables();
        if (vars != null) {
            variableManager.restoreState(ArticySaveState.deepCopyVariables(vars));
        }
        if (seenCounters != null && state.getSeenCounters() != null) {
            seenCounters.restore(state.getSeenCounters());
        }
        if (state.getLanguage() != null) {
            localizationManager.setCurrentLanguage(state.getLanguage());
        }
        // Recreate clones and reapply mutated object properties before touching the flow cursor,
        // so a restored cursor forecasts against the restored object state.
        database.applyObjectState(state.getObjectStates());
        if (flowPlayer != null && state.getCurrentNodeId() >= 0) {
            flowPlayer.restoreState(state.getCurrentNodeId(), state.getSpeakerId());
        }
    }
}
