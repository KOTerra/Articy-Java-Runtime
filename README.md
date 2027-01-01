# Articy Java Runtime

A pure, engine-agnostic Java library (JDK 8+) for parsing and executing narrative data exported from Articy:draft 3 and Articy:draft X using the Generic Engine Export (JSON).

## Features

- **High-Performance Registry**: Uses 64-bit primitive `long` keys for constant-time object lookups.
- **Template-Aware Loading**: Reads `object_definitions.json` so custom templates are instantiated as their declared base class, and parses each object's `Template` block into queryable features.
- **Shadow State Forecasting**: Predicts future narrative branches without affecting the master game state. Each branch is explored in its own isolated shadow clone.
- **Expresso Logic Engine**: Integrated with Apache Commons JEXL 3.3, with the full articy built-in function library (`getObj`, `getProp`, `setProp`, `random`, `fallback`, seen counters, `self`/`speaker`/`unseen`, …). Script errors are contained: a failing condition evaluates to `false` instead of crashing the flow.
- **Recursive Traversal**: Automatically resolves transparent nodes (Hubs, Conditions, Jumps) and halts at interaction points. Branches are ordered by canvas position and bounded by a configurable `ExploreLimit`.

## Core Components

- **ArticyRuntime**: The central entry point for initializing the library and accessing global managers.
- **ArticyDatabase**: A thread-safe registry that stores and retrieves all narrative objects by ID or technical name.
- **ArticyFlowPlayer**: The engine that traverses the story graph, evaluating conditions and executing instructions.
- **ArticyVariableManager**: Manages global variables and supports "shadow states" for non-destructive branch prediction.
- **ExpressoEngine**: A JEXL-based evaluator for Articy's internal scripting language (Expresso).
- **LocalizationManager**: Handles localized text retrieval with support for multiple languages and fallbacks.

## Installation

Publish locally and add the runtime dependency to your `build.gradle` (Jackson Databind and Commons JEXL 3 are pulled in transitively):

```bash
./gradlew publishToMavenLocal
```

```gradle
repositories {
    mavenLocal()
    mavenCentral()
}

dependencies {
    implementation 'com.articy:runtime:1.0.0'
}
```

## Usage

### Initialization

To load your narrative data, simply provide the path to your export directory:

```java
ArticyDatabase db = ArticyRuntime.initialize("path/to/your/Articy-Export-json", new MyScriptMethodProvider());
ArticyVariableManager vm = ArticyRuntime.getVariableManager();
```

### Swapping Exports

`ArticyRuntime`'s static methods delegate to a single **default session**, so each
`initialize(...)` call *replaces* the previous project. If you only ever have one project loaded at
a time, the static API is fine:

```java
// Load Project A (becomes the default session)
ArticyDatabase dbA = ArticyRuntime.initialize("exports/project_a", provider);

// Load Project B — this replaces the default session; dbA's managers are no longer the default
ArticyDatabase dbB = ArticyRuntime.initialize("exports/project_b", provider);
```

To keep **multiple projects loaded side by side**, use `ArticySession` directly. Each session owns
its own database, variable manager, expression engine, localization manager and seen-counter store,
so no project ever orphans another:

```java
ArticySession a = ArticySession.fromDirectory("exports/project_a", provider);
ArticySession b = ArticySession.fromDirectory("exports/project_b", provider);
// or from a .articygen archive:
ArticySession c = ArticySession.fromArchive("exports/project.articygen", provider);

a.getDatabase();          // fully independent from b.getDatabase()
b.getVariableManager();   // b's variables, unaffected by a
```

You can promote a session to be the static default with `ArticyRuntime.setSession(session)`, or read
the current one with `ArticyRuntime.getSession()`.

### Loading via `ArticyResourceProvider`

For platforms without direct `java.io.File` access (Android APK assets, desktop fat JARs, iOS
RoboVM bundles), load exports through `ArticyResourceProvider`. Windows backslash separators
(`Assets\Images\...`) in `.articygen` archives are normalized to `/` automatically:

```java
// From a directory:
try (ArticyResourceProvider provider = ArticyResourceProvider.forDirectory(new File("exports/project"))) {
    new ArticyLoader(db, vm).load(provider);
}

// From a .articygen ZIP archive file:
try (ArticyResourceProvider provider = ArticyResourceProvider.forArchive(new File("exports/project.articygen"))) {
    new ArticyLoader(db, vm).load(provider);
}

// From any InputStream (APK assets, classpath resources, etc.):
try (InputStream in = getClass().getResourceAsStream("/project.articygen");
     ArticyResourceProvider provider = ArticyResourceProvider.forZipStream(in)) {
    new ArticyLoader(db, vm).load(provider);
}
```

