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
- **Every frame is copied whole** (`FlowLensBrowser.WholeFrames`, phase 7i). Chromium names the rectangles that changed, and
  IntelliJ copies only those of the last frame before it paints. When frames come faster than paintings, older pieces stay on
  screen. The builder's `setOSRHandlerFactory` takes a wrapper round IntelliJ's own handler that reports the whole frame as changed.
  It is a Java proxy, because the handler's interfaces differ between versions.
- **One drawing at a time** (`FlowLensHost`, phase 7l). The page can't stop a drawing it has begun, so it gets the next one only when it says the last
  one is done (`DiagramBridge.DRAWN`), or after 30 seconds. Of those that came meanwhile only the newest is drawn. In the Diagram tab a chosen flow
  is drawn once the choice has rested for 0.2 seconds, so holding an arrow key draws the last flow only.
- **Small wheel steps are collected** (`WheelSteps`) before 2026.3: older versions drop or round the tiny steps of a touchpad pinch.
- **If JCEF isn't supported,** show the Mermaid text with Copy and "Open in browser" buttons.

## Architecture (Kotlin packages under `src/main/kotlin/.../reviewbuddy/`)

| Package | Responsibility | Key platform APIs |
|---|---|---|
| `diff` | Which commits are compared (`CompareScope`), the changed files and lines, a file's text at a commit, files changed outside the IDE | git4idea: `GitLineHandler`, `GitBinaryHandler` |
| `psi` | From changed lines to changed members (Added, Modified, Deleted, SignatureChanged, Mechanical), and from a member back to its code | `PsiFileFactory`, `ComparisonManager` |
| `changes` | The change map of a branch, its importance groups, and changes that are the same edit | none |
| `sql` | Statements of MyBatis mapper files as changed members, and which mapper method they belong to | `PsiTreeUtil` |
| `graph` | The engine: entry points, callers, callees, which version of a method runs, messages, conditions, flows, effort | `MethodReferencesSearch`, `OverridingMethodsSearch` |
| `diagram` | Flows and call sequences as Mermaid text, with colours, limits and a box id → code map | plain text |
| `testing` | Which tests reach a changed method, and which points of the change are worth a test | `MethodReferencesSearch` |
| `hints` | One small class for each risk rule, and the team's review guide as a checklist | PSI inspection |
| `dependencies` | Changed versions of libraries, BOMs, parents and plugins, and the modules that get them (Maven and Gradle) | none: the texts of the build files from git |
| `tour` | The steps of the tour, and the author's notes in `.reviewbuddy/tours/` | none |
| `review` | Which steps are ticked, saved for each branch with a fingerprint of the code | `PersistentStateComponent` |
| `settings` | What the branch is compared with, for each project | `PersistentStateComponent` |
| `ui` | The tool window and its eight tabs (a ninth, Table, when it is asked for), the Flow Lens host, the markers beside the code, the right-click actions | `ToolWindowFactory`, `JBCefBrowser`, `LineMarkerProvider` |

The add-on "Review Buddy AI" is a plugin and a Gradle module of its own (`ai/`, package `reviewbuddy.ai`): the question and its preview, the model
servers, the kept answers and the tools for agents. The main plugin knows nothing about it.

### One place for each question (phase 7l)

Phases 7a to 7k were built side by side. What was worked out twice now has one place. New code asks there and doesn't decide again.

| Question | The one place |
|---|---|
| Is this method an entry point? | `EntryPointDetector` |
| Which version of a method can this call run? | `CallTargets.runs` and `mayRun`, then `Receivers` for the object that comes along |
| Nothing calls this: what stands at the top of the way? | `CallGraphBuilder.topOf`, for the Flows tab and for "How work gets here" |
| Does a way come back to where it was? | `Receivers.canBeSame`: the same method on an object that can be the same one (phase 7m) |
| "Nothing calls it": is that known? | `NotRead`, asked by `CallGraphBuilder.unread` for the Flows tab and for "How work gets here" (phase 7m) |
| Which calls lead nowhere because something isn't there? | `UnknownCalls`, asked once for all flows by `FlowBuilder.build` (phase 7q) |
| How far do the walks go? | `GraphLimits`: 8 calls up, 2 down, 500 methods looked up for one method's tests or ways |
| What does a flow change, and where? | `FlowStep.visitAll`, `hasChange` and `changedKeys` |
| How many boxes side by side fit a sequence diagram? | `MermaidGenerator.MAX_PARTICIPANTS` |
| What is a class called at the top of a sequence diagram, one without a name too? | `MermaidGenerator.participantNames` (phase 7p); its key, `shop.Rules$@380`, is never shown |
| How does a tab with a tree look, open and unfold? | `ui/TreeTabs.kt` |
| A diagram, its status line and its text without a browser? | `ui/DiagramCards.kt`, for the Diagram and "Flow from here" tabs |
| What does a failed step of the comparison say and log? | `ReviewSteps.attempt` |

**"Is it a test?" has two answers on purpose.** For a changed file its path decides (`ImportanceGroups.isTestPath`), because the file may be gone
from the disk. For code in the project IntelliJ's build model decides (`ProjectCode.isTest`). They differ only for a test folder with an unusual
name, such as `src/functionalTest/`: its changes are listed as main code.

