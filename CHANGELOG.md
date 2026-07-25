# Changelog

## Unreleased — robustness and state-fidelity sweep (round 3)

An adversarial bug hunt over the areas the test suite did not cover: speculative-state leaks beyond
variables, save/load round-trip fidelity, pathological flow topologies, malformed export input, and
numeric coercion.

### Fixed

- **Exploration is now bounded by a branch cap, not only by depth.** `ExploreLimit` bounds how deep a
  path may go but not how many paths exist, so reconverging (diamond) topologies — a hub that funnels
  choices together and re-splits, which articy authors use constantly — multiplied: K binary
  reconvergence points produced 2^K paths, each with its own variable and seen-counter clone.
  Measured at K=24: 16,777,216 branches in ~9s, and forecasting runs on *every* `advance()`. A new
  `BranchLimit` (default 256, configurable via `setBranchLimit`, `<= 0` disables) stops exploration
  and warns. Unreal declares the same guard as `BranchLimit = 32` but leaves the field and its check
  commented out, so the reference implementation is exposed to this too. The richest sample project
  peaks at 11 branches, so the default has ample headroom.
- **Object property writes no longer leak out of speculative branches.** `setProp` and
  `incrementProp` performed during branch forecasting mutated the live database object permanently,
  so a hub with two scripted exits applied *both* of their side effects before the player had chosen
  either one. Writes are now journalled by `ObjectPropertyShadow` and rolled back per branch, giving
  object state the same isolation that variables and seen counters already had. Unreal's
  `ShadowedOperation` pushes database object state for the same reason.
- **The sticky speaker survives save/load.** `save()` did not record it, and `restoreState` re-derived
  it from the restored node alone — which yields `null` for any non-`DialogueFragment`. Pausing on a
  Hub or Dialogue container (reachable under the *default* pause configuration) therefore lost the
  speaker on reload. `ArticySaveState` now carries `speakerId` and `restoreState(long, Long)`
  reinstates it verbatim.
- **Object property state and clones survive save/load.** The snapshot contained no object data, so
  runtime entity state written with `setProp` (HP, flags, morale — a common pattern) silently reset
  on reload, and every live clone vanished with the clone registry. `ArticySaveState` now carries a
  *diff* of mutated properties plus the live clone set, keyed by object and instance id, with numeric
  types preserved across the JSON round-trip.
- **`incrementProp` / `decrementProp` no longer corrupt a float property to an integer.** The written
  type was chosen with `result == Math.rint(result)`, so a `Double` property landing on a whole
  number was written back as an `Integer` and all later arithmetic silently switched to integer
  semantics — a float stat incremented to `3` then divided by `2` gave `1` instead of `1.5`. The
  property's existing numeric kind is now preserved, and `Long` is no longer narrowed.
- **Malformed exports degrade gracefully instead of throwing undeclared runtime exceptions.** An
  object missing `Type` or `Id`, a package file missing its `Objects` key, and an unparseable numeric
  default each threw `NullPointerException` / `NumberFormatException` straight past a host's
  `catch (IOException)`. Worse, one bad object aborted the load of its entire package. Object parsing
  is now guarded per object: the bad entry is skipped with a warning and the rest of the package
  loads. Unreadable input still surfaces as `IOException`.
- **Null variable values no longer throw.** Variables are held in a `ConcurrentHashMap`, which forbids
  null, so `setVariable(set, var, null)` and loading a hand-edited or foreign save containing a JSON
  `null` both raised `NullPointerException`. Null now means "reset to the declared default",
  consistently across `setVariable`, `declareVariable` and `restoreState`.

### Documented

- An `IScriptMethodProvider` instance must not be shared across concurrent evaluations: the engine
  sets the variable context on it before each evaluation, so two flow players on different threads
  sharing one provider could observe the wrong `isShadowState()` and fire real side effects during
  another thread's forecast.

### Verified clean

Variable-change listeners, `print` and custom script methods are all correctly suppressed or flagged
during forecasting. Self-loops, hubs looping back, zero-branch nodes and a Jump into its own container
all terminate without hanging or overflowing the stack. Integer division, compound assignment, string
comparison and 32-bit integer overflow all behave correctly.

## Unreleased — Unity/Unreal conformance parity (round 2)

Follow-up to the remediation below, driven by researching the official Unity importer, the open
source Unreal importer (`ArticySoftware/ArticyXImporterForUnreal`), the `articy-js` reference
runtime, and an empirical key-path audit of seven real exports.

Four earlier design choices were **confirmed correct** and deliberately left alone: branch ordering
(target `Position.X` then `.Y`, per `ArticyBranchSorters.h`), the `PauseOn` default, `ExploreLimit`
= 128 bounding per-branch path depth, and the "failing condition evaluates false" error policy.

### Fixed

