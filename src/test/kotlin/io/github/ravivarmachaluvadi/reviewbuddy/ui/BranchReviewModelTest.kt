package io.github.ravivarmachaluvadi.reviewbuddy.ui

import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.command.WriteCommandAction
import com.intellij.openapi.components.service
import com.intellij.openapi.progress.ProgressIndicator
import com.intellij.openapi.util.Disposer
import com.intellij.openapi.util.io.FileUtil
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.psi.JavaPsiFacade
import com.intellij.psi.search.GlobalSearchScope
import com.intellij.testFramework.IndexingTestUtil
import com.intellij.testFramework.PsiTestUtil
import com.intellij.testFramework.fixtures.LightJavaCodeInsightFixtureTestCase
import com.intellij.testFramework.runInEdtAndWait
import io.github.ravivarmachaluvadi.reviewbuddy.changes.ChangeMap
import io.github.ravivarmachaluvadi.reviewbuddy.diff.BranchDiff
import io.github.ravivarmachaluvadi.reviewbuddy.diff.CompareScope
import io.github.ravivarmachaluvadi.reviewbuddy.psi.JavaMembers
import io.github.ravivarmachaluvadi.reviewbuddy.psi.readPsiInSmartMode
import io.github.ravivarmachaluvadi.reviewbuddy.settings.CompareSettings
import java.io.File
import java.nio.file.Path
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

/**
 * When the model compares the branch (phase 4g-1). Each test works on a real git repository made with the `git` command
 * in a temp folder, and changes it the way a terminal outside the IDE would: with `git`, with no file-system refresh, so
 * IntelliJ hears nothing. The comparison itself is a stand-in that records which commit it saw (`git rev-parse HEAD`)
 * and can be held at a gate, so a test can send more requests while one comparison is still running. The real steps
 * are tested elsewhere (ReviewStepsTest).
 *
 * Background tasks run in the background here (`intellij.progress.task.ignoreHeadless`), as in the IDE; without it a
 * headless test runs them on the UI thread and a held comparison would block everything.
 */
class BranchReviewModelTest : LightJavaCodeInsightFixtureTestCase() {

    override fun runInDispatchThread() = false

    private val repos = mutableListOf<File>()
    private val sourceFolders = mutableListOf<VirtualFile>()
    private val steps = Steps()

    /** The project's module-and-library change counter, as the model reads it. */
    private val rootsStamp = AtomicLong()
    private var oldHeadless: String? = null
    private lateinit var model: BranchReviewModel

    override fun setUp() {
        super.setUp()
        oldHeadless = System.setProperty(HEADLESS, "true")
    }

    override fun tearDown() {
        try {
            steps.gate?.countDown()
            if (::model.isInitialized) runInEdtAndWait { Disposer.dispose(model) }
            // Light tests share one project: its source folders and saved choices would leak into the next test
            runInEdtAndWait { sourceFolders.forEach { PsiTestUtil.removeContentEntry(module, it) } }
            val settings = CompareSettings.getInstance(project)
            settings.repository = null
            repos.forEach { settings.setCompareWith(it.toPath(), null) }
            if (oldHeadless == null) System.clearProperty(HEADLESS) else System.setProperty(HEADLESS, oldHeadless!!)
            repos.forEach { FileUtil.delete(it) }
        } finally {
            super.tearDown()
        }
    }

    // ---- outside commits and checkouts ----

    /** The bug seen in 4b-1: a commit from a terminal while the IDE kept focus left the tab stale for over a minute. */
    fun testACommitMadeOutsideTheIdeIsComparedWithin5Seconds() {
        val repo = repo()
        start(repo)
        val before = head(repo)

        commit(repo, "B.java")
        val after = head(repo)
        waitUntil("a comparison of the new commit $after", 5_000) { steps.finished.contains(after) }

        assertEquals(listOf(before, after), steps.finished.toList())
    }

    /** 4a-2: a `git checkout` made outside the IDE wasn't noticed until File › Reload All from Disk. */
    fun testACheckoutMadeOutsideTheIdeIsComparedWithin5Seconds() {
        val repo = repo()
        git(repo, "checkout", "-q", "-b", "feature/y")
        commit(repo, "Y.java")
        val y = head(repo)
        git(repo, "checkout", "-q", "feature/x")
        start(repo)

        git(repo, "checkout", "-q", "feature/y")
        waitUntil("a comparison of feature/y at $y", 5_000) { steps.finished.contains(y) }

        assertEquals(listOf("feature/x", "feature/y"), steps.branches.toList())
    }

