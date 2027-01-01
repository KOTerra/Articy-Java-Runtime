package com.articy.runtime.core;

import com.articy.runtime.logic.ArticyVariableManager;
import com.articy.runtime.logic.ExpressoEngine;
import com.articy.runtime.logic.IScriptMethodProvider;
import com.articy.runtime.model.ArticyObject;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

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
    private IScriptMethodProvider methodProvider;
    private ArticyFlowPlayer flowPlayer;

    /** Named parallel flow streams bound to this session. */
    private final Map<String, ArticyFlowPlayer> streams = new ConcurrentHashMap<String, ArticyFlowPlayer>();
    /** Subset of {@link #streams} that own isolated variable/seen-counter state. */
    private final Set<String> isolatedStreamIds = ConcurrentHashMap.newKeySet();

    private ArticySession() {
    }

    private static final ObjectMapper MANIFEST_MAPPER = new ObjectMapper();

    /**
     * Loads a project from an exploded JSON export directory. Localization files are loaded and
     * wired into the loader <em>before</em> objects are created, so every object can resolve its
     * text keys immediately.
     */
    public static ArticySession fromDirectory(String dir, IScriptMethodProvider provider) throws IOException {
        try (ArticyResourceProvider resources = ArticyResourceProvider.forDirectory(new File(dir))) {
            return fromResources(resources, provider);
        }
    }

    /**
     * Loads a project from a {@code .articygen} archive using a single archive handle.
     * Localization entries are loaded and wired into the loader before objects are created.
     */
    public static ArticySession fromArchive(String archivePath, IScriptMethodProvider provider) throws IOException {
        try (ArticyResourceProvider resources = ArticyResourceProvider.forArchive(new File(archivePath))) {
            return fromResources(resources, provider);
        }
    }

    /**
     * Loads a project from a ZIP / {@code .articygen} {@link InputStream} without requiring a
     * filesystem path (suitable for Android APK assets, Desktop fat JARs, and RoboVM bundles).
     */
    public static ArticySession fromZipStream(InputStream zipStream, IScriptMethodProvider provider) throws IOException {
        try (ArticyResourceProvider resources = ArticyResourceProvider.forZipStream(zipStream)) {
            return fromResources(resources, provider);
        }
    }

    /**
     * Loads a project from any {@link ArticyResourceProvider}. Reads localization paths from
     * {@code manifest.json} ({@code ObjectDefinitions.Texts} and {@code Packages[].Files.Texts}),
     * falling back to sorted {@code *localization.json} entries when not listed in the manifest.
     */
    public static ArticySession fromResources(ArticyResourceProvider resources, IScriptMethodProvider provider) throws IOException {
        if (resources == null) {
            throw new IllegalArgumentException("resources must not be null");
        }
        ArticySession s = new ArticySession();
        s.database = new ArticyDatabase();
        s.variableManager = new ArticyVariableManager();
        s.localizationManager = new LocalizationManager();

        List<String> locEntries = collectLocalizationEntries(resources);
        for (String entry : locEntries) {
            if (resources.exists(entry)) {
                try (InputStream is = resources.open(entry)) {
                    s.localizationManager.loadFromStream(is);
                }
            }
        }

        ArticyLoader loader = new ArticyLoader(s.database, s.variableManager);
        loader.setLocalizationManager(s.localizationManager);
        loader.load(resources);

        s.finishInit(provider);
        return s;
    }

    private static List<String> collectLocalizationEntries(ArticyResourceProvider resources) throws IOException {
        Set<String> fromManifest = new LinkedHashSet<String>();
        if (resources.exists("manifest.json")) {
            JsonNode manifest;
            try (InputStream is = resources.open("manifest.json")) {
                manifest = MANIFEST_MAPPER.readTree(is);
            }
            if (manifest != null && manifest.isObject()) {
                JsonNode objDefs = manifest.get("ObjectDefinitions");
                if (objDefs != null && objDefs.isObject()) {
                    addFileName(fromManifest, objDefs.get("Texts"));
                }
                JsonNode packages = manifest.get("Packages");
                if (packages != null && packages.isArray()) {
                    for (JsonNode pkg : packages) {
                        if (pkg == null || !pkg.isObject()) {
                            continue;
                        }
                        JsonNode isIncluded = pkg.get("IsIncluded");
                        if (isIncluded != null && isIncluded.isBoolean() && !isIncluded.booleanValue()) {
                            continue;
                        }
                        JsonNode files = pkg.get("Files");
                        if (files != null && files.isObject()) {
                            addFileName(fromManifest, files.get("Texts"));
                        }
                    }
                }
            }
        }
        // Fallback / supplement: any *localization.json entries not explicitly declared.
        List<String> discovered = new ArrayList<String>();
        for (String entry : resources.listEntries()) {
            if (entry.endsWith("localization.json") && !fromManifest.contains(entry)) {
                discovered.add(entry);
            }
        }
        Collections.sort(discovered);
        List<String> result = new ArrayList<String>(fromManifest);
        result.addAll(discovered);
        return result;
    }

    private static void addFileName(Set<String> out, JsonNode node) {
        if (node == null || !node.isObject()) {
            return;
        }
        JsonNode fileName = node.get("FileName");
        if (fileName != null && fileName.isTextual()) {
            String name = fileName.asText();
            if (name != null && !name.isEmpty()) {
                out.add(ArticyResourceProvider.normalizePath(name));
            }
        }
    }

    private void finishInit(IScriptMethodProvider provider) {
        seedLanguages();
        this.methodProvider = provider;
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

    // ------------------------------------------------------------------
    // Named parallel flow streams
    // ------------------------------------------------------------------

    /**
     * Creates and registers a named flow stream sharing this session's master variables and seen
     * counters (suitable for concurrent dialogues that read/write shared world state).
     */
    public ArticyFlowPlayer createStream(String streamId, IArticyFlowPlayerCallbacks callbacks) {
        return createStreamInternal(streamId, variableManager, seenCounters, callbacks, false);
    }

    /**
     * Creates and registers a named flow stream with its own detached variable manager copy and
     * fresh {@link SeenCounterStore}, so mutations inside this stream never affect the session's
     * main state or other streams.
     */
    public ArticyFlowPlayer createIsolatedStream(String streamId, IArticyFlowPlayerCallbacks callbacks) {
        ArticyVariableManager detachedVars = variableManager.createDetachedCopy();
        SeenCounterStore isolatedSeen = new SeenCounterStore();
        return createStreamInternal(streamId, detachedVars, isolatedSeen, callbacks, true);
    }

    /**
     * Creates and registers a named flow stream with caller-supplied variable manager and seen
     * counter store. Passing instances distinct from the session's own marks the stream as isolated
     * so its state is persisted separately in {@link ArticySaveState}.
     */
    public ArticyFlowPlayer createStream(String streamId, ArticyVariableManager vars,
                                         SeenCounterStore seen, IArticyFlowPlayerCallbacks callbacks) {
        ArticyVariableManager useVars = vars != null ? vars : variableManager;
        SeenCounterStore useSeen = seen != null ? seen : seenCounters;
        boolean isolated = (useVars != this.variableManager) || (useSeen != this.seenCounters);
        return createStreamInternal(streamId, useVars, useSeen, callbacks, isolated);
    }

    private ArticyFlowPlayer createStreamInternal(String streamId, ArticyVariableManager vars,
                                                  SeenCounterStore seen,
                                                  IArticyFlowPlayerCallbacks callbacks,
                                                  boolean isolated) {
        if (streamId == null || streamId.isEmpty()) {
            throw new IllegalArgumentException("streamId must be non-null and non-empty");
        }
        ArticyFlowPlayer player = new ArticyFlowPlayer(
                database, vars, engine, methodProvider, callbacks, seen);
        player.setStreamId(streamId);
        streams.put(streamId, player);
        if (isolated) {
            isolatedStreamIds.add(streamId);
        } else {
            isolatedStreamIds.remove(streamId);
        }
        return player;
    }

    /** Returns the named stream, or {@code null} if not registered. */
    public ArticyFlowPlayer getStream(String streamId) {
        return streamId != null ? streams.get(streamId) : null;
    }

    /** Returns an unmodifiable snapshot of all registered named streams. */
    public Map<String, ArticyFlowPlayer> getStreams() {
        return Collections.unmodifiableMap(new LinkedHashMap<String, ArticyFlowPlayer>(streams));
    }

    /** Unregisters and returns the named stream, or {@code null} if absent. */
    public ArticyFlowPlayer removeStream(String streamId) {
        if (streamId == null) {
            return null;
        }
        isolatedStreamIds.remove(streamId);
        return streams.remove(streamId);
    }

    /**
     * Captures a snapshot of all mutable state: variables (deep-copied), the flow cursor,
     * the sticky speaker, seen counters, the active language, the runtime object-property diff,
     * and all registered named parallel streams.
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

        Map<String, ArticySaveState.FlowStreamState> streamStates =
                new LinkedHashMap<String, ArticySaveState.FlowStreamState>();
        for (Map.Entry<String, ArticyFlowPlayer> e : streams.entrySet()) {
            String sid = e.getKey();
            ArticyFlowPlayer sp = e.getValue();
            ArticySaveState.FlowStreamState fs = new ArticySaveState.FlowStreamState();
            fs.setStreamId(sid);
            fs.setNodeId(sp.getCurrentPausedObjectId());
            ArticyObject sSpeaker = sp.getCurrentSpeaker();
            fs.setSpeakerId(sSpeaker != null ? sSpeaker.getId() : null);
            fs.setEntryPinId(sp.getCurrentEntryPinId());
            boolean isIsolated = isolatedStreamIds.contains(sid);
            fs.setIsolated(isIsolated);
            if (isIsolated) {
                if (sp.getVariableManager() != null) {
                    fs.setIsolatedVariables(sp.getVariableManager().getVariableSets());
                }
                if (sp.getSeenCounters() != null) {
                    fs.setIsolatedSeenCounters(sp.getSeenCounters().snapshot());
                }
            }
            streamStates.put(sid, fs);
        }
        state.setStreams(streamStates);
        return state;
    }

    /**
     * Restores variables, seen counters, language, the runtime object-property diff, the primary
     * flow cursor plus its sticky speaker, and any registered named streams from {@code state}.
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
        if (flowPlayer != null) {
            flowPlayer.restoreState(state.getCurrentNodeId(), state.getSpeakerId());
        }
        Map<String, ArticySaveState.FlowStreamState> savedStreams = state.getStreams();
        if (savedStreams != null) {
            for (Map.Entry<String, ArticySaveState.FlowStreamState> e : savedStreams.entrySet()) {
                ArticyFlowPlayer sp = streams.get(e.getKey());
                ArticySaveState.FlowStreamState fs = e.getValue();
                if (sp == null || fs == null) {
                    continue;
                }
                if (fs.isIsolated() && isolatedStreamIds.contains(e.getKey())) {
                    if (fs.getIsolatedVariables() != null && sp.getVariableManager() != null) {
                        sp.getVariableManager().restoreState(
                                ArticySaveState.deepCopyVariables(fs.getIsolatedVariables()));
                    }
                    if (fs.getIsolatedSeenCounters() != null && sp.getSeenCounters() != null) {
                        sp.getSeenCounters().restore(fs.getIsolatedSeenCounters());
                    }
                }
                sp.restoreState(fs.getNodeId(), fs.getSpeakerId(), fs.getEntryPinId());
            }
        }
    }
}
