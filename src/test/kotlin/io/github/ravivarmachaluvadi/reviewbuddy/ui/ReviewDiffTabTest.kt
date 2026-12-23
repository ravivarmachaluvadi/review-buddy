package io.github.ravivarmachaluvadi.reviewbuddy.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Whether the diff tab Review Buddy shows is pinned, asked of every editor window ([ReviewDiffTab.pinnedIn]). IntelliJ's
 * `EditorWindow.isFilePinned` throws "file is not open" for a window that doesn't hold the file; the stand-in windows
 * here do the same. A headless IDE has no real editor windows to try it on (phase 4j-2 tried).
 *
 * Phase 4j-2's `runIde`, diffs opening in windows of their own: the main window doesn't hold the diff, so every Tour Next
 * and Show Diff after the first threw (2 SEVERE in idea.log, "Plugin to blame: Review Buddy"), the previous window was
 * never closed, and the windows piled up.
 */
class ReviewDiffTabTest {

    /** An editor window holding [files], of which [pinnedFiles] are pinned. */
    private class Window(val files: Set<String>, val pinnedFiles: Set<String> = emptySet())

    private fun pinnedIn(windows: List<Window>, file: String) = ReviewDiffTab.pinnedIn(
        windows, file,
        holds = { window, it -> it in window.files },
        pinned = { window, it ->
            require(it in window.files) { "file is not open: $it" }
            it in window.pinnedFiles
        },
    )

    @Test
    fun aWindowThatDoesNotHoldTheTabIsNotAsked() {
        val main = Window(setOf("OrderController.java"))
        val diffWindow = Window(setOf("diff"))
        assertFalse(pinnedIn(listOf(main, diffWindow), "diff"))
    }

    @Test
    fun theTabIsPinnedIfAnyWindowHoldingItPinsIt() {
        val main = Window(setOf("diff", "README.md"))
        val split = Window(setOf("diff"), pinnedFiles = setOf("diff"))
        assertTrue(pinnedIn(listOf(Window(emptySet()), main, split), "diff"))
        assertFalse(pinnedIn(listOf(main), "diff"))
    }

    @Test
    fun noWindowsMeansNotPinned() {
        assertFalse(pinnedIn(emptyList(), "diff"))
    }

    // ---- closing the previous diff

    /** What was closed: in which window ("main", "diff window"), or by the fallback ("fallback"). */
    private val closed = ArrayList<Pair<String, String>>()

    private fun closeIn(windows: Map<String, Window>, file: String) = ReviewDiffTab.closeIn(
        windows.entries.toList(), file,
        holds = { (_, window), it -> it in window.files },
        close = { (name, _), it -> closed += name to it },
        fallback = { closed += "fallback" to it },
    )

    /**
     * Phase 4j-2's `runIde`, diffs set to open in windows of their own: FileEditorManager.closeFile, called while the
     * main window is in front, left the previous diff's window open, and three Tour Nexts left three windows.
     */
    @Test
    fun theDiffIsClosedInTheWindowOfItsOwnThatHoldsIt() {
        closeIn(mapOf("main" to Window(setOf("README.md")), "diff window" to Window(setOf("diff"))), "diff")
        assertEquals(listOf("diff window" to "diff"), closed)
    }

    @Test
    fun aDiffInTwoWindowsIsClosedInBoth() {
        closeIn(mapOf("main" to Window(setOf("diff")), "split" to Window(setOf("diff", "README.md"))), "diff")
        assertEquals(listOf("main" to "diff", "split" to "diff"), closed)
    }

    @Test
    fun aDiffNoWindowHoldsIsLeftToTheFallback() {
        closeIn(mapOf("main" to Window(setOf("README.md"))), "diff")
        closeIn(emptyMap(), "diff")
        assertEquals(listOf("fallback" to "diff", "fallback" to "diff"), closed)
    }
}