    /** The falsifying check for the HEAD check: when nothing changes, it must not compare again (or every 2 s). */
    fun testNothingChangedComparesNothingMore() {
        val repo = repo()
        start(repo)

        Thread.sleep(3_000)

        assertEquals("comparisons started", 1, steps.started.size)
    }

    // ---- one comparison per start ----

    /**
     * At start the tool window (or the gutter markers), IntelliJ's "repositories found" and IntelliJ's "repository
     * changed" each ask for a comparison, while the first one still runs (on dolphinscheduler it takes about 20 s). They
     * are all about the same commit, so one comparison is enough: no second one starts, none is cut short and redone.
     */
    fun testRequestsForTheCommitBeingComparedStartNothing() {
        val repo = repo()
        configure(repo)
        steps.gate = CountDownLatch(1)

        model.ensureStarted()
        waitUntil("the first comparison to start", 5_000) { steps.started.size == 1 }
        model.repositoriesMapped()
        model.repositoryChanged()
        model.ensureStarted()
        // The second ensureStarted is a no-op once started, so 3 requests reach the UI thread
        waitUntil("the 3 requests decided", 5_000) { model.decisionsForTests >= 3 }
        steps.gate!!.countDown()
        waitUntil("the comparison to finish", 5_000) { steps.finished.size == 1 }
        Thread.sleep(300)

        assertEquals("comparisons started", 1, steps.started.size)
        assertEquals("comparisons finished", 1, steps.finished.size)
    }

    /**
     * Refresh pressed twice in a row: only the second press's comparison may finish. The first is cancelled even when it
     * hasn't started running yet (the old code only cancelled a task that had begun, so two ran side by side).
     */
    fun testTwoRefreshPressesFinishOnlyTheSecond() {
        val repo = repo()
        start(repo)
        val decided = model.decisionsForTests
        steps.gate = CountDownLatch(1)

        runInEdtAndWait {
            model.refresh()
            model.refresh()
        }
        waitUntil("both presses decided", 5_000) { model.decisionsForTests >= decided + 2 }
        steps.gate!!.countDown()
        // At least: the old code finished both presses' comparisons side by side (3 in all), which the assert below names
        waitUntil("the second press's comparison to finish", 5_000) { steps.finished.size >= 2 }
        Thread.sleep(500)

        assertEquals("comparisons finished (the start and the second press)", 2, steps.finished.size)
    }

    // ---- flows found while the project was still loading ----

    /**
     * 4f-2b: flows found while Maven was still importing stayed stale (cross-module calls unresolved). A burst of
     * module or library changes after a comparison gives one new comparison once it is quiet.
     */
    fun testABurstOfProjectChangesComparesOnceMoreWhenQuiet() {
        val repo = repo()
        start(repo)

        repeat(5) {
            rootsStamp.incrementAndGet()
            model.rootsChanged()
            Thread.sleep(100)
        }
        waitUntil("a comparison after the changes", 5_000) { steps.finished.size >= 2 }
        Thread.sleep(QUIET_MILLIS + 500)

        assertEquals("comparisons finished", 2, steps.finished.size)
    }

    /**
     * The falsifying check: IntelliJ also sends "roots changed" when nothing a comparison depends on changed (at start,
     * say). When the counter hasn't moved since the comparison started, nothing more is compared.
     */
    fun testAProjectChangeEventThatChangedNothingComparesNothing() {
        val repo = repo()
        start(repo)

        repeat(3) { model.rootsChanged() }
        Thread.sleep(QUIET_MILLIS + 700)

        assertEquals("comparisons started", 1, steps.started.size)
    }

    // ---- what to compare with (phase 4g-2) ----

    // ---- while the project is being imported (phase 6a) ----

    /** The snapshots shown, as "comparing" or whether the import note is on, in order. */
    private fun recordNotes(): List<String> {
        val shown = CopyOnWriteArrayList<String>()
        runInEdtAndWait {
            model.addListener(testRootDisposable) { shown += if (it is ReviewSnapshot.Ready) "ready, importing ${it.importing}" else "comparing" }
        }
        return shown
    }

