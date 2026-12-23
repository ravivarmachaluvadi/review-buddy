package io.github.ravivarmachaluvadi.reviewbuddy.ui

import com.intellij.diff.contents.DocumentContent
import com.intellij.diff.editor.ChainDiffVirtualFile
import com.intellij.openapi.components.service
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.diff.requests.SimpleDiffRequest
import com.intellij.diff.util.DiffUserDataKeys
import com.intellij.diff.util.Side
import com.intellij.openapi.progress.EmptyProgressIndicator
import com.intellij.openapi.util.Pair
import com.intellij.openapi.util.UserDataHolderBase
import com.intellij.openapi.util.io.FileUtil
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.testFramework.PlatformTestUtil
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import com.intellij.util.SlowOperations
import io.github.ravivarmachaluvadi.reviewbuddy.changes.ChangeMap
import io.github.ravivarmachaluvadi.reviewbuddy.changes.FileReview
import io.github.ravivarmachaluvadi.reviewbuddy.changes.ImportanceGroups
import io.github.ravivarmachaluvadi.reviewbuddy.diagram.FromHerePlace
import io.github.ravivarmachaluvadi.reviewbuddy.diff.BranchDiff
import io.github.ravivarmachaluvadi.reviewbuddy.diff.ChangedFile
import io.github.ravivarmachaluvadi.reviewbuddy.diff.FileChangeStatus
import io.github.ravivarmachaluvadi.reviewbuddy.psi.ChangeKind
import io.github.ravivarmachaluvadi.reviewbuddy.psi.ChangedMember
import io.github.ravivarmachaluvadi.reviewbuddy.psi.MemberType
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * Where the tabs put the caret when they open a line, and where a diff opens.
 *
 * Seen in runIde on apache/dolphinscheduler (19 Dec 2026): a descriptor made from a line and column turns the column
 * into an offset with the file's tab size, which it reads from code style, which loads the file's PSI. While IntelliJ's
 * file index was catching up (a Maven re-import) that is a slow operation on the UI thread: SEVERE in idea.log, with
 * Review Buddy named as the plugin to blame, on double-click or Enter in the Hints tab. A descriptor made from an offset
 * needs no such lookup.
 */
class CodeNavigatorTest : BasePlatformTestCase() {

    private val text = "first\n    second\n\tthird\n"

    fun testALineOpensOnItsFirstCharacterFromAnOffset() {
        val file = myFixture.configureByText("Notes.txt", text).virtualFile
        val navigator = CodeNavigator(project)
        val second = navigator.lineDescriptor(file, 1)
        assertEquals("made from an offset (no line), so no code-style lookup", -1, second.line)
        assertEquals(text.indexOf("second"), second.offset)
        assertEquals(text.indexOf("third"), navigator.lineDescriptor(file, 2).offset)
    }

    fun testAGivenColumnAndLinesOutsideTheFile() {
        val file = myFixture.configureByText("Notes.txt", text).virtualFile
        val navigator = CodeNavigator(project)
        assertEquals(text.indexOf("    second"), navigator.lineDescriptor(file, 1, column = 0).offset)
        assertEquals("before the first line: the file's start", 0, navigator.lineDescriptor(file, -3).offset)
        assertEquals("past the last line: the last line", text.length, navigator.lineDescriptor(file, 99).offset)
    }

    // ---- the diff: which line it opens at, and on which thread that line is found ----

    private val servicePath = "src/shop/OrderService.java"

    /** The version in the commit: `total` is on line 3 (0-based). */
    private val committed = "package shop;\n\nclass OrderService {\n    int total(int price) {\n        return price;\n    }\n}\n"

    /** The reviewer's local file, not committed: a field and a method above `total` moved it down to line 8. */
    private val local = "package shop;\n\nclass OrderService {\n    private final int fee = 2;\n\n    int fee() {\n        return fee;\n    }\n" +
        "    int total(int price) {\n        return price + fee;\n    }\n}\n"