### What runs where, and when it ends (phase 7l)

- `BranchReviewModel` holds the one comparison of a project. `ReviewSteps` works it out in the background, a step at a time: changes, then flows
  and hints, caller counts, tests last. Each step can be cancelled, and a newer comparison replaces an older one.
- IntelliJ's own picture of the files may be old, so `FreshFiles` comes first: `reread` for the files between two commits when HEAD moved, `repository`
  at the first comparison and on Refresh, `indexMissing` before the first search. A refresh passes over folders IntelliJ hasn't loaded since it
  started, and a file it found by name alone is on its list but in no index. Without these, calls would be missing without a word.
- `FreshFiles` comes back only when the new code can be read. IntelliJ parses a changed file anew later, in the background: until then a search finds
  the new file and reads its old methods. And a refresh of IntelliJ's own at the same moment takes over the files `FreshFiles` marked, so it goes twice.
- Tabs only listen to the model. Code is read in read actions off the UI thread, and results come back to the UI thread.
- Tabs, timers and browsers belong to the tool window's content, the model and the markers to the project. `NothingStaysBehindTest` opens and closes
  the tabs, and then whole projects, 20 times each and looks for anything still held.

**Entry points.** The plugin treats these as entry points; the list can be changed in Settings:

- `@RequestMapping` and its variants (`@GetMapping`, `@PostMapping` and so on)
- JAX-RS verbs and `@Path` (`jakarta.ws.rs` and `javax.ws.rs`). A class without `@Path`, also above it, is only asked when a method of another class hands it out
  (`@Path("token") Object token()`), so its address begins with "…" (phase 7r)
- `@KafkaListener`, `@JmsListener` and `@RabbitListener`
- `@Scheduled` and `@EventListener`. A job's time is shown with its `timeUnit`, else in ms; a text such as `"PT5S"` or `"${poll.rate}"` stands as it is,
  because its unit is in it or in a setting (phase 7q)
- `main` methods
- since phase 7h: GraphQL, gRPC, WebSocket and RSocket messages, SQS, Pulsar, Spring Cloud Stream, Quartz, Spring Batch, start-up code
  (`CommandLineRunner`, `@PostConstruct` and the like), servlets, and listeners written as a class (`MessageListener`, `ApplicationListener`)
- since phase 8b: tools an AI calls (`@Tool`, `@McpTool`), actuator operations, RocketMQ, XXL-Job, Guava's `@Subscribe`, and aspects. Their names are
  common ones, so the import has to say whose they are (`isSurely`). An annotation of a team's own that carries a known one counts as that one
  (`EntryPointDetector.way`), with the values `@AliasFor` hands on. What Spring's own annotations carry isn't looked at: to Spring a
  `@KafkaListener` is a `@MessageMapping` too
