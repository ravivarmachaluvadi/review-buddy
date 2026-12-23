# Review Buddy — design (approved plan, 18 Dec 2026)

## Context

**The need.** A reviewer, or someone new to the project, opens a pull request and sees a
list of changed files. That list doesn't show where a request enters the system, which
changed methods are on that path, or what to read first. Review Buddy is an IntelliJ plugin that
compares the checked-out feature branch with master and guides the reader through it with:

- flow and sequence diagrams;
- click-through navigation;
- a reading order;
- risk hints.

**Is there already something like this? (researched 18 Dec 2026)** The pieces exist
separately. No single tool combines them inside the IDE (details in "What we borrow" below).

**What we're building.** A Kotlin IntelliJ plugin built in phases, where each phase leaves
something usable. Decisions:

- The plugin is written in **Kotlin**.
- It reviews **Java first**; Kotlin support comes later.
- It reads changes from **local git**: the feature branch against master/main.
- **AI is pluggable and off by default**; the plugin works fully offline.
  **Since 22 Dec 2026:** it is a separate add-on plugin, "Review Buddy AI", because employers may not allow AI on
  their code. Review Buddy itself has no AI code, whatever the older parts of this file say.
  Since 23 Dec 2026 the add-on also offers the flows to AI agents, through IntelliJ's own MCP server: read-only, without code,
  and off until the user switches it on for a project.
- **Free and open source** (23 Dec 2026): Apache License 2.0. The plugin carries its licence and the notices of what Flow Lens bundles.
- It **borrows proven features from existing tools**.
- **Flow Lens is reused as the diagram viewer.** Flow Lens is the author's own Mermaid viewer in
  the repository `personal-apps`.

## What we borrow, and from where