    private val total = member("total(int)", ChangeKind.MODIFIED, line = 3, baseLine = 3)

    /**
     * Seen in runIde on apache/dolphinscheduler #18830 (4b-1 run, 19 Dec 2026, 3 times): the diff read both versions from
     * git in the background, then found the method's line in the local file on the UI thread. That reads the file's code
     * (its stubs, from the index); for a file not loaded yet it is a slow operation on the UI thread, SEVERE in the
     * sandbox's idea.log through `CodeNavigator.localLine`. The line must be found in the background part.
     *
     * A test normally hides this twice: it runs a background task on the UI thread, and it switches the slow-operation
     * check off. [withTheIdesThreads] undoes both for this test. The file is known to IntelliJ (as a project's files are)
     * but never opened, so its code isn't loaded yet, like a file the reviewer hasn't looked at.
     */
    fun testTheDiffFindsTheMethodsLineInTheBackgroundNotOnTheUiThread() {
        val repo = repoWithLocalEdit(knownToIntelliJ = true)
        val request = diffOf(repo, total)
        assertEquals(
            "the local file's line of total(int), found by its signature, not the commit's line 3",
            Pair.create(Side.RIGHT, local.lines().indexOfFirst { "int total(" in it }),
            request.getUserData(DiffUserDataKeys.SCROLL_TO_LINE),
        )
        assertEquals(listOf(committed, local), request.contents.map { (it as DocumentContent).document.text })
        assertEquals("feature/discount (your local file)", request.contentTitles[1])
    }

    /**
     * A file IntelliJ hasn't seen yet (just written by git, before IntelliJ's next look at the disk): finding it is
     * itself a slow operation (IntelliJ records it on the spot), so it is found in the background part too. Found while
     * writing the test above; not seen in runIde, where the project's files were all known.
     */
    fun testAFileIntelliJHasNotSeenYetIsFoundInTheBackgroundToo() {
        val repo = repoWithLocalEdit(knownToIntelliJ = false)
        assertEquals(
            Pair.create(Side.RIGHT, local.lines().indexOfFirst { "int total(" in it }),
            diffOf(repo, total).getUserData(DiffUserDataKeys.SCROLL_TO_LINE),
        )
    }

    /** The other places a diff can open at, now also worked out in the background part. */
    fun testADeletedMethodOpensOnTheBaseSideAndAMissingOneAtTheBranchesLine() {
        val repo = repoWithLocalEdit(knownToIntelliJ = true)
        val removed = member("discount(int)", ChangeKind.DELETED, line = null, baseLine = 5)
        assertEquals("a deleted method: its old line, on the base side", Pair.create(Side.LEFT, 5), diffOf(repo, removed).getUserData(DiffUserDataKeys.SCROLL_TO_LINE))

        val renamedLocally = member("totalOf(int)", ChangeKind.ADDED, line = 4, baseLine = null)
        assertEquals(
            "not in the local file any more (renamed since the commit): the branch's own line",
            Pair.create(Side.RIGHT, 4),
            diffOf(repo, renamedLocally).getUserData(DiffUserDataKeys.SCROLL_TO_LINE),
        )
    }

    // ---- opening a changed method in the editor: where, and on which thread it is found ----

    private val navigated = ArrayList<String>()

    /** A navigator that records where it would move the editor ("file@offset focus=…") instead of moving it. */
    private fun recordingNavigator() = CodeNavigator(project) { descriptor, requestFocus ->
        navigated += "${descriptor.file.name}@${descriptor.offset} focus=$requestFocus"
    }

    private val atTotal get() = "OrderService.java@${local.indexOf("total(int price)")} focus=false"