- **Seen counters now increment for every node on the played path**, not only the node the player
  pauses on. The official runtimes loop the whole branch path. Previously `once()`, `unseen` and
  `getSeenCounter()` on a pass-through Hub, Condition or Instruction never changed, so a `once()`
  gate on a pass-through node stayed open forever.
- **Speculative seen-counter writes no longer leak.** Branch forecasting now runs against a shadow
  seen-counter store threaded alongside the existing variable shadows. A `setSeenCounter()` or
  `resetAllSeenCounters()` on a branch that is explored but never taken previously mutated master
  state permanently.
- **`speaker` persists across non-dialogue nodes.** A `DialogueFragment` defines its own speaker;
  every other node inherits the one already in effect, matching the official runtimes. It was
  previously `null` on Hubs, Conditions and Instructions.
- **`script_methods.json` parameters are parsed for modern exports.** articy:draft X emits
  `Parameters: [{Param, Type}]`; only the legacy `ParameterTypes` array was read, so every current
  project loaded its host methods with zero parameter information.
- **`random(max)` returns 0..max**, not 1..max, matching the official single-argument form.
- **`fallback(branchingPointRef)` honours its argument.** It previously discarded it and always
  answered for the current branching point.
- **Uppercase `AND` / `OR` are accepted** as the documented synonyms of `&&` / `||`. Because script
  errors evaluate to `false`, such a condition previously failed silently.

### Added

- **`seen` and `seenCounter` script keywords.** Both are documented articy pseudo-values and were
  missing. `seenCounter` is readable and assignable — `seenCounter = 42` is rewritten to
  `setSeenCounter(42)`.
- **Object cloning.** `ArticyDatabase.cloneFrom` / `getOrClone` /
  `cloneWithConsecutiveInstanceId` / `removeClone` / `removeAllClones`, `ArticyObject.getInstanceId()`
  (base objects are instance 0), and `getObj(name, cloneId)` now resolves clones. Each clone gets its
  own deep copy of the template/feature map, so `setProp` on one clone affects neither the base nor
  its siblings. Lets N game entities share one articy template with independent state.
- **Variable change notifications.** `IVariableChangeListener` with global and per-variable
  registration on `ArticyVariableManager`, reporting set, name, old and new value. Fires only on a
  real change and only outside shadow state, so speculative writes during branch forecasting never
  reach listeners. Bulk `restoreState` fires a single `onStateRestored` hook instead of a storm of
  per-variable events.
- **Enum definitions are retained.** `ObjectDefinition` now carries enum `Values` and `DisplayNames`
  with lookup in both directions, plus `ArticyDatabase.resolveEnumName` / `resolveEnumDisplayName`.
  Enum-valued template properties were previously opaque integers. Per-property declared `Type`
  (and array `ItemType`) is retained too, so a host can tell an object reference from a literal.
- **Location spatial data.** `Vertices`, `Transform` (pivot/rotation/translation/matrix), `ShapeType`,
  `ImageAsset`, `ClipRect`, `ImageOpacity`, cached image size and forced text size are now reachable
  on `Zone`, `LocationImage` and `LocationText`. These model classes were previously empty shells and
  the data was parsed away, making polygon hit-testing or map rendering impossible.
- **Smaller retentions**: connection `Color`, global variable `Description`, project name/GUID and
  per-language `IsVoiceOver` / `ArticyLanguageId` from the manifest.

### Behaviour changes to be aware of

- Seen counters rise faster than before, because pass-through nodes are now counted. Any `once()` or
  `limit(n)` gate on a node the flow merely passes through will now actually expire.
- `random(max)` can return 0.
- `speaker` is no longer `null` on non-dialogue nodes.

## Unreleased — articy conformance remediation

Brings the runtime from roughly a third of the articy feature set to broad conformance. The
bundled Manic Manfred sample, which previously looped the same three dialogue options forever,
is now playable.

### Fixed

- **`object_definitions.json` is now loaded**, and objects are instantiated from their declared
  base `Class`. Previously types were guessed by a hardcoded switch with an `Entity` catch-all, so
  every custom template silently degraded to a non-flow object and **lost all of its pins**. On
  Manic Manfred this dropped 39 objects, mis-typed 138, stripped pins from 17 `DialogChoice` nodes
  and left 176 of 455 objects with an unresolvable parent. All four bundled exports now load with
  0 dropped objects, 0 pinless flow objects and 0 orphan parents.
- **Template data is parsed.** Each object's `Template` block becomes a feature map reachable via
  `getFeatures()`, `getFeature(name)`, `getProperty("Feature.Prop")` and `setProperty(...)`.
- **Asset metadata resolves.** `AssetRef` and `Category` are read from the root of the asset node
  (not `Properties`), and `Filename`/`OriginalSource` are parsed. Was 0 of 105 assets resolving
  across the samples; now 100%.
- **Shadow state is cloned per connection, not per output pin.** Sibling branches fanning out of a
  single pin previously shared one mutable state, so an instruction on branch A leaked into the
  condition on branch B — the exact contamination the class documentation claimed to prevent.
