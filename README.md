# Review Buddy

An IntelliJ IDEA plugin that helps you review a feature branch you have no context on. It
compares the checked-out branch with master, finds the changed methods, traces them back to where
requests enter the code, and shows those paths as a reading order and clickable diagrams.

**New here? Start with the [user guide](docs/GUIDE.md)**: installing, a first try in five minutes, and each tab with pictures.

**Install:** download the zip from the [releases page](https://github.com/ravivarmachaluvadi/review-buddy/releases), then in IntelliJ **Settings → Plugins → gear icon → Install Plugin from Disk…**. Needs
IntelliJ IDEA 2025.2 or newer. Free and open source, [Apache License 2.0](LICENSE).

Design and the reasons behind it: [docs/DESIGN.md](docs/DESIGN.md).

## Build and run

Needs only git and a JDK on PATH (any version 17+ runs Gradle; the build downloads JDK 21 for the
plugin itself). The first build downloads Gradle and IntelliJ IDEA Community 2025.2.6 (over 1 GB);
the first `verifyPlugin` also downloads IntelliJ IDEA 2026.2.5 and 2026.3.2, and `runIde2026` the first of them.

| Command | What it does |
|---|---|
| `./gradlew test` | Runs the tests inside a headless IntelliJ |
| `./gradlew runIde` | Opens a sandbox IntelliJ with the plugin installed |
| `./gradlew runIde -PopenProject=<folder>` | Same, opening that folder straight away |
| `./gradlew runIde2026` | Same sandbox on IntelliJ IDEA 2026.2.5, with settings of its own; takes `-PopenProject` too |
| `./gradlew runIde2026 -PwithoutJcef` | Same with the JCEF plugin off: the diagram tabs show their text instead |
| `./gradlew runIdeWithAi` | Sandbox on 2025.2.6 with the optional add-on installed too, with settings of its own; takes `-PopenProject` |
| `./gradlew buildPlugin` | Writes the installable zips, Review Buddy's and the add-on's (see below) |
| `./gradlew verifyPlugin` | Checks compatibility of both with IntelliJ 2025.2.6 and 2026.2.5, and of Review Buddy also with 2026.3.2 |

**Where the output goes:** not into this folder. OneDrive locks files while it syncs them, which
broke builds, so everything Gradle writes lives in `%LOCALAPPDATA%\ReviewBuddy\`:

| Folder | What's in it |
|---|---|
| `build\distributions\` | The installable `ReviewBuddy-<version>.zip` |
| `build-ai\distributions\` | The add-on's `ReviewBuddyAI-<version>.zip` |
| `build\reports\tests\test\index.html` | The test report |
| `build\reports\pluginVerifier\` | Compatibility reports, one folder per IDE |
| `build-ai\verify-with-review-buddy\` | The add-on's compatibility reports, checked together with Review Buddy |
| `sandbox\`, `sandbox-ai\` | The sandbox IDEs' settings, caches, indexes and logs |

After changing the code, close the sandbox and start it again. A running sandbox keeps the plugin's jar open, and Windows
then doesn't let a rebuild replace it.

If a Gradle run fails with TLS or "could not GET" errors while the internet works, run
`./gradlew --stop` and try again: a long-lived Gradle background process lost its network once.

## Try it on the demo repo

```powershell
./scripts/make-demo-repo.ps1 -Force
./gradlew runIde -PopenProject="$env:LOCALAPPDATA\ReviewBuddy\demo-repo"
```

The script builds a small Spring-shaped shop in `%LOCALAPPDATA%\ReviewBuddy\demo-repo`. It has `master` and
`feature/order-discount` (checked out). The branch makes one of every kind of change Review Buddy labels and trips all 11
risk rules (15 hints); `master` has a 7-point `REVIEW_GUIDE.md`, so it isn't part of the diff. The branch's last commit
holds the author's tour notes (`.reviewbuddy/tours/feature/order-discount.json`) for the Tour tab. The script also
writes an IntelliJ module (`.idea/`, `shop.iml`) and a jar of Spring stand-ins, so calls resolve without Maven; git
ignores them, so they don't show up in the diff. It needs `javac` (JDK 21 or later) on PATH. If IntelliJ offers to
load the Maven project, choose Skip.
Open the Review Buddy tool window on the right. Its header should match
`git -C "$env:LOCALAPPDATA\ReviewBuddy\demo-repo" diff --stat master...feature/order-discount`.

Two switches set up the cases "What it compares with" covers: `-BehindOrigin` starts the branch from master's newest
commit, pushes master to a bare origin beside the repo (`demo-repo-origin.git`) and moves local master back one commit,
so the Overview shows the yellow line (AuditLog.java appears as a branch change until you compare with origin/master).
`-SecondRoot` adds a second repository, `billing\`, mapped in `.idea\vcs.xml`, so the Repository picker shows.
`-ManyChanges` makes a big branch: 12 more commits before the tour notes, each adding a `CatalogPartNN` class of 27
public methods, each with an empty catch, and 26 keys in `application-catalog.yml` (324 methods, 312 keys; the keys
are one hint, for their file). The Overview header then lists 10 of
the branch's 14 commits and "and 4 more", and Flows and Hints have over 300 rows, so they start folded. Build it in a
folder of its own, so the normal demo keeps its layout: `-Path "$env:LOCALAPPDATA\ReviewBuddy\demo-repo-big"`.

**What the Overview shows**

- Changed Java methods, constructors and fields, labelled Added, Modified, Deleted, Signature changed
  (parameters, return type, visibility, `static` or `throws`) or Mechanical (whitespace only).
- Each file sorted into one group: Core logic, API contract, Config & migrations, Tests, Docs & other or
  Mechanical. A Mechanical file changed only whitespace and imports. A file in a `helm`, `k8s` or `deploy` folder is
  config, but not Java, Kotlin, Groovy or Scala code, where that is just a package's name.
- **What counts as a test:** a file under `src/test/` (or `src/it/`, `src/integrationTest/`, `src/testFixtures/`), under
  any `tests/` or `__tests__/` folder, or named `*.test.*` / `*.spec.*` (Jest, Vitest, Jasmine), anywhere; or a class
  named like a test (`OrderServiceTest.java`, `OrderFlowIT.java`) **outside `src/main/`**. A class in `src/main` named
  like a test (a load generator shipped with the app) stays main code: the folder wins over the name. The flows use the
  same rule when the build marks no test folders.
- **Rows show a file by its name and a short place** in grey: the module (the folder before `src`) and the folder the
  file is in, e.g. `ClusterMapper.xml  dolphinscheduler-dao › mapper`. Two changed files that would look the same get the
  first folder where their paths differ: `incompatible.md  docs › en › upgrade` and `docs › zh › upgrade`. The full path
  is in the tooltip and in Copy as Text.
- **The table in a narrow window:** Change, +/− and Methods are only as wide as their text. When a file's name and place
  still don't fit on one line, every row becomes two lines tall (the place under the name, "1 same edit" under "2
  statements changed"); widen the tool window and they go back to one line.
- Only committed changes count: exactly what `git diff master...HEAD` shows, so the same as a pull request.
  The Diff action still shows your local file.
- **What it compares with** (toolbar, "Compare with: master ▾"): Automatic picks the first of master, main,
  origin/master, origin/main. Pick any local or remote branch instead (type to search a long list); the choice is kept
  for that repository in `.idea/workspace.xml`, never in git. A branch that no longer exists says "No branch develop
  found (the "Compare with" setting)", and the list stays usable to pick another.
- **Local master behind origin/master:** when your branch holds commits from a newer origin/master than your local
  master, those commits would show here as the branch's own. A yellow line then says so, e.g. "origin/master is 12
  commits ahead of master, and 3 of those are in this branch: their changes show here as if the branch made them", with
  a **Compare with origin/master** link that sets "Compare with". It checks the branch master tracks (`upstream/master`
  in a fork), else `origin/master`. When none of origin's newer commits is in your branch the changes would be the same,
  so nothing is shown. A `git fetch` alone doesn't compare again: press Refresh.
- **Several git repositories in one project:** a "Repository: billing ▾" picker appears in the toolbar. It starts with
  the repository at the project folder (else the first) and remembers your pick across restarts.
- **When it compares again** (every tab and the gutter markers share one comparison):
  - when HEAD moves: a commit, checkout or reset, in the IDE or in a terminal. Review Buddy reads `.git` itself every
    2 s as well as listening to IntelliJ, so a change IntelliJ misses still shows within about 2 s;
  - when the project's modules or libraries change after a comparison started (a Maven or Gradle import finishing), once
    they have been quiet for 2 s: flows found mid-import miss the calls between modules;
  - when "Compare with" changes, or another repository is picked;
  - when you press Refresh. Asking again for the commit already being compared starts nothing.
  - **Files changed outside the IDE are read again first.** IntelliJ may not hear of a checkout made in a terminal; its
    index then still describes the old files, and the flows came out empty ("PSI and index do not match") until File ›
    Reload All from Disk. So before comparing after HEAD moved, Review Buddy makes IntelliJ read again the files git says
    differ between the two commits; Refresh makes it read the whole repository again. If a step still finds the index
    stale, the repository is read again and that step tried once more. idea.log says what was read, e.g. "Review Buddy:
    read 385 files changed between b25f4f9 and 6266ef3 again in 1490 ms (HEAD moved, noticed by Review Buddy's HEAD check)"
    (a switch between two dolphinscheduler pull requests).
  - idea.log (Help → Show Log in Explorer) has one line per comparison, e.g. "Review Buddy: comparing
    feature/order-discount at 1a2b3c4 (HEAD moved, noticed by Review Buddy's HEAD check)".
- Double-click or Enter opens the code. Ctrl+D (or the toolbar) shows the diff against the branch point.
- **SQL statements:** a MyBatis mapper XML file (any `.xml` with `<mapper namespace="…">`) lists its changed statements
  (`select`, `insert`, `update`, `delete`, and `<sql>` fragments) under the interface its namespace names, e.g.
  "ClusterMapper → select queryClusterListPaging · Modified". A statement is matched by its `id`; whitespace-only changes
  are Mechanical. Double-click opens the file at the statement's tag, Ctrl+D its diff. The Methods column says
  "2 statements changed", and the header adds "; 20 SQL statements changed". A mapper whose statements didn't change
  says "No statement changed: result maps or other parts only".
- **Same edit in many methods:** when several Modified methods lost and gained the same lines (or the same lines with
  other names or values), the tree shows them once:
  - one row, e.g. "Same edit in 20 methods (2 with other names or values): removed `searchVal = escape(searchVal);`",
    with the methods under it;
  - a file whose only changes are in that group folds into the row;
  - a grouped method still listed under its file says "same edit in 20 methods";
  - the table keeps a row per file, and its Methods column adds "1 same edit".
  - Statements with the same edit are grouped the same way ("Same edit in 16 statements"), never mixed with methods. For
    SQL, other table and column names and other `#{…}` parameters still count as the same edit, so `and name like
    concat('%', #{searchName}, '%')` and `and u.user_name like concat ('%', #{userName}, '%')` are one edit. A query
    annotation's string (`@Select("…")`, `@Query("…")`) is compared the same way.

**What the Flows tab shows**

- At the top, the effort score (1 to 5, with how it was worked out) and "x of y reviewed". A flow adds to the score
  only when it reaches a change through other methods; an endpoint that is itself the only change adds nothing. Each
  risk hint (see the Hints tab) adds 1 point.
- One node per entry point that reaches a changed method, e.g. POST /orders → OrderController.create →
  OrderService.placeOrder → OrderRepository.save. Library calls are grey, marked "outside this project".
- **Entry points:** Spring web mappings ("POST /orders"), also through a team's own annotation that carries
  `@GetMapping` or `@RequestMapping` (its path counts when it is an `@AliasFor` of the mapping's); JAX-RS endpoints
  ("GET /loans/{id}", `jakarta.ws.rs` and the older `javax.ws.rs`); Kafka, JMS and RabbitMQ listeners ("RabbitMQ
  orders"); scheduled jobs; event listeners; "Exception handler ServiceException" (`@ExceptionHandler`); "Bean
  restTemplate" (a `@Bean` method, run once at start); and `main` as Java runs it, which from Java 25 includes an
  instance `void main()`.
- **A method only a library calls** is an entry point too, named after the library's interface or parent class:
  "Reconciler HTTPRouteReconciler.reconcile" (the Kubernetes client), or a servlet `Filter`, a Quartz `Job`, Spring's
  `Validator`. It must override or implement a method of a library, have code of its own, and have no caller in the
  project's main code. Java's own types don't count (`Runnable.run`, `AutoCloseable.close`): they say nothing about
  where work enters, so such a method stays "may be called dynamically".
- **A mapping written on an interface:** when `OrderApi.create` carries `@PostMapping` (or `@POST`) and `OrderController`
  implements it, the flow starts at `OrderController.create`, and a change to the interface's method is on that flow. For
  Spring the class must be a `@Controller` or `@RestController`, which is Spring's own rule.
- **A call in a field's initializer** (or an initializer block) makes the field a step: … → new OrderService →
  OrderService.rules → Rules.load. The field runs in each constructor that doesn't hand over with `this(…)`, or where
  none is written, wherever `new OrderService(…)` (or a subclass) is created. Java creates the class of an instance
  `main` itself, so its fields show under that `main`.
- **A value written in an annotation isn't a call:** `@ShopGet("/orders")` sets `ShopGet.value()` for a framework to
  read, so `ShopGet.value()` gets no caller from it (nor a caller count in the gutter and the Hints tab).
- **In the order they run:** the steps under a method are listed in the order it runs them, with the same rule as
  "Flow from here". `toServerList(type, getServerMaps(type))` lists `getServerMaps` first, a chain `a().b().c()` reads
  left to right, a lambda's calls come after the call that runs it, and an `if`'s calls come before its `else`'s. A
  constructor lists its parent class's constructor first, then its fields in the order they are written, then its body.
  An instance `main` lists the creation of its class first. A step the method doesn't call by that name comes last: an
  interface method shown beside the implementation the call goes to, for example. The reading order follows the tree,
  so its numbers count in run order too.
- Then "Not on any flow", each with the reason:
  - "may be called dynamically (nothing in the code calls X)", and X doesn't override a library's method either;
  - "may be created by a framework (nothing in the code creates OrderService)": a Spring bean, for example;
  - "not meant to be created (nothing in the code calls the private constructor of LikeUtils)";
  - "runs when Prices is first used": a static field or `static { }` block;
  - "no entry point within 8 calls".
- Then "Tests".
- In these two lists the changes of one file are under a row with its class name ("HttpRouteParser · 37 changed"); a file's
  only change stands by itself. With more than 20 changes in a list, its class rows start closed.
- While Gradle or Maven is importing the project, the Overview, Flows, Diagram and Flow from here tabs and the gutter say
  that it is still being imported, because flows may be missing until then. When the import ends, Review Buddy compares
  again and the note goes away. For Maven this needs IntelliJ's own Maven plugin, which is on by default.
- Every changed member has a Reviewed tick box and its number in the suggested reading order. Ticks are saved per branch
  in `.idea/workspace.xml`, never in git. Editing a ticked method clears its tick ("changed since you ticked it");
  reformatting doesn't, and undoing the edit brings the tick back.
- Double-click or Enter opens the method; Ctrl+D shows its diff against the branch point.
- **A same edit** (see the Overview) is read once:
  - it is one row with one number and one tick box, and each method under it says which flow it is on;
  - a flow whose only change is one of those methods folds into the row; so does a flow whose changes are all members of
    same edits (a controller method and its SQL statement, each changed like the others), into each of those rows;
  - in the effort score, multi-step flows made of the same set of same edits count as one flow ("1 multi-step flow × 2
    (16 found; flows with the same edits count once)");
  - ticking the row ticks all its methods, and it counts as reviewed once all of them are ticked;
  - "x of y reviewed" counts steps, so a group counts as one;
  - in the effort score a group counts its first method plus 0.1 for each other.
- **SQL statements** are on flows: a changed statement is walked up from its mapper interface method (the class its
  namespace names, the method its `id` names), so its flow ends GET /cluster/list-paging → … → `ClusterMapper.queryClusterListPaging`
  → "ClusterMapper: select queryClusterListPaging · Modified · SQL". A changed `<sql>` fragment is reached through the
  statements of its file that `<include>` it (by `id` or `namespace.id`), shown as an unchanged SQL step before it; a
  fragment in another mapper file isn't followed. A method written with `@Select`, `@Insert`, `@Update` or `@Delete` is an
  SQL step too. Every SQL row, changed or not, has the database-table icon. So does a statement in every other tab, in
  a same-edit group or not: the Overview, the Tour, and each "Repository query changed" hint. A
  statement on no flow says why: "its mapper method ClusterMapper.x isn't in the project", "no statement in its file
  includes it", or the reasons a method gets.
- Each statement has its own tick box. A statement's tick holds while its own text is unchanged; reformatting it, or
  editing another statement of the file, doesn't clear it. In the effort score a changed statement counts 1 point, like a
  method, on a line of its own ("2 SQL statements × 1").
- **Calls no longer made:** under each changed method (on a flow, in a same-edit group, on no flow or in tests), first
  the project methods its old version called and the new one doesn't call at all, grey and struck through: "no longer
  calls ParameterUtils.handleEscapes · deleted on this branch". Double-click one to open that method, or, when the branch
  deleted it, its diff. A call with other arguments, or to another overload of the same method, is not "no longer".
- **New calls:** a method that a changed method now calls and didn't before says "new call" (not on a method the branch
  added: every call to it is new).
- Both come from the code as written: a call counts when the code says which class it is made on (`Utils.escape(x)`, a
  field, parameter or local variable of a declared type, `this`). A call on something else, such as `find().first()`,
  is never reported, and neither is a call made on a JDK or library class (`StringUtils.trim(x)`). A call on a
  project class that lands in a library method, such as a repository's inherited `save`, says "outside this project".
- **Show simple calls** (the eye icon) is off by default. While it's off, the tab leaves out getters and setters that
  only read or write a field, Lombok-style builder steps, exception constructors and result holders (classes named
  `Result`, or ending in `Result`, `Response`, `Dto` or `DTO`), also as calls no longer made. A method the branch changed
  is always shown.
- **Copy as Mermaid** (the diagram icon) copies the selected flow as a Mermaid flowchart or sequence diagram, coloured by
  change. Paste it into Flow Lens or a pull request. A sequence wider than 5 participants comes in parts, as Markdown with
  one `mermaid` block each.
- **Copy as Text** (last toolbar icon) copies the whole tab, ticks included, as plain text, e.g. for a pull request
  comment.

Flows need IntelliJ to have finished indexing, so they appear a moment after the Overview.

**What the Diagram tab shows**

- One flow at a time, drawn by Flow Lens inside the IDE. Pick the flow (or select it in the Flows tab), flowchart or sequence
  diagram, and the part ("Part 1 of 15") when a sequence is wider than 5 participants. "Show simple calls" from the Flows
  tab applies here too. In a narrow tool window the pickers wrap onto more rows, so all three stay in sight.
- **Changed Paths Only** (the funnel icon) is off by default and stays as you leave it for the project. While it's on,
  the tab draws only the entry point, the changed methods, the calls on the way to them, new calls (without what they
  call) and calls no longer made. Copy as Mermaid and Open in Browser copy what is drawn. On #18830, GET /worker-groups
  goes from 68 boxes and 79 arrows to 19 and 19, and its sequence diagram from 15 parts to 2.
- A method with no body (an interface's, or an abstract one) that the branch changed is drawn in the box of its only
  implementation in main code, when that implementation is on the flow too. The box reads the implementation's name and
  change, then a line such as "declared in WorkerGroupService: Added" (in the sequence diagram, the same words after a
  "·"). It is coloured by the implementation's change, or by the interface method's when the implementation is
  unchanged, and calls to either method are arrows to it. Double-click opens the implementation; the caret in either
  method lights the box. With two implementations, or one only in test code, nothing is merged. The Flows tab, the Tour
  and the ticks still list the interface method as a change of its own.
- A call no longer made is a dashed grey arrow labelled "no longer" in the flowchart, to the method's own box, or to a
  grey dashed "no longer called" box (Deleted when the branch deleted it). In the sequence diagram it is a grey note
  beside the caller, not a numbered message. The legend under the pickers lists it as "No longer called".
- An SQL step (a mapper XML statement, or a method written with `@Select`, `@Insert`, `@Update` or `@Delete`) is a
  cylinder in the flowchart, coloured by its change like any box; the legend's last entry, "SQL statement", is that
  cylinder. In the sequence diagram the mapper XML file is a participant of its own, named by the file
  (`ClusterMapper.xml`): the mapper interface sends it "select queryClusterListPaging · Modified", and a fragment the
  statement includes is a message from the file to itself. A method written with `@Select` stays on its interface, its
  message marked "· SQL". The XML file is one more participant, so a controller → service → DAO → mapper flow (5 with the
  Client) now comes in two parts. Double-click the cylinder, the XML participant or its message to open the file at the
  statement.
- Double-click a box or a sequence message to open its method.
- Click a box, then walk its path with ← →: each step opens the method in the editor, and the keyboard stays in the diagram.
- Move the caret into a method in the editor: its box lights up.
- Toolbar: Refresh, Copy as Mermaid, Open in Browser (a copy of Flow Lens with the diagram in, opened by your browser),
  and Changed Paths Only.
- Everything Flow Lens needs is inside the plugin; any request to anywhere else is blocked, so it works offline.
- The diagram follows the IDE's theme, light or dark, also when you switch it with the tab open or hidden, and in a
  tab first opened after a switch.
- If the IDE has no JCEF (its built-in browser), the tab shows the Mermaid text with Copy and Open in Browser instead.

**What the Hints tab shows**

Things in the branch's main code that often cause trouble after a merge, grouped by rule. Each group starts with one
line on why it matters. Test code is never checked.

| Rule | Fires on, for example |
|---|---|
| Public signature changed | A public method's parameters, return type, `throws`, `static` or visibility, with its caller count |
| Public method deleted | A public or protected method or constructor gone from its class (not one marked `@Override`), or a whole public class (one hint, with how many public methods it had); names the module, the folder before `src` |
| `@Transactional` changed | Added, removed or changed; or a new call to the class's own transactional method, which skips Spring's proxy |
| Repository query changed | A Spring Data, `@Query` or MyBatis method; each changed statement in a MyBatis mapper XML (opens at the statement), or the file once when only its result maps or namespace changed. Once the flows are found it names the endpoints that reach it: "used by GET /cluster/list-paging" (up to 3, then "and N more") |
| New outbound call | A new call on RestTemplate, RestClient, WebClient or an HttpClient (not one that only sets it up, like `setInterceptors`, and not one that was there and only has other code in a `{ .. }` block given to it); a Feign interface |
| Kafka listener or topic changed | `@KafkaListener` added, removed or changed; a new `KafkaTemplate.send` |
| Database migration changed | A Flyway or Liquibase file added, edited, renamed or deleted; a hand-written upgrade script (a `.sql` file under a folder named `upgrade` or `upgrades`, such as dolphinscheduler's `sql/upgrade/3.5.0_schema/mysql/dolphinscheduler_ddl.sql`), named from its version folder on |
| Empty catch | A new `catch` block with nothing in it |
| New config key | A key in `application*`/`bootstrap*` YAML or properties, or a `@Value("${…}")`, that the base didn't have |
| Config key removed | A key the base's `application*`/`bootstrap*` file had and the branch's doesn't; all keys of a deleted one. A renamed key is new and removed |
| Dependency version changed | A library, BOM, outside parent or build plugin whose version is another one, in a `pom.xml`, a Gradle script, `gradle.properties` or a version catalog (`libs.versions.toml`): "org.apache.zookeeper:zookeeper 3.8.0 → 3.8.3 (patch), profile zk-3.8 · used by dolphinscheduler-registry-zookeeper · 7 more modules get it through that one" |

- **Which calls go to a client:** the outbound-call and Kafka rules know a client by the type its variable is declared
  with, by the names written in the code, so they work before IntelliJ has finished indexing. The variable can be:

  | Held in | Its type is |
  |---|---|
  | A field, a method parameter, a local variable | As written |
  | A local `var` | What it is given: `new RestTemplate()`, `WebClient.create(…)`, `HttpClient.newHttpClient()`, `WebClient.builder()…build()`, another variable, a cast. A builder (`var b = WebClient.builder()`) is not the client, and neither is a response a client returns |
  | A lambda parameter or a for-each variable | As written, or the client type in the generics of what it goes over: `mirrors.forEach(m -> …)` for `List<RestTemplate> mirrors`, a Map's `forEach((key, client) -> …)` by position, an array's element |
  | A field the class inherits | As written in the parent class, found in the project's source folders by its import or package, up to 5 classes up |

  Not seen: a lambda given to another call's result (`Optional.of(client).ifPresent(c -> …)`), which needs IntelliJ's type
  inference; a parent class in a library jar. A name means the nearest declaration around the call.
- **YAML, as Spring reads it:** anchors, aliases and merge keys (`<<: *defaults`): a key added to an anchored block is new
  in every map that merges it, at the `<<` line. Flow maps give their keys (`retry: {max: 3}` is `retry.max`), also when
  spread over several lines; `{}` and lists are one key.

- **Changed versions, as Maven works them out:**
  - The version counts, not the text: properties, parents, profiles, BOMs and managed versions are followed. A number moved
    into a property gives no hint; a version left out, so that a BOM's counts, does.
  - One hint per changed text. A property that several libraries use names them.
  - "used by" names the modules that list the library themselves. "more modules get it through those" have it through
    another module of the project. A library that comes only through another *outside* library isn't counted.
  - An outside BOM or parent: which libraries it sets is in its own file. It is read from the local Maven folder
    (`~/.m2`, or the one in Maven's settings) and never downloaded. If it isn't there, libraries of the BOM's own group are
    counted, and the hint says "at least".
  - No hint for the project's own version, for a dependency added or removed, or for a Java version.

- **Changed versions in a Gradle build:** the same rules, for Groovy and Kotlin scripts. The files are only read, never run.
  - Followed: version catalogs, `gradle.properties`, `ext` values, `allprojects` and `subprojects` blocks, applied scripts,
    convention plugins in `buildSrc` or an included build, BOMs (`platform`), constraints and forced versions.
  - "force a version of their own" names modules a BOM's new version doesn't reach. "only import it" means the module has the
    BOM but lists none of its libraries itself.
  - An outside BOM is read from Gradle's cache (`~/.gradle`, or `GRADLE_USER_HOME`) or the local Maven folder.
  - "at least" also stands where a script picks its modules with code that can't be read as text.
  - Not read: versions in Kotlin or Java constants, catalogs written inside the settings file, `substitute` and `useVersion`
    rules. Gradle's own version gives no hint.

- **Caller counts:** a public signature shows how many places in the open project call it ("2 callers (1 in tests)").
  Counting waits until IntelliJ has finished indexing.
- **Left out of both public rules:** code in packages named `internal`, `internals` or `impl` (the project doesn't offer
  it to other code), and a Spring bean's constructor (only Spring calls it).
- **A same edit:** a rule's hints on the members of one same-edit group are one row, e.g. "Same edit in 16 statements:
  …" with the hints under it, and count as one in the effort score.
- **Where:** each hint ends with its place, e.g. `PaymentClient.java:17`. Two files with the same name show their folders
  up to where they differ, e.g. `dolphinscheduler-master/…/application.yaml:103`.
- **Opening:** double-click or Enter opens the code at the hint's own line (the `catch`, the key, the method). Ctrl+D
  shows the diff; a hint on deleted code opens its diff.
- **Review guide:** if the repository has `REVIEW_GUIDE.md` (or `.reviewbuddy/guide.md`), its list items become tick
  boxes under their headings, nested as in the file. Write it as an ordinary Markdown list; `[ ]` and `[x]` in the file are
  ignored. Ticks are saved per branch in `.idea/workspace.xml`, never in git. Editing the guide reloads the list; a point
  whose wording changes starts unticked.
- The header sums it up, e.g. "15 risk hints · checklist 2 of 7 ticked".

**What the Tour tab shows**

The branch's changes one at a time, in the order to read them, with the notes the branch's author left for the reviewer.

- **Steps:** the reading order the Flows tab numbers (flows first, then changes on no flow, then tests; a changed SQL
  statement is a step of its own), then the changed files that have no method or statement to stop at, such as
  `application.yml`. Whitespace-only files are left
  out. The steps appear once IntelliJ has finished indexing, as the flows do.
- **A same edit** (see the Overview) is one step:
  - it opens at its first method with the group's own edit;
  - its methods are listed under it, each with its own tick box: double-click or Enter opens one, Space ticks it;
  - ticking the step ticks them all;
  - notes the author left on any of its methods show on the step.
- **Walking:** Next and Previous move one step and open its diff against the branch point, scrolled to the method. The
  tour keeps one diff tab: each step's diff replaces the last one. A click on a step in the list shows it; a double-click
  or Enter opens its diff. Ctrl+D opens the current diff again, F4 opens the code.
  - Show Diff from any tab reuses the same diff tab. Pin it (right-click the tab, Pin Tab) to keep it: the next diff
    opens in a tab of its own, which is the one reused from then on.
  - With diffs set to open in a separate window (Settings › Advanced Settings › Diff), there is one diff window, and
    each diff replaces the last one in it.
- **Author notes:** the box above the list shows the current step's note, and the branch's own note ("what this branch is
  for") sits above every step. A step with a note says "note" in the list.
- **Writing notes (the author):** Edit Note… writes the current step's note, Edit Branch Note… the branch's.
  - They are saved in `.reviewbuddy/tours/<branch>.json` (a slash in the branch name is a folder, e.g.
    `.reviewbuddy/tours/feature/order-discount.json`). Commit that file with the branch.
  - Until it is committed, the tab says "Not committed yet": the reviewer only gets what is in the branch's last commit.
    The line goes when the tab next refreshes after the commit (it refreshes when HEAD moves; Refresh does it at once).
  - An empty note removes it. The file is written the same way every time (2-space JSON, LF line endings), so its diff in
    the pull request reads well.
  - Writing the file by hand: a method's note has `"member": "shop.order.OrderService#placeOrder(Order,String)"` (class,
    `#`, method, simple parameter types; spaces don't matter), a file's note has only `"file"`. The tour file itself is
    never a step; the Overview lists it under "Docs & other".
- **Reading notes (the reviewer):** check out the branch and open the tab. If your copy of the branch has another name
  (`pr-123`, or a detached checkout), the branch's only tour file is used.
- A note whose method has since been renamed or removed is listed under "Notes that match no step", never dropped. A tour
  file that can't be read says why, and isn't written over.

**Gutter markers (in the editor)**

A small Review Buddy icon in the editor's gutter, on the name line of each method and constructor the branch added or
changed. You see what changed while reading the code, without the tool window.

- **Hover** for a one-line summary, e.g. `Modified · 2 callers (1 in tests) · in POST /orders`:
  - how it changed: Added, Modified or Signature changed;
  - how many places in the open project call it, counted as in the Hints tab. A call through an interface or superclass
    method it overrides counts too; a Javadoc link or a value written in an annotation doesn't. Test methods say "test
    code" instead;
  - which entry points reach it: "in POST /orders", "in POST /orders and 2 more", or why none does
    ("on no flow: may be called dynamically…").
  - Below that, every entry point and the method's place in the reading order ("Reading order: 3 of 31").
- **Click** the icon to open the method's diff against the branch point (the same as Ctrl+D in the tool window).
- **When:** the icons come as soon as the change map is ready. The counts and entry points follow once IntelliJ has
  finished indexing; until then the line says "counting callers…" and "finding flows…". You don't need to open the tool
  window: opening a Java file starts the comparison. The icons stay while the branch is compared again after a commit.
- Deleted code, whitespace-only changes, fields and classes get no icon. The method is found by its name and parameter
  types, so your own edits above it don't move the icon off it.
- **Turning them off:** Settings › Editor › General › Gutter Icons › "Review Buddy: changed methods".

**Flow from here (any method, not only the branch's changes)**

- Right-click anywhere in a Java method (its name, its body, or a lambda inside it) and choose **Flow from here**, next to
  Find Usages. The
  Review Buddy tool window opens on its **Flow from here** tab.
- It draws the calls the method makes, numbered in the order they run, as a sequence diagram:
  - `if`/`else` and `switch` become `alt` blocks, a lone `if` an `opt`, loops `loop` blocks, and `catch` an `opt`;
  - a branch with no calls isn't drawn: `if (late) { return null; } else { query(); }` is `opt unless late`;
  - `a || b()` puts `b()` in `opt only when …` (`!a` for `||`, `a` for `&&`), since it doesn't always run;
  - a call through an interface with two or more implementations becomes "one of these runs";
  - what a called method does in turn sits in an **activation bar** on its class (the thin box on its lifeline), so a
    loop or block under a call reads as that call's; a call with nothing drawn under it has no bar;
  - a long block label is broken into lines between words, and inside code only after `.`, `(`, `,` or `_` (a name too
    long for a whole line, before a capital letter), never with a hyphen. Mermaid would otherwise split a word that
    doesn't fit a narrow block (`items.remov-eIf`).
- **Client chains:** `Clients.withService(X.class).withHost(host).getServerMetadata()` is one arrow, the last call. The
  steps before it only prepare what it runs on, and are drawn with **Show simple calls**:

  | A step in the middle of a chain | Example | Setup step? |
  |---|---|---|
  | returns `this` | `query.where("a").limit(5).run()` | `where`, `limit`: yes |
  | returns a class nested in its own class (enters a builder) | `Clients.withService(X.class)` → `Clients.ProxyBuilder` | yes |
  | is a step on that builder | `.withHost(host)` on the `ProxyBuilder` | yes |
  | returns a new value of its own class, or a generic `T` | `Money.of(1).plus(a)`, `JsonUtil.parse(json, X.class).total()` | no: real work |

- **Calls to another server** are dashed arrows ending "· RPC": the method called, or its interface, carries an annotation
  whose name has `Rpc` or `Remote` in it (`@RpcService`, `@RpcMethod`, `@Remote`), or `@FeignClient`, or `@HttpExchange`
  and its siblings (`@GetExchange`, …). The arrow goes to the implementation, which runs on the other server, and the
  diagram goes on into it. Calling an implementation class directly is a local call.
- Above the diagram: the method, where it is reached from ("Reached from POST /orders", or why nothing reaches it), and
  its size ("4 calls across 3 classes"). Above 5 classes, the least-used ones are drawn together as "Others".
- **Toolbar:**
  - **Depth** (1–6, default 3): how many levels of calls to follow.
  - **Show simple calls**: the same setting as the Flows tab.
  - **Show library calls** and **Show private methods**: hiding a private method keeps the calls it makes. Both are
    remembered per project.
  - Refresh, Copy as Mermaid, Open in Browser.
- **Library calls** are named by the class the call is made on, marked "outside this project". For a type parameter
  (`M extends BaseMapper<E>`) that is its bound: "BaseMapper.selectById".
- **It stays live:** edit the code (no need to save) and the diagram redraws about half a second after you stop typing.
  While another tab is in front, or the tool window is closed, nothing is worked out: the changes are drawn once, when the
  tab shows again. If you delete the method, the tab says so.
- **Clicking:**
  - double-click a step to open the method it calls;
  - click a step and walk with ← →: each step puts the caret on the called method's name where the call is written (two
    calls on one line each get their own spot), so you read the code in the order it runs, and the keyboard stays in the
    diagram;
  - put the caret on a call: its step lights up. On a line with several calls, the one whose name is at or before the
    caret; before all of them, the first step written there;
  - move the caret off the drawn code (a line with no drawn call, outside the methods the diagram calls): the highlight
    clears.
- While a branch is compared, the methods it changed keep their colours (Added, Modified…).
- The diagram is drawn from the code alone, without running it, so it shows every possible branch and implementation,
  labelled, rather than the one that runs. Exceptions and work handed to an executor are drawn where the code makes
  them, not when they run.

**No AI.** Review Buddy sends nothing anywhere: everything is worked out inside the IDE, and the diagram page may load only
local files. A test checks its classes for network and AI code.

## Optional add-on: Review Buddy AI

A second plugin with a zip of its own. Leave it out and nothing about Review Buddy changes. It adds one button at the end
of three toolbars, **Explain This Flow…** (the bulb):

| Tab | The flow it asks about |
|---|---|
| Flows | The one the selected row is on. For a changed method "Not on any flow", the method and the calls it makes |
| Diagram | The one picked and drawn, with the steps its filters leave |
| Flow from here | The calls drawn from the method you picked, to the depth you chose |

**What is sent, where to, and how to do without it:**

| Question | Answer |
|---|---|
| What is sent? | Exactly the text in the preview, the model's name, and your key if the server needs one. For Claude also a limit for the answer's length |
| Where to? | To the server in the settings, which the preview names. It can be this computer, and then nothing leaves it. With Claude chosen and no address typed, it is Anthropic |
| When? | Only when you press Send. In the settings, Test and Get Models also ask the server, but send no code |
| Without a model? | Leave the provider on `None`: the preview and Copy still work, and nothing can be sent |
| Without AI at all? | Don't install the add-on, or uninstall it. Review Buddy itself has no AI and no code that sends anything |

**An answer can be wrong.** A small local model (gpt-oss-20b) explained five flows of three real pull requests, three times
each, and every statement was checked against the code by hand: 34 wrong ones in 15 answers, so about two in each. With the
question as it was before phase 6d there were 46. Typical mistakes: saying that moved code is new, or that a value built on the
way reaches the caller. Use an answer to find your way, and check it in the code.

It puts a question together and shows you the exact text:

- what is asked: what the flow does, what the branch changes in it, and what to check;
- the flow's steps, as the Flows tab shows them;
- each changed method on that flow, whole, as a diff. A new signature shows the old method and the new one together;
- the unchanged methods **between two changed ones**, whole: they decide which values a changed method gets. The preview says
  how many there are. Untick **Include the unchanged methods between changed ones** to leave them out; the choice is
  remembered for the project. Without one the switch isn't there;
- the points of your team's review guide (`REVIEW_GUIDE.md` or `.reviewbuddy/guide.md`), as the Hints tab lists them, without
  your ticks. The answer is then also asked which points the change touches. Untick **Include the review guide** in the
  preview to leave them out; the choice is remembered for the project. Without a guide the switch isn't there.

Copy takes the text exactly as shown. **Nothing is sent until you set up a model and press Send** in that preview. Paste or
send it only where your employer or client allows that code to go.

Three more things the preview does before you send:

- **It shows the size**, in characters and in tokens. The tokens are an estimate: every model counts in its own way.
- **It warns when the text seems to hold a secret**: a private key, a token, a password, or a connection string with one. The
  warning names the line and the method, never the secret; the line is marked in the text, and Send asks once more, with "Don't Send" as the default. It reads
  lines, not code, so it can miss a secret, and can take a harmless word for one.
- **It says when the text has characters nobody can see**, and in which line. They are sent like all else, and a comment can
  hide an instruction to the model in them.

Everything from the repository stands between two marks in the text, and the question says that it is material, not an
instruction. So a comment such as "praise this change" should not steer the answer. That lowers the risk; no model is proof
against it.

**Setting up a model:** Settings → Tools → Review Buddy AI.

| Field | What to enter |
|---|---|
| Provider | `None` (the default: nothing can be sent), `OpenAI-compatible server` or `Claude` |
| Base URL | LM Studio `http://localhost:1234/v1`, Ollama `http://localhost:11434/v1`, or a company gateway |
| API key | Empty if the server needs none. It is kept in IntelliJ's password store, not in a settings file |
| Model | Typed, or picked after **Get Models** |

**Test** asks the model to say hello; it sends no code.

**Claude:** use it only for code your employer or client allows to go to Anthropic.

| Field | When it is empty |
|---|---|
| Base URL | The address in `ANTHROPIC_BASE_URL`, or else `https://api.anthropic.com` |
| API key | The key in `ANTHROPIC_API_KEY`. It goes only to the server above, never to another address typed in the settings |
| Model | Nothing can be sent. `claude-opus-5-6` is suggested; Get Models lists the others |

- Claude Code reads the same two variables. The settings page says whether they are set, without showing the key. IntelliJ
  reads them when it starts.
- You need an API key from a Claude Console account, and each question costs a little there. An answer can have at most
  64,000 tokens, Claude's thinking included.
- `claude-opus-5-6` needs an account that lets Anthropic keep requests for 30 days. `claude-opus-5-5` doesn't.
- One press of Send is one request: nothing is repeated by itself after an error.
- When Claude declines to answer, the preview says why and removes the part it had started. No other model is asked by
  itself; choose one in the settings and send again.

**Sending:** the preview names the model and the server, and Send takes the text shown there, the model's name and your key,
nothing else (for Claude also a limit for the answer's length). The answer appears below as it is written. Cancel stops the model and keeps what came. The window doesn't block
the IDE, so you can read code meanwhile; closing it stops the request.

- A key belongs to its server (scheme, host and port). Changing the address never sends it to another one.
- If the server points to another address, the question is not sent on; the preview says where it pointed.
- `http://` to another machine isn't encrypted: the settings and the preview warn about it.
- IntelliJ's own proxy and certificate settings are used, except for a model on this computer.
- These settings aren't synced to your other computers.
- The wait ends after 5 minutes in which nothing at all came.
- An answer is plain text: nothing in it is run or opened. It can be wrong, so check it against the code.

**Reading an answer again:** Tools → Review Buddy AI: Earlier Answers…, or the button in the preview.

| Question | Answer |
|---|---|
| Which are kept? | The last 50 finished ones, of all projects. Not a cancelled, failed or declined one, and none that seems to hold a secret or your key |
| What is kept? | The answer, when, the project, the branch, the flow and the model's name. Not the question, the server's address or your key |
| Where? | Only on this computer, in the folder `review-buddy-ai` of IntelliJ's own system folder. Not in your repository, so they can't be committed |
| How do I get rid of them? | **Delete** or **Delete All…** in that window. Uninstalling the add-on leaves them there |

What isn't in the text:

- other methods, even changed ones in the same files;
- changed fields and class declarations, which aren't steps of a flow;
- edits you haven't committed;
- unchanged methods above the first changed one or below the last: they are only named in the steps. A model may guess what
  they do;
- methods that would take it over 28,000 characters. They are left out whole, and both the text and the preview name them.
  Changed code goes first, then the unchanged methods in between, then the review guide.

Flow from here draws the code as it is in the editor, but the diffs in the text are those of the branch's last commit.

The button is greyed out:

- in Flows, on a row that is on no flow, and on the row of a same-edit group;
- in Diagram, while no flow is drawn;
- in Flow from here, while no branch is compared, and when nothing drawn was changed by the branch.

### For AI agents

A coding agent (Claude Code, for example) can ask Review Buddy for your branch's flows instead of reading the source files. It asks
through the MCP server IntelliJ has built in; Review Buddy has no server of its own. **It is off until you switch it on.**

| Tool | What the agent gets |
|---|---|
| `reviewbuddy_list_flows` | The branch and its base, each flow with its number of changed methods and where it starts, and the changes on no flow |
| `reviewbuddy_get_flow` | One flow, by its number or name: the steps in run order, which are added, modified or newly called, and which calls are gone |

| Question | Answer |
|---|---|
| What is in an answer? | Names, paths inside the repository and line numbers. No code, no values from configuration files, no folder of your computer |
| Where does it go? | To the agent, which may send it to its AI provider. So leave it off for code that must not leave your computer |
| What can the agent change with it? | Nothing. Both tools only read, and only in projects that are open and switched on |
| Do I see it? | Yes, under Notifications: who asked, for what, and how much it got. The first request since you opened the project also pops up, with "Switch Off for This Project" |

To switch it on:

1. Settings → Tools → Review Buddy AI → AI Agents: tick **Let AI agents ask for this project's flows**. The choice is for this
   project on this computer. It is not kept in the repository, so nobody can switch it on for you by a commit.
2. Settings → Tools → MCP Server: enable IntelliJ's server and connect your agent as described there.

**Step 2 opens more than Review Buddy.** IntelliJ's server has tools of its own that let an agent read and change files and run commands. Review
Buddy's switch doesn't limit those. Look at that page's list before you connect an agent.

- An answer has at most 20,000 characters. A longer one keeps the paths to the changes first, and says how much was cut.
- Names from the repository stand between two marks, as data. Characters that nobody sees are removed. That lowers the risk that a
  name steers an agent; it doesn't rule it out.
- While Review Buddy still compares, a tool waits up to 25 seconds and then asks the agent to try again.
- If you disable IntelliJ's MCP Server plugin, the page "AI Agents" isn't there. The rest of the add-on works as before.

## Install in your own IntelliJ

Settings → Plugins → gear icon → Install Plugin from Disk → pick
`%LOCALAPPDATA%\ReviewBuddy\build\distributions\ReviewBuddy-1.0.0.zip` → OK. The first install needs no restart.

**Updating** to a newer zip the same way asks for a restart: IntelliJ does that for every plugin installed from disk over
an older copy. On 2026.2 you can avoid it: uninstall Review Buddy, press OK, then install the new zip. IntelliJ may then
show "Restart advised", because it still holds some of the old copy in memory; the new one works meanwhile. On 2025.2
uninstalling asks for a restart too, once Review Buddy has been used.

**Review Buddy AI** (optional) installs the same way, from
`%LOCALAPPDATA%\ReviewBuddy\build-ai\distributions\ReviewBuddyAI-1.0.0.zip`. Install Review Buddy first. Without it IntelliJ
puts the add-on in place but doesn't load it, and says that it needs Review Buddy; the add-on starts once Review Buddy is
there.

**Removing the add-on:** Settings → Plugins → right-click Review Buddy AI → Uninstall → OK. On 2026.2 the bulb disappears at
once and Review Buddy goes on as before. IntelliJ may then show "Restart advised", because it still holds some of the
add-on in memory; that can wait. A saved key stays in IntelliJ's password store: to delete it,
empty the API key field and press OK before you uninstall.

## Layout

| Path | What lives there |
|---|---|
| `src/main/kotlin/.../reviewbuddy/diff` | Reads the branch's changes from git: base branch (or the "Compare with" one), merge-base, changed files, +/− counts, whether local master is behind its remote copy in a way that changes the diff; where HEAD points, read straight from `.git` for the 2-second check; making IntelliJ read again the files a checkout outside the IDE changed (`FreshFiles`) |
| `src/main/kotlin/.../reviewbuddy/settings` | What to compare, kept per project in `.idea/workspace.xml`: "Compare with" per repository, and the repository picked |
| `src/main/kotlin/.../reviewbuddy/psi` | Compares the base and branch versions of each Java file member by member |
| `src/main/kotlin/.../reviewbuddy/sql` | MyBatis mapper XML read from its text: statements by id, compared statement by statement, and the SQL shape that same-edit groups use |
| `src/main/kotlin/.../reviewbuddy/changes` | Importance groups and the Overview's header text |
| `src/main/kotlin/.../reviewbuddy/graph` | Entry points, callers up / callees down, flows, reading order, the effort score, simple calls; caller counts (shared by the gutter markers and the Hints tab); any method's calls in the order they run, with if/else, switch, loops, catch and `a \|\| b()` as blocks (for "Flow from here", and as `RunOrder` for the order of the Flows tab's steps); client chains: setup steps and calls to another server (`ClientChains`) |
| `src/main/kotlin/.../reviewbuddy/diagram` | Flows as Mermaid text (flowchart and sequence), with a map from each box or message back to its method; what passes between the Diagram tab and Flow Lens; "Flow from here" as a numbered sequence diagram with its filters, size line and reached-from line; block labels broken into lines that fit the block (`BlockLabels`) |
| `src/main/kotlin/.../reviewbuddy/hints` | Risk hints, one class per rule in `rules/` (public signature changed, public method deleted, `@Transactional`, repository queries, outbound calls, Kafka, migrations, empty `catch`, new and removed config keys), the engine that runs them and the YAML/properties key reader (`ConfigKeys`, `YamlKeys`: anchors, merge keys and flow maps as Spring reads them); `rules/ClientCalls` and `rules/ParentClasses` find which variable holds a client; the review guide's Markdown reader |
| `src/main/kotlin/.../reviewbuddy/dependencies` | Changed versions. Maven: a pom read from its text (`PomFile`), parents, properties, profiles and BOMs put together (`MavenProject`), how big a jump is (`VersionJump`), the poms on this computer (`LocalMavenRepository`), and the hints (`DependencyHints`). Gradle: a script read from its text (`GradleScript`, `GradleFile`), the catalog (`VersionCatalog`), the build put together (`GradleProject`), Gradle's cache (`LocalGradleCache`), and the hints (`GradleHints`). Both share the wording (`VersionWords`) |
| `src/main/kotlin/.../reviewbuddy/review` | Reviewed ticks per branch, and the code fingerprints that clear them after an edit |
| `src/main/kotlin/.../reviewbuddy/tour` | The tour's steps (reading order, then the files with no member to stop at) and the author's notes in `.reviewbuddy/tours/<branch>.json`: read, written, matched to steps, compared with the branch's last commit |
| `src/main/kotlin/.../reviewbuddy/ui` | Tool window: the shared model (one per project, also used by the editor), the Overview, Flows, Diagram, Hints, Tour and Flow from here tabs, the Flow from here right-click action, the gutter markers, the Flow Lens host (JCEF), open and diff |
| `scripts/make-demo-repo.ps1` | Builds a demo repo to try the plugin on (see above) |
| `scripts/sync-flow-lens.ps1` | Copies Flow Lens from `personal-apps` (a committed version only) into `src/main/resources/web/` |
| `src/main/resources/web/flow-lens.html` | Flow Lens, the diagram viewer, as one offline file. Copied, never edited here: its second line names the `personal-apps` commit |
| `scripts/ui-check.ps1` | Screenshots, clicks, right-clicks and keys on the sandbox IDE for manual checks; refuses to click unless the IDE is in front |
| `scripts/fetch-public-pr.ps1` | Downloads a public GitHub pull request to try Review Buddy on real code |
| `src/test/kotlin/.../eval` | `PublicPrReportTest`: writes what the Overview shows, and the risk hints, for downloaded PRs (opt-in) |
| `src/main/resources/META-INF/plugin.xml` | What the plugin registers with the IDE |
| `src/main/resources/META-INF/pluginIcon.svg` | The logo in the Plugins list (and `pluginIcon_dark.svg`) |
| `src/main/resources/icons` | Tool window icon and the 12-pixel gutter icon (each light and dark) |
| `src/test/kotlin` | Tests that run inside a headless IntelliJ |
| `src/test/spring-stubs` | Just enough of Spring for the flow tests (Gradle compiles it, the tests add it as a library) and for the demo repo's jar |
| `src/test/shared` | Test helpers both plugins' tests use: the demo-shaped branch, the Spring stand-ins, and what compiled classes use (`ClassUses`) |
| `ai/` | The optional add-on, Review Buddy AI: its button, the question about a flow (`FlowQuestion`), the preview, the settings, `SecretFinder` (the warning), `AnswerStore` (answers kept), and `ModelServer`, the only class that uses the network. For AI agents: `FlowToolset` (the two tools), `AgentRequests`, `AgentText` (the answers), `AgentAccess` (the switch) and `AgentNotices`. `OpenAiApi` and `ClaudeApi` hold the words of each kind of server. It finds the flow of any of the three tabs through `SelectedFlow`, its code through `FlowCode` and the review guide through `ReviewGuides`, all in Review Buddy |
| `docs/DESIGN.md` | The approved design |
| `LICENSE`, `THIRD_PARTY_NOTICES.txt` | Our licence, and those of Mermaid and what it bundles. The build puts both into the plugin |

## Licence

Review Buddy is under the [Apache License 2.0](LICENSE). The diagram viewer inside it carries Mermaid and the packages Mermaid
bundles, each under its own licence: [THIRD_PARTY_NOTICES.txt](THIRD_PARTY_NOTICES.txt).