    /**
     * The same bug as the diff's, when a tab opens a changed method in the editor (a double-click in the Overview, Flows
     * or Hints tab, the tour's Open in Editor, a click in the Diagram tab): the method was found by its signature on the
     * UI thread. Seen in the sandbox's idea.log on 18 Dec 2026 (`OverviewPanel.open`, whose code `CodeNavigator.open`
     * now holds): SEVERE "Slow operations are prohibited on EDT".
     */
    fun testOpeningAMethodFindsItInTheBackgroundNotOnTheUiThread() {
        val repo = repoWithLocalEdit(knownToIntelliJ = true)
        open(repo, total)
        assertEquals("the name of total(int) in the local file, not the commit's line 3", listOf(atTotal), navigated)
    }

    /** A hint inside a method opens lines below its name; a method no longer in the local file opens at the branch's line. */
    fun testAHintsLineInsideTheMethodAndAMethodNotThereAnyMore() {
        val repo = repoWithLocalEdit(knownToIntelliJ = true)
        open(repo, total, lineOffset = 1)
        open(repo, member("totalOf(int)", ChangeKind.ADDED, line = 5, baseLine = null))
        assertEquals(
            listOf(
                "OrderService.java@${local.indexOf("return price + fee")} focus=false", // one line below the name, on its first character
                "OrderService.java@${local.indexOf("    int fee()")} focus=false", // line 5 of the local file, at its start
            ),
            navigated,
        )
    }

    fun testOpeningAMethodInAFileIntelliJHasNotSeenYet() {
        val repo = repoWithLocalEdit(knownToIntelliJ = false)
        open(repo, total)
        assertEquals(listOf(atTotal), navigated)
    }

    /**
     * Opening now waits for its background part, so two quick opens (the Diagram tab's walk, a double-click then another)
     * could finish in either order. The editor must end on the last one asked for, as when opening was immediate.
     */
    fun testOnlyTheLastOfTwoQuickOpensMovesTheEditor() {
        val repo = repoWithLocalEdit(knownToIntelliJ = true)
        val (ready, review) = readyFor(repo, total)
        val navigator = recordingNavigator()
        withTheIdesThreads {
            navigator.open(ready, review, total, requestFocus = false, lineOffset = 1)
            navigator.open(ready, review, total, requestFocus = false)
            waitUntilOpened(navigator)
        }
        assertEquals(listOf(atTotal), navigated)
    }

    /** A line opened at once (an unchanged step of a flow, a click in "Flow from here") is newer than an open still waiting. */
    fun testALineOpenedRightAfterIsNotUndoneByAnOpenStillWaiting() {
        val repo = repoWithLocalEdit(knownToIntelliJ = true)
        val (ready, review) = readyFor(repo, total)
        val navigator = recordingNavigator()
        withTheIdesThreads {
            navigator.open(ready, review, total, requestFocus = false)
            navigator.openLine(File(repo, servicePath).invariantSeparatorsPath, 2, requestFocus = false)
            waitUntilOpened(navigator)
        }
        assertEquals(listOf("OrderService.java@${local.indexOf("class OrderService")} focus=false"), navigated)
    }

    /**
     * Show Diff asked for while an open still waits for its background part (4b-2 said so without a test: a diff couldn't
     * be shown in the test IDE before 4c's hook; phase 4j-1). The open must not come back and put the editor over the
     * diff the reviewer asked for last.
     */
    fun testAShowDiffRightAfterIsNotUndoneByAnOpenStillWaiting() {
        val repo = repoWithLocalEdit(knownToIntelliJ = true)
        val (ready, review) = readyFor(repo, total)
        val diffs = recordDiffTabs()
        val navigator = recordingNavigator()
        withTheIdesThreads {
            navigator.open(ready, review, total, requestFocus = false)
            navigator.showDiff(ready, review, total)
            waitUntilOpened(navigator)
            PlatformTestUtil.waitWithEventsDispatching("the diff never opened", { diffs.isNotEmpty() }, 60)
        }
        assertEquals(listOf("OrderService.java: master → feature/discount"), diffs.map { it.name })
        assertEquals("the editor stays behind the diff", emptyList<String>(), navigated)
    }