    private fun startDuringAnImport(): ProjectImports {
        steps.ready = ReviewSnapshot.Ready(Path.of("x"), ChangeMap(BranchDiff("feature/x", "master", "1a2b3c4d", emptyList()), emptyList()), null)
        val imports = project.service<ProjectImports>()
        imports.started("test")
        Disposer.register(testRootDisposable) { imports.ended("test") }
        start(repo())
        return imports
    }

    /** On shenyu the flows were shown 16 s before Maven finished, then found again. The note stays on until then. */
    fun testTheImportNoteStaysUntilTheComparisonAfterTheImport() {
        val imports = startDuringAnImport()
        val shown = recordNotes()
        assertEquals(listOf("ready, importing true"), shown)

        rootsStamp.incrementAndGet()
        imports.ended("test")
        model.rootsChanged()
        waitUntil("a comparison after the import", 5_000) { steps.finished.size == 2 && shown.size == 3 }
        assertEquals(listOf("ready, importing true", "comparing", "ready, importing false"), shown)
    }

    /** An import that changed nothing (it ran again): the note goes, and nothing is compared again. */
    fun testAnImportThatChangedNothingOnlyTakesTheNoteAway() {
        val imports = startDuringAnImport()
        val shown = recordNotes()
        imports.ended("test")
        waitUntil("the note to go", 5_000) { shown.size == 2 }
        assertEquals(listOf("ready, importing true", "ready, importing false"), shown)
        assertEquals("comparisons", 1, steps.finished.size)
    }

    /** Gradle's import has two parts 32 ms apart (measured): the note doesn't blink off between them. */
    fun testAShortPauseInTheImportKeepsTheNote() {
        val imports = startDuringAnImport()
        val shown = recordNotes()
        imports.ended("test")
        Thread.sleep(32)
        imports.started("test")
        Thread.sleep(QUIET_MILLIS * 3)
        assertEquals(listOf("ready, importing true"), shown)
    }

    /** An import that starts later (a build file was edited) puts the note on what is shown already. */
    fun testAnImportStartedLaterPutsTheNoteOn() {
        val imports = startDuringAnImport()
        val shown = recordNotes()
        imports.ended("test")
        waitUntil("the note to go", 5_000) { shown.size == 2 }
        imports.started("test")
        waitUntil("the note to come back", 5_000) { shown.size == 3 }
        assertEquals("ready, importing true", shown.last())
        assertEquals("comparisons", 1, steps.finished.size)
    }

    /**
     * Changing "Compare with" compares again although HEAD didn't move (a request for the same commit is otherwise
     * skipped), and the comparison reads the new setting. The setting is kept per repository and outlives the model.
     */
    fun testChangingCompareWithComparesAgainWithTheNewBranch() {
        val repo = repo()
        val other = repo()
        start(repo)

        model.compareWith(repo.toPath(), "master")
        waitUntil("a comparison with master", 5_000) { steps.finished.size == 2 }
        assertEquals(listOf(null, "master"), steps.compareWith.toList())

        assertEquals("kept for the next start", "master", CompareSettings.getInstance(project).compareWith(repo.toPath()))
        assertNull("another repository keeps its own", CompareSettings.getInstance(project).compareWith(other.toPath()))

        model.compareWith(repo.toPath(), null)
        waitUntil("a comparison with the automatic base", 5_000) { steps.finished.size == 3 }
        assertEquals(listOf(null, "master", null), steps.compareWith.toList())
    }

    /**
     * Two git roots: the one at the project folder is compared first, as before. Picking the other compares it, and a new
     * model (the next start) compares the picked one straight away.
     */
    fun testTwoGitRootsComparePickedOneAndRememberIt() {
        val main = repo()
        val billing = repo()
        configure(listOf(billing, main), projectDir = main)
        model.ensureStarted()
        waitUntil("the first comparison", 5_000) { steps.finished.size == 1 }
        assertEquals("the project folder's repository first", listOf(main.toPath()), steps.roots.toList())
        assertEquals(listOf(billing.toPath(), main.toPath()), model.repositories())

        model.chooseRepository(billing.toPath())
        waitUntil("a comparison of the picked repository", 5_000) { steps.finished.size == 2 }
        assertEquals(listOf(main.toPath(), billing.toPath()), steps.roots.toList())
        assertEquals("each one's files are read again first", List(2) { "the whole repository" }, model.rereadsForTests)

        runInEdtAndWait { Disposer.dispose(model) }
        steps.roots.clear()
        configure(listOf(billing, main), projectDir = main)
        model.ensureStarted()
        waitUntil("the next start's comparison", 5_000) { steps.finished.size == 3 }
        assertEquals("remembered", listOf(billing.toPath()), steps.roots.toList())
    }

