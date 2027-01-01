package com.articy.runtime.core;

import com.articy.runtime.logic.ArticyVariableManager;
import com.articy.runtime.model.*;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * Handles parsing and loading of Articy JSON export files.
 * Populates the database with objects and sets up global variables.
 *
 * <p><b>Robustness contract:</b> loading is best-effort and degrades gracefully. Only
 * {@link IOException} is thrown, and only for genuinely unreadable input (missing/truncated files,
 * malformed JSON syntax). Merely malformed <em>content</em> — a missing {@code Type}/{@code Id},
 * an absent {@code Objects} array, an unparseable numeric default — never propagates a runtime
 * exception to the caller. Instead the offending piece is skipped with a logged warning and the
 * remainder of the package still loads, so one corrupt object cannot abort an entire narrative.
 */
public class ArticyLoader {
    private static final Logger LOG = Logger.getLogger(ArticyLoader.class.getName());

    private final ArticyDatabase database;
    private final ArticyVariableManager variableManager;
    private final ObjectMapper mapper = new ObjectMapper();

    private LocalizationManager localizationManager;

    public ArticyLoader(ArticyDatabase database, ArticyVariableManager variableManager) {
        this.database = database;
        this.variableManager = variableManager;
    }

    /**
     * Optionally attaches a localization manager so every created object can localize its
     * text keys. When null, objects return raw keys unchanged. The call site is wired by
     * the runtime; this loader only uses it when present.
     */
    public void setLocalizationManager(LocalizationManager m) {
        this.localizationManager = m;
    }

    /**
     * Loads all Articy data from the specified directory.
     * Parses manifest.json to find and load packages, variables, and hierarchy.
     */
    public void loadFromDirectory(String exportDir) throws IOException {
        try (ArticyResourceProvider provider = ArticyResourceProvider.forDirectory(new File(exportDir))) {
            load(provider);
        }
    }

    /**
     * Loads Articy data directly from a .articygen (ZIP) archive.
     */
    public void loadFromArchive(File archiveFile) throws IOException {
        try (ArticyResourceProvider provider = ArticyResourceProvider.forArchive(archiveFile)) {
            load(provider);
        }
    }