    /**
     * The same from another tab: each tab has its own navigator, and a gutter marker or a "Flow from here" click makes a
     * new one. A double-click in the Overview, then a click on a marker before the Overview's open came back: the editor
     * must stay on the marker's diff (phase 4j-1).
     */
    fun testAShowDiffFromAnotherTabIsNotUndoneByAnOpenStillWaiting() {
        val repo = repoWithLocalEdit(knownToIntelliJ = true)
        val (ready, review) = readyFor(repo, total)
        val diffs = recordDiffTabs()
        val overview = recordingNavigator()
        withTheIdesThreads {
            overview.open(ready, review, total, requestFocus = false)
            recordingNavigator().showDiff(ready, review, total)
            waitUntilOpened(overview)
            PlatformTestUtil.waitWithEventsDispatching("the diff never opened", { diffs.isNotEmpty() }, 60)
        }
        assertEquals(listOf("OrderService.java: master → feature/discount"), diffs.map { it.name })
        assertEquals("the editor stays behind the diff", emptyList<String>(), navigated)
    }

    /** A line opened from another tab ("Flow from here", the Diagram tab's walk) is newer than this tab's open too. */
    fun testALineOpenedFromAnotherTabIsNotUndoneByAnOpenStillWaiting() {
        val repo = repoWithLocalEdit(knownToIntelliJ = true)
        val (ready, review) = readyFor(repo, total)
        val overview = recordingNavigator()
        withTheIdesThreads {
            overview.open(ready, review, total, requestFocus = false)
            recordingNavigator().openLine(File(repo, servicePath).invariantSeparatorsPath, 2, requestFocus = false)
            waitUntilOpened(overview)
        }
        assertEquals(listOf("OrderService.java@${local.indexOf("class OrderService")} focus=false"), navigated)
    }

    /** The Tour's Next reads its diff through [CodeNavigator.diffRequest], not Show Diff: newer than another tab's open too. */
    fun testATourDiffIsNotUndoneByAnOpenStillWaitingInAnotherTab() {
        val repo = repoWithLocalEdit(knownToIntelliJ = true)
        val (ready, review) = readyFor(repo, total)
        val overview = recordingNavigator()
        var shown = 0
        withTheIdesThreads {
            overview.open(ready, review, total, requestFocus = false)
            CodeNavigator(project).diffRequest(ready, review, total) { shown++ }
            waitUntilOpened(overview)
            PlatformTestUtil.waitWithEventsDispatching("the Tour's diff never came", { shown > 0 }, 60)
        }
        assertEquals("the editor stays behind the diff", emptyList<String>(), navigated)
    }

    /**
     * Two quick Show Diffs, from two tabs: each reads both versions from git in the background, so the older could finish
     * last and replace the newer. Only the diff asked for last is shown.
     */
    fun testOnlyTheLastOfTwoQuickShowDiffsIsShown() {
        val repo = repoWithLocalEdit(knownToIntelliJ = true)
        val (ready, review) = readyFor(repo, total)
        val removed = member("discount(int)", ChangeKind.DELETED, line = null, baseLine = 5)
        val shown = ArrayList<VirtualFile>()
        project.service<ReviewDiffTab>().replaceTabsForTests(testRootDisposable, open = { file, _ -> shown += file }, close = {})
        val (first, second) = CodeNavigator(project) to CodeNavigator(project)
        withTheIdesThreads {
            first.showDiff(ready, review, total)
            second.showDiff(ready, review, removed)
            PlatformTestUtil.waitWithEventsDispatching("a diff never came back", { !first.isReadingDiff && !second.isReadingDiff }, 60)
        }
        val scrolls = shown.map { ((it as ChainDiffVirtualFile).chain.requests.single().process(UserDataHolderBase(), EmptyProgressIndicator())).getUserData(DiffUserDataKeys.SCROLL_TO_LINE) }
        assertEquals("only the deleted method's diff, asked for last", listOf(Pair.create(Side.LEFT, 5)), scrolls)
    }

