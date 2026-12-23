package io.github.ravivarmachaluvadi.reviewbuddy.ai

import com.intellij.openapi.application.PathManager
import com.intellij.openapi.ide.CopyPasteManager
import com.intellij.openapi.util.io.FileUtil
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import java.awt.datatransfer.DataFlavor
import java.nio.file.Files
import java.nio.file.Path

/** Phase 6d: finished answers, kept on this computer to be read again, and the window that shows them. */
class AnswerStoreTest : BasePlatformTestCase() {

    private lateinit var folder: Path
    private lateinit var store: AnswerStore

    override fun setUp() {
        super.setUp()
        folder = FileUtil.createTempDirectory("answers", null).toPath().resolve("not/there/yet")
        store = AnswerStore(folder, most = 3)
    }

    private fun answer(time: Long, text: String = "It places an order. ₹ 😀\n\"quoted\" \\ é") =
        SavedAnswer(time, "shop", "feature/order-discount", "POST /orders", "big-model", false, text)

    fun testWhatIsKeptIsReadAgainByTheNextIde() {
        val kept = answer(1_700_000_000_000).copy(cutOff = true)
        store.keep(kept)
        assertEquals(listOf(kept), AnswerStore(folder).all().map { it.answer })
    }

    fun testTheNewestComesFirstAndTheOldestGoesOverTheLimit() {
        for (time in listOf(3L, 1L, 5L, 4L)) store.keep(answer(time))
        assertEquals(listOf(5L, 4L, 3L), store.all().map { it.answer.time })
        assertEquals("gone from the disk too", 3, Files.list(folder).use { files -> files.filter { it.toString().endsWith(".json") }.count() }.toInt())
    }

    fun testTwoAnswersOfTheSameMomentAreBothKept() {
        store.keep(answer(7, "one"))
        store.keep(answer(7, "two"))
        assertEquals(setOf("one", "two"), store.all().map { it.answer.text }.toSet())
    }

    fun testOneIsDeletedOrAll() {
        for (time in 1L..3L) store.keep(answer(time))
        store.delete(store.all().first { it.answer.time == 2L })
        assertEquals(listOf(3L, 1L), store.all().map { it.answer.time })
        store.deleteAll()
        assertEquals(emptyList<Long>(), store.all().map { it.answer.time })
        assertEquals("nothing of them is left", 0, Files.list(folder).use { files -> files.filter { it.toString().endsWith(".json") }.count() }.toInt())
    }

    /** A file damaged or put there by someone else is skipped, and not deleted: it isn't ours to judge. */
    fun testAFileThatIsNoAnswerIsSkipped() {
        store.keep(answer(1))
        Files.writeString(folder.resolve("broken.json"), "{\"time\": ")
        Files.writeString(folder.resolve("other.json"), "{\"time\": 5}")
        Files.writeString(folder.resolve("notes.txt"), "mine")
        assertEquals(listOf(1L), store.all().map { it.answer.time })
        store.deleteAll()
        assertTrue(Files.exists(folder.resolve("notes.txt")))
    }

    /** In the IDE's own folder; and should even that be inside a repository, git doesn't see them. */
    fun testTheyAreOutsideTheRepositoryAndGitIgnoresThem() {
        val place = AnswerStore.getInstance().folder
        assertTrue("$place", place.startsWith(PathManager.getSystemDir()))
        assertFalse("$place", place.startsWith(Path.of(project.basePath!!)))
        assertEquals(50, AnswerStore.MOST)

        store.keep(answer(1))
        assertEquals("*", Files.readString(folder.resolve(".gitignore")).trim())
    }

    /** Only these: not the server's address, the question, the key or a header. */
    fun testAFileHasOnlyWhatIsNeededToReadItAgain() {
        store.keep(answer(1))
        val file = store.all().single().file
        val json = com.google.gson.JsonParser.parseString(Files.readString(file)).asJsonObject
        assertEquals(setOf("time", "project", "branch", "flow", "model", "cutOff", "text"), json.keySet())
    }

    // ---- the window ----

    private fun panel() = AnswersPanel(store).also { it.show(store.all()) }

    fun testTheWindowShowsTheNewestAndTheOnePicked() {
        store.keep(answer(1_700_000_000_000, "old one"))
        store.keep(answer(1_700_000_500_000, "new one").copy(flow = "GET /orders", cutOff = true))
        val panel = panel()
        assertEquals("new one", panel.shownText)
        for (part in listOf("shop", "feature/order-discount", "GET /orders", "big-model", "cut off")) assertTrue("$part: ${panel.about}", part in panel.about)
        panel.list.selectedIndex = 1
        assertEquals("old one", panel.shownText)
        assertFalse(panel.about, "cut off" in panel.about)
        panel.copy()
        assertEquals("old one", CopyPasteManager.getInstance().getContents<String>(DataFlavor.stringFlavor))
    }

    fun testDeletingInTheWindowDeletesTheFile() {
        for (time in 1L..3L) store.keep(answer(time, "answer $time"))
        val panel = panel()
        panel.list.selectedIndex = 1
        panel.delete()
        assertEquals(listOf(3L, 1L), store.all().map { it.answer.time })
        assertEquals("the next one is shown", "answer 1", panel.shownText)
        panel.deleteAll()
        assertEquals(0, store.all().size)
        assertEquals("", panel.shownText)
        assertEquals(0, panel.list.model.size)
        panel.delete() // nothing picked: nothing happens
    }

    fun testAnEmptyWindowSaysWhatWillBeHere() {
        val text = panel().list.emptyText.text
        assertTrue(text, "No answers" in text)
    }
}
