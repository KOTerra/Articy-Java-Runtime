package com.articy.runtime.core;

import com.articy.runtime.logic.ArticyVariableManager;
import com.articy.runtime.logic.ExpressoEngine;
import com.articy.runtime.logic.IScriptMethodProvider;
import java.io.File;
import java.io.IOException;

/**
 * Central entry point for the Articy runtime.
 * Manages the database, variable manager, expression engine, and localization.
 */
public class ArticyRuntime {

    /** Current version of the Articy Java Runtime library. */
    public static final String VERSION = "1.1.0";

    private static ArticyDatabase database;
    private static ArticyVariableManager variableManager;
    private static ExpressoEngine engine;
    private static LocalizationManager localizationManager;
    private static ArticyFlowPlayer flowPlayer;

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
     * @param exportDir The path to the Articy JSON export directory.
     * @param methodProvider Provider for custom script methods.
     * @return The initialized ArticyDatabase.
     * @throws IOException If loading fails.
     */
    public static ArticyDatabase initialize(String exportDir, IScriptMethodProvider methodProvider) throws IOException {
        System.out.println("[ArticyRuntime v" + VERSION + "] Initializing from directory: " + exportDir);
        database = new ArticyDatabase();
        variableManager = new ArticyVariableManager();
        engine = new ExpressoEngine(methodProvider);
        localizationManager = new LocalizationManager();

        ArticyLoader loader = new ArticyLoader(database, variableManager);
        loader.loadFromDirectory(exportDir);

        // Load localization from directory (looking for any localization.json)
        File dir = new File(exportDir);
        File[] files = dir.listFiles((d, name) -> name.endsWith("localization.json"));
        if (files != null) {
            for (File f : files) {
                localizationManager.loadFromFile(f);
            }
        }

        System.out.println("[ArticyRuntime v" + VERSION + "] Initialization complete.");
        return database;
    }

    /**
     * Initializes the runtime by loading data from a .articygen archive.
     * @param archivePath The path to the .articygen archive file.
     * @param methodProvider Provider for custom script methods.
     * @return The initialized ArticyDatabase.
     * @throws IOException If loading fails.
     */
    public static ArticyDatabase initializeFromArchive(String archivePath, IScriptMethodProvider methodProvider) throws IOException {
        System.out.println("[ArticyRuntime v" + VERSION + "] Initializing from archive: " + archivePath);
        database = new ArticyDatabase();
        variableManager = new ArticyVariableManager();
        engine = new ExpressoEngine(methodProvider);
        localizationManager = new LocalizationManager();

        File archiveFile = new File(archivePath);
        ArticyLoader loader = new ArticyLoader(database, variableManager);
        loader.loadFromArchive(archiveFile);

        // Load all localization.json files from the archive
        try (java.util.zip.ZipFile zip = new java.util.zip.ZipFile(archiveFile)) {
            java.util.Enumeration<? extends java.util.zip.ZipEntry> entries = zip.entries();
            while (entries.hasMoreElements()) {
                java.util.zip.ZipEntry entry = entries.nextElement();
                if (entry.getName().endsWith("localization.json")) {
                    try (java.io.InputStream is = zip.getInputStream(entry)) {
                        localizationManager.loadFromStream(is);
                    }
                }
            }
        }

        System.out.println("[ArticyRuntime v" + VERSION + "] Initialization complete.");
        return database;
    }

    public static LocalizationManager getLocalization() {
        return localizationManager;
    }

    public static ArticyDatabase getDatabase() {
        return database;
    }

    public static ArticyVariableManager getVariableManager() {
        return variableManager;
    }

    public static ExpressoEngine getEngine() {
        return engine;
    }

    /**
     * Returns the stored convenience flow player handle.
     * Note: ArticyFlowPlayer is designed for per-traversal instantiation; this handle
     * is a convenience for simple single-flow games. For multiple simultaneous flows,
     * instantiate ArticyFlowPlayer directly.
     */
    public static ArticyFlowPlayer getFlowPlayer() {
        return flowPlayer;
    }

    public static void setFlowPlayer(ArticyFlowPlayer player) {
        flowPlayer = player;
    }
}