    /** A picked repository that is no longer in the project (its folder removed from the VCS mappings) falls back. */
    fun testAPickedRepositoryThatIsGoneFallsBackToTheProjectFolders() {
        val main = repo()
        CompareSettings.getInstance(project).repository = main.toPath().resolveSibling("removed-repo")
        configure(listOf(main), projectDir = null)
        model.ensureStarted()
        waitUntil("the first comparison", 5_000) { steps.finished.size == 1 }
        assertEquals(listOf(main.toPath()), steps.roots.toList())
    }

    // ---- files changed on disk behind IntelliJ's back (phase 4g-4) ----

    /**
     * 4h-1's `runIde`: a checkout from a terminal rewrote 383 files; the HEAD check compared 1 s later, and the flow search
     * read IntelliJ's old copy of them ("PSI and index do not match", 0 flows) until Ctrl+Alt+Y. Here the checkout changes
     * one class, adds one (and one in a new folder) and deletes one, and IntelliJ is told nothing (no file watcher runs in tests). The comparison reads
     * them as the flow search does (the index, then each method's code), and must see every change.
     */
    fun testAnOutsideCheckoutIsComparedWithTheFilesItChanged() {
        val repo = codeRepo()
        steps.read = ::code
        start(repo)
        assertEquals("Prices: price | Coupons: none | Old: old | Codes: none", steps.reads.single())

        git(repo, "checkout", "-q", "feature/y")
        val y = head(repo)
        waitUntil("a comparison of feature/y at $y", 5_000) { steps.finished.contains(y) }

        assertEquals("Prices: priceInCents | Coupons: code | Old: none | Codes: list", steps.reads.last())
    }

    /** Phase 7p's test IDE: a branch switched while the IDE was closed, and at opening IntelliJ still had the old files. */
    fun testTheFirstComparisonSeesACheckoutMadeBeforeIt() {
        val repo = codeRepo()
        assertEquals("Prices: price | Coupons: none | Old: old | Codes: none", code())
        git(repo, "checkout", "-q", "feature/y")
        steps.read = ::code
        start(repo)
        assertEquals("Prices: priceInCents | Coupons: code | Old: none | Codes: list", steps.reads.single())
    }

    /** Refresh after a file changed on disk without HEAD moving (Refresh 2 minutes later failed the same way in 4h-1). */
    fun testRefreshComparesWithAFileChangedOutsideTheIde() {
        val repo = codeRepo()
        steps.read = ::code
        start(repo)

        write(repo, PRICES, "package shop;\npublic class Prices {\n    long priceInCents() { return 100; }\n    long cents = 100;\n}\n")
        model.refresh()
        waitUntil("the Refresh comparison", 5_000) { steps.finished.size == 2 }

        val want = "Prices: priceInCents | Coupons: none | Old: old | Codes: none"
        if (steps.reads.last() != want) {
            val io = File(repo, PRICES)
            val vf = LocalFileSystem.getInstance().findFileByIoFile(io)!!
            fun state() = "[${System.currentTimeMillis() % 1_000_000}] disk ${io.length()} bytes at ${io.lastModified()}, IntelliJ ${vf.length} bytes at ${vf.timeStamp}, its text ${String(vf.contentsToByteArray()).lines()[2].trim()}, index ${code()}, " +
                "refresh running ${com.intellij.openapi.vfs.newvfs.RefreshQueueImpl.isRefreshInProgress()}, events pending ${com.intellij.openapi.vfs.newvfs.RefreshQueueImpl.isEventProcessingInProgress()}"
            val said = mutableListOf("reads ${steps.reads}", "reread ${model.rereadsForTests}", "started ${steps.started}", state())
            Thread.sleep(300); said += "after 0.3 s " + state()
            Thread.sleep(2_000); said += "after 2.3 s " + state()
            runInEdtAndWait { com.intellij.psi.PsiManager.getInstance(project).dropPsiCaches() }; said += "PSI caches dropped " + state()
            io_github_refresh(repo); said += "read again " + state()
            throw IllegalStateException("DIAGNOSIS\n" + said.joinToString("\n"))
        }
        assertEquals(want, steps.reads.last())
    }