    /** Records the diff tabs Review Buddy opens (a headless IDE can't open one); the list holds the tabs still open. */
    private fun recordDiffTabs(): List<VirtualFile> {
        val open = ArrayList<VirtualFile>()
        project.service<ReviewDiffTab>().replaceTabsForTests(testRootDisposable, open = { file, _ -> open += file }, close = { open -= it })
        return open
    }

    /**
     * A walk step in "Flow from here" opens the line of a call at the called method's name (phase 4i-2: two calls on one
     * line took the walk to the same spot, the line's first character). Without a column it is still the first character.
     */
    fun testAFlowFromHereLineOpensAtTheCallsColumn() {
        val repo = repoWithLocalEdit(knownToIntelliJ = true)
        val path = File(repo, servicePath).invariantSeparatorsPath
        val line = local.lines().indexOfFirst { "return price + fee;" in it }
        val navigator = recordingNavigator()
        navigator.open(FromHerePlace.Line(path, line, column = "        return price + ".length), requestFocus = false)
        navigator.open(FromHerePlace.Line(path, line), requestFocus = false)
        assertEquals(
            listOf("OrderService.java@${local.indexOf("fee;", local.indexOf("return price"))} focus=false", "OrderService.java@${local.indexOf("return price + fee;")} focus=false"),
            navigated,
        )
    }

    /** Opens [member] of OrderService.java the way the tabs do (keyboard left where it is) and waits until it is done. */
    private fun open(repo: File, member: ChangedMember, lineOffset: Int = 0, path: String = servicePath) {
        val (ready, review) = readyFor(repo, member, path)
        val navigator = recordingNavigator()
        withTheIdesThreads {
            navigator.open(ready, review, member, requestFocus = false, lineOffset = lineOffset)
            waitUntilOpened(navigator)
        }
    }

    /**
     * Show Diff from any tab (each has its own navigator) reuses one editor tab, named by the file, as the Tour does: on
     * #18919 every Show Diff opened another tab titled by a cut-off path, and over 38 methods they piled up.
     */
    fun testASecondShowDiffLeavesOneReviewBuddyDiffTabNamedByTheFile() {
        val repo = repoWithLocalEdit(knownToIntelliJ = true)
        val (ready, review) = readyFor(repo, total)
        // A headless IDE can't open a diff tab (IntelliJ's diff tabs need the real editor manager), so the editor tabs are
        // recorded here instead: what was opened, with or without the keyboard, and what is still open
        val open = ArrayList<VirtualFile>()
        val focused = ArrayList<Boolean>()
        project.service<ReviewDiffTab>().replaceTabsForTests(testRootDisposable, open = { file, focus -> open += file; focused += focus }, close = { open -= it })

        CodeNavigator(project).showDiff(ready, review, total)
        PlatformTestUtil.waitWithEventsDispatching("the first diff never opened", { open.isNotEmpty() }, 60)
        assertEquals(listOf("OrderService.java: master → feature/discount"), open.map { it.name })
        assertTrue("a diff tab", open.single() is ChainDiffVirtualFile)
        // What the editor tab really says: IntelliJ titles a diff tab by its request's title
        // (ChainDiffVirtualFile.getEditorTabName), not by the file's name. In runIde on #18919 the tab still read
        // "dolphinscheduler-api/src/ma…" while the file was named right.
        assertEquals("OrderService.java: master → feature/discount", requestTitle(open.single()))

        val first = open.single()
        CodeNavigator(project).showDiff(ready, review, null) // another tab's navigator
        PlatformTestUtil.waitWithEventsDispatching("the second diff never opened", { open.any { it != first } }, 60)
        assertEquals("the first tab was closed", listOf("OrderService.java: master → feature/discount"), open.map { it.name })
        assertNotSame(first, open.single())
        assertEquals("Show Diff moves the keyboard to the diff, as before", listOf(true, true), focused)
    }