- a method nothing in the project calls that overrides or implements a library's method, such as Kubernetes'
  `Reconciler.reconcile` (not Java's own, such as `Runnable.run`)

Tests are listed separately and are never treated as entry points.

A start-up method or a servlet's `doGet` may be called by the project's own code too. Such an entry point (`alsoCalled`) doesn't end the
walk up: its callers are followed as well, so that no request's flow is lost.

**One method, several addresses (phase 7o).** A request or a message comes in to an object, so the address is that of the class that runs the method, not of the one it is
written in. `EntryPoint.Inherited` keeps the addresses by class; `EntryPoint.on(objects)` leaves those a way can come from. `Receivers.running` says which classes run it.

**All of them (phase 7h).** `ProjectEntryPoints` asks the index which files use a known annotation, extend or implement a known type, or
have a `main`, and reads only those, each in a read action of its own. `EntryPointDetector` then decides, so the list and the flows agree.

**From a sender to its listener (phase 7c).** `MessageLinks` finds the calls that send to Kafka, RabbitMQ or JMS and the annotated listeners;
`MessageNames` reads the names. `CallGraphBuilder` treats such a pair as a step, marked "by message", up and down.

- A wrong link is worse than none: the kind of broker, its address where it is written, and the name must fit. Otherwise the reason is shown.
- The same configuration key without one certain value links only inside one application.
- A listener stays an entry point, and its senders are followed as well. Tests don't follow messages.
- AI and agents get the configuration's key, not its value.

**From an event to who hears it (phase 8a).** `EventLinks` does the same for `publishEvent`, by type instead of by name, with Spring's own rules. They were tried with Spring 5.3, 6.0, 6.1,
6.2 and 7.0: 48 events and some 50 listeners to each, many of them generic, some wrapped by hand. Brackets have to be the same, and count as forgotten in an object made with `new Changed<>(…)`. What a listener adds (after the commit, in another thread, only for some events) is `MessageName.how` and `Sent.conditions`.
A listener of every event gets no link: a step from each event to a logger says nothing.

**Transactions and threads (phase 8d).** Three things decide what changes on the way into a step, and each has one file:

- `Transactions`: what Spring does around a method, by its annotations and Spring's order of looking for them. It knows nothing about calls.
- `CallWay`: how a call gets there: on another object or the own one, and through whom (a thread, a template, a listener, somebody unknown).
- `Boundaries`: the two together with what was open before. It is pure: it asks nothing about the code, so the same rules serve the flows, the diagrams and Flow from here.

What isn't known says nothing. A function kept in a variable or given to the project's own code may run anywhere, so below it only "starts a transaction if none is open" is left.
`CallsInTransactions` then looks for calls to other services (`OutsideCalls`) on the flows. It reads a method's body only where a transaction is open and the branch changed something
on that way, so that old code gives no hints.

Both were compared with lists made by javac for seven public projects. All 3,738 methods with code that have a transaction were found, and all 268 calls on the own
object. For two the settings differed: the list had missed that the overridden method comes before the class.

The rules were tried with Spring 5.3, 6.2 and 7.0 and a database, 71 cases each. One was wrong before: after a commit the old transaction is still there, and a plain `@Transactional`
joins it (`Transaction.Open.OVER`). With JTA a new one would start; that isn't told apart. An event that is published then was tried the same way, in 7 places with 6 listeners
each: from inside a listener after the commit it doesn't reach a second one (`TOLD`), and a plain `@Transactional` between them makes no difference (`JOINED`).

**A method named by reflection (phase 8c).** `NamedMethods` looks for the name in quotes inside `getMethod` and its relatives, never elsewhere: `@PostMapping("copy")` says nothing about a
`copy()`. It never makes a step, since in 64 of 136 places in public projects nothing tells the class. It says so at a dead end, and as a hint when the method is deleted.

**Which version of a method runs (phase 7j).** `CallTargets.runs` and `mayRun` are the one rule for the walks up and down, "Flow from here",
"How work gets here", the tests and the caller counts. IntelliJ's reference search also reports calls of other versions, so its answer is
never taken as it is.

- What a call is made on decides: its type, that type's parents and children, and the types in angle brackets. What isn't sure counts.
- A version with code is left out when every class that can be meant has its own. An interface without a class in the project gets one from a
  library, so there it stays.
- Its answer is for any object. `Receivers` (phase 7k) then narrows it to the object that comes along the way.
- Where a walk starts, nothing has said which object it is. But `go()` doesn't run on a child that has a `go()` of its own and never calls
  `super.go()` (or Lombok writes that for it: `@EqualsAndHashCode(callSuper = true)`), so such classes are out from the first step on
  (`Receivers.running`, phase 7p). A child in Kotlin isn't read, so it stays when its file says `super` anywhere. When that leaves no class, `go()`
  is read as an object of its own class would run it. The same is asked of the class around an inner or anonymous one, and of the object that one was made on
  (`Receivers.above`, `maker`): up and down have to use the same classes.
- IntelliJ looks for the uses, children and versions of what is neither public nor private in the folders of its package only. A file may lie elsewhere
  than its `package` says, so all these searches go through `Searches`, which looks into such files too (phase 7p). Nearly always there is none.
- They read Java files only (`Searches.java`, phase 7r). IntelliJ goes through every file that has the word, and a use in XML or Kotlin was thrown away afterwards anyway.
  hapi-fhir keeps 396 MB of XML beside its code; there "How work gets here" of 189 methods took 2 h 19 min, now about 4 minutes.
  The name's ending decides, before IntelliJ is asked whether the file belongs to the project (`Searches.java`): IntelliJ's own scope for a file type
  tries patterns on every name, and that was a fortieth of the work on flowable.
- A `super()` nobody writes runs the parent's constructor without values. When there is none in reach, it runs the one that takes any number of them,
  `Parent(String... names)` (`CallTargets.parentsConstructor`, phase 7p).
- The `close()` a `try (…)` ends with follows the same rule: it is made on the resource's own type. Its file may name neither the class nor its
  parent (`try (var w = open())`, `try (pool.kept)`, or `try (C one = …)` in a `Keeper<C extends Closeable>`), so `TryBlocks` (phase 7p) knows the
  files with a `try (…)` and reads those once whose text has such a one. A resource kept as a library's type, `try (Closeable back = action::run)`,
  closes nothing we know of, going up as well as down (phase 7q).
- `CallTargets.callsOf` gives the walks up and the number of callers (`CallerCounter`) the same places: the calls, and what runs the method though nobody
  writes a call, such as the end of a `try (…)`, a record's pattern or an unwritten `super()`. An `import static` is none (phase 7p).
- Something held as `A & B`, or a `T extends A & B`, is each of them at once (phase 7p). javac and IntelliJ put one type in their place, which lets in
  classes that can't be there. `CallTargets.everyType` and `Receivers.allOf` keep all of them, and `isAll` asks a class for each. When no class of the
  project is all of them, the object comes from elsewhere and only the version written there counts.
- A lambda is an object of the interface it is written for, so it keeps that one's `default` methods, but none of an interface below it (phase 7p).
- **A version counts when a class objects are made from has it** (phase 7o, `CallTargets.canHave`): that class has to be what the call is made on, its own
  brackets have to fit, and the version has to be the one it runs. The brackets of the abstract class that has the code say nothing: `Base<T>` fits all.
  An abstract class in the middle whose children all have their own version never runs its own; one that nobody extends counts only when nothing
  else can be there (phase 7p, before the join `keptByAChild`).
- **Brackets are compared exactly** (`typesFit`, `exact`): Java lets nobody keep a `Callback<Sub>` as a `Callback<Base>`. Only a cast, or main code that writes the type
  without brackets somewhere (`isKeptLoosely`), makes the wider comparison count. Brackets inside brackets are compared too.
- **Bounds count** (phase 7o, `CallTargets.boundsFit`): `? extends User`, `? super Admin` and a type parameter `T extends Item` say what they can be. A `Builder<Order>` is no
  `ItemBuilder<T extends Item>`. Two upper bounds can meet when one extends the other or one is an interface. Of `<T, J extends T>` only
  T's own bounds count, for T is no class. An array is below `Object`, `Serializable` and `Cloneable` alone. What stands in the brackets of a bound is compared exactly
  (`isBelow`, repair 35): no `Handler<List<Host>>` is a `Handler<? super List<Order>>`, and no `Page<Order>` a `? extends Page<Big>`.
- **The brackets of one object go along the way** (phase 7o, `OwnBrackets`, kept in `Receivers.Self.brackets`): the class `Machine<V>` doesn't say which `Listener<V>` it calls, the
  caller's `Machine<Order>` does. Going down V is what the caller writes; going up from a listener of orders only a machine of orders is let through. Nothing is known when main code
  uses the class without brackets, with a cast, or as `Machine<?>`; a `Machine<? extends Order>` tells listeners of orders and of what extends them (`OwnBrackets.put` leaves V as it
  is where that would turn the bound round). Only parameters that change which method runs are kept, so that the walks don't get more objects than they need. V counts where it stands
  deeper too, as in `Listener<List<V>>` or `Listener<V[]>` (`OwnBrackets.meant`), and `new Machine<Order>(…)` says what V is like a variable of that type does.
- **Limits with V in them** (phase 7o, repair 34): where a field `Listener<? super V> one` is used, Java gives it a type of its own ("captured"), and IntelliJ's own substitution puts nothing in for the V
  of that one. `Receivers.asWritten` writes it back as it stands in the code before anything is filled in; every new use of an expression's type has to go through it. Going up, a limit
  counts as well: a listener of `X extends Master` is in no machine of workers, and "an Order or wider" is handed on to the next object (`OwnBrackets.needed`). `(first ? one : other).changed(x)` between
  two such fields has the type `Listener<?>` in Java itself, so every listener is offered there.
- **What is only half known counts** (phase 7o, repair 35, `OwnBrackets.said`): a `Machine<List<T>>` is a machine of some list also when nobody knows the T, so its V is a `List<?>`. And a limit that can't be
  filled in is asked the other way round: a `Base<? extends Order>` keeps the T of its `Handler<? super T>`, but what a handler of hosts would need, a T that is a host, contradicts it
  (`needed`, `agree`), as it contradicts the limit the class itself has, `Base<T extends Item>` (`isPossible`). Both directions ask the same questions.
  What a method calls on its own `<L extends Listener<V>> L one`, or on the `J extends Listener<V>` of its class, is a `Listener<V>` with the object's V.
- **One of several is still something** (phase 7o, repair 36, `OwnBrackets.oneOf`): when a UserKeeper and an OrderKeeper inherit `Keeper.save` and a HostKeeper has its own, a
  page whose code calls `Keeper.save` is one of users or of orders. `Self.brackets` keeps the list, so that a page of hosts isn't among the callers; of more than 20 it keeps what
  they have in common, usually nothing, and all callers are offered. Two limits are compared with their brackets: nothing is a `Crate<Order>` and a `Crate<Host>` (`canMeet`).
- **Two types with brackets are compared as the class above both sees them** (phase 7o, repair 37, `OwnBrackets.inBrackets`): with `class Sheet<A> extends Page<Host>`, a handler of `Sheet<Order>`
  that is held as a `Handler<? extends Page<V>>` says that V is a Host. What is below a `Page<V>` and below a `Page<Order>` is a page of orders; of what is only above two types nothing follows.
- **A library makes objects of the type that is held, not of a sister of it** (phase 7o, repair 38, `Receivers.madeOutside`): when `UserService` extends a `NamedService<R extends Named>` with its
  `UserRepository`, the `R` in there is a UserRepository or one below it, and no OrderRepository.
- **A `?` inside another type counts as anything** (`Handler<Box<?>>` is offered a handler of `Box<Order>`): `OwnBrackets.said` writes "not known" the same way, so the two can't be told apart, and a stricter rule
  could take right steps away.
- **What the code itself makes is known** (phase 7o, repairs 40 to 42, `NewObjects`): after `Resource it = new DhcpResource()`, `it.configure()` configures no other
  resource. A local variable counts, and a field that is final or private, without an annotation (a library may read it) and without a Lombok annotation on its class that writes a
  setter or a second constructor. So does what a method nobody can replace returns, when every `return` is a new object. A lambda has no class; its interface stands for it.
  One value from elsewhere, and every class of the declared type counts again. Values handed over by a parameter, or returned by a method a child could replace, aren't followed.
  Its brackets count too: a `Task it = new Machine<Order>()` is a machine of orders, though `Task` doesn't say so (`OwnBrackets.of`, `made`). An empty `<>` says nothing.
  `new Job().start()` and `Op.ADD.run()` name their object themselves. A variable that got an enum's constant doesn't: a library can set another one (`NewObjects.addNamed`).
- **What the code has asked is known** (phase 7o, repair 43, `AskedTypes`): inside `if (one instanceof Order)`, `one.id()` is an order's `id`, and in the `else`, or behind
  `if (one instanceof Order) return;`, it is no order's. Read from the text around the call: `if`, `? :`, `&&`, `||`, `!`, the condition of a `while` or `for`, and an earlier `if` of the same
  block whose branch leaves it (`Conditions.leaves`), but not past a `case`, which can be jumped to. Only for a local variable or a parameter, and only when it gets no other value between the
  question and the call, or in a loop that only the call is in. A field, or what a method returns, can be another object the next time: nothing is concluded. When no class of the project is
  left, the object comes from elsewhere, so of the project only the called method itself can run, as for an `A & B` that no class is (phase 7q, `CallTargets.comesFromElsewhere`; until then
  every class counted, and a step stood below "unless url instanceof NullUrl" that led to `NullUrl`). Not read: a `switch` over types, `x.getClass() == Order.class`, and patterns that ask for parts of a record.
- **The object around goes along too** (phase 7o, `Receivers.Self.around`): code of an inner, a local or an anonymous class calls methods of the class around it, on the object it was
  made on. When `Base.start` runs `new Worker().go()` and `Worker.go` calls `Base.work()`, a start on class A leads to `A.work` alone. An inner object made elsewhere, or kept in a
  field and called later, can belong to any object of the class around: then all of them count, as before. Going up, the class around can be further out than the one the
  object is made in, because an inner class may extend an inner class of that one (repair 39, `Receivers.above`).
- **What is asked for every object or every step is kept** (phase 7o): going up, what a call is made on is the same for each object that can run what it calls (`Receivers.onAny`), and where the lines of a
  file begin is the same for each step in it (`Lines`). Worked out anew each time, the first took a third of the time of flowable's flows and the second a fifth of cloudstack's. Whoever adds a question to
  `Receivers` measures the flows of both against the version before, in the same turn.
- **What a library declares and the project replaces** (phase 7o): `CallTargets.librarySuperMethods` going up and `Receivers.belowLibrary` going down lead from
  `orders.save(o)` to `OrderServiceImpl.save`, though `save` is declared by a library's `IService`. Only calls on a type of the project; what `Object` declares isn't followed.
  A `T extends Comparable<T>` is a type of the project only where the class around fills T with one, and a version in a `final` class or a record has callers like any other.
- **`catch (A | B e)`** (phase 7o, `Receivers.caught`): `e` is one of these two or a child of theirs, not whatever extends what both have in common.
  A parent's version counts only when a class that can be there keeps it.
- **The body of an enum constant, or of an anonymous class in a static field** (`enclosingCode`, phases 7o and 7p): its methods are steps by themselves. They run when they are
  called; loading the class only makes the object. Their fields still belong to the loading. A lambda there has no method to name, so the walk ends with "a function in static
  code" (`CallerWalk.kept`). In test code such an anonymous class still counts as the code around it, so that the test is found.
- An interface's method without code takes the calls of its only implementation, because the two are one thing to read (phase 4i-3).

**An error in one file** (phase 7o) ends the comparison of that file only: `ChangeMapBuilder.build` lists it as "not compared" (`FileReview.failed`), and the Overview names it
under "Not read".

**One key, two members.** Two overloads whose parameter types have the same short name get the types as they are written in their keys (phase 7o). A member's key has no path, so a class moved to another module is Added and Deleted under the same key. `byKey` lets the
one that is there now win, and `FlowMap.itemByKey` finds a step's row by it.

**Limits are said.** Callers beyond 8 calls (`FlowMap.farther`), also the senders of a listener that stands at the limit (phase 7l), methods 2 levels below a change that call more (`FlowText.deeper`) and arrows
Mermaid has no room for (`MermaidGenerator.fitting`) are counted on the screen. More than 10 same-edit groups are summed up in the effort's
working, because the whole list filled the Flows tab.

**What isn't read is said (phase 7m).** `NotRead` looks in the index of words for the places where a call may be that nobody follows: Kotlin,
Groovy and Scala files, Java files with syntax errors, Java's own types. The index leaves out files outside the source folders (a module that isn't
imported), so `NotRead` reads the words of those itself, once. So "nothing in the code calls it" is only said when it is known. It is
asked only for a method no way leads to. What a call hands over isn't followed: `FlowMap.guessed` counts the entry points that reach a change only
through a call that can run any of 20 or more classes (`Condition.classes`).