    private fun io_github_refresh(repo: File) = io.github.ravivarmachaluvadi.reviewbuddy.diff.FreshFiles.repository(project, repo.toPath())

    /**
     * The cost guard: the first comparison and Refresh read the whole repository again, a checkout exactly the files git
     * says it changed.
     */
    fun testOnlyWhatChangedIsReadAgain() {
        val repo = codeRepo()
        start(repo)
        assertEquals(listOf("the whole repository"), model.rereadsForTests)

        git(repo, "checkout", "-q", "feature/y")
        val y = head(repo)
        waitUntil("a comparison of feature/y", 5_000) { steps.finished.contains(y) }
        assertEquals(listOf("the whole repository", "4 files: $COUPONS, $OLD, $PRICES, $CODES"), model.rereadsForTests)

        model.refresh()
        waitUntil("the Refresh comparison", 5_000) { steps.finished.size == 3 }
        assertEquals(listOf("the whole repository", "4 files: $COUPONS, $OLD, $PRICES, $CODES", "the whole repository"), model.rereadsForTests)
    }

    /** The picker names a repository by its folder under the project, or by its folder name. */
    fun testRepositoryNames() {
        val project = Path.of("C:/work/shop")
        assertEquals("shop", RepositoryChoice.name(project, project))
        assertEquals("billing", RepositoryChoice.name(project.resolve("billing"), project))
        assertEquals("libs/common", RepositoryChoice.name(project.resolve("libs/common"), project))
        assertEquals("tools", RepositoryChoice.name(Path.of("D:/elsewhere/tools"), project))
        assertEquals("tools", RepositoryChoice.name(Path.of("D:/elsewhere/tools"), null))
    }

    // ---- only a part of the branch (phase 7b) ----

    private fun scopes() = steps.scopes.toList()

    fun testPickingAPartComparesAgainAndABranchShowsTheWholeAgain() {
        val repo = repo()
        start(repo)
        val sha = head(repo)
        model.show(repo.toPath(), CompareScope.Commit(sha))
        waitUntil("the commit", 5_000) { steps.finished.size == 2 }
        model.compareWith(repo.toPath(), null)
        waitUntil("the whole branch", 5_000) { steps.finished.size == 3 }
        assertEquals(listOf(CompareScope.Branch, CompareScope.Commit(sha), CompareScope.Branch), scopes())
    }

    /** A commit made while one commit is shown keeps showing that one; another branch checked out starts with its whole. */
    fun testAnotherBranchIsShownWhole() {
        val repo = repo()
        start(repo)
        val scope = CompareScope.Commit(head(repo))
        model.show(repo.toPath(), scope)
        waitUntil("the commit", 5_000) { steps.finished.size == 2 }
        commit(repo, "More.java")
        waitUntil("the new commit", 5_000) { steps.finished.size == 3 }
        git(repo, "checkout", "-q", "-b", "feature/y", "master")
        waitUntil("the other branch", 5_000) { steps.finished.size == 4 }
        assertEquals(listOf(CompareScope.Branch, scope, scope, CompareScope.Branch), scopes())
    }

    /** What isn't committed is what is on disk: unsaved edits are saved first, as IntelliJ does before its own git commands. */
    fun testUnsavedEditsAreSavedBeforeUncommittedWorkIsCompared() {
        val repo = codeRepo()
        start(repo)
        val file = LocalFileSystem.getInstance().findFileByIoFile(File(repo, PRICES))!!
        runInEdtAndWait {
            WriteCommandAction.runWriteCommandAction(project) { FileDocumentManager.getInstance().getDocument(file)!!.insertString(0, "// typed\n") }
        }
        assertFalse("not saved yet", File(repo, PRICES).readText().startsWith("// typed"))
        steps.read = { File(repo, PRICES).readText().lines().first() }
        model.show(repo.toPath(), CompareScope.Uncommitted)
        waitUntil("the comparison", 5_000) { steps.finished.size == 2 }
        assertEquals(listOf("// typed"), steps.reads.toList())
    }