    /**
     * A diff tab the reviewer pinned is one they want to keep: phase 4j-2's `runIde` saw the next Show Diff close it
     * anyway (FileEditorManager.closeFile ignores pinning). It stays open, and the next diff opens in a tab of its own,
     * which is the one reused from then on.
     */
    fun testAPinnedDiffTabStaysOpenAndTheNextDiffGetsATabOfItsOwn() {
        val repo = repoWithLocalEdit(knownToIntelliJ = true)
        val (ready, review) = readyFor(repo, total)
        val open = ArrayList<VirtualFile>()
        val pinned = HashSet<VirtualFile>()
        project.service<ReviewDiffTab>().replaceTabsForTests(
            testRootDisposable,
            open = { file, _ -> open += file },
            close = { open -= it },
            pinned = { it in pinned },
        )

        CodeNavigator(project).showDiff(ready, review, total)
        PlatformTestUtil.waitWithEventsDispatching("the first diff never opened", { open.size == 1 }, 60)
        val first = open.single()
        pinned += first

        CodeNavigator(project).showDiff(ready, review, null)
        PlatformTestUtil.waitWithEventsDispatching("the second diff never opened", { open.any { it != first } }, 60)
        assertTrue("the pinned tab is still open", first in open)
        val second = open.single { it != first }
        assertEquals(2, open.size)

        CodeNavigator(project).showDiff(ready, review, total)
        PlatformTestUtil.waitWithEventsDispatching("the third diff never opened", { open.any { it != first && it != second } }, 60)
        assertEquals("the second (not pinned) was reused, the pinned one kept", listOf(first, open.last()), open)
        assertFalse(second in open)
    }

    /** The title of the diff [tab] holds, which IntelliJ shows as the tab's title. */
    private fun requestTitle(tab: VirtualFile): String? =
        (tab as ChainDiffVirtualFile).chain.requests.single().process(UserDataHolderBase(), EmptyProgressIndicator()).title

    // ---- phase 4f-1: an SQL statement of a mapper XML file ----

    private val mapperPath = "src/main/resources/shop/OrderMapper.xml"
    private val mapperCommitted = "<mapper namespace=\"shop.OrderMapper\">\n    <select id=\"findOpen\">select * from orders</select>\n</mapper>\n"

    /** Not committed: a fragment above findOpen moved it from line 1 to line 3. */
    private val mapperLocal = "<mapper namespace=\"shop.OrderMapper\">\n    <sql id=\"columns\">id, status</sql>\n\n" +
        "    <select id=\"findOpen\">select <include refid=\"columns\"/> from orders</select>\n</mapper>\n"

    private val findOpen = ChangedMember(MemberType.STATEMENT, "shop.OrderMapper", "findOpen", "select findOpen", "shop.OrderMapper#sql:findOpen", ChangeKind.MODIFIED, 1, 1)

    /** A statement is found in the local file by its id, as a method is by its signature: its line may have moved. */
    fun testAStatementOpensAtItsTagInTheLocalFileAndItsDiffScrollsThere() {
        val repo = repoWithLocalEdit(knownToIntelliJ = true, path = mapperPath, committed = mapperCommitted, local = mapperLocal)
        open(repo, findOpen, path = mapperPath)
        assertEquals(listOf("OrderMapper.xml@${mapperLocal.indexOf("<select id=\"findOpen\"")} focus=false"), navigated)
        assertEquals(Pair.create(Side.RIGHT, 3), diffOf(repo, findOpen, mapperPath).getUserData(DiffUserDataKeys.SCROLL_TO_LINE))
    }

    /** Waits until every open [navigator] was asked for has come back from its background part. */
    private fun waitUntilOpened(navigator: CodeNavigator) =
        PlatformTestUtil.waitWithEventsDispatching("an open never came back from its background part", { !navigator.isOpening }, 60)

    // ---- shared by the diff and open tests ----