**Calls that IntelliJ can't follow are counted, with their cause (phase 7q).** A call whose method, constructor or class IntelliJ can't find is no step, up or
down. `UnknownCalls` looks at every call in the methods of the flows and in the changed methods on no flow, each once. For one that isn't found it goes back from the call to
what it is called on, to its variables and their types, and last to what it is handed, until it comes to a class that isn't known, or to a method that
Lombok writes. Only then a cause is named; else the line says that it can't be told, and where the first such call is. It names a class, never "the project isn't
imported". Checked on fourteen public pull requests, most of them without their generated code: nine have the line, for 1,939 calls. For 1,919 of them it names 193 classes, and none of
these is in the project's Java code or in a library that was loaded: they are made by a build (protobuf, JPA's metamodel, ANTLR), belong to a library that wasn't there, or are written in
Scala. For the other 20 it says that it can't tell. A call IntelliJ guesses, because only one method has that name, counts as followed.
An annotation's or a type's name in a file that isn't open stands in a small file of its own, so its imports are read from the annotation's file.

**Hundreds of versions of one method (phase 7m).** For a `Command.execute` with 550 versions, `CallTargets.references` looks up the calls of that name
once, groups them by the method they mean, and asks IntelliJ's own rule once for each group. `Receivers` keeps which classes fit a type, and `callersUp` and
`WayFinder` keep each step they have walked down. What a call is made on is asked again for every object a way up comes from; `Receivers.onAny` keeps
it for each call, by the class around it and with or without test code. Whether code is test code is asked for every version of a method, and is worked out
from its path; `ProjectCode.isTest` keeps it for each file until one moves or the project's folders change. Each way through a call asks again which
versions it runs; where there are 20 or more, `CallTargets.runs` keeps them for the call (phase 7p).

