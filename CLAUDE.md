# CLAUDE.md

This file provides guidance to Claude Code (claude.ai/code) when working with code in this repository.

## Project Overview

This is an IntelliJ IDEA plugin that integrates [PMD](https://pmd.github.io) static analysis into the IDE. It supports Java and Kotlin analysis, displays results in a dedicated tool window, shows inline editor annotations, and can run PMD before VCS commits.

- Plugin ID: `PMDPlugin`
- PMD version: see `pmd` in `gradle/libs.versions.toml`
- Target IntelliJ Platform: see `platformVersion` and `pluginSinceBuild` in `gradle.properties` (no upper bound)

## Build Commands

```bash
# Build the plugin ZIP
./gradlew buildPlugin

# Run a development IDE instance with the plugin loaded
./gradlew runIde

# Run tests
./gradlew test

# Run plugin compatibility verifications
./gradlew verifyPlugin

# Run the UI test IDE instance
./gradlew runIdeForUiTests
```

There are also pre-configured IntelliJ run configurations in `.run/`.

## Architecture

### Core Data Flow

User triggers PMD run → **`PMDMenuGroup`** / **`PreDefinedJavaMenuGroup`** / **`PreDefinedKotlinMenuGroup`** (actions) → **`PMDInvoker.runPMD()`** → **`PMDResultCollector.runPMDAndGetResults()`** → **`PMDResultAsTreeRenderer`** populates tree nodes → **`PMDResultPanel`** displays the result tree.

For in-editor annotations: **`PMDExternalJavaAnnotator`** / **`PMDExternalKotlinAnnotator`** (extend `PMDExternalLanguageAnnotator`) → `PMDResultCollector.runPMDAndGetResultsForSingleFileNew()` → **`PMDAnnotationRenderer`** → annotations shown in the editor gutter.

### Key Classes

| Class | Role |
|---|---|
| `PMDProjectComponent` | Project-level service; holds all plugin state (custom rule sets, options, in-editor annotation rule sets). Persisted to `PMDPlugin.xml` via `PersistentData`. |
| `PMDInvoker` | Singleton; collects the set of `VirtualFile`s to scan and dispatches async PMD execution via `ProgressManager`. |
| `PMDResultCollector` | Wraps `PmdAnalysis` (PMD 7 API); groups files by language/version, configures `PMDConfiguration`, runs analysis, and returns `PMDRuleSetEntryNode` lists. |
| `PMDResultPanel` | The bottom tool window panel; contains the result `Tree`, an HTML rule documentation panel (`JCEFHtmlPanel`), and code example fields. |
| `PMDConfigurable` / `PMDConfigurationForm` | Settings UI registered under **Settings > Tools > PMD**. |
| `PMDExternalLanguageAnnotator` | Abstract base for Java/Kotlin annotators; calls PMD only for rule sets whose path contains the language ID (e.g., `java`, `kotlin`). |
| `PMDCheckinHandler` | Runs PMD on staged files before a VCS commit when the opt-in checkbox is enabled. |

### Package Structure

- `actions/` — menu groups and action classes; `PMDMenuGroup` builds the "Run PMD" menu dynamically.
- `annotator/` — in-editor annotation logic and language version resolution.
- `annotator/langversion/` — `LanguageVersionResolver` extension point (`PMDPlugin.languageResolver`) and its implementations for Java and Kotlin; the `LanguageVersionResolverService` is an `applicationService`.
- `core/` — PMD execution (`PMDResultCollector`), result model (`PMDViolation`, `PMDProcessingError`, `PMDSuppressedViolation`, `PMDUselessSuppression`), and renderers (`PMDResultAsTreeRenderer`, `PMDJsonExportingRenderer`, `PMDProgressRenderer`).
- `tree/` — tree node hierarchy for the result panel: `PMDRootNode` → `PMDRuleSetNode` → `PMDRuleNode`/`PMDViolationNode`/`PMDSuppressedNode`/error nodes.
- `handlers/` — `PMDCheckinHandler` and its factory for the before-commit integration.
- `filter/` — `VirtualFileFilters` utilities for restricting scans to source (not test) files of supported extensions.

### Plugin XML Split

- `plugin.xml` — core registrations (tool window, configurable, annotators, checkin handler, startup activities, the `languageResolver` extension point).
- `plugin-java.xml` — contributes `JavaLanguageVersionResolver`; loaded only when `com.intellij.modules.java` is present.
- `plugin-kotlin.xml` — contributes `KotlinLanguageVersionResolver`; loaded only when `org.jetbrains.kotlin` is present.

### State Persistence

`PMDProjectComponent` implements `PersistentStateComponent<PersistentData>`. Settings are saved per-project to `.idea/PMDPlugin.xml`. Config options (target JDK, target Kotlin version, thread count, statistics URL) are stored as key→value entries via the `ConfigOption` enum.

### Extension Point

`PMDPlugin.languageResolver` (`LanguageVersionResolver` interface) allows contributing language version detection logic. Implementations are ordered by their `order()` return value and the first non-null result wins.

## Important Implementation Notes

- PMD is run on the **unsaved in-memory content** of files (via `IDETextFile` in `PMDResultCollector`), not disk contents, so the IDE does not need to save before scanning.
- The context class loader must be set to the plugin's class loader before calling PMD APIs (`Thread.currentThread().setContextClassLoader(...)`), because PMD uses service loader internally.
- `pmd.error_recovery=true` is set as a system property to let PMD continue past individual file parse errors.
- `slf4j-api` is excluded from the PMD dependency bundle to avoid a `LinkageError` with IntelliJ's own SLF4J binding.
- Multiple rule sets are comma-delimited (`PMDInvoker.RULE_DELIMITER = ","`).
- The in-editor annotator uses a path-based heuristic to match rule sets to language: the rule set path must contain the PMD language ID (e.g., `java` or `kotlin`).

## Writing and Reviewing Code: Scale

Users run this plugin on large projects with files of thousands of lines. Correct code that is slow on large input is a bug, not a follow-up.

- **Check the cost of every API called in a loop** over files, PSI elements, tokens or violations. Do not trust the name: look at the implementation (IntelliJ Platform sources are on GitHub in `JetBrains/intellij-community`). Example: `StringUtil.offsetToLineNumber(text, offset)` scans from offset 0 on every call, so calling it per PSI leaf made `CodeLineCounter` quadratic (9 s instead of 3 ms on a 5,000-line file). Precompute once (e.g. line start offsets plus binary search) or use `Document.getLineNumber`.
- **Test with realistic size**, not only with a few lines. For code that walks a whole file or project, add a test on a generated file of thousands of lines with a generous time limit (see `CodeLineCounterTest.testLargeFileIsCountedInLinearTime`). The limit must catch quadratic behaviour, not measure small differences, so CI stays stable.
- **Keep the EDT and read actions short**: no PMD runs, file walks or I/O on the EDT; take a read action per file instead of one for a whole project; check `ProgressIndicator.checkCanceled()` inside long loops.
- **When reviewing**, ask for each changed loop: what is n in a large project, and what does one iteration cost? Report anything worse than linear in file or project size as a problem to fix before merge.