### Localization

Localized text is resolved automatically. `DialogueFragment.getText()` (and `getMenuText()`,
`getStageDirections()`, `getDisplayName()`) return the **resolved string** for the active language;
the matching `getTextKey()` / `getMenuTextKey()` / … accessors return the raw localization key.

```java
LocalizationManager loc = session.getLocalization();
loc.getAvailableLanguages();      // e.g. ["de", "en"] — deterministic, sorted
loc.setCurrentLanguage("de");     // switch language; tolerant matching ("en" matches "en-US")
loc.localize("DFr_ABCD1234.Text"); // resolve a key manually
loc.getVoAsset("DFr_ABCD1234.Text", "de"); // per-language voice-over asset id (or null)
```

Resolution order is deterministic: requested language → current language → fallback language →
first available language (sorted) → the key itself. Values that are not localization keys (e.g. a
literal `"Greeting"`) pass through unchanged.

### Saving and Loading

A session can snapshot and restore its mutable state (variables, flow cursor, seen counters and
active language):

```java
ArticySaveState state = session.save();
String json = state.toJson();                 // persist anywhere
// ... later ...
session.load(ArticySaveState.fromJson(json)); // restores variables, cursor, seen counters, language
```

### Playing the Flow

Implement `IArticyFlowPlayerCallbacks` to handle narrative events. `getText()` returns the
localized dialogue line:

```java
ArticyFlowPlayer player = new ArticyFlowPlayer(db, vm, ArticyRuntime.getEngine(), provider, new IArticyFlowPlayerCallbacks() {
    @Override
    public void onFlowPlayerPaused(FlowObject object) {
        if (object instanceof DialogueFragment) {
            System.out.println(((DialogueFragment)object).getText()); // resolved dialogue text
        }
    }

    @Override
    public void onBranchesUpdated(List<Branch> branches) {
        // Display available choices to the player
    }
});

// Start traversal at a specific node ID
player.startOn(0x0100000000002CC2L);
```

When a paused node has outgoing script pins that should run before exiting (matching the official
Articy runtimes' `FinishCurrentPausedObject`), call `player.finishCurrentPausedObject()` (or pass a
`Branch` directly to `advance(branch)`). Multiple concurrent `ArticyFlowPlayer` instances can be
driven in parallel over separate `ArticySession`s or isolated parallel streams with independent
shadow-state forecasting.

Everything a branch does while it is merely being *forecast* is isolated: global variables, seen
counters and object properties written by a branch that is explored but never taken are all rolled
back. Only `advance(branch)` commits.

### Seen Counters

Every node on the played path has its visit count incremented, matching the official runtimes — not
just the node the player stops on. Scripts can read and write the count:

```java
session.getSeenCounters().get(nodeId);
```

```
once()                  // true only on the first visit
limit(3)                // true for the first three visits
seen                    // this node has been visited before
seenCounter             // read the current node's count
seenCounter = 0         // assignable; rewritten to setSeenCounter(0)
getSeenCounter(nodeRef) // count for another node
```

### Object Cloning

Instance-specific copies of an entity — one per NPC spawned from the same template — are managed by
the database. Clone `0` is always the original:

```java
ArticyObject goblinA = db.cloneFrom("Chr_Goblin", 1);   // explicit instance id
ArticyObject goblinB = db.getOrClone("Chr_Goblin", 2);  // create on first use
ArticyObject next    = db.cloneWithConsecutiveInstanceId("Chr_Goblin");
db.removeClone("Chr_Goblin", 1);
```

Scripts reach a clone with the two-argument form `getObj("Chr_Goblin", 1)`.

### Reacting to Variable Changes

```java
vm.addVariableChangeListener("GS.Gold",
        (set, variable, oldValue, newValue) -> updateHud(newValue));

vm.addVariableChangeListener(
        (set, variable, oldValue, newValue) -> log(set + "." + variable + " -> " + newValue));
```

Listeners fire only on a genuine change, and never for speculative writes made while branches are
being forecast. A bulk `restoreState(...)` (loading a save) fires the single `onStateRestored` hook
instead of one event per variable.

## Testing

Run the test suite to verify your setup:

```bash
./gradlew test
```