| Source (what it is) | Feature borrowed | How Review Buddy uses it | Phase |
|---|---|---|---|
| **Flow Lens** (the author's own, `personal-apps`) | The whole diagram viewer: numbered arrows, click-to-trace (Before / After / Both / Just this), Ctrl+click arrow picks, "Show only these", path list + Copy all, walk with ← →, find (/), minimap, readable start for big drawings, SVG/PNG export, numbered and walkable sequence diagrams, ELK layout | Embedded unchanged in the plugin as the diagram pane, plus a small "embed mode" (see below). Before = who calls this changed method; After = what it calls | 3 |
| **CodeRabbit** walkthrough (web PR bot) | A walkthrough table of file → what changed, and a review-effort score | An Overview table of file → change kind → which flow it sits on. The effort score is worked out from counts (changed methods, flows, hints), not AI | 1–2 |
| **JetBrains AI "Group with AI"** (experimental) | Group diffs by importance | Groups worked out without AI: Core logic / API contract / Config & migrations / Tests / Mechanical. Mechanical = whitespace-only or import-only, found with `ComparisonManager` ignoring whitespace | 1 |
| **JetBrains AI Self-Review** | A team's review guide in a Markdown file | Reads `REVIEW_GUIDE.md` or `.reviewbuddy/guide.md` from the repo and shows it as a checklist next to Hints. AI uses it when switched on | 4 |
| **SequenceDiagram plugin** (Vanco) | Diagram from any method, with filters (hide getters/setters, library calls, private methods) and interface → implementation resolution | A "Flow from here" right-click on *any* method, so new joiners can explore beyond the PR. Uses the same filters | 3 |
| **Bito / CodeAnt** (web PR bots) | A sequence diagram per PR with the changed interactions marked | Changed calls in the sequence diagram are highlighted with a Mermaid `rect` block or a note | 3 |
| **IntelliJ GitHub PR review** | "Viewed" ticks and review progress | A Reviewed tick on each flow step with an "x of y" progress count, saved per branch. A tick clears if that method changes again (detected by a hash of the method's text) | 2 |
| **CodeTour** (VS Code extension) | Author-written guided tours stored in the repo | The PR author can attach a note to each tour step, saved as `.reviewbuddy/tours/<branch>.json` and committed with the branch. The reviewer's tour then shows the author's "why" | 4 |
| **RefactorInsight / RefactoringMiner** (open source) | Recognise renames, moves and method extractions | Marks pure refactorings as "moved, not changed" so reviewers can skip them. Not checked yet: RefactoringMiner's licence and how much it adds to plugin size | 6 |

## Where it lives and the toolchain

- **Starting point:** a clone of JetBrains' `intellij-platform-plugin-template`. It comes with
  Kotlin, the Gradle wrapper and IntelliJ Platform Gradle Plugin 2.x. Delete the template's
  sample code.
- **Target IDE:** IntelliJ IDEA Community 2025.2.6.
  - `sinceBuild = 252`.
  - Bundled plugins: `com.intellij.java` and `Git4Idea`.
  - `jvmToolchain(21)`. The IDE runs on Java 21; the build may run on a newer JDK, and the template's
    foojay resolver downloads 21.
- **To confirm while scaffolding (unverified):**
  - the current Gradle plugin version (the docs list 2.20.1);
  - Gradle 9 being the minimum;
  - whether OneDrive locks Gradle's build files. If it does, move `build/` outside OneDrive.

## Flow Lens as the diagram pane: exact integration

Flow Lens already has what an embed needs:

- `tools/standalone-flow-lens.py` writes it as **one self-contained offline HTML file**, with
  Mermaid 12.4.1 and ELK inside and no network requests.
- `tools/check-flow-lens.py` is a 2,578-line headless-Chrome test suite. It already checks
  that the page works offline and when opened from `file://`.

**Step 1 — add an embed mode in `personal-apps` (`site/flow-lens.html`, the source file;
`docs/` is built from it by `tools/build-site.py`).** Everything goes behind `?embed=1`, so the
public page doesn't change.

- **Hide** the Text pane, Open, Folder, Samples and the site strip. Keep Style, Steps,
  find, walk, minimap and SVG/PNG.
- `FlowLens.load(src)` draws a Mermaid source handed in by the host, keeping the view when
  it's a redraw. It reuses the existing `draw(src, keepView)` at line ~1028.
- `FlowLens.select(nodeId)` lets the IDE light up a box. When the caret moves into a changed
  method, its box lights up. It reuses the existing `select()` at line ~1809.
- `FlowLens.onOpen(fn)`: double-clicking a box calls the host with the node id. Today a
  double-click on a node does nothing (the stage `dblclick` handler at line ~2281 returns
  early for nodes), so this frees no existing gesture. A single click still traces.
- `FlowLens.onWalk(fn)`: each ← → step of a walk tells the host, so the editor follows along.
- **Theme:** the host passes light or dark to match the IDE.
- **Change colours:** the plugin emits `classDef added/modified/deleted`. Flow Lens appears to
  leave role colours off nodes that carry their own class (line ~647 marks them `styled`).
  The embed test must confirm this.
- **Tests:** add a `--only=embed` section to `tools/check-flow-lens.py` covering load, select,
  onOpen, onWalk and the hidden controls. Then run the full suite.

**Step 2 — vendor it into the plugin.**

- `scripts/sync-flow-lens.ps1` runs
  `python -I tools/standalone-flow-lens.py <ReviewBuddy>\src\main\resources\web\flow-lens.html`.
- The file is committed with the source commit hash in a header comment. That way the plugin
  builds without personal-apps on disk.

**Step 3 — host it in JCEF (`ui/DiagramPanel.kt`).**

- Extract the HTML to the plugin's system folder and load it as a `file://` URL. Flow Lens's
  checker already proves `file://` works.
- On `onLoadEnd`:
  - inject `JBCefJSQuery` callbacks as `window.reviewBuddy.open(id)` and `.walk(id)`;
  - register them with `onOpen` and `onWalk`;
  - call `FlowLens.load(...)` through `executeJavaScript`.
- Each node id maps to a `SmartPsiElementPointer`.
- **If JCEF isn't supported,** show the Mermaid text with Copy and "Open in browser" buttons.

## Architecture (Kotlin packages under `src/main/kotlin/.../reviewbuddy/`)

| Package | Responsibility | Key platform APIs |
|---|---|---|
| `diff` | Find the base branch (master or main, configurable) and `git merge-base`, then list changed files and line ranges | git4idea `GitChangeUtils`, `GitLineHandler`, `GitRepositoryManager` |
| `psi` | Map line ranges to methods and classes; label each Added, Modified, Deleted, SignatureChanged or Mechanical | `PsiTreeUtil`; `PsiFileFactory` to parse the base version; `ComparisonManager` |
| `graph` | Walk callers up to entry points and callees down to a set depth, producing flows | `MethodReferencesSearch`, `OverridingMethodsSearch`, `ReadAction.nonBlocking`, `DumbService` |
| `diagram` | Turn flows into Mermaid `flowchart TD` and `sequenceDiagram` text (split above 5 participants), with change classes and a node id → code map | plain text |
| `hints` | One small class per risk rule, plus the team review-guide checklist | PSI inspection |
| `dependencies` | Changed versions of libraries, BOMs, parents and plugins, and the modules that get them (Maven and Gradle) | none: the texts of the poms and Gradle files from git |
| `tour` | Reading order, Next/Prev, author notes in `.reviewbuddy/tours/` | `OpenFileDescriptor`, diff request API |
| `ui` | Tool window, Flow Lens host, gutter markers, "Flow from here" action | `ToolWindowFactory`, `JBCefBrowser`, `JBCefJSQuery`, `LineMarkerProvider` |
| `ai` (optional) | `AiProvider` interface with three implementations: None, OpenAI-compatible (LM Studio), Anthropic | `HttpClient`, `PasswordSafe` |
| `settings` | Base branch, depth, entry-point annotations, excluded packages, filters, AI provider | `PersistentStateComponent`, `Configurable` |

**Entry points.** The plugin treats these as entry points; the list can be changed in Settings:

- `@RequestMapping` and its variants (`@GetMapping`, `@PostMapping` and so on)
- JAX-RS verbs and `@Path` (`jakarta.ws.rs` and `javax.ws.rs`)
- `@KafkaListener`, `@JmsListener` and `@RabbitListener`
- `@Scheduled` and `@EventListener`
- `main` methods
- a method nothing in the project calls that overrides or implements a library's method, such as Kubernetes'
  `Reconciler.reconcile` (not Java's own, such as `Runnable.run`)

Tests are listed separately and are never treated as entry points.

**Blind spots, shown in the UI rather than hidden.** Reflection, Spring AOP, events published
by name and XML wiring can't be traced through code. Where a chain breaks for one of these
reasons, the plugin labels it "may be called dynamically".

## What the reviewer sees (tool window "Review Buddy")

1. **Overview.**
   - Branch and base, with counts of changed files, methods and entry points.
   - The effort score.
   - A walkthrough table and the importance groups (Core / API / Config / Tests / Mechanical).
   - Suggested reading order.
   - "Classes changed with no test changed".
2. **Flows.**
   - A tree of entry point → steps → changed methods.
   - Double-click a step to open it; a diff action shows it against base.
   - Reviewed ticks with progress.
3. **Diagram:** Flow Lens embedded, with two-way sync between the diagram and the editor
   (caret ↔ box, walk ↔ editor).
4. **Hints.**
   - Risk findings, each with a jump link.
   - The team guide checklist.
   - Starter rules:
     - public signature changed, with its caller count;
     - `@Transactional` added, removed or self-invoked;
     - repository/query method changed;
     - new outbound call (RestTemplate, WebClient, Feign);
     - Kafka listener or topic changed;
     - Flyway or Liquibase migration changed;
     - empty `catch`;
     - new config key;
     - changed dependency version (phase 6c).
5. **Tour.** Next and Prev walk the changes in reading order, opening each diff and showing
   any notes the author left.
6. **Editor.**
   - A gutter marker on each changed method, for example
     "changed · 7 callers · in POST /orders".
   - "Flow from here" on any method.
7. **AI summary (off by default).** An "Explain this flow" button.
   - Sends only that flow's changed methods and their diff, and shows a preview of what will
     be sent first. Since phase 6d also the unchanged methods between two changed ones, unless switched off.
   - What comes from the repository stands between two marks, as data (phase 6d).
   - Warns before a text that seems to hold a secret is sent (phase 6d).
   - Says when the text has characters nobody can see (final checks of phase 6).
   - Keeps the last 50 finished answers on this computer, outside the repository (phase 6d).
   - Default provider: LM Studio at `http://127.0.0.1:1234/v1`.
   - Claude API is opt-in, with its key kept in PasswordSafe.

## Phases

| Phase | Usable result | Done means |
|---|---|---|
| 0 Scaffold | `runIde` opens a sandbox IDE with an empty Review Buddy window | `buildPlugin` and `verifyPlugin` pass |
| 1 Change map | Changed methods by class, importance groups, walkthrough table, click to open / diff | Counts match a manual `git diff master...HEAD` on the demo repo; whitespace-only changes are marked Mechanical |
| 2 Flows | Entry point → chain tree, reading order, effort score, Reviewed ticks + progress | Demo repo shows POST /orders → OrderService → OrderRepo; a tick clears after the method is edited |
| 3 Diagrams | Flow Lens embed mode (personal-apps) + JCEF host + two-way sync + "Flow from here" with filters + changed calls marked | `check-flow-lens.py` passes, including `--only=embed`; double-clicking a box opens the right method; works offline |
| 4 Hints + tour | Risk rules, review-guide checklist, guided tour with author notes, gutter markers | Each rule has a red-first test (fails, then passes); a tour note saved on the branch shows up for the reviewer |
| 5 AI (optional) | "Explain this flow" through LM Studio or Claude | Everything still works with AI off; the send-preview matches the request body |
| 6 Later | Kotlin via UAST; refactoring detection (RefactoringMiner); hosted PR context (GitHub/Bitbucket); Jira key from branch name | Scoped once phases 1–5 are in use |

Phase 5 loads the `claude-api` skill before writing the Anthropic client.

## Critical files

**ReviewBuddy (new):**

- `build.gradle.kts`, `gradle.properties`, `settings.gradle.kts`
- `src/main/resources/META-INF/plugin.xml`
- `diff/BranchDiffService.kt`, `psi/ChangedSymbolMapper.kt`, `graph/CallGraphBuilder.kt`,
  `graph/EntryPointDetector.kt`, `diagram/MermaidGenerator.kt`, `hints/rules/*.kt`,
  `tour/TourService.kt`, `ui/ReviewBuddyToolWindowFactory.kt`, `ui/DiagramPanel.kt`
- `src/main/resources/web/flow-lens.html` (vendored)
- `scripts/sync-flow-lens.ps1`, `scripts/make-demo-repo.ps1`
- `src/test/testData/sample-spring/`
- `README.md`

**personal-apps (existing, phase 3 only):**

- `site/flow-lens.html`: embed mode, additive and behind `?embed=1`
- `tools/check-flow-lens.py`: new `embed` section
- `docs/flow-lens.html`: rebuilt by `tools/build-site.py`
- `tools/standalone-flow-lens.py`: reused as is

## Verification

1. **Tests first, written to fail before the code exists.**
   `LightJavaCodeInsightFixtureTestCase` on the fixture Java files checks:
   - line ranges map to the right methods;
   - whitespace-only changes are marked Mechanical;
   - the caller walk reaches the expected entry points;
   - the Mermaid output matches a saved snapshot, including the change classes;
   - each hint rule fires on a positive case and stays quiet on a negative one.
2. **Git layer.** An integration test builds a temporary repo with a base commit and a
   feature commit, then checks the change set. An empty diff must show "no changes", never a
   green "all reviewed".
3. **Flow Lens.**
   - Run `python -I tools/check-flow-lens.py`, then `--only=embed` and `--only=standalone`;
     all must pass.
   - Run the existing offline check, `tools/check-offline.py`, so the public page still makes
     no unexpected requests.
4. **Build.** `./gradlew test buildPlugin verifyPlugin` must pass. Plugin Verifier checks
   2025.2 and the latest IntelliJ release.
5. **Manual end-to-end check.**
   - Run `./gradlew runIde`, open the demo repo, check out `feature/order-discount` and open
     Review Buddy.
   - Compare the counts with `git diff --stat master...feature/order-discount`.
   - Double-click diagram boxes; each should open the right method.
   - Walk a path and check the editor follows.
   - Move the caret into a changed method and check its box lights up.
   - Repeat on `github\full-stack-react-springboot` with a hand-made branch.
   - Falsifying check: count changed methods by hand from the diff and compare.
6. **Install.** Use "Install Plugin from Disk" with the zip from `build/distributions`.
   - On a work computer, ask first whether third-party plugins are allowed.
   - Never switch on Claude-API mode for code your employer or client doesn't allow to leave.
