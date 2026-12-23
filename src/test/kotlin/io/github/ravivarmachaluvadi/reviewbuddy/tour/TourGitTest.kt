package io.github.ravivarmachaluvadi.reviewbuddy.tour

import com.intellij.openapi.util.io.FileUtil
import com.intellij.testFramework.fixtures.LightJavaCodeInsightFixtureTestCase
import io.github.ravivarmachaluvadi.reviewbuddy.ui.ReviewSnapshot
import io.github.ravivarmachaluvadi.reviewbuddy.ui.ReviewSteps
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * Phase 4b-1's "done means" on real git repositories (made with the `git` command, not the code under test): a note the
 * author commits on the branch shows up for the reviewer, on its step, even when the reviewer's copy of the branch has
 * another name. Runs off the UI thread, as the tool window's refresh does.
 */
class TourGitTest : LightJavaCodeInsightFixtureTestCase() {

    override fun runInDispatchThread() = false

    private val folders = ArrayList<File>()
    private lateinit var author: File

    private val tourPath = ".reviewbuddy/tours/feature/prices.json"
    private val priceKey = "shop.Prices#price()"
    private val authorsNotes = TourNotes(
        "Prices move to cents.",
        listOf(TourNote("src/main/java/shop/Prices.java", priceKey, "Prices.price()", "Returns cents now: callers divide by 100.")),
    )

    override fun setUp() {
        super.setUp()
        author = tempFolder("review-buddy-tour-author")
        git(author, "init", "-q", "-b", "master")
        configure(author)
        write(author, "src/main/java/shop/Prices.java", "package shop;\npublic class Prices {\n    long price() { return 1; }\n}\n")
        commitAll(author, "base")
        git(author, "checkout", "-q", "-b", "feature/prices")
        write(author, "src/main/java/shop/Prices.java", "package shop;\npublic class Prices {\n    long price() { return 100; }\n}\n")
        commitAll(author, "prices in cents")
    }

    override fun tearDown() {
        try {
            folders.forEach { FileUtil.delete(it) }
        } finally {
            super.tearDown()
        }
    }

    fun testANoteCommittedOnTheBranchShowsUpForTheReviewer() {
        write(author, tourPath, TourFiles.write(authorsNotes))
        commitAll(author, "tour notes")

        // The reviewer clones the repository and checks the branch out under a name of their own
        val reviewer = tempFolder("review-buddy-tour-reviewer")
        git(reviewer.parentFile, "-c", "core.autocrlf=false", "clone", "-q", author.path, reviewer.name)
        configure(reviewer)
        git(reviewer, "checkout", "-q", "-b", "pr-7", "origin/feature/prices")

        val ready = refresh(reviewer)
        assertEquals("pr-7", ready.map.diff.branch)
        assertEquals(tourPath, ready.tour?.path)

        val state = TourNotesState.load(reviewer.toPath(), ready.map.diff.branch, ready.tour)
        assertEquals(authorsNotes, state.notes)
        assertFalse("the reviewer has exactly what was committed", state.uncommitted)

        val tour = TourBuilder.build(ready.map, ready.flows!!, state.notes)
        val step = tour.steps.single { it.key == priceKey }
        assertEquals("Returns cents now: callers divide by 100.", step.note?.text)
        assertEquals("Prices move to cents.", tour.about)
        assertTrue("the tour file is not a step of its own", tour.steps.none { TourFiles.isTourFile(it.path) })
    }

    /** The author writes a note: they see it at once, flagged until it is committed; after the commit the flag goes. */
    fun testANoteOnlyOnDiskIsFlaggedUntilItIsCommitted() {
        write(author, tourPath, TourFiles.write(authorsNotes))
        val before = refresh(author)
        assertEquals(tourPath, before.tour?.path)
        assertNull("not in the branch's last commit yet", before.tour?.committed)
        val onDisk = TourNotesState.load(author.toPath(), before.map.diff.branch, before.tour)
        assertEquals(authorsNotes, onDisk.notes)
        assertTrue(onDisk.uncommitted)

        commitAll(author, "tour notes")
        val after = refresh(author)
        val committed = TourNotesState.load(author.toPath(), after.map.diff.branch, after.tour)
        assertEquals(authorsNotes, committed.notes)
        assertFalse(committed.uncommitted)
    }

    fun testABranchWithoutATourFileHasNoNotesAndWritesToItsOwnFile() {
        val ready = refresh(author)
        assertNull(ready.tour)
        val state = TourNotesState.load(author.toPath(), ready.map.diff.branch, ready.tour)
        assertEquals(TourNotes(), state.notes)
        assertEquals("where Edit Note will write", tourPath, state.path)
        assertFalse(state.uncommitted)
        assertNull(state.error)
    }

    private fun refresh(root: File): ReviewSnapshot.Ready {
        val shown = ArrayList<ReviewSnapshot>()
        ReviewSteps(project).run(root.toPath(), null) { shown += it }
        val ready = shown.last() as ReviewSnapshot.Ready
        assertTrue("every step carries the tour file", shown.all { (it as ReviewSnapshot.Ready).tour == ready.tour })
        return ready
    }

    private fun tempFolder(prefix: String): File = FileUtil.createTempDirectory(prefix, null, false).also { folders += it }

    private fun configure(repo: File) {
        git(repo, "config", "user.name", "Review Buddy Test")
        git(repo, "config", "user.email", "test@example.invalid")
        git(repo, "config", "core.autocrlf", "false")
        git(repo, "config", "commit.gpgsign", "false")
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

    private fun git(dir: File, vararg args: String) {
        val process = ProcessBuilder(listOf("git") + args).directory(dir).redirectErrorStream(true).start()
        val output = process.inputStream.bufferedReader().readText()
        assertTrue("git ${args.joinToString(" ")} timed out", process.waitFor(30, TimeUnit.SECONDS))
        assertEquals("git ${args.joinToString(" ")} failed: $output", 0, process.exitValue())
    }
}
