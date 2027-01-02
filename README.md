# Review Buddy

An IntelliJ IDEA plugin that helps you review a feature branch you have no context on. It
compares the checked-out branch with master, finds the changed methods, traces them back to where
requests enter the code, and shows those paths as a reading order and clickable diagrams.

**New here? Start with the [user guide](docs/GUIDE.md)**: installing, a first try in five minutes, and each tab with pictures.

**Install:** download the zip from the [releases page](https://github.com/ravivarmachaluvadi/review-buddy/releases), then in IntelliJ **Settings → Plugins → gear icon → Install Plugin from Disk…**. Needs
IntelliJ IDEA 2025.2 or newer. Free and open source, [Apache License 2.0](LICENSE).

**Good to know:** calls are followed in Java code only, up to 8 calls away from a change, and not through reflection (a call that names its method in quotes is said, not followed). So a missing flow is no proof that nothing
reaches a change. The guide says [what you can rely on](docs/GUIDE.md#what-you-can-rely-on), and where to look yourself.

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
Open the Review Buddy tool window on the right. Size in its Summary should match
`git -C "$env:LOCALAPPDATA\ReviewBuddy\demo-repo" diff --stat master...feature/order-discount`.

Two switches set up the cases "What it compares with" covers: `-BehindOrigin` starts the branch from master's newest
commit, pushes master to a bare origin beside the repo (`demo-repo-origin.git`) and moves local master back one commit,
so the Overview shows the yellow line (AuditLog.java appears as a branch change until you compare with origin/master).
`-SecondRoot` adds a second repository, `billing\`, mapped in `.idea\vcs.xml`, so the Repository picker shows.
`-ManyChanges` makes a big branch: 12 more commits before the tour notes, each adding a `CatalogPartNN` class of 27
public methods, each with an empty catch, and 26 keys in `application-catalog.yml` (324 methods, 312 keys; the keys
are one hint, for their file). The Overview's Summary then lists 10 of
the branch's 14 commits and "and 4 more", and Flows and Hints have over 300 rows, so they start folded. Build it in a
folder of its own, so the normal demo keeps its layout: `-Path "$env:LOCALAPPDATA\ReviewBuddy\demo-repo-big"`.
`-Messages` lets POST /orders go on through Kafka and RabbitMQ to three listeners, with a circle, a queue that has the name of a
topic, and a topic name that can't be read: `-Path "$env:LOCALAPPDATA\ReviewBuddy\demo-messages"`.
`-Events` lets POST /orders publish an event inside the application, which one method hears at once (and calls another service in the
open transaction), one after the commit and one in another thread: `-Path "$env:LOCALAPPDATA\ReviewBuddy\demo-events"`.

**What the Overview shows**

- **Two sections, Summary and Changed files.** A click on a title closes or opens its section; so do Space and Enter when the
  title has the focus (Tab), Left closes and Right opens. What you leave closed stays closed, also after a restart (kept for the
  project in `.idea/workspace.xml`, never in git). A closed Summary still says the most important numbers in one line, e.g.
  "46 files, +119 −104 · 37 methods in 29 classes · 20 SQL statements · 24 entry points".
- **Summary** has a row for each fact: Branch (and what it is compared with), Size (the same words as `git diff --stat`), Methods
  (how many, in how many classes, main code and tests apart), SQL statements, Reached from (the entry points), Modules, Commits (the
  tooltip has them with their hashes, up to 30). A long summary takes at most half of the window and scrolls.
- **Modules** is there when more than one matters: "Touches 2: shop-core, shop-rest", and "Its flows start in 1 other: shop-app", which no changed file names. A module is the
  folder before `src`; tests, documents and scripts don't count.
- **Not read**, after "Reached from", is there only when some code isn't looked at: Kotlin, Groovy and Scala files, Java files outside the
  project's source folders (a module that isn't imported), changed files with syntax errors, and Java files git calls binary. Calls in such
  code aren't found. A changed file whose comparison ends in an error is named here too; all the others are shown.
  - It also counts the calls that IntelliJ can't follow in the methods of the flows and in changed methods, and names what is missing: "107 of 8,326 calls
    need 11 classes, such as JpaAction_ and JpaTarget_, which IntelliJ doesn't know: what they run isn't shown. Is a library or a language
    plugin missing, or a build needed?" For methods that Lombok writes it asks for IntelliJ's Lombok plugin.
  - With everything loaded and built there is no such line. A caller that can't be followed and stands on no flow isn't counted.
- **Changed files** lists every changed file once, in its group. The row says what happened to the file (Added, Modified,
  Deleted, Renamed with the old path, Mechanical), its lines, and how many methods changed:
  `AlertGroupMapper.xml  dolphinscheduler-dao › mapper  Modified  +4 −2  2 statements changed, 2 same edit`.
- Changed Java methods, constructors and fields, labelled Added, Modified, Deleted, Signature changed
  (parameters, return type, visibility, `static` or `throws`) or Mechanical (whitespace only).
- Two methods that only differ by the package of a type (`of(Order)` for two classes named Order) are written with it: `of(stock.Order)`.
- Each file sorted into one group: Core logic, API contract, Config & migrations, Tests, Docs & other or
  Mechanical. A Mechanical file changed only whitespace and imports. One where an import now names another class of the
  same name isn't Mechanical, but its methods aren't marked: their code is the same. A file in a `helm`, `k8s` or `deploy` folder is
  config, but not Java, Kotlin, Groovy or Scala code, where that is just a package's name.
- **What counts as a test:** a file under `src/test/` (or `src/it/`, `src/integrationTest/`, `src/test-fixtures/`, `src/dockerTest/` and
  other names below `src` with the word test in them), under any `tests/` or `__tests__/` folder, or named `*.test.*` /
  `*.spec.*` (Jest, Vitest, Jasmine), anywhere; or a class named like a test (`OrderServiceTest.java`, `OrderFlowIT.java`) **outside `src/main/`**. A class in `src/main` named
  like a test (a load generator shipped with the app) stays main code: the folder wins over the name. The flows use the
  same rule when the build marks no test folders.
- **Rows show a file by its name and a short place** in grey: the module (the folder before `src`) and the folder the
  file is in, e.g. `ClusterMapper.xml  dolphinscheduler-dao › mapper`. Two changed files that would look the same get the
  first folder where their paths differ: `incompatible.md  docs › en › upgrade` and `docs › zh › upgrade`. The full path
  is in the tooltip and in Copy as Text.
- **In a narrow window** nothing is cut off: a row that doesn't fit goes on in a second line, and so does the summary. Only an
  endless line of code or commit message ends in "…"; the tooltip has the first 2,400 characters, and says how many more there are.
- Only committed changes count: exactly what `git diff master...HEAD` shows, so the same as a pull request.
  The Diff action still shows your local file. To see what isn't committed yet, or one commit, see the next two points.
- **Only what isn't committed yet** (toolbar, "Compare with" › "Not committed yet"): your files against the last commit, staged or
  not, new files included, ignored ones not. Unsaved edits are saved first. It needs no master or main. When you edit a file
  afterwards, the tabs say "Files were edited since this comparison. Refresh shows them"; they don't compare again by themselves.
- **Only one commit** ("Compare with" › "One commit"): the commit against the one before it; a merge against the branch before
  it; the first commit against nothing. The list has the branch's own commits, newest first, or on master itself the latest 30.
  - Every tab then says so in a line on top, with a link **Show the whole branch**. Picking a branch in "Compare with" does the same.
  - **Older commits:** IntelliJ knows only today's code. The changes, hints and diffs are the commit's own; callers and tests are
    today's. Flows are found in today's code too, so some can be missing: a call that is gone today isn't found, and a call, a
    method or an address the commit didn't have isn't followed. The line on top says how many files are different today (only
    those that can matter to a flow: Java, XML, YAML and properties) and how many of today's calls were left out.
  - A double-click opens the editor while the file is as it was in that commit, else the commit's diff at that line.
  - A method that was renamed, moved or got other parameters later is on no flow: "not in today's code: renamed, moved or deleted
    since this commit".
  - Reviewed ticks and the guide's ticks are kept for each commit, for uncommitted work and for the whole branch apart: ticking in
    one never ticks or clears another.
  - Checking out another branch shows that branch whole. After a restart you always see the whole branch.
- **What it compares with** (toolbar, "Compare with: master ▾", under "The whole branch"): Automatic picks the first of master, main,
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
    differ between the two commits. If a step still finds the index stale, the repository is read again and that step
    tried once more.
  - The first comparison after opening a project, and Refresh, make IntelliJ read the whole repository again, and the
    project's folders outside it: a branch may have been switched while the IDE was closed. A file IntelliJ knows but never
    indexed is indexed before the first search.
  - The comparison begins when IntelliJ has taken over all these files and parsed them anew.
  - idea.log says what was read, e.g. "Review Buddy: read 385 files changed between b25f4f9 and 6266ef3 again in 1490 ms
    (HEAD moved, noticed by Review Buddy's HEAD check)" (a switch between two dolphinscheduler pull requests).
  - idea.log (Help → Show Log in Explorer) has one line per comparison, e.g. "Review Buddy: comparing
    feature/order-discount at 1a2b3c4 (HEAD moved, noticed by Review Buddy's HEAD check)".
- Double-click or Enter opens the code. Ctrl+D (or the toolbar) shows the diff against the branch point.
- **SQL statements:** a MyBatis mapper XML file (any `.xml` with `<mapper namespace="…">`) lists its changed statements
  (`select`, `insert`, `update`, `delete`, and `<sql>` fragments) under the interface its namespace names, e.g.
  "ClusterMapper → select queryClusterListPaging · Modified". A statement is matched by its `id`; whitespace-only changes
  are Mechanical. One written once for each database (`databaseId`) is one for each: "select findOpen (oracle)". Double-click opens the file at the statement's tag, Ctrl+D its diff. The file's row says
  "2 statements changed", and the Summary has a row "SQL statements". A mapper whose statements didn't change
  says "No statement changed: result maps or other parts only".
- **Same edit in many methods:** when several Modified methods lost and gained the same lines (or the same lines with
  other names or values), the tree shows them once:
  - one row, e.g. "Same edit in 20 methods (2 with other names or values): removed `searchVal = escape(searchVal);`",
    with the methods under it;
  - a file whose only changes are in that group stands under the row, with its methods;
  - a grouped method still listed under its file says "same edit in 20 methods";
  - every file's row says how many of its methods are in one: "3 methods changed, 1 same edit".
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
  `@GetMapping` or `@RequestMapping` (its path counts when it is an `@AliasFor` of the mapping's; the same goes for listeners and jobs); JAX-RS endpoints
  ("GET /loans/{id}", `jakarta.ws.rs` and the older `javax.ws.rs`; "GET …/{noteId}" in a class without `@Path`: how its
  address begins is written in another class and isn't worked out); Kafka, JMS and RabbitMQ listeners ("RabbitMQ
  orders"); scheduled jobs; event listeners; "Exception handler ServiceException" (`@ExceptionHandler`); "Bean
  restTemplate" (a `@Bean` method, run once at start); and `main` as Java runs it, which from Java 25 includes an
  instance `void main()`. Further kinds are in the table under "What the Entry points tab shows". Some of those the project's own
  code may call as well (a start-up method, a servlet's `doGet`): then the flows of its callers are listed too.
- **A method only a library calls** is an entry point too, named after the library's interface or parent class:
  "Reconciler HTTPRouteReconciler.reconcile" (the Kubernetes client), or a servlet `Filter`, Spring's
  `Validator`, unless the library's type is one the plugin has a kind of its own for (a Quartz `Job` is "Quartz job SampleJob").
  It must override or implement a method of a library, have code of its own, and have no caller in the
  project's main code. Java's own types don't count (`Runnable.run`, `AutoCloseable.close`): they say nothing about
  where work enters, so such a method stays "may be called dynamically".
- **From a sender to its listener:** when a step sends to a Kafka topic, a RabbitMQ queue or a JMS destination, the flow goes on to the
  listeners of that name in the project, marked "by message, Kafka orders.placed". See "Messages" below.
- **Which version of a method a call runs:** a call counts for every version it can run, and only for those:
  - a call on an interface or a parent class runs any version of the classes that fit: "one of these runs". A call on `PriceRule` never
    runs `StockRule`'s version, one on a child class not its parent's, and `super.load()` only the parent's;
  - a version that every class which can be meant replaces isn't shown;
  - a method doesn't run on a child that has one of its own: when `Base.list()` calls `load()`, and a child replaces both, the child's `load()` isn't
    shown there, unless some code of that child calls `super.list()`. When every child replaces `list()`, nothing in the project runs it, and
    its calls are shown as an object of the class itself would make them;
  - the types in angle brackets have to fit: what is held as `Listener<Order>` runs no `Listener<Payment>`, and no `ItemListener<T extends Item>`
    when an Order is no Item. What counts are the types of the classes objects are made from, not those of the abstract class that has the code.
    A `Listener<SpecialOrder>` counts only where the project's code casts it, or somewhere writes that type without its brackets: Java allows it
    nowhere else. Going down through a `Machine<Order>`, its own `Listener<V>` is taken as exactly a `Listener<Order>`;
  - a `?` inside another type counts as anything, so a `Listener<List<?>>` is offered the listeners of every kind of list;
  - a method a library or Java itself declares, called on a type of the project: when `OrderServiceImpl` has its own `save`, then
    `orders.save(o)` on an `OrderService extends IService<Order>` (MyBatis-Plus) leads there and not "outside this project". Left out are
    calls on the library's own type (`Runnable.run`), and what every object has (`toString`, `equals`);
  - `catch (StockException | PriceException e)` holds one of these two or of their children, and no other exception of the project.
- **Spring Data repositories:** the part written by hand (`OrderRepositoryImpl`, the class of an interface the repository extends, or what the
  code gives to `getRepository(OrderRepository.class, part)`) runs when the repository is called, and so does a base class for all repositories
  (`class BaseRepository<T, ID> extends SimpleJpaRepository<T, ID>`).
  Only their public methods do, because Spring calls no others. A query declared again in the repository (`@Query` on a method it has from
  the project's own interface) is what a call on that interface runs.
- **One method, several addresses:** a request method written in a parent class answers at the address of each class below it. The flow says those
  that can reach the change, at most three: "GET /orders/{id}, /users/{id}, /items/{id} and 2 more". The Entry points tab has all of them.
- **Two classes with the same full name:** of a class moved to another module the one that is there now is followed, the old one is listed as
  Deleted. When two modules both have the class, one of them is followed, and the other is listed under "Not on any flow" with that reason.
- **Which object is handed over isn't followed:** in `executor.execute(new DeleteTaskCmd(id))` the types only say that some `Command` runs. In an
  application built like that, every entry point seems to lead to every command. When a call can run any of 20 or more classes, the Overview and
  the top of the Flows tab say how many entry points reach a change only through such a call. Don't take those flows as proof.
- **An object is what its type says, unless the code makes it there or has asked:** of `Handler h = new MailHandler()` it is known that no other handler runs, when the
  code gives `h` nothing but new objects or lambdas and nobody else can set it. The same goes for what a `static`, `private` or `final` method always makes.
  And inside `if (h instanceof MailHandler)`, `h` is one, in its `else` it is none. When that leaves no class of the project, the object comes from a library, and only the called
  method itself is a step. That is read for a variable or a parameter, not for a field or for what a method returns
  (`if (box.get() instanceof MailHandler)`): there a step to a class the code has just ruled out can still be shown.
- **A long flow can join two objects that never meet,** such as one vendor's driver and another vendor's handler, though each step alone can happen: what comes from a parameter,
  a list, a setter, any other method or the configuration can be every class that fits the type. Look for the steps that say "one of these runs": the whole way holds only if that
  class is the one. The same goes for commands: all that is handed to one `dispatcher.dispatch(command)` leads to every command's `execute`.
- **One way to each changed method:** a flow shows the shortest way from the entry point to a changed method, not every one. Every way that leads
  to a method is listed by "How work gets here" on the Flow from here tab.
- **A method can stand twice on one way** when it runs on two objects of different classes: one engine that sets up another by the method both
  inherit. In a flowchart it is one box, with an arrow back to it. Two objects of one class count as the same, whatever is in their brackets: when a
  `Machine<Order>` starts a `Machine<Host>` by the method it is in, the second is marked as going round, and its listeners aren't listed below the first.
- **A call back to a method already on the way isn't drawn** (a `count(node)` that calls `count(child)`), and the Flows tab doesn't mention it.
  "Flow from here" does: "recursive, not expanded".
- **Callers more than 8 calls away aren't followed.** When that leaves callers of a changed method out, the Overview and the top of the Flows
  tab say for how many methods. "How work gets here" goes up to 20 calls.
- **Calls are followed 2 levels below a change.** When methods there call more, the top of the Flows tab and the line under a diagram say how
  many methods that is. "Flow from here" goes deeper.
- **A very large flow isn't shown whole.** A method is on every way that leads to it, so a branch that adds a whole service can have millions of
  steps. After 100,000 steps, or 500 calls in a row, a flow shows what a method calls once at most, and the same two places say so. When all
  flows together have more than a million steps, that starts at 1,000.
- **A mapping written on an interface:** when `OrderApi.create` carries `@PostMapping` (or `@POST`) and `OrderController`
  implements it, the flow starts at `OrderController.create`, and a change to the interface's method is on that flow. For
  Spring the class must be a `@Controller` or `@RestController`, which is Spring's own rule.
- **A call in a field's initializer** (or an initializer block) makes the field a step: … → new OrderService →
  OrderService.rules → Rules.load. The field runs in each constructor that doesn't hand over with `this(…)`, or where
  none is written, wherever `new OrderService(…)` (or a subclass) is created. Java creates the class of an instance
  `main` itself, so its fields show under that `main`.
- **Only ways that can happen:** a call through an interface or parent class leads to every implementation that fits. Those that can't be meant are left
  out: a method reached through a parent class doesn't lead into a sister class, and a call on a `Handler<Pause>` doesn't lead to a
  `Handler<Recover>`. "How work gets here" and "What to test" use the same rule.
- **The object goes along the way:** when `Export.write` calls `row()`, a flow that starts with a `CsvExport` goes on to `CsvExport.row` and never to
  `XmlExport.row`. The same holds for default methods, `super.x()` and types in angle brackets, also those of one object: a `Machine<Order>` tells
  only the listeners of orders in its `List<Listener<V>>`. An inner or anonymous class that calls a method of the class around it does so on the
  object that made it. Where the code doesn't tell which class it is (Spring picks a bean, a library makes the class at run time, a list holds
  several), all that fit are shown, as "one of these runs".
- **An enum's constant with code of its own** (`SUB { void run() { … } }`) is a step by itself: `Op.SUB.run`. `Op.SUB.run()` leads to that one alone; for a
  variable that got a constant, every constant's version is shown.
- **Calls nobody writes** are steps too: the parent class's constructor before a constructor's body, `close()` at the end of `try (…)`, and a
  record's own `low()` where `case Range(var low, var high)` takes a `Range` apart.
- **Code written inside a method counts as that method's:** the calls of a lambda, and of a class made there (`new Rule() { … }`, or a `class Late` between
  the lines), stand below the method around them, also when somebody else runs them later.
- **What `new Order()` runs by itself isn't shown below it:** the calls in the first values of its fields. And a class with no constructor written is no step of its own:
  when `class Job extends Base` has none, `new Job()` runs `Base()` all the same, but what `Base()` calls isn't shown there. The way up knows both: a change in
  `Base()`, or in what a field's first value calls, is on the flow of whoever creates a `Job`.
- **Other calls Java makes by itself aren't followed:** `iterator()` for a `for (x : items)`, `toString()` in `"a" + x`, `equals` and `compareTo` in
  a collection. A changed method that is only called like that is under "Not on any flow": "may be called through Iterable.iterator, whose calls
  aren't followed".
- **`equals`, `hashCode` and `toString` on an interface** that doesn't declare them itself (`type.equals(other)`) aren't followed either. A step to a
  class's own `equals` can therefore name too few cases: "case UTF8", though `case JSON` compares through the interface.
- **A Feign client's method** is a request to another application, not an entry point, so the flow goes on to who calls it.
- **A call that only writes an address isn't a call:** in `linkTo(methodOn(OrderApi.class).find(id))` Spring notes which method was named and
  makes a link from it; `find` never runs there. The same for `on(OrderApi.class).find(id)` and `controller(…)` of `MvcUriComponentsBuilder`,
  and for a column named by its getter: MyBatis-Plus never calls `getName` for `eq(User::getName, name)`.
- **A value written in an annotation isn't a call:** `@ShopGet("/orders")` sets `ShopGet.value()` for a framework to
  read, so `ShopGet.value()` gets no caller from it (nor a caller count in the gutter and the Hints tab).
- **In the order they run:** the steps under a method are listed in the order it runs them, with the same rule as
  "Flow from here". `toServerList(type, getServerMaps(type))` lists `getServerMaps` first, a chain `a().b().c()` reads
  left to right, a lambda's calls come after the call that runs it, and an `if`'s calls come before its `else`'s. A
  constructor lists its parent class's constructor first, then its fields in the order they are written, then its body.
  An instance `main` lists the creation of its class first. The reading order follows the tree, so its numbers count in
  run order too.
- **One step for each method called:** a method called twice there is one step, at the place of its first call. A step
  the method doesn't call by that name comes last: an interface method shown beside the implementation the call goes to,
  for example.
- Then "Not on any flow", each with the reason:
  - "a call by reflection names verify: SqlService.java:190", after one of the others: `type.getMethod("verify", …)` stands there. Mostly the code doesn't
    tell which class it means, so this is said only while at most five methods of the project have that name. Look there before you delete the method.
  - "may be called dynamically (nothing in the code calls X)", and X doesn't override a library's method either. When its class has several
    methods called X, or several constructors, the types say which one is meant: `new Range(int)`;
  - "may be created by a framework (nothing in the code creates OrderService)": a Spring bean, for example;
  - "may be called through Runnable.run, whose calls aren't followed", "may be called from Job.kt: only Java code is read", or "may be called
    from OrderService.java: it has syntax errors", or "may be called from Far.java: it is outside the project's source folders", when the
    calls may be in code that isn't read;
  - "every call of it runs DbUsers.update instead": the code calls the method, but every class that can be meant replaces it;
  - "not meant to be created (nothing in the code calls the private constructor of LikeUtils)";
  - "runs when Prices is first used": a static field or `static { }` block;
  - "may be called from Orders.export: IntelliJ can't tell which map is meant": the call fits several methods named `map`, because a class it
    needs is missing. Often a build generates that class and hasn't run yet: build the project once, then Refresh. The same is said for
    one of several constructors, "which new Range is meant";
  - "may be called through a function in static code of Prices, whose calls aren't followed": a lambda or `Prices::load` kept in a static field;
  - "no way found: all calls of X are on objects of other classes";
  - "no entry point within 8 calls".
- With no flow at all, the Overview and the Diagram tab say when that is no proof: "No entry point found within 8 calls of these changes", or that changed methods
  "aren't in the project as IntelliJ knows it: are their source folders set?"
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
  project class that lands in a library method, such as a repository's inherited `save`, says "outside this project",
  unless a class of the project that can be meant has its own version: then that one is the call.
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
- Holding an arrow key in the list of flows draws only the flow you stop at, a moment after you let go.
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
- **Conditions on the flowchart's arrows:** a call that doesn't always run says when it does, in the words of the code:

  | In the code | On the arrow |
  |---|---|
  | `if (code != null)`, and its `else` | `if code != null`, `unless code != null` |
  | `else if (n > 1)` after `if (late)` | `else if n > 1`; hovering adds `(not late)` |
  | Loops | `for each item in items`, `while n > 5` |
  | `switch` | `case 1, 2`, `default`; hovering adds `of switch (kind)` |
  | `catch (IOException e)` | `on IOException` |
  | `a && b()` | `only when a` |
  | `case Order o when paid(o)`: the call of `paid` | `case Order o`: only an `Order` is asked |
  | `o instanceof Range(var low, var high)`: the record's own `low()` | `only when o instanceof Range` |
  | `assert ok()` | `only when assertions are on`: Java leaves it out unless it is started with `-ea` |
  | An interface with several implementations | `one of these runs`; hovering names them |

  - A flow with more than 490 arrows can't be drawn whole. The ways to the changed methods come first, then what is nearest the entry point,
    and a box says how many calls aren't drawn. "Changed paths only" makes it smaller.
  - An arrow without a label always runs when the method gets that far. An early `return`, `throw`, `break`
    or `continue` isn't shown.
  - Hover the arrow or its label for the whole text. A label is cut at 48 characters. Conditions inside each other are joined by "›";
    when there is no room for all, the label is "… ›" and the nearest one.
  - Calls of one method under different conditions have an arrow each. More than three share one: "4 different conditions", listed on hover.
  - **Show Conditions** in the toolbar switches them off and on, for this tab and Flow from here together. It is on at first and remembered per project.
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
- In the sequence diagram a class without a name of its own is called what the boxes call it: "Size.SMALL" for the code of an enum's
  constant, "anonymous Rule" for a `new Rule() { … }`. Where two would have the same name, the class around them and the line are added:
  "anonymous Rule (Rules, line 5)".
- Numbers on the flowchart's arrows (Flow Lens's **Numbers** button) follow the Flows tab, where a method called twice is one step: its
  arrows have neighbouring numbers, at the place of the first call. Flow from here numbers each call where it runs.
- Double-click a box or a sequence message to open its method.
- Click a box, then walk its path with ← →: each step opens the method in the editor, and the keyboard stays in the diagram.
- Move the caret into a method in the editor: its box lights up.
- Zoom with two fingers on the touchpad, Ctrl and the wheel, or the zoom bar. **The percentage can be typed:** click it, type `75` or
  `75%`, Enter. The middle of the view stays where it is. Esc, or something that isn't a number, brings the old value back, and
  leaving the field applies the new one. The limits are 2% and 800%. "Flow from here" has the same zoom bar.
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
| Public signature changed | A public or protected method's or constructor's parameters, return type, `throws`, `static` or visibility, with its caller count |
| Public method deleted | A public or protected method or constructor gone from its class (not one marked `@Override`), or a whole public class (one hint, with how many public methods it had); names the module it was in, the folder before `src` |
| Deleted method still named in the code | A deleted method of any visibility that a call by reflection still names in quotes: "a call by reflection names verifySql: SqlService.java:190". Not when another method that the call can mean is left |
| `@Transactional` changed | Added, removed or changed; or a new call to the class's own transactional method, which skips Spring's proxy ("may call" where another method of that name takes as many values) |
| Call to another service in a transaction | A request, a mail or a message that is sent while a transaction is open, when the branch changed something between its start and the call. It is found on the flows, so it comes a little later than the others ([more](#transactions-and-threads)) |
| Repository query changed | A Spring Data, `@Query` or MyBatis method; each changed statement in a MyBatis mapper XML (opens at the statement), or the file once when only its result maps or namespace changed. Once the flows are found it names the endpoints that reach it: "used by GET /cluster/list-paging" (up to 3, then "and N more") |
| New outbound call | A new call on RestTemplate, RestClient, WebClient or an HttpClient (not one that only sets it up, like `setInterceptors`, and not one that was there and only has other code in a `{ .. }` block given to it); an interface with `@FeignClient` or `@HttpExchange` above it (not one with `@GetExchange` only at its methods) |
| Kafka listener or topic changed | `@KafkaListener`, or a listener class's `@KafkaHandler`, added, removed or changed; another type of message (not another header or `Acknowledgment`); a new `KafkaTemplate.send` |
| Database migration changed | A Flyway or Liquibase file added, edited, renamed or deleted; a hand-written upgrade script (a `.sql` file under a folder named `upgrade` or `upgrades`, such as dolphinscheduler's `sql/upgrade/3.5.0_schema/mysql/dolphinscheduler_ddl.sql`), named from its version folder on. Then the tables, read from its text (SQL, Liquibase XML, YAML or JSON, or the SQL in a Java or Kotlin migration): "It drops carts; changes orders; changes rows of prices; creates refunds"; for an edited file only what the edited statements are about. Temporary tables, tables it drops again itself, and what a function writes that the migration doesn't call aren't named; a name put together when it runs is said to be that |
| Empty catch | A new `catch` block with nothing in it. Not one whose exception is named `ignored`, `ignore` or `expected`: that says it is meant so |
| New config key | A key in `application*`/`bootstrap*` YAML or properties, or in a `@Value("${…}")`, that the base didn't have. A key in a `@Value` isn't new when a changed class read it before, or when the module's `application`/`bootstrap` file sets it already (not one for a profile, such as `application-dev.yml`; a module without such a file takes the other modules') |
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
- **Whose repository:** a query is made from a method's name only in an interface below one of Spring Data's or Micronaut Data's repositories. The
  rule follows `extends` by the imports, also through the project's own source folders. A `UserRepository extends CrudRepository` that means the
  project's own `CrudRepository` gets no hint. When the parent is in a library, the hint says what it depends on: "query made from the method name,
  if AcmeRepository is one of Spring Data's".
- **Not called a query:** what an interface with only `@Repository` above it declares ("data access in a @Repository interface"), and Micronaut's
  `@Delete` on a controller.
- **A class that moved to another package** with its file is compared with what it was before, so only what else changed in it gives a hint. The
  one about the deleted class stays ("class OrderEvents deleted"), because code that still names the old package breaks.
- **Flyway files:** what the hints say was checked with Flyway itself (12.4.0). An edited baseline (`B2__…`) reaches only new databases. A file that
  only moved to another folder is fine. Undo scripts (`U2__…`) and callbacks (`afterMigrate.sql`) don't run once at the deploy, and a name without a
  version is skipped. The hint doesn't compare versions: a new file with a lower version than one that already ran makes Flyway refuse to start.
- **YAML, as Spring reads it:** anchors, aliases and merge keys (`<<: *defaults`): a key added to an anchored block is new
  in every map that merges it, at the `<<` line. Flow maps give their keys (`retry: {max: 3}` is `retry.max`), also when
  spread over several lines; `{}` and lists are one key. Aliases that multiply, or maps nested more than 100 deep, are
  given up instead of holding up the IDE.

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
  Counting waits until IntelliJ has finished indexing. When none is found in main code though there may be some, it says where:
  "no callers found, may be called from `Orders.export`: IntelliJ can't tell which `map` is meant".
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

**Messages: from a sender to its listener**

The Flows tab, both kinds of diagram (a dotted arrow) and Flow from here go through messages. A listener says who sends to it, e.g.
"Kafka orders.placed · sent to by OrderEvents.placed". The listener keeps its own flow too, as messages can also come from other systems.

| Question | Answer |
|---|---|
| What counts as sending? | `KafkaTemplate`, `RabbitTemplate`, `AmqpTemplate`, `JmsTemplate` and the types that extend them |
| Who listens? | Methods with `@KafkaListener`, `@RabbitListener` or `@JmsListener` or a team's own annotation that carries one, and the `@KafkaHandler` or `@RabbitHandler` methods of a class |
| Which names are read? | Texts, constants, `@Value`, `@ConfigurationProperties`, `application.yml` and `.properties`, variables that never change |
| RabbitMQ exchanges? | Yes, when the listener's own annotation binds the queue (direct, topic, fanout) |
| When is there no link? | Another kind of broker or another broker address, a topic pattern, a name only the running code knows |

- **No link is said, not hidden:** "sends to Kafka · the name comes from whoever calls AuditEvents.log", or "no listener of that name found in this project".
- **Not seen:** `@SendTo`, queues bound in `@Bean` methods, listeners written as a class, Kafka Streams, Spring Cloud Stream, SQS, Pulsar, RocketMQ.
- A link means that the names fit. Whether both programs run against the same broker, only the running system knows.
- **Limits, so that no file of a repository can hold up the IDE:** a configuration file over 2 MB isn't read, and a name that needs more than
  1,000 steps to work out, or gets longer than 1,000 characters, counts as worked out while the code runs.
- "What to test" doesn't go through messages: a test that calls the sender isn't taken for a test of the listener.

**Events: from `publishEvent` to who hears it**

A Spring application's own events are followed the same way: "Mails.on · by event, OrderPlaced, after the commit". The method that publishes stands
above its listeners, and a listener says who publishes what it hears, e.g. "Event OrderPlaced · published by OrderService.place".

| Question | Answer |
|---|---|
| What counts as publishing? | `publishEvent` of `ApplicationEventPublisher` or `ApplicationContext`, also as `publisher::publishEvent` |
| And a method of your own that only hands the event on? | `DomainEvents.publish(Object event)`: whoever calls it publishes, as only that code says which event it is |
| Who listens? | `@EventListener`, `@TransactionalEventListener`, Spring Modulith's `@ApplicationModuleListener`, a team's own annotation that carries one, `ApplicationListener` classes |
| Who hears it? | Listeners of the event's class and of every type above it |
| A listener of a class below it? | Marked "if the event is OnlineOrder": what the code publishes can be one |
| When? | "before the commit", "after the commit", "after a rollback", "after the transaction", "in another thread" (`@Async`) |

- **Generic events:** a listener to `Changed<Order>` hears `OrderChanged extends Changed<Order>`, but not `new Changed<Order>(…)`: Java forgets there what is in the brackets, and Spring
  leaves the listener out without a word. Then the event says "Orders.on won't hear it", with the reason. An event that tells it itself (`ResolvableTypeProvider`) is heard, and one that
  extends `ApplicationEvent` too, by `@EventListener`.
- **Without a transaction:** Spring leaves out a listener that waits for the commit when none is open, also without a word. The step says "heard only in a transaction, and none is seen",
  unless the annotation has `fallbackExecution = true`. Transactions set up in XML or by a pointcut aren't seen, so look there first.
- **After the commit:** an event that is published there, by a listener or in `afterCompletion`, no longer reaches a listener that waits for the commit: Spring has told them all. The
  step says "not heard, the transaction is over by then". A method with `REQUIRES_NEW` that publishes it, or a plain `@EventListener`, cures that.
- **Listeners of every event** are named, not followed: "Log.all hears every event".
- **Events that leave the application** (Spring Modulith's `@Externalized`) are said: "goes out of the application to orders".
- **Not known is said:** "publishes an event · its type isn't known here", or "the one its caller hands in".
- **Not seen:** an event that a listener gives back, listeners written as a lambda, in which order listeners run, and a profile that switches one off.

<a id="transactions-and-threads"></a>
**Transactions and threads: where they start and end**

The Flows tab, both kinds of diagram and Flow from here say on the way into a method what changes there. For a transaction, the
reason shows on hover: "starts a read-only transaction: @Transactional(readOnly = true) on the class OrderService".

| It says | When |
|---|---|
| starts a transaction, starts a read-only transaction | None is open there, and `@Transactional` asks for one |
| starts a transaction if none is open | Who calls the first method isn't known, or one way to it has a transaction open and another hasn't |
| in a transaction of its own | `REQUIRES_NEW` while another one is open |
| outside the transaction | `NOT_SUPPORTED` or `NEVER` while one is open |
| in a transaction | Code given to a `TransactionTemplate` |
| in another thread | `@Async`, or code given to an executor, a `CompletableFuture`, a timer or a new thread. A transaction doesn't go along |
| after the transaction | `afterCommit`, `afterCompletion`, and listeners to events after the commit |
| in the finished transaction | After the transaction, a method asks for one with a plain `@Transactional`. Spring hasn't cleared the old one away yet, so none is started, and what is saved there may be lost. `REQUIRES_NEW` starts one |
| nothing | It runs in what was open before, or that can't be told |

- **Spring's own rules:** the annotation on the method, or the one it overrides, comes before the class's. A call on the own object (`save(x)`, `this.save(x)`) starts
  nothing, and neither does a private, static or final method, or one that isn't public before Spring 6. A team's own annotation that carries `@Transactional` counts.
- **Another service inside one:** "DashboardService.save calls RestTemplate.postForEntity inside a transaction started by MonitorService.add". Known are RestTemplate, RestClient,
  WebClient with `block()`, the HTTP clients of Java, Apache, OkHttp, Retrofit, Hutool and JAX-RS, Feign and `@HttpExchange` interfaces, Dubbo, gRPC, mail, Spring Cloud Stream's `StreamBridge`,
  and messages to Kafka, RabbitMQ and JMS that don't wait for the commit themselves.
- "if it is the one that runs (one of 3 classes)": the call goes through an interface, and which class runs isn't known. Another of them may call outside too, further down than
  the steps go. From 20 classes on nothing is said. More than
  three that differ only in the class are one hint, with their number.
- **How far:** the way from the start of the transaction to the call is followed for a few calls only; one that is further down gets no hint. Values aren't followed: where
  the way there hands over a fixed `true` that chooses another branch, the hint comes all the same.
- **Not seen:** transactions set up in XML or by a pointcut, `PlatformTransactionManager` used directly, a second transaction manager, several databases. What a reactive method's
  `@Transactional` covers isn't said, and with Seata's `@GlobalTransactional` there is no hint, as it takes back what the other service did.

**What the Entry points tab shows**

Every place in the project's main code where work comes in, grouped by kind. It needs no branch to compare, and no git.
In a narrow window the last tabs are behind the small arrow to the right of the tab names.

```text
263 places where work comes in: 240 HTTP endpoints, 1 Quartz job, … · also 2 exception handlers, 34 beans
HTTP endpoints · 240
  POST /login · LoginController.login · dolphinscheduler-api
Quartz jobs · 1
  Quartz job ProcessScheduleTask · ProcessScheduleTask.executeInternal · dolphinscheduler-scheduler-quartz
```

| Kind | What counts |
|---|---|
| HTTP endpoints | Spring mappings and JAX-RS, as in the Flows tab; servlets (`doGet`, `service`, …) with the paths of `@WebServlet`; the operations of an actuator `@Endpoint` or `@WebEndpoint` |
| GraphQL, gRPC | `@QueryMapping`, `@MutationMapping`, `@SubscriptionMapping`, `@SchemaMapping`, `@BatchMapping`; methods of a class that extends a generated `…ImplBase` |
| WebSocket and RSocket | `@MessageMapping`, `@SubscribeMapping`, `@OnOpen`, `@OnMessage`, `@OnClose`, `@OnError`, the methods of Spring's `WebSocketHandler` that get a message (not those for a connection that opens, closes or fails) |
| AI tools | What a language model may call: `@Tool` of Spring AI and LangChain4j, `@McpTool`, `@McpResource`, `@McpPrompt` |
| Messages | Kafka, RabbitMQ and JMS (annotation, or a class that implements the library's `MessageListener` or one of its variants), SQS, Pulsar, Spring Cloud Stream (`@StreamListener`, or a `Consumer` or `Function` bean), RocketMQ (`RocketMQListener`) |
| Jobs | `@Scheduled`, `@XxlJob`, Quartz jobs, Spring Batch jobs, tasklets, readers, processors and writers |
| Events | `@EventListener`, `@TransactionalEventListener`, `ApplicationListener`, Guava's `@Subscribe` |
| Start-up | `CommandLineRunner`, `ApplicationRunner`, `@PostConstruct`, `InitializingBean`, `SmartInitializingSingleton`, `Lifecycle.start`, `ServletContextListener`; `main` methods |
| Exception handlers, beans, aspects | Closed at first and counted apart: they are no work coming in. An aspect (`@Around`, `@Before`, …) says what it runs around |

- **Filter:** type words of a path, topic, class, method, package or module; a row must have all of them.
- **Opening:** double-click or Enter opens the method. **Flow from here** is in the toolbar and in the right-click menu.
- **Marks:** while a branch is compared, a row says what the branch does to it: "modified", "reaches 2 changed methods".
- **Several modules or repositories:** each row says which one it is in.
- **When:** it looks in the background, and only once you open the tab. After an edit it says that the list is older; Refresh, or opening
  the tab again, makes it new. After an import it makes the list new by itself while you look at it.
- **Copy as Text** copies the list, closed groups too; with a filter, what the filter shows.
- **Not seen:** routes built at run time (a `RouterFunction`, a gateway's configuration), calls by reflection, callers in other
  repositories, code that isn't Java. Listeners of frameworks not in the table (Netflix DGS, Akka) aren't known either.
- **A team's own annotation** counts when it carries one of the table's annotations: a mapping, `@KafkaListener`, `@Scheduled`, `@Tool` and so on. Not followed
  are those of JAX-RS, `@PostConstruct`, and `@OnMessage` and its like. One that only the project's own code looks for isn't known either: such a
  method is under "may be called dynamically" in the Flows tab, with the annotation's name ("VmManager.state has @MessageHandler, the project's own").
- **Actuator:** the address is the usual one, `/actuator/…`. A project that moves them all (`management.endpoints.web.base-path`) has them elsewhere.
- **A name many libraries share** (`@Tool`, `@Before`, `@Subscribe`) counts only when the file's import says whose it is.
- **Not listed:** "a method only a library calls" of the Flows tab. A large project has hundreds, mostly parsers and converters.

**What the Table tab shows**

Who uses a table of the database. Right-click an entity's name, a query in the code, a mapper's statement or a word of an SQL file and choose
**Who Uses This Table**. The tab comes with the first question and can be closed; in its box you can type another table's name. It needs no branch.

```text
orders: 2 places that write it, 3 places that read it, 1 entity, 1 repository found in the code
Writes · 2
  OrderRepository.reset · @Query
  OrderService.place · OrderRepository.save
Reads · 3, 1 changed in this branch
  OrderDao.all · modified in this branch · SQL in a string
  OrderMapper: select findOpen · mapper XML
  OrderRepository.findByState · query by its name
Through the entity · 2
  Order · @Entity
  OrderRepository · JpaRepository
```

| Found | How |
|---|---|
| Entities | `@Entity`, `@Table`, `@TableName`, a class in MyBatis-Plus's `BaseMapper<…>`; without a name in the code, the one Spring Boot makes of the class (`OrderItem` is `order_item`); `@JoinTable`, `@CollectionTable`, `@SecondaryTable` |
| Repositories | An interface or class that extends one for the entity: `JpaRepository<Order, Long>`, `BaseMapper<Order>`, a project's own `…Dao<Order>`, or its own class that extends one of these for every entity (`BaseMapperX<Order>`) |
| Calls on a repository | `orders.save(order)`, `orders::deleteById`, MyBatis-Plus's `getById` and `updateById`, also those of a project's own `BaseDao<Order>` and of its class behind every repository (`repositoryBaseClass`), when their code asks the database. The method's first word says whether it writes or reads |
| Queries by a method's name | Spring Data's `findByState`, `deleteByCustomer`: nobody wrote the query, but it uses the table and its columns |
| JPA and Hibernate by hand | `entityManager.persist(order)`, `session.get(Order.class, id)`, and `from(Order.class)` of a criteria query |
| Queries in annotations | `@Query` and `@NamedQuery` (they name the class), native ones and `@Select`, `@Insert`, `@Update`, `@Delete` (they name the table) |
| Mapper files | Statements of MyBatis XML, with their `<include>` parts |
| SQL in the code | Texts that are SQL, put together over several lines, from constants of other files too, and with `String.format` |

- **Opening:** double-click or Enter opens the place. **Flow from here** draws its method, and says how work gets to it.
- **More than 25 places** in one group are put together by class, closed at first.
- **Not listed:** tests, and migrations: those have their own hint, which names the tables.
- **Not seen:** calls on a project's own base class of services (`alertService.get(id)`, inherited from its `BaseService<Alert>`), a table's name that is put together when the code runs, queries of Querydsl and jOOQ, views and triggers in the database, other repositories, code that isn't Java.
  "No use found in the code" therefore never means that nobody uses the table.
- **A method that calls the same one twice** is one row. A call whose name says neither, such as `flush()`, has none.
- **Through another table's entity:** `customers.save(customer)` can also save its orders (`cascade`). The orders' list doesn't say so.
- **Limit:** 1,000 files with the name in them are read, first those that are most likely to use the table; when there are more, the tab says how many.

**What the What to test tab shows**

For each flow, the changed methods of the main code: which ones no test in the project reaches, and for the others which test does.

```text
POST /orders · 2 of 5 without a test found
  OrderService.placeOrder(Order, String) · no test found that reaches it
    branch `discountCode != null`: with null and with a value
  DiscountPolicy.apply(BigDecimal, String) · 1 test reaches it, through 1 other method
    branch `code.startsWith("VIP")`: true and false
    OrderServiceTest.appliesVipDiscount
```

- **Order:** methods without a test come first in each flow. Changes on no flow follow at the end. A method on several flows
  shows its details once; on the other flows they are folded.
- **Which tests:** the nearest ones, up to 5 by name, then "and N more". The search goes up to 8 calls away and looks up at most 500
  methods; when it stops there, the row says so.
- **What counts as a test:** JUnit 3 to 5, TestNG (also with `@Test` above the class or a parent of it) and jqwik, and what a test class runs around its tests
  (`@BeforeEach`, JUnit 3's `setUp()`, its fields, also those of a parent class or around a `@Nested` class). A project's own annotation counts when it carries one of
  theirs: Kafka's `@ClusterTest` has `@TestTemplate` above it.
- **What doesn't:** tests switched off with `@Disabled`, `@Ignore` or `@Test(enabled = false)`, a `@BeforeEach` when all tests of its class are
  switched off, and a method that only makes a test's values (`@MethodSource`, `@DataProvider`).
- **Mocks:** a call to something the test replaces by a mock (Mockito) doesn't run the project's code, so it doesn't count, nor does an object made while
  `mockConstruction` replaces its class, or what a mock with `RETURNS_DEEP_STUBS` gives. A spy does, and so does
  a mock with `CALLS_REAL_METHODS`.
- **Modules:** a test runs with its own module and those it depends on. A test of a library isn't listed for the code of an
  application that uses the library, although both call the same interface.
- **Points worth a test** come from fixed rules, by comparing the old and the new method:

  | Changed in the method | The point says |
  |---|---|
  | A new condition of an `if` or a `? :` | "true and false", or "with null and with a value" |
  | A new or changed limit | The numbers on both sides: `items > 100` gives "try 100 and 101"; without a number, the limit itself and the nearest value that changes the result |
  | A new exception, or a new `catch` | When it is thrown: the nearest `if`, `catch` or `case` around it; which failure to cause. Where a method makes it (`throw notFound(id)`), that code is named instead of the class |
  | New `switch` cases | Which ones, with what stands behind `when`; and "a value with no case", unless Java makes the `switch` cover them all. For the constants of an enum it adds "if there is one": whether the enum has more isn't read |
  | A changed query, also in a MyBatis mapper file | "rows that match, rows that don't, and none at all" |

- **"No test found" is not "not tested".** Not seen: calls by reflection, requests to a URL (MockMvc), tests in Kotlin, tests in other
  repositories, and calls IntelliJ can't work out, for example because a class is missing that a build generates. A controller that is only
  tested by its URL therefore says "no test found".
- **"Reaches" is read from the code;** no test is run. A test that reaches a method may still skip some of its branches.
- **Opening:** double-click or Enter opens a method, a point at its line, or a test. **Copy as Text** copies the whole tab.
- **When:** it is filled last, after Hints and Flows, so it doesn't hold them up.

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
    method it overrides counts too, and so does a place where Java makes the call: the end of a `try (…)` for `close()`, a
    record's pattern, a `super()` that isn't written. A Javadoc link, an `import static` or a value written in an annotation
    doesn't. Test methods say "test code" instead;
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
  Find Usages. The Review Buddy tool window opens on its **Flow from here** tab. The menu doesn't have it in the code of an enum's
  constant, of a class inside a method, or of an anonymous class in a field.
- It draws the calls the method makes, numbered in the order they run, as a sequence diagram or as a flowchart. In the sequence diagram:
  - `if`/`else` and `switch` become `alt` blocks, a lone `if` an `opt`, loops `loop` blocks, and `catch` and `assert` an `opt`;
  - a branch with no calls isn't drawn: `if (late) { return null; } else { query(); }` is `opt unless late`;
  - `a || b()` puts `b()` in `opt only when …` (`!a` for `||`, `a` for `&&`), since it doesn't always run;
  - a call that can run two or more versions of a method (an interface's, or a parent's and its children's) becomes "one of these runs";
  - what a called method does in turn sits in an **activation bar** on its class (the thin box on its lifeline), so a
    loop or block under a call reads as that call's; a call with nothing drawn under it has no bar;
  - a long block label is broken into lines between words, and inside code only after `.`, `(`, `,` or `_` (a name too
    long for a whole line, before a capital letter), never with a hyphen. Mermaid would otherwise split a word that
    doesn't fit a narrow block (`items.remov-eIf`).
- **What fields run isn't drawn:** `new Job()` shows the calls written in Job's constructor, not a call that starts a field
  (`private final Rules rules = Rules.load();`), and no arrow at all when Job has no constructor of its own, not even for the calls of its parent's.
  The Flows tab and "How work gets here" do follow a change in such code up to who creates a Job.
- **A class with a name inside a method** (`class Late implements Rule { … }`) isn't drawn where it is written, only below a call that runs one of its
  methods. The code of a lambda or a `new Rule() { … }` is drawn at its place. "How work gets here" leads from any of the three to the method around it.
- **In the flowchart** each method is one box, and every call is one arrow. A method called twice has two arrows, so both kinds of picture
  show the same calls with the same numbers. An arrow says when its call runs, as in the Diagram tab. It stops at 490 arrows and says so,
  because Mermaid refuses more than 500.
- **How work gets here:** a list above the picture of the ways that lead to the method, one row for each:

  | Row | What it means |
  |---|---|
  | `None: only what it calls` | The picture starts at the method |
  | `POST /orders > OrderController.create > placeOrder` | A way from an entry point. These come first, the shortest first |
  | `Warmer.run > save · may be called dynamically (…)` | A way that starts at code nothing calls, with the reason |
  | `and 12 more` | Ways that aren't listed. This row can't be picked |

  - Pick a row, and that way is drawn in front of the method, which is marked "picked method". If there is only one way, it is
    picked at once.
  - Two ways from the same entry point are two rows. A method is never twice on one way, unless it runs on
    two objects of different classes.
  - Tests aren't ways. If nothing but tests can call the code, the row says "only tests call …"; where a library may call it as well
    (`Runnable.run`), it says that.
  - Limits: a way is followed for 20 calls, the callers of 500 methods are looked up, 50 ways are listed and 1,000 counted. The list
    says when one of them applies.
  - The ways are looked for in the background. The picture is there first when that takes long.
  - A call whose target IntelliJ can't work out, for example because a library isn't loaded or a build hasn't generated its classes yet, is on
    no way, and no step in the picture. The Overview's row "Not read" counts such calls for the flows of the branch.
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
  its size ("4 calls across 3 classes"). In the sequence diagram, above 5 classes (7 with a way in front), the least-used ones are
  drawn together as "Others".
- **Toolbar:**
  - **Sequence diagram** or **Flowchart**, remembered per project.
  - **Depth** (1–6, default 3): how many levels of calls to follow.
  - **Show simple calls**: the same setting as the Flows tab.
  - **Show Conditions**: on the flowchart's arrows, the same setting as the Diagram tab.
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
`%LOCALAPPDATA%\ReviewBuddy\build\distributions\ReviewBuddy-1.2.0.zip` → OK. The first install needs no restart.

**Updating** to a newer zip the same way asks for a restart: IntelliJ does that for every plugin installed from disk over
an older copy. On 2026.2 you can avoid it: uninstall Review Buddy, press OK, then install the new zip. IntelliJ may then
show "Restart advised", because it still holds some of the old copy in memory; the new one works meanwhile. On 2025.2
uninstalling asks for a restart too, once Review Buddy has been used.

**Review Buddy AI** (optional) installs the same way, from
`%LOCALAPPDATA%\ReviewBuddy\build-ai\distributions\ReviewBuddyAI-1.2.0.zip`. Install Review Buddy first. Without it IntelliJ
puts the add-on in place but doesn't load it, and says that it needs Review Buddy; the add-on starts once Review Buddy is
there.

**Removing the add-on:** Settings → Plugins → right-click Review Buddy AI → Uninstall → OK. On 2026.2 the bulb disappears at
once and Review Buddy goes on as before. IntelliJ may then show "Restart advised", because it still holds some of the
add-on in memory; that can wait. A saved key stays in IntelliJ's password store: to delete it,
empty the API key field and press OK before you uninstall.

## Layout

| Path | What lives there |
|---|---|
| `src/main/kotlin/.../reviewbuddy/diff` | Reads the branch's changes from git: base branch (or the "Compare with" one), merge-base, changed files, +/− counts, whether local master is behind its remote copy in a way that changes the diff; where HEAD points, read straight from `.git` for the 2-second check; making IntelliJ read again the files a checkout outside the IDE changed (`FreshFiles`); which part of the branch to show (`CompareScope`): all, what isn't committed, or one commit |
| `src/main/kotlin/.../reviewbuddy/settings` | What to compare, kept per project in `.idea/workspace.xml`: "Compare with" per repository, and the repository picked; the part of the branch shown, until the IDE closes |
| `src/main/kotlin/.../reviewbuddy/psi` | Compares the base and branch versions of each Java file member by member |
| `src/main/kotlin/.../reviewbuddy/sql` | MyBatis mapper XML read from its text: statements by id, compared statement by statement, and the SQL shape that same-edit groups use; `MigrationTables`: which tables a migration changes (`TableNames` for SQL, `ChangeLogTables` for Liquibase, `TableChanges` for what is left at the end); `TableUses`: every place that uses a table (`RepositoryCalls` for `orders.save(order)` and the like, `MapperSql` for a mapper's statement, `SqlText` to tell SQL from a sentence) |
| `src/main/kotlin/.../reviewbuddy/changes` | Importance groups and the Overview's texts |
| `src/main/kotlin/.../reviewbuddy/graph` | Entry points, callers up / callees down, flows, reading order, the effort score, simple calls; caller counts (shared by the gutter markers and the Hints tab); every entry point of the project, found through the index (`ProjectEntryPoints`); any method's calls in the order they run, with if/else, switch, loops, catch and `a \|\| b()` as blocks (for "Flow from here", and as `RunOrder` for the order of the Flows tab's steps); client chains: setup steps and calls to another server (`ClientChains`); every way that leads to a method (`WayFinder`); from a send to its listeners (`MessageLinks`) and the names both use (`MessageNames`); under which conditions a call runs (`Conditions`) |
| `src/main/kotlin/.../reviewbuddy/diagram` | Flows as Mermaid text (flowchart and sequence), with a map from each box or message back to its method; what passes between the Diagram tab and Flow Lens; "Flow from here" as a numbered sequence diagram or a flowchart, with a way to the method in front of it, its filters, size line and reached-from line; block labels broken into lines that fit the block (`BlockLabels`) |
| `src/main/kotlin/.../reviewbuddy/hints` | Risk hints, one class per rule in `rules/` (public signature changed, public method deleted, `@Transactional`, repository queries, outbound calls, Kafka, migrations, empty `catch`, new and removed config keys), the engine that runs them and the YAML/properties key reader (`ConfigKeys`, `YamlKeys`: anchors, merge keys and flow maps as Spring reads them); `rules/ClientCalls` and `rules/ParentClasses` find which variable holds a client; the review guide's Markdown reader |
| `src/main/kotlin/.../reviewbuddy/testing` | "What to test": the nearest tests that reach a changed method (`TestFinder`), what a framework runs and what a test mocks (`TestCode`), the points worth a test (`TestPoints`), and all of it for a branch (`TestMapBuilder`) |
| `src/main/kotlin/.../reviewbuddy/dependencies` | Changed versions. Maven: a pom read from its text (`PomFile`), parents, properties, profiles and BOMs put together (`MavenProject`), how big a jump is (`VersionJump`), the poms on this computer (`LocalMavenRepository`), and the hints (`DependencyHints`). Gradle: a script read from its text (`GradleScript`, `GradleFile`), the catalog (`VersionCatalog`), the build put together (`GradleProject`), Gradle's cache (`LocalGradleCache`), and the hints (`GradleHints`). Both share the wording (`VersionWords`) |
| `src/main/kotlin/.../reviewbuddy/review` | Reviewed ticks per branch (and apart for a single commit and for uncommitted work), and the code fingerprints that clear them after an edit |
| `src/main/kotlin/.../reviewbuddy/tour` | The tour's steps (reading order, then the files with no member to stop at) and the author's notes in `.reviewbuddy/tours/<branch>.json`: read, written, matched to steps, compared with the branch's last commit |
| `src/main/kotlin/.../reviewbuddy/ui` | Tool window: the shared model (one per project, also used by the editor), the Overview, Flows, Diagram, Hints, What to test, Tour, Flow from here, Entry points and Table tabs, the right-click actions "Flow from here" and "Who Uses This Table", the gutter markers, the Flow Lens host (JCEF; `FlowLensBrowser` has every picture copied whole, `WheelSteps` collects a gentle pinch), open and diff |
| `scripts/make-demo-repo.ps1`, `scripts/demo-stand-ins` | Builds a demo repo to try the plugin on (see above) |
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