    /** A file changed outside the IDE is read again, so the flows aren't those of the old text. */
    fun testAFileEditedOutsideTheIdeIsReadAgainForUncommittedWork() {
        val repo = codeRepo()
        start(repo)
        assertTrue(code(), "price" in code())
        write(repo, PRICES, "package shop;\npublic class Prices {\n    long edited() { return 1; }\n    long more = 100;\n}\n")
        steps.read = { code() }
        model.show(repo.toPath(), CompareScope.Uncommitted)
        waitUntil("the comparison", 10_000) { steps.finished.size == 2 }
        assertTrue("${steps.reads}", steps.reads.single().startsWith("Prices: edited"))
    }

    /** An edit after the comparison: the tabs say that they are behind; Refresh takes the line away. */
    fun testAnEditSinceTheComparisonIsNotedForUncommittedWorkOnly() {
        val repo = codeRepo()
        val file = File(repo, PRICES)
        fun edit(text: String) {
            file.appendText("// $text\n")
            LocalFileSystem.getInstance().findFileByIoFile(file)!!.refresh(false, false)
        }
        fun noted() = (model.snapshot as? ReviewSnapshot.Ready)?.editedSince
        steps.ready = ReviewSnapshot.Ready(repo.toPath(), ChangeMap(BranchDiff("feature/x", "master", "1a2b3c4d", emptyList()), emptyList()), flows = null)
        start(repo)
        waitUntil("the branch", 5_000) { noted() == false }
        edit("one")
        Thread.sleep(500)
        assertEquals("the whole branch is about commits", false, noted())

        model.show(repo.toPath(), CompareScope.Uncommitted)
        waitUntil("uncommitted work", 5_000) { steps.finished.size == 2 && noted() == false }
        edit("two")
        waitUntil("the note", 5_000) { noted() == true }
        model.refresh()
        waitUntil("no note after Refresh", 5_000) { steps.finished.size == 3 && noted() == false }
    }

    // ---- helpers ----

    /** The stand-in comparison: records HEAD, the branch, the root and its setting as it sees them; waits at [gate] if set. */
    private inner class Steps {
        val started = CopyOnWriteArrayList<String>()
        val finished = CopyOnWriteArrayList<String>()
        val branches = CopyOnWriteArrayList<String>()
        val roots = CopyOnWriteArrayList<Path>()
        val compareWith = CopyOnWriteArrayList<String?>()
        val scopes = CopyOnWriteArrayList<CompareScope>()

        /** What each comparison read through IntelliJ, when [read] is set. */
        val reads = CopyOnWriteArrayList<String>()

        @Volatile
        var gate: CountDownLatch? = null

        @Volatile
        var read: (() -> String)? = null

        /** What each comparison publishes instead of a message, when set. */
        @Volatile
        var ready: ReviewSnapshot.Ready? = null

        fun run(root: Path, indicator: ProgressIndicator, publish: (ReviewSnapshot) -> Unit) {
            val repo = root.toFile()
            val head = head(repo)
            val branch = git(repo, "rev-parse", "--abbrev-ref", "HEAD").trim()
            roots.add(root)
            compareWith += CompareSettings.getInstance(project).compareWith(root)
            scopes += CompareSettings.getInstance(project).scope(root)
            started += head
            gate?.let { while (!it.await(20, TimeUnit.MILLISECONDS)) indicator.checkCanceled() }
            indicator.checkCanceled()
            read?.let { reads += it() }
            // A step boundary, as the real steps publish after each step: a comparison that was replaced stops here
            publish(ready?.copy(root = root) ?: ReviewSnapshot.Message("compared", head))
            // The branch before the commit, so a test that waits for the commit also sees its branch
            branches += branch
            finished += head
        }
    }

    private fun configure(repo: File) = configure(listOf(repo), projectDir = repo)

    private fun configure(roots: List<File>, projectDir: File?) {
        model = BranchReviewModel(project)
        Disposer.register(testRootDisposable, model)
        model.configureForTests(
            roots = { roots.map(File::toPath) },
            projectDir = projectDir?.toPath(),
            steps = { root, indicator, publish -> steps.run(root, indicator, publish) },
            rootsStamp = { rootsStamp.get() },
            quietMillis = QUIET_MILLIS,
        )
    }

    /** Starts the model on [repo] and waits for its first comparison to finish. */
    private fun start(repo: File) {
        configure(repo)
        model.ensureStarted()
        waitUntil("the first comparison", 5_000) { steps.finished.size == 1 }
    }

    private fun waitUntil(what: String, timeoutMillis: Long, condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + timeoutMillis
        while (!condition()) {
            if (System.currentTimeMillis() > deadline) {
                fail("$what: not within $timeoutMillis ms. Started ${steps.started}, finished ${steps.finished}")
            }
            Thread.sleep(20)
        }
    }