**A method twice on one way (phase 7m).** Every walk ends where it comes back to a method, unless the two objects have no class in common: a process
engine's `init` that calls `build()` of a case engine runs the same inherited `build` again, on another object. The rule is
`Receivers.canBeSame`, for Flows, "Flow from here" and `WayFinder` alike.

On a way to an entry point the object is known from both ends (`EntryPath.onThisWay`, phase 7n). A scheduled `build()` can run on every engine, but on this
way it goes on to the outer engine's `init`, so it is the outer engine's. Without that the inner engine's `build` looked like a circle and was left out. The
conditions on the arrows still use `EntryPath.objects`: the entry point itself doesn't say which engine it runs on.

**Code that may not run has a condition (phase 7p).** `Conditions.around` says of every place in the code when it runs. Three places had been
forgotten: what a `case` asks (`when paid(o)`) runs only for the case's type, a record is taken apart only when the `instanceof` or the `case` fits, and
an `assert` runs only with `-ea`. `CallSequence` draws the same as blocks. Whether a `case` can go on into the next one (`leaves`) follows
JLS 14.22: a `try` whose parts all leave, `synchronized`, `while (true)` and an inner `switch` count too.

**A call that is only noted down (phase 7p).** `methodOn(OrderApi.class).find(id)` looks like a call, to javac too. But Spring hands out an object
that writes down which method was named, for a link, and runs nothing. `CallTargets.isOnlyNoted` leaves such calls out, down and up. It knows Spring's
three methods that hand out such an object, by their full names; no other library in our projects does this in main code. A `User::getName` can also be
only a name: MyBatis-Plus, MyBatis-Flex and tk.mybatis read the column from it (`namesAColumn`, by the type of the parameter). MyBatis-Plus's
`SimpleQuery` does call what it gets, so there it stays a step. Such a library has to read Java's `SerializedLambda`; of the 4,591 library jars of our
twelve projects only MyBatis-Plus makes a name of it.