    /** The comparison the tabs hold, for OrderService.java with [member] changed. */
    private fun readyFor(repo: File, member: ChangedMember, path: String = servicePath): kotlin.Pair<ReviewSnapshot.Ready, FileReview> {
        val file = ChangedFile(path, null, FileChangeStatus.MODIFIED, 1, 1, false)
        val review = FileReview(file, listOf(member), false, ImportanceGroups.classify(path, emptySet(), mechanical = false), mapper = path.endsWith(".xml"))
        val ready = ReviewSnapshot.Ready(
            repo.toPath(),
            ChangeMap(BranchDiff("feature/discount", "master", git(repo, "rev-parse", "HEAD").trim(), listOf(file)), listOf(review)),
            flows = null,
        )
        return ready to review
    }

    /** Builds the diff of OrderService.java for [member] the way the tabs do, and returns what it would show. */
    private fun diffOf(repo: File, member: ChangedMember, path: String = servicePath): SimpleDiffRequest {
        val (ready, review) = readyFor(repo, member, path)
        var shown: SimpleDiffRequest? = null
        withTheIdesThreads {
            CodeNavigator(project).diffRequest(ready, review, member) { shown = it }
            PlatformTestUtil.waitWithEventsDispatching("the diff was never shown", { shown != null }, 60)
        }
        return shown!!
    }

    /**
     * Runs [block] the way the IDE runs things, not the way a test does: a background task runs on a background thread
     * (in a test it runs on the UI thread), and a slow operation on the UI thread is reported as an error (a test
     * normally allows them all). The sandbox IDE reports them because it runs plugins in sandbox mode; IntelliJ keeps that
     * choice in a private field, so it is switched here and put back afterwards.
     */
    private fun withTheIdesThreads(block: () -> Unit) {
        val alwaysAllow = SlowOperations::class.java.getDeclaredField("ourAlwaysAllow").apply { isAccessible = true }
        val before = alwaysAllow.getInt(null)
        alwaysAllow.setInt(null, 0)
        try {
            PlatformTestUtil.withSystemProperty<RuntimeException>("intellij.progress.task.ignoreHeadless", "true") { block() }
        } finally {
            alwaysAllow.setInt(null, before)
        }
    }

    /**
     * A git repository with [committed] in its one commit and [local] on disk, never opened in the IDE. With
     * [knownToIntelliJ], IntelliJ has already recorded the file (here, before the slow-operation check is on).
     */
    private fun repoWithLocalEdit(knownToIntelliJ: Boolean, path: String = servicePath, committed: String = this.committed, local: String = this.local): File {
        val repo = FileUtil.createTempDirectory("review-buddy-navigator", null, true)
        git(repo, "init", "-q", "-b", "feature/discount")
        git(repo, "config", "user.name", "Review Buddy Test")
        git(repo, "config", "user.email", "test@example.invalid")
        git(repo, "config", "core.autocrlf", "false")
        git(repo, "config", "commit.gpgsign", "false")
        val file = File(repo, path)
        file.parentFile.mkdirs()
        file.writeText(committed)
        git(repo, "add", "-A")
        git(repo, "commit", "-q", "-m", "base")
        file.writeText(local)
        if (knownToIntelliJ) assertNotNull(LocalFileSystem.getInstance().refreshAndFindFileByIoFile(file))
        return repo
    }

    private fun git(repo: File, vararg args: String): String {
        val process = ProcessBuilder(listOf("git") + args).directory(repo).redirectErrorStream(true).start()
        val output = process.inputStream.bufferedReader().readText()
        assertTrue("git ${args.joinToString(" ")} timed out", process.waitFor(30, TimeUnit.SECONDS))
        assertEquals("git ${args.joinToString(" ")} failed: $output", 0, process.exitValue())
        return output
    }

    private fun member(signature: String, kind: ChangeKind, line: Int?, baseLine: Int?) = ChangedMember(
        MemberType.METHOD, "shop.OrderService", signature.substringBefore('('), signature, "shop.OrderService#$signature", kind, line, baseLine,
    )
}