    /** A repository on `feature/x`, one commit ahead of `master`. */
    private fun repo(): File {
        val dir = FileUtil.createTempDirectory("review-buddy-model", null, false)
        repos += dir
        git(dir, "init", "-q", "-b", "master")
        git(dir, "config", "user.name", "Review Buddy Test")
        git(dir, "config", "user.email", "test@example.invalid")
        git(dir, "config", "commit.gpgsign", "false")
        commit(dir, "A.java")
        git(dir, "checkout", "-q", "-b", "feature/x")
        commit(dir, "X.java")
        return dir
    }

    /**
     * A [repo] whose `src` folder is a source folder of the test project, indexed. `feature/x` (checked out) has
     * `Prices.price()` and `Old`; `feature/y`, one commit on, has `Prices.priceInCents()`, adds `Coupons` and deletes `Old`.
     */
    private fun codeRepo(): File {
        val dir = repo()
        write(dir, PRICES, "package shop;\npublic class Prices {\n    long price() { return 1; }\n}\n")
        write(dir, OLD, "package shop;\npublic class Old {\n    void old() {}\n}\n")
        commitAll(dir, "x code")
        git(dir, "checkout", "-q", "-b", "feature/y")
        write(dir, PRICES, "package shop;\npublic class Prices {\n    long priceInCents() { return 100; }\n    long cents = 100;\n}\n")
        write(dir, COUPONS, "package shop;\npublic class Coupons {\n    String code() { return \"A\"; }\n}\n")
        write(dir, CODES, "package shop.coupons;\npublic class Codes {\n    String list() { return \"A,B\"; }\n}\n")
        git(dir, "rm", "-q", OLD)
        commitAll(dir, "y code")
        git(dir, "checkout", "-q", "feature/x")

        val src = LocalFileSystem.getInstance().refreshAndFindFileByIoFile(File(dir, "src"))!!
        runInEdtAndWait {
            PsiTestUtil.addSourceRoot(module, src)
            IndexingTestUtil.waitUntilIndexesAreReady(project)
        }
        sourceFolders += src
        return dir
    }

    /**
     * The three classes as the flow search reads them (`MemberLocator.findInProject`): found through the index, then their
     * methods read from the code, which makes IntelliJ parse the file. `Codes` is in a folder `feature/x` doesn't have.
     */
    private fun code(): String = readPsiInSmartMode(project) {
        val facade = JavaPsiFacade.getInstance(project)
        listOf("Prices", "Coupons", "Old", "coupons.Codes").joinToString(" | ") { name ->
            val cls = facade.findClass("shop.$name", GlobalSearchScope.projectScope(project))
            "${name.substringAfter('.')}: " + (cls?.let { found -> JavaMembers.methods(found).joinToString(",") { it.name } } ?: "none")
        }
    }

    private fun head(repo: File) = git(repo, "rev-parse", "HEAD").trim()

    private fun commit(repo: File, name: String) {
        File(repo, name).writeText("class ${name.substringBefore('.')} {}\n")
        git(repo, "add", "-A")
        git(repo, "commit", "-q", "-m", "add $name")
    }

    private fun write(repo: File, path: String, text: String) {
        val file = File(repo, path)
        file.parentFile.mkdirs()
        file.writeText(text)
    }

    private fun commitAll(repo: File, message: String) {
        git(repo, "add", "-A")
        git(repo, "commit", "-q", "-m", message)
    }

    private fun git(repo: File, vararg args: String): String {
        val process = ProcessBuilder(listOf("git") + args).directory(repo).redirectErrorStream(true).start()
        val output = process.inputStream.bufferedReader().readText()
        assertTrue("git ${args.joinToString(" ")} timed out", process.waitFor(30, TimeUnit.SECONDS))
        assertEquals("git ${args.joinToString(" ")} failed: $output", 0, process.exitValue())
        return output
    }

    private companion object {
        const val HEADLESS = "intellij.progress.task.ignoreHeadless"
        const val QUIET_MILLIS = 500L
        const val PRICES = "src/shop/Prices.java"
        const val COUPONS = "src/shop/Coupons.java"
        const val OLD = "src/shop/Old.java"
        const val CODES = "src/shop/coupons/Codes.java"
    }
}
