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
| Can something lead me through the changes one by one? | **Tour** tab | [Tour](#tour) |
| What does this method do, changed or not? | **Flow from here** tab | [Flow from here](#flow-from-here) |
| Did the branch change the method I am looking at? | Icon beside the code | [Icons in the editor](#icons-in-the-editor) |
| Can an AI explain a flow to me? | Optional add-on | [The AI add-on](#the-ai-add-on) |
| How do I install it, and try it? | | [Install](#install), [First five minutes](#first-five-minutes) |
| In which order do I use all this? | | [A review routine](#a-review-routine) |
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
| A service you don't know | Diagram and Flow from here show how the code hangs together |
| Before you raise your own pull request | Hints shows what a reviewer will ask about. In Tour you can leave notes for the reviewer |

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

The quick way: download `ReviewBuddy-1.0.0.zip` from the [releases page](https://github.com/ravivarmachaluvadi/review-buddy/releases). Your browser may unpack it by itself; the plugin needs the zip.

Or build it yourself:

There are two zips, and the second is optional. Both are built from this repository. You need git and a JDK, version 17 or newer; the first
build downloads over 1 GB.

```powershell
./gradlew buildPlugin
```

| Plugin | Zip, in `%LOCALAPPDATA%\ReviewBuddy\` |
|---|---|
| Review Buddy | `build\distributions\ReviewBuddy-1.0.0.zip` |
| Review Buddy AI (optional) | `build-ai\distributions\ReviewBuddyAI-1.0.0.zip` |

### Install Review Buddy

1. In IntelliJ, open **Settings** and choose **Plugins**.
2. Click the gear icon at the top, then **Install Plugin from Disk…**
3. Pick `ReviewBuddy-1.0.0.zip`. Don't unpack it.
4. Press **OK**. The first install needs no restart.

![The gear menu on the Plugins page, with "Install Plugin from Disk…"](images/guide-install.png)

You now have an icon called **Review Buddy** on the right edge of the window.

### Install the AI add-on, if you want it

Do the same with `ReviewBuddyAI-1.0.0.zip`, **after** Review Buddy. Without Review Buddy, IntelliJ doesn't load the add-on. Nothing is sent to an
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
points. If the tab names don't all fit, drag the left edge of the tool window to make it wider.

![IntelliJ with the demo project, and Review Buddy's Overview on the right](images/guide-window.png)

**4. Click Flows.** The first flow is `POST /orders`. Its changed methods are numbered in the order to read them. Double-click
`OrderService.placeOrder` to open it. When you have read it, tick its box. Here two of 39 are ticked:

![The Flows tab with two methods ticked](images/guide-flows.png)

**5. Click Diagram.** You see the same flow as a picture. Double-click a box to open its method.

![The Diagram tab with POST /orders as a flowchart](images/guide-diagram.png)

**6. Click Hints.** There are 15 hints. Under **Empty catch** you find `PaymentClient.charge`: when the payment call fails, nobody notices. Double-click
the hint to go to the line.

![The Hints tab](images/guide-hints.png)

**7. Click Tour, then the right arrow** (**Next Step**), twice. The change opens on the left. On the right is a note from the author of the branch.

![The Tour at step 2: the change on the left, the author's note and the steps on the right](images/guide-tour.png)

**8. Open `OrderController.java`. Right-click the name of the method `create`, and choose Flow from here.**

![The editor's right-click menu with "Flow from here"](images/guide-menu.png)

You get the calls that this method makes, in the order they run. The box "opt" says that the discount is applied only if there is a
discount code.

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
committed.

### Overview

![The Overview tab](images/guide-overview.png)

**What it shows.** At the top: the branch, its commits, how much changed, and from which entry points the changes are reached. In the middle:
one row for each file. At the bottom: the same files in groups, with the changed classes, methods and fields.

**How to read it.** The groups come in order of importance:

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
pick another branch. Your choice is kept for this repository.

**One real use.** A pull request changes 60 methods. The line "9 in main code, 51 in tests" tells you at once that only a few of them need
careful reading.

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
| *outside this project* | A call to a library |
| new call | A changed method now calls this, and didn't before |
| no longer calls … (struck through) | The old version called this, and the new one doesn't |

Review Buddy knows these entry points: Spring and JAX-RS endpoints, Kafka, JMS and RabbitMQ listeners, scheduled jobs, event listeners, exception
handlers, `@Bean` methods, `main`, and methods that only a library calls, such as a servlet `Filter`.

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

**Its limits.** Review Buddy reads the code and doesn't run it. Calls made by reflection or put together at run time are not seen. It looks at
most 8 calls up for an entry point, and shows two levels of calls below a changed method.

### Diagram

**What it shows.** One flow as a picture. Pick the flow in the first list, or select it in the Flows tab before. In the second list, choose
**Flowchart** (picture in [step 5](#first-five-minutes)) or **Sequence diagram**:

![The same flow as a sequence diagram](images/guide-sequence.png)

**How to read it.** The colours are explained above the picture. They differ from those in the Flows tab: here Added is green, Modified yellow, and
Signature changed red. A cylinder is an SQL statement. In the flowchart, a dashed arrow with "no longer" is a call
that the branch took out.

| Do this | To |
|---|---|
| Double-click a box or an arrow | Open its method |
| Click a box, then use ← and → | Walk along the path; the editor follows |
| Put the cursor in a method in the editor | Light up its box |
| **Fit**, at the bottom right | See the whole picture |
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

**All 11 rules:**

| Rule | You see it when | Ask yourself |
|---|---|---|
| Public signature changed | A public or protected method has other parameters, another return type, `throws`, `static` or visibility | Who else calls it, outside this repository too? |
| Public method deleted | A public or protected method, or a whole public class, is gone | Does another service or library still use it? |
| @Transactional changed | It was added, removed or changed, or a class now calls its own transactional method | What is rolled back when something fails? |
| Repository query changed | A Spring Data, `@Query` or MyBatis query is new or changed | Is there an index? Are these the same rows as before? |
| New outbound call | New call through RestTemplate, RestClient, WebClient or an HttpClient; a Feign client | What if the other side is slow or down? |
| Kafka listener or topic changed | `@KafkaListener` was added, removed or changed, or there is a new `KafkaTemplate.send` | Does the team on the other side know? |
| Database migration changed | A Flyway or Liquibase file, or a script in an `upgrade` folder, was added, edited or deleted | Did this one already run somewhere? |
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

**Its limits.** Test code isn't checked. "No risk hints" means that these 11 rules found nothing, not that the change is safe. Callers are
counted only in the project you have open.

### Tour

The picture is in [step 7 above](#first-five-minutes).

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

The picture is in [step 8 above](#first-five-minutes).

**What it shows.** The calls that one method makes, in the order they run. It works for **any** Java method, also without a branch to review.

**How to open it.** Right-click in a method and choose **Flow from here**.

| You see | It means |
|---|---|
| opt | Runs only sometimes: a lone `if`, or a `catch` |
| alt | One of several: `if`/`else`, `switch` |
| loop | A loop |
| one of these runs | The interface has two or more implementations |
| A dashed arrow with "· RPC" | A call to another server |

**In the toolbar:** **Depth** (1 to 6, at first 3) is how many levels of calls it follows. **Show Library Calls** and **Show Private Methods** hide or show
those calls. Click a step and use ← and → to walk through the code in the order it runs. The picture follows when you edit the code.

**One real use.** You have to change a service that you have never seen. Start at its endpoint and see what happens, before you read any file.

**Its limits.** It shows everything that *can* run, not what does run for one request. Above 5 classes, the least used ones are drawn together as "Others".

### Icons in the editor

![A Review Buddy icon beside each changed method, with its tooltip](images/guide-gutter.png)

**What it shows.** A small icon beside each method that the branch added or changed. Rest the mouse on it to see how it changed, how many callers it
has, and from where it is reached. Click it to see the change.

**One real use.** You read a class and wonder what is new in it. The icons tell you, without the tool window.

**Its limits.** Deleted methods, fields and classes have no icon. To switch the icons off: **Settings → Editor → General → Gutter Icons**, "Review
Buddy: changed methods".

## A review routine

```mermaid
flowchart TD
    A["Check out the branch"] --> B["Overview<br>What is it, how big?"]
    B --> C["Hints<br>What could go wrong?"]
    C --> D["Flows or Tour<br>Read and tick"]
    D --> E{"Hard to follow?"}
    E -- yes --> F["Diagram or<br>Flow from here"]
    F --> D
    E -- no --> G["Not on any flow, tests<br>Read what is left"]
    G --> H["Review guide<br>Tick the points"]
    H --> I["Write your review"]
```

1. **Overview, one minute.** Read the commits and the counts. Is there a yellow line about `origin/master`? Click its link first, or you will review changes
   of others.
2. **Hints, two minutes.** Don't solve them yet. Remember them as questions while you read.
3. **Flows or Tour, most of your time.** Go in the order of the numbers. Use the Tour if the author left notes, or if you like one step at a time. Use Flows if
   you want to see the whole path.
4. **Tick only what you have understood.** When the author pushes a fix, update your branch. Methods that changed again lose their tick, so you see what to read
   again.
5. **Diagram or Flow from here, when you are lost.**
6. **What is left.** Read "Not on any flow" and the tests. Is there a test for each flow that changed?
7. **Go back to the hints.** Can you answer each one from the code? If not, that is a good question for the author.
8. **Tick the review guide**, if your team has one.
9. **Write your review** where you always do. **Copy as Text** in the Flows tab gives you a list with your ticks to paste.

**Before your own pull request:** commit, then go through steps 2, 6 and 8 as if you were the reviewer. Add notes in the Tour and commit them.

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
| "No changes compared with master" | You are on `master` itself, or nothing is committed yet | Check out the branch, or commit your changes |
| "No master or main branch found" | Your repository has other branch names, or only a part was fetched | Pick a branch in **Compare with**, or fetch `master` |
| "No branch develop found (the "Compare with" setting)" | The branch you picked before is gone | Pick another in **Compare with**, or Automatic |
| "Finding the flows…" for a long time | IntelliJ is still indexing | Wait. The Overview works meanwhile |

### Flows are missing or look wrong

| You see | Why | What to do |
|---|---|---|
| "The project is still being imported, so flows may be missing." | Maven or Gradle is still loading the project | Wait. Review Buddy compares again by itself |
| "No changed method on this branch is reached from an entry point" | There is no flow to draw | Look at "Not on any flow" in the Flows tab |
| Changes that aren't from this branch | Your `master` is older than the one on the server | Click **Compare with origin/master** in the yellow line |
| Changes of another feature branch | The branch was started from that one, not from `master` | Choose that branch in **Compare with** |
| Another repository's changes | The project has several git repositories | Choose one in **Repository**, in the Overview's toolbar |
| Something looks out of date | | Press **Refresh** |

### Not on any flow

No entry point reaches these changes. The row says why:

| Reason | What it means |
|---|---|
| "may be called dynamically (nothing in the code calls …)" | Nobody calls it, or a framework does in a way that the code doesn't show. It can also be dead code: ask |
| "may be created by a framework (nothing in the code creates …)" | Usually the constructor of a Spring bean. That is normal |
| "no entry point within 8 calls" | The way up is longer than Review Buddy looks |
| "fields aren't traced", "class declarations aren't traced" | Only methods and constructors are followed |
| "deleted on this branch" | It is gone, so nothing can reach it |

### Buttons, menus and pictures

| You see | Why | What to do |
|---|---|---|
| No **Flow from here** in the menu | The cursor isn't in a Java method | Right-click inside a method |
| The Diagram tab shows text, not a picture | This IDE has no built-in browser (JCEF) | Use **Open in Browser**, or copy the text |
| A tick is gone | The code of that method changed | Read it again, then tick it |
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