**A call that can mean several methods (phase 7p).** In a project nobody has built, the classes a build generates are missing, and `map(order)` fits every
`map` with one parameter. IntelliJ then resolves the call to nothing, but its search for uses reports it for each of them, or for none when the
types of the parameters are missing too. It is no step, down or up, and a method or constructor left without callers says where such a call stands
(`CallTargets.unclearCalls`, which looks for the name itself, once for each name). A call with another number of values isn't meant.

**What a reason claims (phase 7p).** "Nothing in the code calls X", "nothing in the code creates X", "only tests call X" and "all calls of X are on
objects of other classes" are claims like any step, so each one was compared with javac's list. A constructor nobody uses only says "nothing in the code
creates Range" when no other constructor of the class is used and no class extends it (`CallGraphBuilder.topOf`); "not meant to be created" needs all of them
to be private. Where a class has several methods called X, a reason has the types with it (`inFull`).

**What a method is called (phase 7p).** The change map, the flows, the marks in the editor and the ticks all know a method by `JavaMembers.methodKey`:
its class, its name and the simple names of its parameters' types. A mapper class often has `map(Order)` twice, for two classes named Order in two
packages: 124 such pairs in six of our twelve projects. Both had one key, so a change of the second showed the flow of the first. Now the types of such
a pair, and only of a pair, stand in full. One version of a file can have the pair and the other only one of the two, so versions are compared by
`JavaMembers.pairingKeys`, which looks at both.

**What counts as a change (phase 7p).** IntelliJ's tree gives a `//` comment to the member below it, and the comma after an enum's constant to the
enum. Taken as they are, a deleted field makes the next one "Modified", and a new constant the enum. So `ChangedSymbolMapper.standing` finds the
comments that only stayed where they were, and `JavaMembers` leaves the separators out.

