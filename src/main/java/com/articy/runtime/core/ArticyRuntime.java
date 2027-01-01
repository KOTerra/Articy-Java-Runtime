package com.articy.runtime.core;

import com.articy.runtime.logic.ArticyVariableManager;
import com.articy.runtime.logic.ExpressoEngine;
import com.articy.runtime.logic.IScriptMethodProvider;
import java.io.IOException;
import java.util.logging.Logger;

/**
 * Central entry point for the Articy runtime.
 *
 * <p>Historically every service here was static, which meant loading a second project silently
 * repointed the shared managers and orphaned the first project. The runtime now delegates to an
 * instance-scoped {@link ArticySession}; the static methods are retained unchanged for backward
 * compatibility and operate on a single "default" session. Hosts that need to load multiple
 * projects side by side should use {@link ArticySession} directly (or {@link #getSession()} /
 * {@link #setSession(ArticySession)}).
 */
public class ArticyRuntime {

    /** Current version of the Articy Java Runtime library. */
    public static final String VERSION = "1.0.0";

    private static final Logger LOG = Logger.getLogger(ArticyRuntime.class.getName());

    private static ArticySession defaultSession;

    private static final java.util.Map<String, Class<? extends com.articy.runtime.model.ArticyObject>> customTypeRegistry =
            new java.util.concurrent.ConcurrentHashMap<>();

    /**
     * Registers a custom Java class to be instantiated for a specific Articy type.
     * Use this for custom templates or entities.
     * @param articyType The type name from Articy (e.g., "PlayerCharacter").
     * @param javaClass The Java class extending ArticyObject.
     */
    public static void registerCustomType(String articyType, Class<? extends com.articy.runtime.model.ArticyObject> javaClass) {
        customTypeRegistry.put(articyType, javaClass);
    }

    /**
     * Package-private getter for the loader to access registered custom types.
     */
    static java.util.Map<String, Class<? extends com.articy.runtime.model.ArticyObject>> getCustomTypeRegistry() {
        return customTypeRegistry;
    }

    /**
     * Initializes the runtime by loading data from the specified export directory.
     * Replaces the default session.
     * @param exportDir The path to the Articy JSON export directory.
     * @param methodProvider Provider for custom script methods.
     * @return The initialized ArticyDatabase.
     * @throws IOException If loading fails.
     */
    public static ArticyDatabase initialize(String exportDir, IScriptMethodProvider methodProvider) throws IOException {
        LOG.info("[ArticyRuntime v" + VERSION + "] Initializing from directory: " + exportDir);
        defaultSession = ArticySession.fromDirectory(exportDir, methodProvider);
        LOG.info("[ArticyRuntime v" + VERSION + "] Initialization complete.");
        return defaultSession.getDatabase();
    }

    /**
     * Initializes the runtime by loading data from a .articygen archive.
     * Replaces the default session.
     * @param archivePath The path to the .articygen archive file.
     * @param methodProvider Provider for custom script methods.
     * @return The initialized ArticyDatabase.
     * @throws IOException If loading fails.
     */
    public static ArticyDatabase initializeFromArchive(String archivePath, IScriptMethodProvider methodProvider) throws IOException {
        LOG.info("[ArticyRuntime v" + VERSION + "] Initializing from archive: " + archivePath);
        defaultSession = ArticySession.fromArchive(archivePath, methodProvider);
        LOG.info("[ArticyRuntime v" + VERSION + "] Initialization complete.");
        return defaultSession.getDatabase();
    }

    /**
     * Returns the default session backing the static accessors, or null before {@code initialize}.
     */
    public static ArticySession getSession() {
        return defaultSession;
    }

    /**
     * Replaces the default session backing the static accessors. Lets hosts that build sessions
     * directly wire one up as the static default.
     */
    public static void setSession(ArticySession session) {
        defaultSession = session;
    }

    public static LocalizationManager getLocalization() {
        return defaultSession != null ? defaultSession.getLocalization() : null;
    }

    public static ArticyDatabase getDatabase() {
        return defaultSession != null ? defaultSession.getDatabase() : null;
    }

    public static ArticyVariableManager getVariableManager() {
        return defaultSession != null ? defaultSession.getVariableManager() : null;
    }

    public static ExpressoEngine getEngine() {
        return defaultSession != null ? defaultSession.getEngine() : null;
    }

    /**
     * Returns the stored convenience flow player handle.
     * Note: ArticyFlowPlayer is designed for per-traversal instantiation; this handle
     * is a convenience for simple single-flow games. For multiple simultaneous flows,
     * instantiate ArticyFlowPlayer directly.
     */
    public static ArticyFlowPlayer getFlowPlayer() {
        return defaultSession != null ? defaultSession.getFlowPlayer() : null;
    }

    public static void setFlowPlayer(ArticyFlowPlayer player) {
        if (defaultSession != null) {
            defaultSession.setFlowPlayer(player);
        }
    }
}
