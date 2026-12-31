# Custom Fork Maintenance & Upstream Sync Guide

This repository (`fandiidnaf/dart-intellij-third-party`) is a custom fork of [`flutter/dart-intellij-third-party`](https://github.com/flutter/dart-intellij-third-party) (`upstream`).

Read this document completely before checking upstream updates, modifying fork behavior, building a release, or cleaning up workspace artifacts.

---

## 1. What This Fork Does & Why It Exists

### Problem Solved
In upstream `dart-intellij-third-party`, the Quick Documentation popup fails to appear (or omits field documentation) when completing or inspecting named arguments and field-formal parameters—for example:

```dart
/// this is A class
class A {
  /// this is a doc
  final String a;

  new({required this.a});
}

void main(List<String> args) {
  A(a) // Typing `a` inside `A(...)` should show `{required String a}`, `Declared in A.`, and `this is a doc`
}
```

Two distinct pipelines exist depending on IDE settings and Dart SDK version:

1. **LSP Completion Pipeline (Active by default on Dart SDK `>= 3.14.0-226.0.dev` when `Experimental LSP features` is enabled)**
   - Upstream routes completion through `LspCompletionContributor` -> `LspCompletionObject`, bypassing `DartServerCompletionContributor` and `DartDocumentationProvider`.
   - Dart's LSP server omits `documentation` and `data` on named-argument `CompletionItem`s (`textDocument/completion` and `completionItem/resolve`), and with `labelDetailsSupport = true` emits `label = "a:"` (no trailing space) and `filterText = null`.
   - Furthermore, `LspCompletionContributor` uses `Semaphore(2)`, which triggers concurrent `completionItem/resolve` calls that can cause concurrent legacy `completion_getSuggestions2` requests on DAS to abort each other.

2. **Legacy DAS Completion Pipeline (When `Experimental LSP features` is disabled or on older Dart SDKs)**
   - Upstream's `DartDocumentationProvider.generateDoc` gated documentation behind an active `DartLookupObject`, and `DartLookupObject.findPsiElement()` / `DartDocUtil.generateDoc()` did not resolve constructor `DartFieldFormalParameter` (`this.a`) back to the underlying class field `a` or handle `file://` / `temp://` URI fallbacks.

---

## 2. Inventory of Customizations in This Fork

### A. LSP Named-Argument, Class & Constructor Documentation Enrichment
- [`third_party/src/main/java/com/jetbrains/lang/dart/analyzer/DartAnalysisServerService.java`](third_party/src/main/java/com/jetbrains/lang/dart/analyzer/DartAnalysisServerService.java)
  - `buildLspCapabilities()`: advertises `documentationFormat: ["markdown", "plaintext"]` on `textDocument.completion.completionItem` and `signatureHelp.signatureInformation`, plus `contentFormat: ["markdown", "plaintext"]` on `textDocument.hover`, so DAS returns `MarkupContent(kind: "markdown")` instead of plain strings.
- [`third_party/src/main/java/com/jetbrains/lang/dart/lsp/DartBridgeLspServer.kt`](third_party/src/main/java/com/jetbrains/lang/dart/lsp/DartBridgeLspServer.kt)
  - `completion()`: tags named-argument candidates (`__dartBridgeNamedArg`) and constructor candidates lacking documentation and `data` (`__dartBridgeCtorDoc`, capturing sibling `Class` item metadata when available), and normalizes initial `documentation` to `MarkupContent(MarkupKind.MARKDOWN, ...)` with a leading ```` ```dart ```` signature block when missing.
  - `resolveCompletionItem()`: intercepts `__dartBridgeNamedArg` (serialized DAS `completion_getSuggestions2` + PSI `DartLookupObject`/`DartDocUtil` Markdown formatting) and `__dartBridgeCtorDoc` (resolving constructor docs or falling back to enclosing class docs via DAS/PSI or sibling `Class` item resolution, with constructor signature header), and falls back to enclosing class docs + Markdown normalization for resolved constructors whose own doc is `null`.
  - `hover()`: redirects hover positions on `:` or whitespace after `:` in named arguments (`A(a:)`, `A(a:   )`) back to the parameter identifier (without overriding actual value expressions like `A(a: myVar)`), and falls back to named-argument Markdown docs when DAS returns `InvalidType` (including pre-colon `A(a)`).
- [`third_party/src/main/java/com/jetbrains/lang/dart/ide/documentation/DartDocUtil.java`](third_party/src/main/java/com/jetbrains/lang/dart/ide/documentation/DartDocUtil.java)
  - Exposes `findDartComponent(PsiElement)`, `getDocumentationText(DartComponent)`, `findNamedArgIdentifierAtCaret(PsiFile, int)`, `findBareArgumentIdentifierAtCaret(PsiFile, int)`, and `resolveNamedParameterInCall(PsiElement, String)` as `public static` helpers shared between `DartBridgeLspServer` and `DartDocumentationProvider`.

### B. Legacy DAS Quick Documentation Fixes
- [`third_party/src/main/java/com/jetbrains/lang/dart/ide/completion/DartLookupObject.java`](third_party/src/main/java/com/jetbrains/lang/dart/ide/completion/DartLookupObject.java)
  - Adds `VirtualFileManager` fallback (`file://`, `temp://`) and resolves `DartFieldFormalParameter` (`this.x`), `DartReferenceExpression`, and `DartComponent`.
- [`third_party/src/main/java/com/jetbrains/lang/dart/ide/documentation/DartDocUtil.java`](third_party/src/main/java/com/jetbrains/lang/dart/ide/documentation/DartDocUtil.java)
  - Resolves `DartFieldFormalParameter` and `DartReferenceExpression` to their underlying target field/component, falls back to enclosing `DartClass` documentation for constructors lacking their own doc comment, and renders fenced language code blocks (e.g. ```` ```dart ````) via `DocMarkdownToHtmlConverter` with syntax highlighting.
- [`third_party/src/main/java/com/jetbrains/lang/dart/ide/documentation/DartDocumentationProvider.java`](third_party/src/main/java/com/jetbrains/lang/dart/ide/documentation/DartDocumentationProvider.java)
  - Delegates `generateDoc()` directly to `DartDocUtil.generateDoc(element)` without requiring an active lookup, and implements `getCustomDocumentationElement()` so Quick Doc persists at `A(a)`, `A(a:)`, and `A(a:   )` in Legacy DAS mode.
- [`third_party/src/main/java/com/jetbrains/lang/dart/ide/documentation/DartNamedArgCompletionDocManager.kt`](third_party/src/main/java/com/jetbrains/lang/dart/ide/documentation/DartNamedArgCompletionDocManager.kt)
  - Registered as a `LookupManagerListener` in `plugin.xml`: displays a secondary non-focusable `JBPopup` (`JBHtmlPane`) above the active caret whenever a completion lookup is open past `:` of a named argument (`A(a:|)`, `A(a:   |)`, `A(a: my|)`), provided the parameter has `///` doc comments, and auto-closes when the lookup dismisses.
- [`third_party/src/main/java/com/jetbrains/lang/dart/ide/completion/DartCompletionColorResolver.kt`](third_party/src/main/java/com/jetbrains/lang/dart/ide/completion/DartCompletionColorResolver.kt), [`third_party/src/main/java/com/jetbrains/lang/dart/lsp/DartLspServerDescriptor.kt`](third_party/src/main/java/com/jetbrains/lang/dart/lsp/DartLspServerDescriptor.kt), and [`third_party/src/main/java/com/jetbrains/lang/dart/ide/completion/DartServerCompletionContributor.java`](third_party/src/main/java/com/jetbrains/lang/dart/ide/completion/DartServerCompletionContributor.java)
  - Replaces the generic `AllIcons.Actions.Colors` completion icon with a dynamic `DartColorIcon` swatch (with alpha checkerboard for translucent colors) resolved from Dart PSI (`Colors.*`, `CupertinoColors.*`, `MaterialColor.shade*`, and user-defined `const Color(...)` constants) in both LSP completion (`DartLspCompletionSupport`) and Legacy DAS fallback.

### C. Custom Plugin Metadata, Versioning & Archive Naming
- [`third_party/src/main/resources/META-INF/plugin.xml`](third_party/src/main/resources/META-INF/plugin.xml): `<name>Dart-Custom</name>` (keeping `<id>Dart</id>`).
- [`third_party/settings.gradle.kts`](third_party/settings.gradle.kts): `rootProject.name = "Dart-Custom"`.
- [`third_party/gradle.properties`](third_party/gradle.properties): `pluginName = Dart-Custom`, `pluginId = Dart`, `pluginVersion = 513.0.1-custom` (bump as needed).
- [`third_party/build.gradle.kts`](third_party/build.gradle.kts): reads `pluginVersion` property when present and outputs `<pluginName>-<pluginVersion>.zip` from `buildPlugin`.

### D. Local Mac Gradle & JDK Alignment
- [`third_party/gradle/wrapper/gradle-wrapper.properties`](third_party/gradle/wrapper/gradle-wrapper.properties): pinned to the latest Gradle `-all` distribution already cached locally on this Mac (currently `gradle-9.9.4-all.zip`, shared with the Flutter and Android tutorial workspaces to save disk space).

### E. Regression Tests
- [`third_party/src/test/java/com/jetbrains/lang/dart/lsp/DartBridgeLspServerTest.kt`](third_party/src/test/java/com/jetbrains/lang/dart/lsp/DartBridgeLspServerTest.kt): unit tests for `label: "a:"` (`labelDetailsSupport`), `resolveCompletionItem`, no marker leakage, and type-only fallback without `///`.
- [`third_party/src/test/java/com/jetbrains/lang/dart/documentation/DartDocumentationProviderTest.java`](third_party/src/test/java/com/jetbrains/lang/dart/documentation/DartDocumentationProviderTest.java): unit tests for class properties, `Main({required this.name})`, and `new({required this.a});`.
- [`third_party/src/test/java/com/jetbrains/dart/analysisServer/DartServerCompletionTest.java`](third_party/src/test/java/com/jetbrains/dart/analysisServer/DartServerCompletionTest.java): real-SDK E2E test `testLspNamedArgCompletionDoc` (requires `DART_HOME`).

---

## 3. Workflow for Future Upstream Updates

Follow these steps whenever checking or syncing with `upstream`:

### Step 1: Fetch Upstream & Check Whether Upstream Already Solves Our Use Case
1. Fetch latest upstream changes without modifying local branches:
   ```bash
   git fetch upstream
   git log HEAD..upstream/main --oneline
   ```
2. Inspect upstream changes touching completion, documentation, and LSP:
   - `DartBridgeLspServer.kt`, `DartLspServerDescriptor.kt`, `DartServerCompletionContributor.java`
   - `DartDocumentationProvider.java`, `DartDocUtil.java`, `DartLookupObject.java`
   - `third_party/thirdPartySrc/platform-lsp/.../completion/LspCompletionObject.kt`
3. **Empirically test the local Dart SDK / Flutter SDK** (if the Dart SDK was also upgraded) to check whether `dart language-server --protocol=lsp` (`textDocument/completion` with `labelDetailsSupport: true` + `completionItem/resolve`) now returns `documentation` for named arguments on `new({required this.a});` and `A({required this.a});`, AND whether upstream's plugin renders them in `LspCompletionObject` and `DartDocumentationProvider`.
4. **Decision point**:
   - If upstream now satisfies all custom requirements natively, present the evidence to the user and propose dropping the custom patches.
   - If upstream still does not satisfy them, summarize what new features/bugfixes exist in `upstream/main` compared to our current fork and plan the merge.

### Step 2: Check Local Mac Gradle, JDK & Latest Versions
Before running builds or updating `gradle-wrapper.properties`:
1. **Check local cached Gradle & JDKs on this Mac** to avoid downloading duplicates:
   - Local Gradle wrapper cache: `ls -lh ~/.gradle/wrapper/dists`
   - Current official Gradle release: `https://services.gradle.org/versions/current`
   - Local JDK / Android Studio JBR: `~/Applications/Android Studio.app/Contents/jbr/Contents/Home/bin/java -version` (and `echo $JAVA_HOME`)
2. **Rule**: Always prefer the **latest Gradle `-all` version and JDK already cached/installed on this Mac** (e.g. `gradle-9.9.4-all.zip` + Android Studio JBR) or verify online if a newer shared version is already in use across the user's Flutter/Android projects.
3. **Always research latest info online** when evaluating dependency/plugin/IDE version bumps (e.g., `intellijPlatform` plugin, `ideaVersion`, Kotlin/Gradle compatibility).

### Step 3: Merge Upstream & Update Version
1. Create a new sync branch for major upstream syncs (e.g. `sync/513-custom`) or stay on the active `sync/<major>-custom` branch for patch bumps (`512.0.x-custom`).
2. Merge `upstream/main`, preserving the customizations listed in Section 2 and keeping `gradle-wrapper.properties` aligned to the latest shared local Gradle `-all` distribution.
3. Update `pluginVersion` in `third_party/gradle.properties` (e.g., `513.0.0-custom` or `512.0.3-custom`).

### Step 4: Verify Tests & Build the Plugin ZIP
1. Locate the active Dart SDK (e.g. from Flutter FVM: `dirname $(dirname $(which dart))` or `~/fvm/versions/<version>/bin/cache/dart-sdk`).
2. Run both unit tests and the real-SDK E2E test:
   ```bash
   DART_HOME=/path/to/dart-sdk ./gradlew test \
     --tests "com.jetbrains.lang.dart.lsp.DartBridgeLspServerTest" \
     --tests "com.jetbrains.lang.dart.documentation.DartDocumentationProviderTest" \
     --tests "com.jetbrains.dart.analysisServer.DartServerCompletionTest.testLspNamedArgCompletionDoc" \
     --console=plain
   ```
3. Build the installable plugin archive:
   ```bash
   ./gradlew buildPlugin --console=plain
   ```
   Confirm `third_party/build/distributions/Dart-Custom-<pluginVersion>.zip` was produced.

### Step 5: Clean Up Project Build/Caches & Keep Only 1 Latest Build
To keep the repository lightweight on disk after verification:
1. Remove generated repo-local caches and intermediate build outputs, **preserving only the single latest ZIP** in `third_party/build/distributions/`:
   ```bash
   ./gradlew --stop || true
   rm -rf third_party/.gradle third_party/.kotlin third_party/.intellijPlatform
   find third_party/build -mindepth 1 -maxdepth 1 ! -name 'distributions' -exec rm -rf {} +
   find third_party/build/distributions -mindepth 1 ! -name "Dart-Custom-<pluginVersion>.zip" -exec rm -rf {} +
   ```
2. Do **not** delete global `~/.gradle` caches without explicitly asking the user first (list any unused old Gradle version caches and their sizes for the user to decide).

### Step 6: Commit per Section & Push to GitHub
1. Stage and commit changes logically **per section** (never lump unrelated changes into one commit):
   - e.g., `merge: sync upstream/main ...` / `feat(lsp): ...`
   - `test: ...`
   - `build: bump custom plugin version to ...` / `build(gradle): ...`
   - `docs: ...`
2. Create an annotated or lightweight version tag if appropriate (e.g. `v<pluginVersion>`).
3. Push the branch (and tag) to `origin` (`fandiidnaf/dart-intellij-third-party`):
   ```bash
   git push origin <branch>
   git push origin v<pluginVersion>
   ```
   **Never** push to `upstream`.

---

## 4. Loop Engineering Verification Setup

This fork uses a **Strict** agent-agnostic outer loop centered on [`scripts/loop/verify.sh`](scripts/loop/verify.sh).

### One-Time Local Setup
Git hooks do not activate automatically on clone. Enable them once per clone:
```bash
git config core.hooksPath .githooks
```
- **Platform note**: Requires `bash` and `python3` (macOS, Linux, WSL, or Git Bash on Windows).
- **Personal AI-harness overrides**: Place local-only settings in gitignored files (e.g., `.claude/settings.local.json`), not shared configs (`.agents/hooks.json`, `.claude/settings.json`).

### Manual Commands
```bash
bash scripts/loop/verify.sh fast           # Diff-scoped rapid checks + review reminder (Stop hook target <= 20s)
bash scripts/loop/verify.sh commit         # Staged/diff checks + secret scan + review-marker gate (pre-commit)
bash scripts/loop/verify.sh full           # Full verification suite (pre-push / CI)
bash scripts/loop/verify.sh mark-reviewed  # Record review approval hash after fresh-context review
bash scripts/loop/verify.sh status         # Show detected tools and active settings
```

### Independent Review Gate (`Strict`)
When a commit diff touches `>= 80` logic lines, `>= 3` logic files, or sensitive paths (`lsp/`, `build.gradle.kts`, `.github/`, `.githooks/`, `scripts/loop/`), `verify.sh commit` requires a matching review marker recorded after an isolated read-only review using [`scripts/loop/review-prompt.md`](scripts/loop/review-prompt.md) (max 2 rounds).

### Strictly Separated Override Flags
- `LOOP_SKIP=1` — Emergency WIP bypass for hooks (prints loud warning; CI still enforces).
- `LOOP_ALLOW_SUPPRESS=1` — Allow newly added lint/type suppressions & style rules only.
- `LOOP_ALLOW_TEST_REMOVAL=1` — Allow test skips or net assertion deletions only.
- `LOOP_ALLOW_VENDOR_EDIT=1` — Allow direct edits to generated/vendored paths only.
- `LOOP_SKIP_REVIEW=1` — Bypass the commit review-marker gate only (prints loud warning).
- `LOOP_SKIP_GRADLE=1` — Skip Gradle compile/test tasks while debugging non-JVM changes.
- `LOOP_FULL_BUILD=1` — Also run `./gradlew buildPlugin` during `verify.sh full`.
- `LOOP_STRICT_SKILLS=1` — Treat `tool/check_agent_skills.sh` as blocking across `fast`/`commit`/`full` (currently warns by default due to custom-fork `sync-custom-fork`).
- `LOOP_ALLOW_SECRET_FP=1` — Last-resort override for verified false-positive secret findings **only**. No other flag can disable secret scanning.
- `LOOP_VERBOSE=1` — Disable error output compaction.