**A flow has an upper size (phase 7p).** The tree shows a method on each way that leads to it. Where nearly all the code is new, each layer
multiplies the steps: 80 methods had 2.8 million and took 226 MB, and a chain of 4,000 calls ended in a crash. Up to 100,000 steps
(`GraphLimits.flowSteps`; the largest flow of a real pull request so far has 28,095) nothing is left out. After that `FlowBuilder.Trees` brings what a method
calls only the first time it is in that flow, so that each call can still be found. When all flows together have a million steps, that starts
at 1,000 in each, so a small flow is always whole; at two million a call isn't shown even the first time. The ways up to the changes always
stay. `FlowText.deeper` says it.

**Test our own checks against Java's rules (phase 7p).** The lists made by javac say who calls whom, but the program that writes them had some of the
plugin's own rules in it: conditions, separators, the names of test annotations. There both had the same fault, and no comparison could show it. Such
rules are checked with small examples written from the Java Language Specification: `UnusualCodeTest` holds them. After that, random small programs
that javac accepts were asked about on both sides; three more rules about flows turned out wrong, and one about switched-off tests
(`TestFinderTest`).

The third way needs no list at all: the plugin is compared with itself. What "Flow from here" shows going down has to agree with what "How work gets
here" shows going up, for thousands of methods, changed or not. A step that only one of the two knows is a fault in one of them, or a limit that has to
be written down. That is how the calls that only write an address were found: javac's list had counted them as calls since phase 7j.

**Blind spots, shown in the UI rather than hidden.** Reflection, Spring AOP, events published
by name and XML wiring can't be traced through code. Where a chain breaks for one of these
reasons, the plugin labels it "may be called dynamically".

## What the reviewer sees (tool window "Review Buddy")

1. **Overview.**
   - Two sections that open and close, "Summary" and "Changed files" (phase 7f); which are open is remembered for the project.
   - Summary: branch and base, with counts of changed files, methods and entry points, as short labelled rows. Closed, it still
     shows its most important numbers in one line.
   - The effort score.
   - The changed files in importance groups (Core / API / Config / Tests / Mechanical), each file once, with its change, lines and
     number of changed methods. Until phase 7f a walkthrough table above them listed the same files a second time.
   - Suggested reading order.
   - "Classes changed with no test changed".
2. **Flows.**
   - A tree of entry point → steps → changed methods.
   - Double-click a step to open it; a diff action shows it against base.
   - Reviewed ticks with progress.
   - Goes on from a sender to its listeners, "by message"; a send without a link says why (phase 7c). So for an application's own events, "by event" (phase 8a).
   - Only ways that can happen (phase 7e): `CallTargets` answers for Flows, "How work gets here" and "What to test" which implementations
     a call can mean, by the class it is made on and its type arguments.
   - A way can be impossible although each of its steps is right. So every walk takes along which classes the object can be (`Receivers`, phase
     7k), up and down. Where nothing in the code tells, all versions stay and the screen says "one of these runs".
   - "None found" is only said as a fact when the search was complete (`FlowText.notSure`, phase 7k).
   - Files of a repository are data nobody checked. Reading names and configuration has budgets (`MessageNames`, `YamlKeys`): over them
     the name counts as unknown, so a made-up file can't freeze or crash the IDE (phase 7e).
3. **Diagram:** Flow Lens embedded, with two-way sync between the diagram and the editor
   (caret ↔ box, walk ↔ editor).
4. **Hints.**
   - Risk findings, each with a jump link.
   - The team guide checklist.
   - Starter rules:
     - public signature changed, with its caller count;
     - public method or class deleted. The hint names the module and the file it was in, also when git takes that file for a renamed one (`Hint.basePath`, phase 7r);
     - `@Transactional` added, removed or self-invoked (by name and number of values: the rules read text, so "may call" where that fits two methods);
     - a call to another service while a transaction is open (phase 8d), found on the flows;
     - a deleted method that a call by reflection still names (phase 8c);
     - repository/query method changed;
     - new outbound call (RestTemplate, WebClient, Feign);
     - Kafka listener or topic changed;
     - Flyway or Liquibase migration changed, with the tables it is about (phase 8e);
     - empty `catch`;
     - new config key;
     - changed dependency version (phase 6c).
   - A class that moved to another package with its file is Deleted and Added in the change map, because its full name is another one. The rules that say
     something is new compare it with what it was (`ChangedText.compared`, phase 7r). The hint about the deleted class stays: code with the old name breaks.
5. **What to test** (phase 7a).
   - For each flow, the changed methods no test reaches, first, and for the others the nearest tests.
   - Points worth a test, from fixed rules over the old and the new code: a new branch, limit, exception, `catch` or `case`, a changed query.
   - Says "no test found that reaches it", never "not tested". Requests to a URL, reflection and other repositories aren't seen,
     and the tab says so. A way through a mock doesn't count.
   - Which tests really run the method (phase 7r):

     | In the test | Counts? |
     |---|---|
     | `mock(X.class)`, `@Mock`, `mockStatic`, an object made under `mockConstruction`, what a mock with `RETURNS_DEEP_STUBS` gives | No |
     | A call inside `when(…)` or `given(…)`, and the `close()` of a mock at the end of a `try (…)` | No |
     | `X::open` on objects the test has mocks of | No |
     | A spy, or a mock with `CALLS_REAL_METHODS` | Yes |
     | A mock that a helper of the test class makes | Only against the tests that call this helper |
     | A test whose module doesn't have the changed class, or a class on the way (`TestFinder.ClassPath`) | No. What no module has counts as there |

     The modules are those of the build's import, with every scope. Flows and "How work gets here" don't ask for them: a library's code does run in the application that uses it.
   - Worked out last, so that it never delays the other tabs.
