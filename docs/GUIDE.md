# Review Buddy: user guide

Review Buddy is a plugin for IntelliJ IDEA. It helps you review a Java branch that you don't know. This guide is for a Java
developer who has never seen it. The pictures come from IntelliJ IDEA 2025.2.6 and the small demo project that you can build
yourself.

| What do I want to know? | Where | Section |
|---|---|---|
| What did this branch change, and how much? | **Overview** tab | [Overview](#overview) |
| Which requests, messages or jobs are affected? In what order do I read? | **Flows** tab | [Flows](#flows) |
| What does one of these paths look like? | **Diagram** tab | [Diagram](#diagram) |
| What could go wrong after the merge? | **Hints** tab | [Hints](#hints) |
| Which changed methods have no test? | **What to test** tab | [What to test](#what-to-test) |
| Can something lead me through the changes one by one? | **Tour** tab | [Tour](#tour) |
| What does this method do, and how does work get to it? | **Flow from here** tab | [Flow from here](#flow-from-here) |
| Where does work come in, in the whole project? | **Entry points** tab | [Entry points](#entry-points) |
| Which code uses this table of the database? | **Table** tab | [Table](#table) |
| What is in one commit, or in what I haven't committed? | **Compare with** | [Only a part of the branch](#only-a-part-of-the-branch) |
| Did the branch change the method I am looking at? | Icon beside the code | [Icons in the editor](#icons-in-the-editor) |
| Can an AI explain a flow to me? | Optional add-on | [The AI add-on](#the-ai-add-on) |
| How do I install it, and try it? | | [Install](#install), [First five minutes](#first-five-minutes) |
| In which order do I use all this? | | [A review routine](#a-review-routine) |
| Where can I trust it, and where do I look myself? | | [What you can rely on](#what-you-can-rely-on) |
| Why do I see nothing? | | [Problems and answers](#problems-and-answers) |

## What it is for

A pull request shows changed files in the order of their names. That tells you *what* changed, but not where a request comes in, what
runs after what, and which change matters most.

Review Buddy compares the branch you have checked out with `master`. It finds the changed methods and follows the calls back to the
place where work enters the code: an HTTP endpoint, a Kafka listener, a scheduled job. We call such a place an **entry point**, and
the path from there to the changes a **flow**.

It helps most in three situations:

| Situation | What helps |
|---|---|
| A big pull request | Flows gives you an order to read in, and ticks for what you have read. Same edits in many methods become one row |
| A service you don't know | Entry points lists where work comes in. Diagram and Flow from here show how the code hangs together |
| Before you raise your own pull request | Hints shows what a reviewer will ask about, and What to test which changes no test reaches. In Tour you can leave notes for the reviewer |

**What it is not for:**

- It doesn't find bugs for you and doesn't say whether a change is right. It shows you where to look.
- It doesn't run your code, your tests or your build.
- It doesn't write comments on GitHub or any other server.
- It follows calls in **Java** code, and in the SQL of MyBatis mapper files. Files in other languages are listed in the Overview, but
  they are on no flow.

**Review Buddy itself has no AI and sends nothing anywhere.** AI is only in the [add-on](#the-ai-add-on), which you can leave out.

## Install

You need IntelliJ IDEA 2025.2 or newer. Both plugins are checked against 2025.2.6 and 2026.2.5. Review Buddy itself is also checked against 2026.3.2.

### Get the zips

The quick way: download `ReviewBuddy-1.2.0.zip` from the [releases page](https://github.com/ravivarmachaluvadi/review-buddy/releases). Your browser may unpack it by itself; the plugin needs the zip.

Or build it yourself:

There are two zips, and the second is optional. Both are built from this repository. You need git and a JDK, version 17 or newer; the first
build downloads over 1 GB.

```powershell
./gradlew buildPlugin
```

| Plugin | Zip, in `%LOCALAPPDATA%\ReviewBuddy\` |
|---|---|
| Review Buddy | `build\distributions\ReviewBuddy-1.2.0.zip` |
| Review Buddy AI (optional) | `build-ai\distributions\ReviewBuddyAI-1.2.0.zip` |

### Install Review Buddy

1. In IntelliJ, open **Settings** and choose **Plugins**.
2. Click the gear icon at the top, then **Install Plugin from Disk…**
3. Pick `ReviewBuddy-1.2.0.zip`. Don't unpack it.
4. Press **OK**. The first install needs no restart.

![The gear menu on the Plugins page, with "Install Plugin from Disk…"](images/guide-install.png)

You now have an icon called **Review Buddy** on the right edge of the window.

### Install the AI add-on, if you want it

Do the same with `ReviewBuddyAI-1.2.0.zip`, **after** Review Buddy. Without Review Buddy, IntelliJ doesn't load the add-on. Nothing is sent to an
AI just because the add-on is there: see [the AI add-on](#the-ai-add-on).

### Update

Install the newer zip the same way. IntelliJ then asks for a restart.

### Remove

1. **Settings → Plugins → Installed**. Search for `Review Buddy`.
2. Right-click the plugin, choose **Uninstall**, press **OK**. IntelliJ may ask for a restart.

The add-on can go alone; Review Buddy works on without it. Two things stay behind when you remove the add-on, so delete them first if you want
them gone:

- **a saved API key**: empty the **API key** field in the add-on's settings and press **OK**;
- **kept answers**: **Tools → Review Buddy AI: Earlier Answers…**, then **Delete All…**

## First five minutes

The demo is a small web shop in Java. Its branch `feature/order-discount` adds discount codes to orders. It has one of every kind of
change that Review Buddy knows.

**1. Build the demo.** You need git and a JDK, version 21 or newer. In PowerShell, in the folder of this repository:

```powershell
./scripts/make-demo-repo.ps1 -Force
```

The demo is now in `%LOCALAPPDATA%\ReviewBuddy\demo-repo`. `-Force` replaces an older demo there.

**2. Open that folder in IntelliJ.** If IntelliJ says "Maven 'demo-repo' build scripts found", click **Skip**: the demo is ready without Maven.
Haven't installed the plugin yet? This opens a separate test IntelliJ that already has it:

```powershell
./gradlew runIde -PopenProject="$env:LOCALAPPDATA\ReviewBuddy\demo-repo"
```

**3. Click the Review Buddy icon on the right edge.** The **Overview** opens. It says 20 files changed, 22 methods changed, reached from 7 entry
points. If the tab names don't all fit, the rest are behind the small arrow to their right. Or drag the left edge of the tool window to make it wider.

![IntelliJ with the demo project, and Review Buddy's Overview on the right](images/guide-window.png)

**4. Click Flows.** The first flow is `POST /orders`. Its changed methods are numbered in the order to read them. Double-click
`OrderService.placeOrder` to open it. When you have read it, tick its box. Here two of 39 are ticked:

![The Flows tab with two methods ticked](images/guide-flows.png)

**5. Click Diagram.** You see the same flow as a picture. An arrow says when its call runs: "if discountCode != null". Double-click a box to open its method.

![The Diagram tab with POST /orders as a flowchart](images/guide-diagram.png)

**6. Click Hints.** There are 15 hints. Under **Empty catch** you find `PaymentClient.charge`: when the payment call fails, nobody notices. Double-click
the hint to go to the line.

![The Hints tab](images/guide-hints.png)

**7. Click What to test.** It says "12 of 17 changed methods: no test found that reaches them". `OrderService.placeOrder` is one of them, and below it stands what a
test should try: a discount code with null and with a value.

![The What to test tab](images/guide-test.png)

**8. Click Tour, then the right arrow** (**Next Step**), twice. The change opens on the left. On the right is a note from the author of the branch.

![The Tour at step 2: the change on the left, the author's note and the steps on the right](images/guide-tour.png)

**9. Open `OrderController.java`. Right-click the name of the method `create`, and choose Flow from here.**

![The editor's right-click menu with "Flow from here"](images/guide-menu.png)

You get the calls that this method makes, in the order they run. If they come as boxes and arrows, choose **Sequence diagram** at the top left. The box "opt" says that
the discount is applied only if there is a discount code.

![The Flow from here tab for OrderController.create](images/guide-from-here.png)

That's all. Now try it on a branch of your own: check it out, and open the tool window.

## The tabs

In every tab with a list:

| Do this | To |
|---|---|
| Double-click, or Enter | Open the code. In the Tour: open the change |
| Ctrl+D, or **Show Diff Against Base** in the toolbar | See the change: old code on the left, new code on the right |
| **Refresh** in the toolbar | Compare again |

You seldom need Refresh. Review Buddy compares again by itself when you commit or check out another branch, also in a terminal. After
`git fetch` alone, press Refresh.

**Only committed changes count**, just as in a pull request. The change view does show your local file, with edits you haven't
committed. To look at those edits alone, see [the next part](#only-a-part-of-the-branch).

### Only a part of the branch

Click **Compare with: master** in the Overview's toolbar:

![The list "Compare with", with "Not committed yet" and "One commit" at the top](images/guide-compare.png)

| Choose | All tabs then show |
|---|---|
| **Not committed yet** | Your files against the last commit, staged or not, with new files. Good before you commit |
| **One commit** | That commit alone. Good when a branch was made step by step, or to look only at the last fix |
| A branch, or **Automatic** | The whole branch again |

A line at the top of every tab says that you see only a part. **Show the whole branch** in it takes you back:

![The Overview of one commit](images/guide-commit.png)

- **Ticks are kept apart.** A tick in one commit doesn't count for the whole branch.
- **Not committed yet** doesn't follow your typing. When you edited a file, the tab says so: press **Refresh**.
- **An older commit can miss flows.** IntelliJ knows only today's code. If later commits changed the same code, the line at the top says how many files are
  different today. The list of changes, the hints and the diffs are always the commit's own.

### Overview

![The Overview tab](images/guide-overview.png)

**What it shows.** Two parts. **Summary** has the branch, its commits, how much changed, and from which entry points the changes are reached. **Changed files** has
each file once, with what happened to it, its lines, and under it the changed classes, methods and fields.

Click a title to close or open its part. IntelliJ remembers it. A closed Summary still shows the main numbers in one line.

**How to read it.** The files stand in groups, and the groups come in order of importance:

| Group | What is in it |
|---|---|
| Core logic | Source code that is in no other group, and MyBatis mapper files |
| API contract | Controllers, Feign clients, OpenAPI and other interface files |
| Config & migrations | YAML, properties, build files, SQL, `@Configuration` classes |
| Tests | Test code |
| Docs & other | The rest |
| Mechanical | Only whitespace or imports changed. Starts closed, because you can skip it |

Each method has a label: **Added**, **Modified**, **Deleted**, **Signature changed** (its parameters, return type, visibility, `static` or `throws`) or
**Mechanical** (whitespace only).

**Same edit in many methods.** When several methods had the same lines changed, you see one row, such as "Same edit in 20 methods", with the methods
under it. Read it once.

**Compare with.** Review Buddy picks the first of `master`, `main`, `origin/master` and `origin/main` that exists. Click **Compare with: master** to
pick another branch. Your choice is kept for this repository. The list also has [one commit and uncommitted work](#only-a-part-of-the-branch).

**One real use.** A pull request changes 60 methods. The line "9 in main code, 51 in tests" tells you at once that only a few of them need
careful reading.

**Not read.** This row stands in the Summary only if there is code that Review Buddy can't follow: Kotlin, Groovy or Scala files, Java files outside the project's
source folders, or a changed file with a syntax error. Calls in that code are missing in all tabs. "Outside the project's source folders" usually means that a module isn't
imported: load the whole Maven or Gradle project, then press **Refresh**.

The row also counts the calls that IntelliJ can't follow, and says what they need: "30 of 366 calls need 6 classes, such as ResponseStatusException and JpaRepository,
which IntelliJ doesn't know: what they run isn't shown." Such classes come from a library that isn't loaded, are made by a build that hasn't run yet, or are written in a language
your IntelliJ has no plugin for. If the line names Lombok, switch on IntelliJ's Lombok plugin.

**Its limits.** Single changes are listed only for Java (classes, methods, fields) and for MyBatis statements. For any other file you see just the file.

### Flows

The picture is in [step 4 above](#first-five-minutes).

**What it shows.** One block for each entry point that reaches a change. Under it, indented, are the calls that lead to the changed methods.

**How to read it.**

| You see | It means |
|---|---|
| `POST /orders`, `Kafka orders.placed`, `main Reprice` … | The entry point: here work comes in |
| A number and a tick box | A changed method. The number is its place in the reading order |
| Green, blue, orange | Added, Modified, Signature changed |
| No number | An unchanged step on the way |
| by message, Kafka orders.placed | The step before sends a message, and this method receives it |
| sends to Kafka … | A message is sent, but no receiver was found. The row says why |
| by event, OrderPlaced, after the commit | The step before publishes a Spring event, and this method hears it once the data is saved |
| publishes event OrderPlaced … | An event is published, and there is more to know: nobody hears it, or it leaves the application |
| starts a transaction, in a transaction of its own | From here on, everything is saved together or not at all. Hover over it to see the annotation |
| in the finished transaction | It runs after the commit, and Spring starts no new transaction. What it saves may be lost, without an error. `REQUIRES_NEW` cures that |
| in another thread | It runs beside the code above, and outside its transaction |
| *outside this project* | A call to a library |
| new call | A changed method now calls this, and didn't before |
| no longer calls … (struck through) | The old version called this, and the new one doesn't |

Review Buddy knows many kinds of entry points: endpoints, listeners, jobs, start-up code, `main` and more. The list is under [Entry points](#entry-points). Flows also
starts at methods that only a library calls, such as a servlet `Filter`.

**From a sender to its receiver.** A flow doesn't stop where a message is sent. If a method in the project listens to the same Kafka topic, RabbitMQ queue or JMS
destination, the flow goes on there. In this picture placing an order leads to the payment, the receipt and the stock, over three messages:

![A flow that goes on by message](images/guide-messages.png)

- This is a bigger demo. `./scripts/make-demo-repo.ps1 -Force -Messages` builds it, in place of the other one.
- The name may stand in the code or in `application.yml`. If only the running program knows it, there is no link, and the row says so.
- The link means that the names are the same. Whether both programs use the same message server, Review Buddy can't know.
- Not followed: Kafka Streams, Spring Cloud Stream, `@SendTo`, and queues that are set up in `@Bean` methods.

**From an event to who hears it.** Inside one Spring application, `publishEvent(new OrderPlaced(…))` calls nobody by name, so an editor's search ends there. Review Buddy goes on to
each `@EventListener` for that event, and says when it runs: before or after the commit, or in another thread. "if the event is OnlineOrder" means that this listener hears
only some of the events that this line can publish. It also sees through a method of your own that only hands the event on to Spring. Here three methods hear about a new order:

![An event and the three methods that hear it](images/guide-events.png)

- This is a demo of its own too: `./scripts/make-demo-repo.ps1 -Force -Events`.
- The stock is reserved at once, so inside the transaction, and by a call to another service. The Hints tab warns about that: "Call to another service in a transaction".

Three mistakes with events make no error at all: the listener just never runs. Review Buddy says so. "heard only in a transaction, and none is seen": the listener waits for a commit, and
nothing here starts a transaction. "not heard, the transaction is over by then": a listener that runs after the commit publishes a second event, and who waits for a commit there waits
for nothing. "Orders.on won't hear it": it waits for a `Changed<Order>`, and a plain `new Changed<Order>(…)` doesn't know its `Order` when it runs.

**Where a transaction starts and ends.** `@Transactional` stands on one method, but it counts for all that this method calls. So the steps say where one starts, where another one
begins inside it, and where work goes to another thread and leaves it. They follow Spring's rules, also the one that surprises most: a method that calls its *own* class's `@Transactional`
method starts nothing. Transactions that are set up in XML or by a pointcut aren't seen.

**Effort 4 of 5** is a guess at how much work the review is. The grey line under it shows the sum. It counts changed methods, signatures, flows and
hints:

| Points | Effort |
|---|---|
| up to 5 | 1 |
| up to 15 | 2 |
| up to 35 | 3 |
| up to 70 | 4 |
| more | 5 |

**Ticks** are yours alone. They are kept for each branch on your computer, never in git. If the method's code changes later, its tick goes away and
the row says "changed since you ticked it". Reformatting keeps the tick.

**Not on any flow** lists the changes that no entry point reaches, each with the reason. Read them too: see
["not on any flow"](#not-on-any-flow) below.

**In the toolbar:** **Show Simple Calls** (the eye) also shows getters, setters and builder steps, which are left out at first. **Copy as Mermaid** copies
the flow as the text of a diagram (see [Diagram](#diagram) for how to paste it). **Copy as Text** copies the whole tab with your ticks.

**One real use.** In the demo, `DiscountPolicy.apply` is on two flows: `POST /orders` and `main Reprice`. So you know that both must be
tested.

**Its limits.** Review Buddy reads the code and doesn't run it.

- Calls made by reflection or put together at run time are not followed. Where such a call names a method in quotes, the method says so.
- Where a call goes to an interface with several implementations, all that fit are followed, though only one runs.
- It looks at most 8 calls up for an entry point, and shows two levels of calls below a changed method. The lines above the list say when that leaves something out.
- A flow has one way to each changed method, the shortest. [Flow from here](#flow-from-here) lists all ways.

If everything in your application goes through one method such as `execute(Command)`, every endpoint seems to reach every command. The top of the tab
then says "only through calls that can run any of 20 or more classes". Don't take those flows as proof.

### Diagram

**What it shows.** One flow as a picture. Pick the flow in the first list, or select it in the Flows tab before. In the second list, choose
**Flowchart** (picture in [step 5](#first-five-minutes)) or **Sequence diagram**:

![The same flow as a sequence diagram](images/guide-sequence.png)

**How to read it.** The colours are explained above the picture. They differ from those in the Flows tab: here Added is green, Modified yellow, and
Signature changed red. A cylinder is an SQL statement. In the flowchart, a dashed arrow with "no longer" is a call
that the branch took out, and a dotted arrow is a message.

**When does a call run?** In the flowchart, text on an arrow, such as "if discountCode != null", says that the call runs only then. No text means that it always runs. A long
condition is cut short; rest the mouse on it to read it whole. **Show Conditions** in the toolbar switches the texts off and on. The sequence diagram of this tab doesn't show conditions;
the one of [Flow from here](#flow-from-here) does.

| Do this | To |
|---|---|
| Double-click a box or an arrow | Open its method |
| Click a box, then use ← and → | Walk along the path; the editor follows |
| Put the cursor in a method in the editor | Light up its box |
| **Fit**, at the bottom right | See the whole picture |
| Click the percentage, type `75`, press Enter | Zoom to exactly that. 2 to 800 is possible |
| Ctrl and the mouse wheel, or two fingers | Zoom in and out |
| **Changed Paths Only** (the funnel) | Keep only the paths that lead to a change |
| **Open in Browser** | See it large, in your web browser |

**One real use.** Show the reviewers of your pull request the path you changed. Press **Copy as Mermaid** and paste the text between these two
lines; GitHub then draws it:

````text
```mermaid
(the copied text)
```
````

A sequence diagram in several parts already comes with these lines.

**Its limits.** A sequence diagram with more than 5 participants comes in parts; choose the part in a third list. A large flow gets hard to read: switch
**Changed Paths Only** on.

### Hints

**What it shows.** Changes in the main code that often cause trouble after a merge. Each group starts with a line on why it matters. A hint isn't
an error. It is a question to ask.

**All 13 rules:**

| Rule | You see it when | Ask yourself |
|---|---|---|
| Public signature changed | A public or protected method has other parameters, another return type, `throws`, `static` or visibility | Who else calls it, outside this repository too? |
| Public method deleted | A public or protected method, or a whole public class, is gone. The hint names the module it was in | Does another service or library still use it? |
| Deleted method still named in the code | A method is gone, but `getMethod("verify")` or a similar call still names it. The build stays green | Does that call mean this method? |
| @Transactional changed | It was added, removed or changed, or a class now calls its own transactional method | What is rolled back when something fails? |
| Call to another service in a transaction | A request, mail or message goes out while a transaction is open, and the branch changed something on that way | Can it happen after the transaction? What if the other side is slow? |
| Repository query changed | A Spring Data, `@Query` or MyBatis query is new or changed | Is there an index? Are these the same rows as before? |
| New outbound call | New call through RestTemplate, RestClient, WebClient or an HttpClient; a Feign client | What if the other side is slow or down? |
| Kafka listener or topic changed | `@KafkaListener` was added, removed or changed, or there is a new `KafkaTemplate.send` | Does the team on the other side know? |
| Database migration changed | A Flyway or Liquibase file, or a script in an `upgrade` folder, was added, edited or deleted. The hint says which tables it drops, renames, changes or creates | Did this one already run somewhere? Which code uses these tables? |
| Empty catch | A new `catch` with nothing in it | Who notices the error? |
| New config key | A key in `application*` or `bootstrap*` files, or in `@Value`, that wasn't there | Has every environment a value? |
| Config key removed | A key that was there is gone. A renamed key is one removed and one new | Does anything still read it? |
| Dependency version changed | A library, BOM, parent or build plugin has another version | What do the release notes say? |

**The version hint** works for Maven and Gradle. An example from the demo: "com.google.code.gson:gson 2.10.1 → 2.13.2 (minor) · used by shop".

| Topic | Maven | Gradle |
|---|---|---|
| Where versions are read | `pom.xml`: properties, parents, profiles, BOMs | Groovy and Kotlin scripts, `gradle.properties`, `libs.versions.toml`, `buildSrc` |
| Outside BOMs are looked up in | The Maven folder on your computer | Gradle's cache or the Maven folder on your computer |
| Not seen | Dependencies added or removed; the project's own version | The same, and versions in Kotlin or Java constants, and `substitute` or `useVersion` rules |

- "patch", "minor" or "major" says how big the step is. Look at a major one first.
- "used by" names the modules that list the library themselves.
- "at least" means that Review Buddy couldn't read everything it needed for the count.
- Nothing is downloaded and no build script is run.

**The review guide.** If your repository has a file `REVIEW_GUIDE.md` (or `.reviewbuddy/guide.md`), its list items appear below the hints as tick boxes. Write
it as a normal Markdown list. The whole team then checks the same points. Ticks are kept for each branch on your computer.

![The lower half of the Hints tab, with the review guide's tick boxes](images/guide-review-guide.png)

**One real use.** Before you raise a pull request, look at **New config key**. In the demo it names 5 new keys. Is there a value for each in
production?

**Its limits.** Test code isn't checked. "No risk hints" means that these 13 rules found nothing, not that the change is safe. Callers are
counted only in the project you have open.

### What to test

The picture is in [step 7 above](#first-five-minutes).

**What it shows.** For each flow, the changed methods. First those that no test in the project reaches, then the others with their nearest tests.

**How to read it.**

| You see | It means |
|---|---|
| no test found that reaches it | No test calls this method, not even through other methods |
| 1 test calls it | A test calls it directly. Its name stands below |
| 1 test reaches it, through 1 other method | A test calls something that calls it |
| branch `code.startsWith("VIP")`: true and false | A new condition. Try both sides |
| limit … : try below, at and above the limit | A new or changed limit. Mistakes sit right at the edge |

Double-click opens the method, the line or the test. **Copy as Text** copies the list, for example into your review.

**One real use.** You are about to approve. The list says that nobody tests placing an order without a discount code. That is a good question for the author.

**Its limits.** "No test found" is not the same as "not tested". A test that calls a URL (MockMvc) isn't seen, so for controllers it is a weak sign. Neither are tests in
other repositories or in Kotlin. And a test that reaches a method may still skip a part of it.

A test isn't listed when it can't run the method: when it uses a stand-in object (a mock) instead of the real one, or when its module doesn't have the class.

### Tour

The picture is in [step 8 above](#first-five-minutes).

**What it shows.** Every change as one step, in the reading order. After the methods come changed files that have no methods, such as `application.yml`.

**How to use it.**

| Button | What it does |
|---|---|
| **Next Step**, **Previous Step** (arrows) | Open the next or the previous change |
| **Reviewed, Next** (tick), or Ctrl+Enter | Tick this step and go on |
| **Skip Reviewed** (funnel) | Next passes over steps you have ticked |
| **Edit Note…** | Write a note on this step |
| **Edit Branch Note…** | Write what the whole branch is for |

The ticks are the same as in the Flows tab.

**Notes for the reviewer.** You are the author? Write notes on the steps that need a word. They are saved in `.reviewbuddy/tours/<branch>.json`.
**Commit that file with your branch**, or the reviewer won't see the notes. The reviewer checks out the branch and opens the Tour.

**One real use.** The author of the demo wrote on step 2: "The discount is applied before saving, so the stored total is already final. A null code means
no discount." That saves you a question.

**Its limits.** The notes travel only with the branch. They aren't comments on GitHub. If a method was renamed later, its note is listed under "Notes
that match no step".

### Flow from here

The picture is in [step 9 above](#first-five-minutes).

**What it shows.** The calls that one method makes, in the order they run, and the ways that lead to it. It works for **any** Java method, also without a branch to review.

**How to open it.** Right-click in a method and choose **Flow from here**.

**Two kinds of picture.** At the top left, choose **Sequence diagram** (who calls whom, from top to bottom) or **Flowchart** (boxes and arrows, as in the Diagram tab). Both
show the same calls with the same numbers.

**How work gets here.** The list above the picture has every way that leads to the method. Pick one, and it is drawn in front of the method. Here is
`OrderService.calculateTotal`, reached by two requests:

![The list "How work gets here", with the way from POST /orders picked](images/guide-ways.png)

A way can also start at code that nothing calls. The row then says why. Very long lists are cut at 50 ways, and the list says so.

In the sequence diagram:

| You see | It means |
|---|---|
| opt | Runs only sometimes: a lone `if`, or a `catch` |
| alt | One of several: `if`/`else`, `switch` |
| loop | A loop |
| one of these runs | The interface has two or more implementations |
| A dashed arrow with "· RPC" | A call to another server |

In the flowchart the same conditions stand on the arrows.

**In the toolbar:** **Depth** (1 to 6, at first 3) is how many levels of calls it follows. **Show Library Calls** and **Show Private Methods** hide or show
those calls. Click a step and use ← and → to walk through the code in the order it runs. The picture follows when you edit the code.

**One real use.** You have to change a service that you have never seen. Start at its endpoint and see what happens, before you read any file.

**Its limits.** It shows everything that *can* run, not what does run for one request. Above 5 classes, the least used ones are drawn together as "Others". A method that comes up again below itself is
marked "recursive, not expanded". When it can run on another kind of object the second time, open "Flow from here" on the method that calls it to see what else can run.

### Entry points

![The Entry points tab](images/guide-entry-points.png)

**What it shows.** Every place in the project's main code where work comes in, by kind. It needs no branch to review, and no git.

| Kind | For example |
|---|---|
| HTTP and the like | Spring and JAX-RS endpoints, servlets, actuator endpoints, GraphQL, gRPC, WebSocket. "POST …/" means that another class says how the address begins (JAX-RS) |
| Messages | Kafka, RabbitMQ, JMS, SQS, Pulsar, RocketMQ, Spring Cloud Stream |
| Jobs | `@Scheduled`, Quartz, Spring Batch, XXL-Job |
| AI tools | Methods that a language model may call: `@Tool`, `@McpTool` |
| Events and start-up | `@EventListener`, `CommandLineRunner`, `@PostConstruct`, `main` |
| Closed at first | Exception handlers, `@Bean` methods and aspects: they bring no work in |

Your team's own annotation counts too, if it carries one of these: an `@OnOrders` with `@KafkaListener` on it is a Kafka listener.

**How to use it.** Type in the filter: a part of a path, a topic, a class or a method. Double-click opens the method. Right-click has **Flow from here**. The orange text says what your
branch changes there, or how many changed methods can be reached from there.

**One real use.** You get a ticket about `/orders/{id}/total` in a service that you don't know. Type `total`, right-click the row, choose **Flow from here**: you see all it does.

**Its limits.** Addresses that are put together at run time aren't seen, such as a `RouterFunction` or the settings of a gateway. Neither is code that isn't Java. Actuator endpoints are shown under `/actuator`, also if your settings move them. After an edit the list
says that it is older: press **Refresh**.

### Table

**What it shows.** Every place in the code that writes or reads one table of the database: queries, and calls such as `orders.save(order)`. Below them, the entity and repository for it. The tab isn't there at first: it comes with your first question.

![The Table tab for the table orders](images/guide-table.png)

**How to use it.** Right-click an entity, a query, a statement of a mapper file or a table's name in an SQL file, and choose **Who Uses This Table**. Or type another name into the tab's
box and press Enter. Double-click opens the place. Right-click a row for **Flow from here**, which also shows how work gets there.

**One real use.** A pull request drops a column of `orders`. The hint about the migration names the table. Right-click the hint and choose
**Who Uses orders**: you get the queries that may still read the column, also those in
files that the pull request doesn't touch.

**Its limits.** It finds what is written in the code. A name that is put together at run time, a view or a trigger isn't seen, so an empty list doesn't prove that nobody uses the table.
Saving one entity can save others with it; those tables' lists don't say so.

### Icons in the editor

![A Review Buddy icon beside each changed method, with its tooltip](images/guide-gutter.png)

**What it shows.** A small icon beside each method that the branch added or changed. Rest the mouse on it to see how it changed, how many callers it
has, and from where it is reached. Click it to see the change.

**One real use.** You read a class and wonder what is new in it. The icons tell you, without the tool window.

**Its limits.** Deleted methods, fields and classes have no icon. To switch the icons off: **Settings → Editor → General → Gutter Icons**, "Review
Buddy: changed methods".

## What you can rely on

We compared Review Buddy with lists made from the source code by another program, on twenty-seven public pull requests, twenty-two of them with 108 to 800 changed files.

| You can rely on | Look yourself |
|---|---|
| The changed methods and fields of Java files | Files in other languages: only their names are listed |
| Each step of a flow: this method does call that one | Which of several implementations runs. "One of these runs" means that the code doesn't tell. All that fit the type are listed, also when every caller passes the same one |
| The condition on an arrow | An early `return` or `throw` above the call. It isn't shown as a condition |
| The way up from a change to where an object is created | What creating an object runs further down: the first values of its fields aren't shown below `new Order()` |
| The entry points that are listed | Addresses and calls that are put together at run time, or made by reflection |
| Steps from one class to another that the code names | Handlers the code finds by reflection, one class for each command. A call seems to lead to all of them, also to those that can't be meant |
| The tests that What to test names | "No test found". A test may call the URL instead |

**A missing flow is no proof.** "Not on any flow" means that Review Buddy found no way, not that there is none. The reason beside it says where the search ended.

**The project has to be imported whole.** If IntelliJ doesn't know a library, if a class that the build generates isn't there yet, or if Lombok's plugin is switched off, some calls are missing. The Overview's row **Not read** then says how many, and names the classes. Build the project once, then press **Refresh**. The row counts the calls in the methods that the flows show and in changed methods; a caller elsewhere that can't be followed isn't counted.

**Large pull requests take a while.** With about 300 changed files the Overview is there after 10 to 30 seconds, and the flows after one to two more minutes. In a very large project
the flows took three to five minutes. You can work in the meantime.

## A review routine

```mermaid
flowchart TD
    A["Check out the branch"] --> B["Overview<br>What is it, how big?"]
    B --> C["Hints<br>What could go wrong?"]
    C --> D["Flows or Tour<br>Read and tick"]
    D --> E{"Hard to follow?"}
    E -- yes --> F["Diagram or<br>Flow from here"]
    F --> D
    E -- no --> G["Not on any flow<br>Read what is left"]
    G --> T["What to test<br>What has no test?"]
    T --> H["Review guide<br>Tick the points"]
    H --> I["Write your review"]
```

1. **Overview, one minute.** Read the commits and the counts. Is there a yellow line about `origin/master`? Click its link first, or you will review changes
   of others.
2. **Hints, two minutes.** Don't solve them yet. Remember them as questions while you read.
3. **Flows or Tour, most of your time.** Go in the order of the numbers. Use the Tour if the author left notes, or if you like one step at a time. Use Flows if
   you want to see the whole path.
4. **Tick only what you have understood.** When the author pushes a fix, update your branch. Methods that changed again lose their tick, so you see what to read
   again. **Compare with › One commit** shows the fix alone.
5. **Diagram or Flow from here, when you are lost.**
6. **What is left.** Read "Not on any flow".
7. **What to test, two minutes.** Which changed methods does no test reach? Which of them matter?
8. **Go back to the hints.** Can you answer each one from the code? If not, that is a good question for the author.
9. **Tick the review guide**, if your team has one.
10. **Write your review** where you always do. **Copy as Text** in the Flows tab gives you a list with your ticks to paste.

**Before your own pull request:** look at **Compare with › Not committed yet** and commit. Then go through steps 2, 6, 7 and 9 as if you were the reviewer. Add notes in the Tour and commit them.

## The AI add-on

**Review Buddy AI** is a second plugin. It asks a language model to explain one flow. You choose the model. At first none is set, and then
nothing can be sent.

> **Not for company code with an outside AI.** Don't send code of your employer or of a client to an AI outside the company, unless they allow it. That
> includes copying the text into a chat, and AI agents (see below). If you aren't sure, ask first. A model on your own computer keeps the code
> there, but your company may have a rule for that too.

### Set it up with a local model

You need a program that runs models on your computer, such as LM Studio or Ollama, with its server started and a model loaded.

1. Open **Settings → Tools → Review Buddy AI**.
2. **Provider:** `OpenAI-compatible server`.
3. **Base URL:** `http://localhost:1234/v1` for LM Studio, `http://localhost:11434/v1` for Ollama.
4. **API key:** leave it empty if the server needs none.
5. **Model:** press **Get Models** and pick one, or type its name.
6. Press **Test**. It asks the model to say hello, and sends no code. Then press **OK**.

![The add-on's settings for LM Studio](images/guide-ai-settings.png)

The same setting works for a company gateway: enter its address. There is also the provider `Claude`. That is an outside AI: it needs an API key, and each
question costs a little.

### Ask about a flow

1. Pick a flow in the **Flows**, **Diagram** or **Flow from here** tab.
2. Click the bulb at the end of the toolbar, **Explain This Flow…**
3. A preview opens. **It shows exactly the text that would be sent.** Read it.
4. Press **Send**, or **Copy** to use the text somewhere else.

![The preview, without a model set up: Send is greyed out](images/guide-ai-preview.png)

### What is sent, and where

| Question | Answer |
|---|---|
| What? | The text in the preview, the model's name, and your API key if you entered one. With Claude also a limit for the answer's length |
| What is in the text? | The question, the steps of the flow, the changed methods with old and new code, and unchanged methods between two changed ones |
| Can I leave something out? | Yes, with **Include the review guide** and **Include the unchanged methods between changed ones**. You see a switch only if there is something to leave out |
| Where to? | To the address that the preview names. "(this computer)" means that it doesn't leave your computer |
| When? | Only when you press **Send**. In the settings, **Test** and **Get Models** also contact the server, but send no code |

The preview warns you about three things:

- **A secret**, such as a password or a key in the code. **Send** then asks once more. The check can miss one, so look yourself too.
- **Characters that nobody can see.** They can hide an instruction to the model.
- **An address with `http://` on another computer.** Others on the way could read the code.

![Send asks again when the text seems to hold a secret](images/guide-ai-secret.png)

### Read the answer

The answer appears below the text. In this picture it is an example, not written by a model:

![The preview after an answer](images/guide-ai-answer.png)

**An answer can be wrong.** We checked 15 answers of a small local model (gpt-oss-20b) by hand. They had 34 wrong statements, about two in each. Use an answer to find
your way, and check it in the code.

### Kept answers

**Tools → Review Buddy AI: Earlier Answers…** shows the last 50 finished answers, of all projects. They are only on your computer, not in your repository. The question
isn't kept. An answer that seems to hold a secret isn't kept either. **Delete** and **Delete All…** remove them.

![The Earlier Answers window](images/guide-ai-earlier.png)

### For AI agents

A coding agent, such as Claude Code, can ask Review Buddy for the flows of your branch instead of reading all files. **This is off until you switch it on.** An agent
gets names, paths inside the repository and line numbers, but no code. It may send these to its AI provider, so the rule for company code counts here too.

**Switch it on:**

1. **Settings → Tools → Review Buddy AI → AI Agents**: tick **Let AI agents ask for this project's flows**. This is for one project on this computer.
2. **Settings → Tools → MCP Server**: tick **Enable MCP Server**, and connect your agent there. This is IntelliJ's own server, not a part of Review Buddy.

![The AI Agents page, switched off](images/guide-ai-agents.png)

> **Step 2 opens more than Review Buddy.** IntelliJ's server has tools of its own. With them an agent can read and change files and run commands. The switch in step 1
> doesn't limit them.

**See what it did.** Each request is listed under **Notifications**. The first one also pops up, with **Switch Off for This Project**.

**Switch it off:** remove the tick from step 1. If you don't need IntelliJ's server for anything else, remove the tick from step 2 too.

## Problems and answers

### Nothing shows

| You see | Why | What to do |
|---|---|---|
| "This project is not a git repository" | The open folder isn't in git | Open the folder that has the `.git` folder in it |
| "No changes compared with master" | You are on `master` itself, or nothing is committed yet | Check out the branch, or choose **Not committed yet** or **One commit** in **Compare with** |
| "No master or main branch found" | Your repository has other branch names, or only a part was fetched | Pick a branch in **Compare with**, or fetch `master` |
| "No branch develop found (the "Compare with" setting)" | The branch you picked before is gone | Pick another in **Compare with**, or Automatic |
| "… have no commit in common" | The branch was started from nothing, or only a part of the history was fetched | Pick another branch in **Compare with**, or run `git fetch --unshallow` |
| "Finding the flows…" for a long time | IntelliJ is still indexing, or the pull request is very large | Wait. The Overview works meanwhile |

### Flows are missing or look wrong

| You see | Why | What to do |
|---|---|---|
| "The project is still being imported, so flows may be missing." | Maven or Gradle is still loading the project | Wait. Review Buddy compares again by itself |
| "No changed method on this branch is reached from an entry point" | There is no flow to draw | Look at "Not on any flow" in the Flows tab |
| Changes that aren't from this branch | Your `master` is older than the one on the server | Click **Compare with origin/master** in the yellow line |
| Changes of another feature branch | The branch was started from that one, not from `master` | Choose that branch in **Compare with** |
| Another repository's changes | The project has several git repositories | Choose one in **Repository**, in the Overview's toolbar |
| Far fewer changes than you expect | You see only one commit, or only uncommitted work | Click **Show the whole branch** in the line at the top |
| A flow stops at a message | No receiver of that name was found | The row says why. See [Flows](#flows) |
| Something looks out of date | | Press **Refresh** |

### Not on any flow

No entry point reaches these changes. The row says why:

| Reason | What it means |
|---|---|
| "a call by reflection names …" | The method's name stands in quotes in a call such as `getMethod("verify")`. It may be in use: look there before you delete it |
| "may be called dynamically (nothing in the code calls …)" | Nobody calls it, or a framework does in a way that the code doesn't show. It can also be dead code: ask |
| "… has @MessageHandler, the project's own" | The method carries an annotation of your own project. Look at the code that searches for it: that may be what calls the method |
| "may be created by a framework (nothing in the code creates …)" | Usually the constructor of a Spring bean. That is normal |
| "may be called through …", "may be called from …" | The call may be in code that Review Buddy doesn't follow: a library's own type, a Kotlin file, a module that isn't imported. Search for it yourself |
| "every call of it runs … instead" | The code names this method, but each class that can be meant has its own version |
| "all calls of … are on objects of other classes" | It is called, but only on other versions of the class |
| "no entry point within 8 calls" | The way up is longer than Review Buddy looks. **Flow from here** goes up to 20 calls |
| "fields aren't traced", "class declarations aren't traced" | Only methods and constructors are followed |
| "deleted on this branch" | It is gone, so nothing can reach it |

### Buttons, menus and pictures

| You see | Why | What to do |
|---|---|---|
| No **Flow from here** in the menu | The cursor isn't in a Java method | Right-click inside a method |
| The Diagram tab shows text, not a picture | This IDE has no built-in browser (JCEF) | Use **Open in Browser**, or copy the text |
| A tab is missing | The tool window is too narrow for all eight names | Click the small arrow to the right of the names |
| A tick is gone | The code of that method changed, or you look at another commit | Read it again and tick it, or show the whole branch |
| "Not committed yet" in the Tour | Your notes are only on your computer | Commit the file it names |
| No tick boxes from a review guide | There is no `REVIEW_GUIDE.md` in the repository | Add one, see [Hints](#hints) |

### Problems with the AI add-on

| You see | Why | What to do |
|---|---|---|
| The bulb is grey | No flow is selected, or it has no change of this branch | Select a row on a flow |
| **Send** is grey, "no model is set up" | The provider is `None`, or a field is empty | Press **Set Up…** |
| "Nothing answers at …" | The model's server isn't running, or the address is wrong | Start the server, check the port |
| "The server does not have the model …" | The name is wrong | Press **Get Models** and pick one |
| "Nothing came from … for 5 min" | The model is too slow for this text | Take a smaller flow or a faster model |
| No page **AI Agents** in the settings | IntelliJ's plugin "MCP Server" is disabled | Enable it, if you want agents |

Still stuck? **Help → Show Log in Explorer** opens the folder of `idea.log`. Lines with "Review Buddy" in them say what it did.

More detail on every tab is in the [README](../README.md). Why it was built this way is in [DESIGN.md](DESIGN.md).