- **Script errors no longer crash the flow.** `evaluateCondition` returns `false` and
  `executeInstruction` returns quietly on any script failure, both logging the offending script.
  Previously a single unimplemented host method or designer typo threw out of `startOn` into the
  host application.
- **The script preprocessor no longer corrupts scripts.** It is now literal- and comment-aware, so
  text such as `"press start(now) to play"` survives intact, and `++`/`--` are namespace-aware so
  `GS.n++` works (all articy globals are `Namespace.Variable`, so increment previously never worked).
- **`fallback()` behaves correctly.** It marks a branch usable only when no other branch is valid,
  via a second fallback-mode exploration pass. It previously returned `null`, which the engine read
  as an unconditional pass, so fallback options were always shown.
- **`unseen` is real**, driven by the new seen-counter store instead of being hardcoded to `true`.
- **Variable types are enforced on script writes.** `setVariable` validated types, but JEXL wrote
  straight into the context map, so a script could leave a `String` in an `Integer` variable.
- **Localization is deterministic.** The previous fallback picked an arbitrary entry from a
  `ConcurrentHashMap`; asking for French could return German. Resolution is now
  requested → current → fallback → first available in sorted order → the key itself.
- **`restoreState` is passive.** It no longer auto-advances, executes instructions against master
  state, or increments seen counters when the restored node happens to have exactly one valid branch.
- **`ShortId` widened to `Long`.** articy short ids are unsigned 32-bit and overflowed to negative
  values (Manic Manfred contains `2325892332`).

### Added

- Expresso built-ins: `getObj`, `getProp`, `setProp`, `incrementProp`, `decrementProp`,
  `isInRange`, `isPropInRange`, `getSeenCounter`, `setSeenCounter`, `resetAllSeenCounters`,
  `random`, `print`, `fallback`, `once`, `limit`, plus the `self` and `speaker` context objects.
  `ExpressoEngine.setRandomSeed(long)` makes `random` deterministic for tests.
- `ArticySession` — an instance-scoped container for the database, variables, engine, localization
  and seen counters. Two sessions loaded from different exports now coexist without orphaning each
  other. `ArticyRuntime` is retained as a static facade over a default session.
- Save/load: `ArticySession.save()` / `load(ArticySaveState)` covering variables, flow cursor,
  seen counters and language, with JSON serialisation.
- `SeenCounterStore`, incremented when the player commits to a node and never during forecasting.
- `Branch.isValid()` / `getIndex()` / `isFallback()`. Invalid branches are retained internally and
  exposed via `getAllBranches()`, or in the callback when `setKeepInvalidBranches(true)` is set.
- Branch ordering by target canvas `Position.X` then `.Y`, matching the official runtimes.
- A configurable `ExploreLimit` (default 128) with per-path cycle detection, replacing a shared
  visited-node set that also silently dropped legitimate reconverging paths.
- Missing model classes: `Location`, `Zone`, `Spot`, `Path`, `Link`, `LocationText`,
  `LocationImage`, `Document`, `TextObject`, `Comment`, `UserFolder`.
- Universal properties: `DisplayName`, `StageDirections`, `Position`, `Size`, `Color`, `ZIndex`,
  `ShortId`, `ExternalId`, `PreviewImage`, `Attachments`, and connection `Label`.
- Database enumeration (`getAllObjects`, `getObjectsOfType`, `getObjectsByArticyType`, `size`),
  object definitions, script-method definitions, and manifest `Languages` / `ExportVersion`.
- Localization: `setCurrentLanguage`, `setFallbackLanguage`, `getAvailableLanguages`, `hasKey`,
  `getVoAsset`.

### Changed — behaviour, review before upgrading

These are source-compatible but observably different. Each has an opt-out.

- **`getText()` now returns localized text instead of the raw localization key.** The same applies
  to `getMenuText()`, `getStageDirections()` and `getDisplayName()`. Call `getTextKey()`,
  `getMenuTextKey()`, `getStageDirectionsKey()` or `getDisplayNameKey()` for the old behaviour.
- **The default `PauseOn` set is now `DialogueFragment | Dialogue | FlowFragment`**, matching the
  official articy default; it was `DialogueFragment` only. The flow player will therefore pause on
  containers it previously passed through, and hosts that assume "a pause is always a dialogue
  line" will see extra pause events. Restore the old behaviour with
  `player.setPauseOnDialogueFragmentsOnly()`.
- **Branches are ordered by canvas position** rather than raw JSON array order, so choice lists may
  be presented in a different order than before.
- **Built-in Expresso functions take precedence over host-provided methods of the same name.** A
  host that registered its own `print` (or any other built-in name) must now override
  `IScriptMethodProvider.overridesBuiltin(String)` to return `true` for that name.
- `advance()` no longer re-executes input-pin conditions as instructions, so host methods invoked
  from an input-pin condition are no longer called a second time against live state.