6. **Tour.** Next and Prev walk the changes in reading order, opening each diff and showing
   any notes the author left.
7. **Editor.**
   - A gutter marker on each changed method, for example
     "changed · 7 callers · in POST /orders".
   - "Flow from here" on any method. Since phase 7g as a sequence diagram or a flowchart, with every way that leads to the method as a
     list ("How work gets here"); the way picked is drawn in front of the method.
   - Flowcharts, here and in the Diagram tab, say on the arrow when a call runs (phase 7d), in the sequence diagram's words. `Conditions`
     reads them from the call upwards; both diagrams take their wording from it. The whole text shows on hover, in a box of our own
     (`DiagramBridge.TIPS_SCRIPT`), so Flow Lens itself is unchanged.
8. **Entry points** (phase 7h). Every place in the project's main code where work comes in, by kind, without a branch.
   - Looked for in the background when the tab is opened, never before.
   - Filter, open, "Flow from here", Copy as Text; what the branch shown changes or reaches is marked.
   - Beans and exception handlers are closed at first. The header says what can't be seen.
9. **Table** (phase 8e). Every place in the main code that uses one table of the database.
   - Asked for with a right-click ("Who Uses This Table"; on a migration's hint one line for each of its tables) or typed. The tab isn't there before the first question.
   - Writes, reads, and what goes through the entity; what the branch changes is marked. Says "found in the code", never "nobody uses it".
   - From the text only: IntelliJ's index of words gives the files, each is read once. No connection to a database.
10. **AI summary (off by default).** An "Explain this flow" button.
   - Sends only that flow's changed methods and their diff, and shows a preview of what will
     be sent first. Since phase 6d also the unchanged methods between two changed ones, unless switched off.
   - What comes from the repository stands between two marks, as data (phase 6d).
   - Warns before a text that seems to hold a secret is sent (phase 6d).
   - Says when the text has characters nobody can see (final checks of phase 6).
   - Keeps the last 50 finished answers on this computer, outside the repository (phase 6d).
   - Default provider: LM Studio at `http://127.0.0.1:1234/v1`.
   - Claude API is opt-in, with its key kept in PasswordSafe.

### Only a part of the branch (phase 7b)

"Compare with" also offers what isn't committed yet and one commit. The comparison is the same one with two other sides
(`CompareScope`), so every tab follows without code of its own:

| Shown | Left side | Right side | Ticks saved under |
|---|---|---|---|
| Whole branch | where the branch left its base | the last commit | the branch |
| Not committed yet | the last commit | the files on disk (`BranchDiff.WORKING_TREE`) | the branch, "(not committed)" |
| One commit | its first parent, or nothing | the commit | the branch and the commit's full hash |

IntelliJ's code model knows only the files on disk. For an older commit:

- What is read from text (changes, lines, hints, points worth a test, diffs) is read from the commit, so it is right.
- Flows are walked in today's code, and `CodeAtCommit` asks for each call whether the commit had it: both methods were there, and
  the caller's code is the same or called something of that name. An entry point counts only if its annotations were the same.
  A flow can therefore be missing, also when a call of the commit is gone today. The tab says both, and how many calls weren't followed.
- Callers and tests are today's, and the line on top of every tab says so.
- The editor opens only when the file is as it was in the commit. Else the commit's diff opens, with both sides from git.

## Phases

This is the first plan, of 18 Dec 2026.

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

**ReviewBuddy:**

- `build.gradle.kts`, `gradle.properties`, `settings.gradle.kts`
- `src/main/resources/META-INF/plugin.xml`
- What changed: `diff/BranchDiffService.kt`, `psi/ChangedSymbolMapper.kt`, `changes/ChangeMap.kt`
- Flows: `graph/CallGraphBuilder.kt` (also `CallTargets`), `graph/Receivers.kt`, `graph/Searches.kt`, `graph/EntryPointDetector.kt`, `graph/FlowBuilder.kt`
- "Flow from here": `graph/CallSequence.kt`, `graph/WayFinder.kt`, `diagram/FlowFromHere.kt`
- Diagrams: `diagram/MermaidGenerator.kt`, `diagram/DiagramBridge.kt`, `ui/FlowLensHost.kt`, `ui/FlowLensBrowser.kt`
- The rest: `testing/TestFinder.kt`, `hints/rules/*.kt`, `tour/Tour.kt`
- The window: `ui/BranchReviewModel.kt`, `ui/ReviewSteps.kt`, `ui/ReviewBuddyToolWindowFactory.kt`, one `ui/*Panel.kt` for each tab
- `ai/`: the add-on
- `src/main/resources/web/flow-lens.html` (vendored)
- `scripts/sync-flow-lens.ps1`, `scripts/make-demo-repo.ps1`
- `src/springStubs/`: the small Spring stand-ins the tests compile against; the tests write their Java code themselves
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