    /**
     * Loads all Articy data from an {@link ArticyResourceProvider} (directory, ZIP archive, or
     * in-memory ZIP stream). Opens each entry at most once.
     */
    public void load(ArticyResourceProvider provider) throws IOException {
        if (provider == null) {
            throw new IllegalArgumentException("provider must not be null");
        }
        if (!provider.exists("manifest.json")) {
            throw new IOException("Export source is missing manifest.json");
        }

        JsonNode manifest = readJson(provider, "manifest.json");
        if (manifest == null || !manifest.isObject()) {
            throw new IOException("manifest.json must contain a JSON object");
        }

        parseManifestMetadata(manifest);

        // 1. Load Global Variables
        String gvFile = optionalFileName(manifest.get("GlobalVariables"));
        if (gvFile != null && provider.exists(gvFile)) {
            loadGlobalVariables(readJson(provider, gvFile));
        }

        // 2. Load Object Definitions BEFORE any package objects so they can be typed by Class.
        String odFile = resolveDefinitionsFileName(manifest.get("ObjectDefinitions"));
        if (odFile != null && provider.exists(odFile)) {
            loadObjectDefinitions(readJson(provider, odFile));
        }

        // 3. Load Script Methods (optional).
        String smFile = optionalFileName(manifest.get("ScriptMethods"));
        if (smFile != null && provider.exists(smFile)) {
            loadScriptMethods(readJson(provider, smFile));
        }

        // 4. Load Packages (skipping any with IsIncluded == false).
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
                JsonNode objectsNode = files != null ? files.get("Objects") : null;
                String objFile = optionalFileName(objectsNode);
                if (objFile == null) {
                    LOG.warning("[ArticyRuntime] Skipping package entry with missing Objects.FileName.");
                    continue;
                }
                if (!provider.exists(objFile)) {
                    throw new IOException("Package objects file not found: " + objFile);
                }
                loadObjects(readJson(provider, objFile));
            }
        }

        // 5. Resolve Hierarchy (populates parentId and children lists in authored sibling order).
        String hierarchyFile = optionalFileName(manifest.get("Hierarchy"));
        if (hierarchyFile != null && provider.exists(hierarchyFile)) {
            loadHierarchy(readJson(provider, hierarchyFile));
        }
    }

    private JsonNode readJson(ArticyResourceProvider provider, String path) throws IOException {
        try (InputStream is = provider.open(path)) {
            return mapper.readTree(is);
        }
    }

    private String resolveDefinitionsFileName(JsonNode objectDefinitions) {
        if (objectDefinitions == null || !objectDefinitions.isObject()) {
            return null;
        }
        if (objectDefinitions.has("Types")) {
            return optionalFileName(objectDefinitions.get("Types"));
        }
        return optionalFileName(objectDefinitions);
    }

    private String optionalFileName(JsonNode node) {
        if (node != null && node.isObject() && node.has("FileName")) {
            JsonNode fn = node.get("FileName");
            if (fn != null && !fn.isNull()) {
                String text = fn.asText();
                return (text != null && !text.isEmpty()) ? text : null;
            }
        }
        return null;
    }

    private void parseManifestMetadata(JsonNode manifest) {
        JsonNode project = manifest.get("Project");
        if (project != null && project.isObject()) {
            if (project.has("Name") && !project.get("Name").isNull()) {
                database.setProjectName(project.get("Name").asText());
            }
            if (project.has("Guid") && !project.get("Guid").isNull()) {
                database.setProjectGuid(project.get("Guid").asText());
            }
        }
        JsonNode languages = manifest.get("Languages");
        if (languages != null && languages.isArray()) {
            List<String> langs = new ArrayList<>();
            for (JsonNode lang : languages) {
                if (lang == null || lang.isNull()) {
                    continue;
                }
                if (lang.isObject() && lang.has("CultureName") && !lang.get("CultureName").isNull()) {
                    String culture = lang.get("CultureName").asText();
                    langs.add(culture);
                    Boolean voiceOver = lang.has("IsVoiceOver") && !lang.get("IsVoiceOver").isNull()
                            ? lang.get("IsVoiceOver").asBoolean() : null;
                    Integer languageId = lang.has("ArticyLanguageId") && lang.get("ArticyLanguageId").isNumber()
                            ? lang.get("ArticyLanguageId").asInt() : null;
                    database.setLanguageMetadata(culture, voiceOver, languageId);
                } else if (lang.isTextual()) {
                    langs.add(lang.asText());
                }
            }
            database.setAvailableLanguages(langs);
        }
        JsonNode settings = manifest.get("Settings");
        if (settings != null && settings.isObject()
                && settings.has("ExportVersion") && !settings.get("ExportVersion").isNull()) {
            database.setExportVersion(settings.get("ExportVersion").asText());
        }
    }

    private void loadObjectDefinitions(JsonNode root) {
        if (root == null || !root.has("ObjectDefinitions")) {
            return;
        }
        for (JsonNode defNode : root.get("ObjectDefinitions")) {
            ObjectDefinition def = new ObjectDefinition();
            if (defNode.has("Type")) def.setType(defNode.get("Type").asText());
            if (defNode.has("Class")) def.setBaseClass(defNode.get("Class").asText());
            if (defNode.has("InheritsFrom")) def.setInheritsFrom(defNode.get("InheritsFrom").asText());

            // Enum definitions carry Values (name->int) and DisplayNames (name->label).
            if ("Enum".equals(def.getBaseClass()) && defNode.has("Values")) {
                def.setEnum(true);
                JsonNode values = defNode.get("Values");
                JsonNode displayNames = defNode.get("DisplayNames");
                java.util.Iterator<Map.Entry<String, JsonNode>> it = values.fields();
                while (it.hasNext()) {
                    Map.Entry<String, JsonNode> e = it.next();
                    if (!e.getValue().isNumber()) continue;
                    String name = e.getKey();
                    String display = (displayNames != null && displayNames.has(name))
                            ? displayNames.get(name).asText() : name;
                    def.addEnumValue(name, e.getValue().asInt(), display);
                }
            }

            // Base-class property Type metadata (top-level Properties[]).
            parsePropertyTypes(def, null, defNode.get("Properties"));

            JsonNode template = defNode.get("Template");
            if (template != null && template.has("Features")) {
                for (JsonNode feature : template.get("Features")) {
                    String featureName = feature.has("TechnicalName")
                            ? feature.get("TechnicalName").asText() : null;
                    if (featureName == null) continue;
                    List<String> propNames = new ArrayList<>();
                    if (feature.has("Properties")) {
                        for (JsonNode prop : feature.get("Properties")) {
                            if (prop.has("Property")) {
                                propNames.add(prop.get("Property").asText());
                            } else if (prop.has("TechnicalName")) {
                                propNames.add(prop.get("TechnicalName").asText());
                            }
                        }
                    }
                    def.addFeature(featureName, propNames);
                    // Feature property Type metadata (qualified by featureName to prevent collisions).
                    parsePropertyTypes(def, featureName, feature.get("Properties"));
                }
            }
            database.registerDefinition(def);
        }
    }

    /** Retains each property's declared {@code Type} (and {@code ItemType} for arrays). */
    private void parsePropertyTypes(ObjectDefinition def, String featureName, JsonNode properties) {
        if (properties == null || !properties.isArray()) {
            return;
        }
        for (JsonNode prop : properties) {
            String name = prop.has("Property") ? prop.get("Property").asText()
                    : (prop.has("TechnicalName") ? prop.get("TechnicalName").asText() : null);
            if (name == null) continue;
            String type = prop.has("Type") ? prop.get("Type").asText() : null;
            String itemType = prop.has("ItemType") ? prop.get("ItemType").asText() : null;
            def.addPropertyType(featureName, name, type, itemType);
        }
    }

    private void loadScriptMethods(JsonNode root) {
        JsonNode methods = null;
        if (root == null) {
            return;
        }
        if (root.isArray()) {
            methods = root;
        } else if (root.has("ScriptMethods")) {
            methods = root.get("ScriptMethods");
        }
        if (methods == null) {
            return;
        }
        for (JsonNode m : methods) {
            ScriptMethodDef def = new ScriptMethodDef();
            if (m.has("Name")) def.setName(m.get("Name").asText());
            if (m.has("ReturnType")) def.setReturnType(m.get("ReturnType").asText());
            // Legacy schema: "ParameterTypes": ["System.String", ...] — types only, no names.
            if (m.has("ParameterTypes")) {
                List<String> params = new ArrayList<>();
                for (JsonNode p : m.get("ParameterTypes")) {
                    params.add(p.asText());
                }
                def.setParameterTypes(params);
            } else if (m.has("Parameters")) {
                // articy:draft X schema: "Parameters": [{"Param": "aParam0", "Type": "string"}].
                List<String> types = new ArrayList<>();
                List<String> names = new ArrayList<>();
                int i = 0;
                for (JsonNode p : m.get("Parameters")) {
                    if (p.isTextual()) {
                        types.add(p.asText());
                        names.add("aParam" + i);
                    } else {
                        types.add(p.has("Type") ? p.get("Type").asText() : "");
                        names.add(p.has("Param") ? p.get("Param").asText() : "aParam" + i);
                    }
                    i++;
                }
                def.setParameterTypes(types);
                def.setParameterNames(names);
            }
            database.registerScriptMethod(def);
        }
    }

    private void loadGlobalVariables(File file) throws IOException {
        loadGlobalVariables(mapper.readTree(file));
    }

    /**
     * Parses global_variables.json and calls {@link ArticyVariableManager#declareVariable}
     * so that types are recorded for later enforcement.
     * Supports both "GlobalVariables" (Dracula/ManicManfred format with Namespace/Variable keys)
     * and "VariableSets" (test-project format with Name keys).
     */
    private void loadGlobalVariables(JsonNode root) {
        if (root == null || !root.isObject()) {
            return;
        }
        if (root.has("GlobalVariables")) {
            parseVariableSets(root.get("GlobalVariables"), "Namespace", "Variable");
        } else if (root.has("VariableSets")) {
            parseVariableSets(root.get("VariableSets"), "Name", "Name");
        }
    }

    private void parseVariableSets(JsonNode setsNode, String setKey, String varKey) {
        if (setsNode == null || !setsNode.isArray()) {
            return;
        }
        for (JsonNode setNode : setsNode) {
            if (setNode == null || !setNode.isObject()) {
                continue;
            }
            JsonNode setNameNode = setNode.get(setKey);
            JsonNode varsNode = setNode.get("Variables");
            if (setNameNode == null || setNameNode.isNull() || varsNode == null || !varsNode.isArray()) {
                LOG.warning("[ArticyRuntime] Skipping malformed variable set missing " + setKey + " or Variables.");
                continue;
            }
            String setName = setNameNode.asText();
            for (JsonNode varNode : varsNode) {
                if (varNode == null || !varNode.isObject()) {
                    continue;
                }
                JsonNode nameNode = varNode.get(varKey);
                JsonNode typeNode = varNode.get("Type");
                JsonNode valueNode = varNode.get("Value");
                if (nameNode == null || nameNode.isNull() || typeNode == null || typeNode.isNull()) {
                    LOG.warning("[ArticyRuntime] Skipping malformed variable in set \"" + setName + "\".");
                    continue;
                }
                String varName = nameNode.asText();
                String type = typeNode.asText();
                String valueStr = (valueNode != null && !valueNode.isNull()) ? valueNode.asText() : "";
                JsonNode descNode = varNode.get("Description");
                String desc = (descNode != null && !descNode.isNull()) ? descNode.asText() : null;
                Object value = parseValue(type, valueStr);
                variableManager.declareVariable(setName, varName, type, value, desc);
            }
        }
    }

    private Object parseValue(String type, String valueStr) {
        if ("Boolean".equals(type)) return Boolean.parseBoolean(valueStr);
        if ("Integer".equals(type)) {
            try {
                return Integer.parseInt(valueStr);
            } catch (NumberFormatException e) {
                LOG.warning("[ArticyRuntime] Unparseable Integer default \"" + valueStr
                        + "\" — falling back to 0.");
                return 0;
            }
        }
        return valueStr; // String
    }

    private void loadHierarchy(File file) throws IOException {
        loadHierarchy(mapper.readTree(file));
    }

    private void loadHierarchy(JsonNode root) {
        if (root == null || !root.isObject()) {
            return;
        }
        JsonNode top = root.has("Hierarchy") ? root.get("Hierarchy") : root;
        if (top == null || !top.isObject()) {
            return;
        }

        java.util.Map<Long, JsonNode> nodeById = new java.util.HashMap<>();
        java.util.Map<Long, Long> parentById = new java.util.HashMap<>();
        indexHierarchy(top, 0L, nodeById, parentById);

        // 1. Apply the authoritative hierarchy parent to every registered object.
        for (Map.Entry<Long, JsonNode> e : nodeById.entrySet()) {
            ArticyObject obj = database.getObject(e.getKey(), ArticyObject.class);
            if (obj != null) {
                Long pid = parentById.get(e.getKey());
                obj.setParentId(pid != null ? pid : 0L);
            }
        }

        // 2. Materialise only the container ancestors that real objects reference, so no
        //    registered object is left with an unresolvable parent id. Editor/design-tree
        //    nodes (Templates, Features, RuleSets, ...) are never referenced as a content
        //    parent and are therefore not polluted into the database.
        for (ArticyObject obj : new ArrayList<>(database.getAllObjects())) {
            long pid = obj.getParentId();
            if (pid != 0L && database.getObject(pid, ArticyObject.class) == null) {
                ensurePlaceholder(pid, nodeById, parentById);
            }
        }

        // 3. Wire children lists in exact hierarchy.json sibling order.
        Set<Long> wiredIds = new HashSet<>();
        wireHierarchyChildren(top, wiredIds);

        // 4. Fallback pass: attach any orphan objects whose parentId != 0 was not present in hierarchy.json.
        for (ArticyObject obj : database.getAllObjects()) {
            long pid = obj.getParentId();
            if (pid != 0L && !wiredIds.contains(obj.getId())) {
                ArticyObject parent = database.getObject(pid, ArticyObject.class);
                if (parent != null) {
                    parent.addChild(obj);
                    wiredIds.add(obj.getId());
                }
            }
        }
    }

    private void wireHierarchyChildren(JsonNode node, Set<Long> wiredIds) {
        if (node == null || !node.has("Id") || node.get("Id").isNull()) {
            return;
        }
        long parentId = ArticyDatabase.parseHexId(node.get("Id").asText());
        ArticyObject parent = parentId != 0L ? database.getObject(parentId, ArticyObject.class) : null;
        JsonNode children = node.get("Children");
        if (children != null && children.isArray()) {
            for (JsonNode childNode : children) {
                if (childNode == null || !childNode.has("Id") || childNode.get("Id").isNull()) {
                    continue;
                }
                long childId = ArticyDatabase.parseHexId(childNode.get("Id").asText());
                if (parent != null && childId != 0L) {
                    ArticyObject child = database.getObject(childId, ArticyObject.class);
                    if (child != null && wiredIds.add(childId)) {
                        parent.addChild(child);
                    }
                }
                wireHierarchyChildren(childNode, wiredIds);
            }
        }
    }

    private void indexHierarchy(JsonNode node, long parentId,
                                java.util.Map<Long, JsonNode> nodeById,
                                java.util.Map<Long, Long> parentById) {
        if (node == null || !node.has("Id")) return;
        long id = ArticyDatabase.parseHexId(node.get("Id").asText());
        if (id != 0L) {
            nodeById.put(id, node);
            parentById.put(id, parentId);
        }
        if (node.has("Children")) {
            for (JsonNode child : node.get("Children")) {
                indexHierarchy(child, id, nodeById, parentById);
            }
        }
    }

    /**
     * Creates and registers a placeholder for a structural container node (e.g. the
     * {@code Project}/{@code Flow}/{@code Assets} roots) and recursively for its ancestors,
     * so that a real object's parent chain is always resolvable.
     */
    private void ensurePlaceholder(long id, java.util.Map<Long, JsonNode> nodeById,
                                   java.util.Map<Long, Long> parentById) {
        if (id == 0L || database.getObject(id, ArticyObject.class) != null) {
            return;
        }
        JsonNode node = nodeById.get(id);
        if (node == null) {
            return;
        }
        String type = node.has("Type") ? node.get("Type").asText() : "Entity";
        ArticyObject placeholder = createObjectByType(type);
        if (placeholder == null) {
            return;
        }
        placeholder.setId(id);
        placeholder.setArticyType(type);
        if (localizationManager != null) {
            placeholder.setLocalization(localizationManager);
        }
        if (node.has("TechnicalName")) {
            placeholder.setTechnicalName(node.get("TechnicalName").asText());
        }
        Long pid = parentById.get(id);
        placeholder.setParentId(pid != null ? pid : 0L);
        database.registerObject(placeholder);

        if (pid != null && pid != 0L) {
            ensurePlaceholder(pid, nodeById, parentById);
        }
    }

    private void loadObjects(File file) throws IOException {
        loadObjects(mapper.readTree(file));
    }

    private void loadObjects(JsonNode root) {
        JsonNode objects = root != null ? root.get("Objects") : null;
        if (objects == null || !objects.isArray()) {
            LOG.warning("[ArticyRuntime] Objects file has no \"Objects\" array — skipping package.");
            return;
        }
        for (JsonNode objNode : objects) {
            // Per-object isolation: a single corrupt entry must not abort loading of the whole
            // package (~500 objects). Log and skip the offender, keep the rest.
            try {
                parseObject(objNode);
            } catch (RuntimeException e) {
                LOG.log(Level.WARNING,
                        "[ArticyRuntime] Skipping malformed object — parse failed.", e);
            }
        }
    }

    private void parseObject(JsonNode node) {
        if (node == null) {
            return;
        }
        JsonNode typeNode = node.get("Type");
        if (typeNode == null) {
            LOG.warning("[ArticyRuntime] Skipping object with no \"Type\" field.");
            return;
        }
        String type = typeNode.asText();
        JsonNode props = node.get("Properties");
        ArticyObject obj = createObjectByType(type);
        if (obj == null) return;

        obj.setArticyType(type);
        if (localizationManager != null) {
            obj.setLocalization(localizationManager);
        }

        if (props != null) {
            JsonNode idNode = props.get("Id");
            if (idNode == null) {
                LOG.warning("[ArticyRuntime] Skipping " + type
                        + " object with no \"Id\" property.");
                return;
            }
            obj.setId(ArticyDatabase.parseHexId(idNode.asText()));
            if (props.has("TechnicalName")) obj.setTechnicalName(props.get("TechnicalName").asText());
            if (props.has("Parent")) {
                obj.setParentId(ArticyDatabase.parseHexId(props.get("Parent").asText()));
            }

            parseUniversalProperties(obj, props);

            if (obj instanceof FlowObject) {
                parseFlowProperties((FlowObject) obj, props);
            }

            if (obj instanceof DialogueFragment) {
                DialogueFragment df = (DialogueFragment) obj;
                if (props.has("Speaker")) df.setSpeakerId(ArticyDatabase.parseHexId(props.get("Speaker").asText()));
                if (props.has("Text")) df.setText(props.get("Text").asText());
                if (props.has("MenuText")) df.setMenuText(props.get("MenuText").asText());
                if (props.has("StageDirections")) df.setStageDirections(props.get("StageDirections").asText());
            } else if (obj instanceof Condition) {
                if (props.has("Expression")) ((Condition) obj).setExpression(props.get("Expression").asText());
            } else if (obj instanceof Instruction) {
                if (props.has("Expression")) ((Instruction) obj).setExpression(props.get("Expression").asText());
            } else if (obj instanceof Jump) {
                Jump j = (Jump) obj;
                if (props.has("Target")) j.setTargetId(ArticyDatabase.parseHexId(props.get("Target").asText()));
                if (props.has("TargetPin")) j.setTargetPinId(ArticyDatabase.parseHexId(props.get("TargetPin").asText()));
            } else if (obj instanceof Link) {
                if (props.has("Target")) ((Link) obj).setTargetId(ArticyDatabase.parseHexId(props.get("Target").asText()));
            } else if (obj instanceof Comment) {
                Comment c = (Comment) obj;
                if (props.has("Text")) c.setCommentText(props.get("Text").asText());
                if (props.has("CreatedBy")) c.setCreatedBy(props.get("CreatedBy").asText());
                if (props.has("CreatedOn")) c.setCreatedOn(props.get("CreatedOn").asText());
            }

            parseSpatialProperties(obj, props);
        }

        if (obj instanceof AssetObject) {
            parseAsset((AssetObject) obj, node, props);
        }

        // Template block -> features.
        JsonNode template = node.get("Template");
        if (template != null && template.isObject()) {
            parseTemplate(obj, template);
        }

        database.registerObject(obj);
    }

    /** Parses the universal properties shared by all articy objects. */
    private void parseUniversalProperties(ArticyObject obj, JsonNode props) {
        if (props.has("DisplayName") && !props.get("DisplayName").isNull()) {
            obj.setDisplayName(props.get("DisplayName").asText());
        }
        if (props.has("Text") && !props.get("Text").isNull()) {
            obj.setText(props.get("Text").asText());
        }
        if (props.has("ExternalId") && !props.get("ExternalId").isNull()) {
            obj.setExternalId(props.get("ExternalId").asText());
        }
        if (props.has("ShortId") && props.get("ShortId").isNumber()) {
            obj.setShortId(props.get("ShortId").asLong());
        }
        if (props.has("Color")) {
            String hex = colorToHex(props.get("Color"));
            if (hex != null) obj.setColor(hex);
        }
        if (props.has("Position")) {
            JsonNode p = props.get("Position");
            obj.setPosition(readNumber(p, "x"), readNumber(p, "y"));
        }
        if (props.has("Size")) {
            JsonNode s = props.get("Size");
            obj.setSize(readNumber(s, "w"), readNumber(s, "h"));
        }
        if (props.has("ZIndex") && props.get("ZIndex").isNumber()) {
            obj.setZIndex(props.get("ZIndex").asDouble());
        }
        if (props.has("Attachments")) {
            for (JsonNode att : props.get("Attachments")) {
                obj.getAttachments().add(ArticyDatabase.parseHexId(att.asText()));
            }
        }
        if (props.has("PreviewImage")) {
            JsonNode pi = props.get("PreviewImage");
            if (pi.isObject() && pi.has("Asset")) {
                obj.setPreviewImageId(ArticyDatabase.parseHexId(pi.get("Asset").asText()));
            }
        }
    }

    /**
     * Parses spatial data ({@code Vertices}, {@code Transform}, {@code ShapeType}) and image/text
     * metadata onto the location model classes. Every key is optional; absent values leave the
     * graceful defaults untouched so exports without spatial data still load.
     */
    private void parseSpatialProperties(ArticyObject obj, JsonNode props) {
        if (obj instanceof Zone) {
            Zone z = (Zone) obj;
            for (Vertex v : parseVertices(props)) z.addVertex(v);
            if (props.has("ShapeType") && props.get("ShapeType").isNumber()) {
                z.setShapeType(props.get("ShapeType").asInt());
            }
            applyTransform(props.get("Transform"), z::setTransformPivot, z::setTransformRotation,
                    z::setTransformTranslation, z::setTransformMatrix);
        } else if (obj instanceof LocationImage) {
            LocationImage li = (LocationImage) obj;
            for (Vertex v : parseVertices(props)) li.addVertex(v);
            if (props.has("ShapeType") && props.get("ShapeType").isNumber()) {
                li.setShapeType(props.get("ShapeType").asInt());
            }
            applyTransform(props.get("Transform"), li::setTransformPivot, li::setTransformRotation,
                    li::setTransformTranslation, li::setTransformMatrix);
            if (props.has("ImageAsset")) {
                li.setImageAssetId(ArticyDatabase.parseHexId(props.get("ImageAsset").asText()));
            }
            if (props.has("ImageOpacity") && props.get("ImageOpacity").isNumber()) {
                li.setImageOpacity(props.get("ImageOpacity").asDouble());
            }
            if (props.has("CachedImageWidth") && props.get("CachedImageWidth").isNumber()) {
                li.setCachedImageWidth(props.get("CachedImageWidth").asInt());
            }
            if (props.has("CachedImageHeight") && props.get("CachedImageHeight").isNumber()) {
                li.setCachedImageHeight(props.get("CachedImageHeight").asInt());
            }
            JsonNode clip = props.get("ClipRect");
            if (clip != null && clip.isObject()) {
                li.setClipRect(readNumber(clip, "x"), readNumber(clip, "y"),
                        readNumber(clip, "w"), readNumber(clip, "h"));
            }
        } else if (obj instanceof LocationText) {
            LocationText lt = (LocationText) obj;
            for (Vertex v : parseVertices(props)) lt.addVertex(v);
            if (props.has("ShapeType") && props.get("ShapeType").isNumber()) {
                lt.setShapeType(props.get("ShapeType").asInt());
            }
            applyTransform(props.get("Transform"), lt::setTransformPivot, lt::setTransformRotation,
                    lt::setTransformTranslation, lt::setTransformMatrix);
            if (props.has("ForcedWidth") && props.get("ForcedWidth").isNumber()) {
                lt.setForcedWidth(props.get("ForcedWidth").asDouble());
            }
            if (props.has("ForcedHeight") && props.get("ForcedHeight").isNumber()) {
                lt.setForcedHeight(props.get("ForcedHeight").asDouble());
            }
        } else if (obj instanceof Path) {
            Path p = (Path) obj;
            for (Vertex v : parseVertices(props)) p.addVertex(v);
            applyTransform(props.get("Transform"), p::setTransformPivot, p::setTransformRotation,
                    p::setTransformTranslation, p::setTransformMatrix);
            if (props.has("StartCap") && !props.get("StartCap").isNull()) {
                p.setStartCap(props.get("StartCap").asText());
            }
            if (props.has("EndCap") && !props.get("EndCap").isNull()) {
                p.setEndCap(props.get("EndCap").asText());
            }
            if (props.has("LineWidth") && props.get("LineWidth").isNumber()) {
                p.setLineWidth(props.get("LineWidth").asDouble());
            }
        }
    }

    private List<Vertex> parseVertices(JsonNode props) {
        List<Vertex> out = new ArrayList<>();
        JsonNode verts = props.get("Vertices");
        if (verts != null && verts.isArray()) {
            for (JsonNode v : verts) {
                out.add(new Vertex(readNumber(v, "x"), readNumber(v, "y")));
            }
        }
        return out;
    }

    private Vertex readVertex(JsonNode node) {
        if (node == null || !node.isObject()) {
            return null;
        }
        return new Vertex(readNumber(node, "x"), readNumber(node, "y"));
    }

    private void applyTransform(JsonNode transform,
                                java.util.function.Consumer<Vertex> pivot,
                                java.util.function.DoubleConsumer rotation,
                                java.util.function.Consumer<Vertex> translation,
                                java.util.function.Consumer<double[]> matrix) {
        if (transform == null || !transform.isObject()) {
            return;
        }
        pivot.accept(readVertex(transform.get("Pivot")));
        translation.accept(readVertex(transform.get("Translation")));
        if (transform.has("Rotation") && transform.get("Rotation").isNumber()) {
            rotation.accept(transform.get("Rotation").asDouble());
        }
        JsonNode m = transform.get("Matrix");
        if (m != null && m.isArray()) {
            double[] arr = new double[m.size()];
            for (int i = 0; i < m.size(); i++) {
                arr[i] = m.get(i).asDouble();
            }
            matrix.accept(arr);
        }
    }

    private void parseAsset(AssetObject a, JsonNode node, JsonNode props) {
        // AssetRef and Category live at the ROOT of the asset node; tolerate the Properties layout too.
        if (node.has("AssetRef")) {
            a.setAssetRef(node.get("AssetRef").asText());
        } else if (props != null && props.has("AssetRef")) {
            a.setAssetRef(props.get("AssetRef").asText());
        }
        if (node.has("Category")) {
            a.setCategory(node.get("Category").asText());
        } else if (props != null && props.has("Category")) {
            a.setCategory(props.get("Category").asText());
        } else if (node.has("AssetCategory")) {
            a.setCategory(node.get("AssetCategory").asText());
        } else if (props != null && props.has("AssetCategory")) {
            a.setCategory(props.get("AssetCategory").asText());
        }
        if (props != null) {
            if (props.has("Filename")) a.setFilename(props.get("Filename").asText());
            if (props.has("OriginalSource")) a.setOriginalSource(props.get("OriginalSource").asText());
        }
    }

    private void parseTemplate(ArticyObject obj, JsonNode template) {
        java.util.Iterator<Map.Entry<String, JsonNode>> features = template.fields();
        while (features.hasNext()) {
            Map.Entry<String, JsonNode> featureEntry = features.next();
            JsonNode featureNode = featureEntry.getValue();
            if (!featureNode.isObject()) {
                continue;
            }
            String featureName = featureEntry.getKey();
            java.util.Iterator<Map.Entry<String, JsonNode>> propsIt = featureNode.fields();
            while (propsIt.hasNext()) {
                Map.Entry<String, JsonNode> propEntry = propsIt.next();
                obj.putFeatureProperty(featureName, propEntry.getKey(), jsonToJava(propEntry.getValue()));
            }
        }
    }

    private double readNumber(JsonNode obj, String field) {
        if (obj != null && obj.has(field) && obj.get(field).isNumber()) {
            return obj.get(field).asDouble();
        }
        return 0.0;
    }

    /**
     * Converts an articy Color object ({r,g,b[,a]} floats 0..1) to a "#RRGGBB" string (or
     * "#RRGGBBAA" when alpha &lt; 255).
     */
    private String colorToHex(JsonNode color) {
        if (color == null) {
            return null;
        }
        if (color.isTextual()) {
            return color.asText();
        }
        if (color.isObject() && color.has("r") && color.has("g") && color.has("b")) {
            int r = clampChannel(color.get("r").asDouble());
            int g = clampChannel(color.get("g").asDouble());
            int b = clampChannel(color.get("b").asDouble());
            if (color.has("a") && color.get("a").isNumber()) {
                int a = clampChannel(color.get("a").asDouble());
                if (a < 255) {
                    return String.format("#%02X%02X%02X%02X", r, g, b, a);
                }
            }
            return String.format("#%02X%02X%02X", r, g, b);
        }
        return null;
    }

    private int clampChannel(double v) {
        int c = (int) Math.round(v * 255.0);
        if (c < 0) c = 0;
        if (c > 255) c = 255;
        return c;
    }

    /** Converts a JSON scalar/container into a plain Java value for feature storage. */
    private Object jsonToJava(JsonNode node) {
        if (node == null || node.isNull()) {
            return null;
        }
        if (node.isBoolean()) {
            return node.booleanValue();
        }
        if (node.isTextual()) {
            return node.textValue();
        }
        if (node.isNumber()) {
            if (node.isIntegralNumber()) {
                long l = node.longValue();
                if (l >= Integer.MIN_VALUE && l <= Integer.MAX_VALUE) {
                    return (int) l;
                }
                return l;
            }
            return node.doubleValue();
        }
        if (node.isArray()) {
            List<Object> list = new ArrayList<>();
            for (JsonNode item : node) {
                list.add(jsonToJava(item));
            }
            return list;
        }
        if (node.isObject()) {
            Map<String, Object> map = new java.util.LinkedHashMap<>();
            java.util.Iterator<Map.Entry<String, JsonNode>> it = node.fields();
            while (it.hasNext()) {
                Map.Entry<String, JsonNode> e = it.next();
                map.put(e.getKey(), jsonToJava(e.getValue()));
            }
            return map;
        }
        return node.asText();
    }

    /**
     * Parses input and output pins from the object's Properties node.
     * Each parsed Pin is also registered in the database for O(1) pin-by-ID lookups.
     */
    private void parseFlowProperties(FlowObject flowObj, JsonNode props) {
        JsonNode inputPins = props.get("InputPins");
        if (inputPins != null && inputPins.isArray()) {
            for (JsonNode pinNode : inputPins) {
                Pin pin = parsePin(pinNode);
                if (pin == null) continue;
                pin.setOwnerId(flowObj.getId());
                flowObj.getInputPins().add(pin);
                database.registerPin(pin);
            }
        }
        JsonNode outputPins = props.get("OutputPins");
        if (outputPins != null && outputPins.isArray()) {
            for (JsonNode pinNode : outputPins) {
                Pin pin = parsePin(pinNode);
                if (pin == null) continue;
                pin.setOwnerId(flowObj.getId());
                flowObj.getOutputPins().add(pin);
                database.registerPin(pin);
            }
        }
    }

    private Pin parsePin(JsonNode node) {
        if (node == null || !node.isObject()) {
            return null;
        }
        JsonNode idNode = node.get("Id");
        if (idNode == null || idNode.isNull()) {
            LOG.warning("[ArticyRuntime] Skipping pin with missing Id.");
            return null;
        }
        Pin pin = new Pin();
        pin.setId(ArticyDatabase.parseHexId(idNode.asText()));
        if (node.has("Text") && !node.get("Text").isNull()) pin.setScript(node.get("Text").asText());
        if (node.has("Expression") && !node.get("Expression").isNull()) pin.setScript(node.get("Expression").asText());

        JsonNode connections = node.get("Connections");
        if (connections != null && connections.isArray()) {
            for (JsonNode connNode : connections) {
                if (connNode == null || !connNode.isObject()) {
                    continue;
                }
                JsonNode targetPinNode = connNode.get("TargetPin");
                JsonNode targetNodeJson = connNode.get("Target");
                if (targetPinNode == null || targetPinNode.isNull()
                        || targetNodeJson == null || targetNodeJson.isNull()) {
                    LOG.warning("[ArticyRuntime] Skipping malformed pin connection missing Target/TargetPin.");
                    continue;
                }
                long targetPin = ArticyDatabase.parseHexId(targetPinNode.asText());
                long targetNode = ArticyDatabase.parseHexId(targetNodeJson.asText());
                Connection connection = new Connection(targetPin, targetNode);
                if (connNode.has("Label") && !connNode.get("Label").isNull()) {
                    connection.setLabel(connNode.get("Label").asText());
                }
                if (connNode.has("Color")) {
                    connection.setColor(colorToHex(connNode.get("Color")));
                }
                pin.getConnections().add(connection);
            }
        }
        return pin;
    }

    private ArticyObject createObjectByType(String type) {
        // 1. Host-registered custom Java class always wins.
        Map<String, Class<? extends ArticyObject>> registry = ArticyRuntime.getCustomTypeRegistry();
        if (registry.containsKey(type)) {
            try {
                return registry.get(type).getDeclaredConstructor().newInstance();
            } catch (Exception e) {
                LOG.log(Level.WARNING, "ArticyLoader: Failed to instantiate custom type: " + type, e);
                return null;
            }
        }

        // 2. Instantiate from the object_definition's declared base Class.
        ObjectDefinition def = database.getDefinition(type);
        if (def != null && def.getBaseClass() != null) {
            ArticyObject byClass = instantiateByClassName(def.getBaseClass());
            if (byClass != null) {
                return byClass;
            }
        }

        // 3. Fall back to the type name itself matching a core class.
        ArticyObject byType = instantiateByClassName(type);
        if (byType != null) {
            return byType;
        }

        // 4. Legacy hardcoded aliases not covered above.
        switch (type) {
            case "DialogueLine":
                return new DialogueFragment();
            default:
                // 5. Unknown type: treat as a generic entity so nothing is dropped.
                return new Entity();
        }
    }

    /** Maps an articy base class name (or type name) to a concrete model instance, or null. */
    private ArticyObject instantiateByClassName(String className) {
        if (className == null) {
            return null;
        }
        switch (className) {
            case "DialogueFragment": return new DialogueFragment();
            case "Dialogue":         return new Dialogue();
            case "FlowFragment":     return new FlowFragment();
            case "Hub":              return new Hub();
            case "Condition":        return new Condition();
            case "Instruction":      return new Instruction();
            case "Jump":             return new Jump();
            case "Asset":            return new AssetObject();
            case "Entity":           return new Entity();
            case "Location":         return new Location();
            case "Zone":             return new Zone();
            case "Spot":             return new Spot();
            case "Path":             return new Path();
            case "Link":             return new Link();
            case "LocationText":     return new LocationText();
            case "LocationImage":    return new LocationImage();
            case "Document":         return new Document();
            case "TextObject":       return new TextObject();
            case "Comment":          return new Comment();
            case "UserFolder":       return new UserFolder();
            default:                 return null;
        }
    }
}
