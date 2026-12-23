package io.github.ravivarmachaluvadi.reviewbuddy.tour

import io.github.ravivarmachaluvadi.reviewbuddy.diff.ChangedFile
import io.github.ravivarmachaluvadi.reviewbuddy.diff.FileChangeStatus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The tour file, `.reviewbuddy/tours/<branch>.json`: what it holds, how it is read (forgiving) and written (stable, so its
 * diff in a pull request stays readable), which file a branch uses, and whether the notes on disk are committed.
 */
class TourNotesTest {

    private val full = """
        {
          "about": "Orders can take a discount code. Start with placeOrder.",
          "notes": [
            {
              "file": "src/main/java/shop/order/OrderService.java",
              "member": "shop.order.OrderService#placeOrder(Order, String)",
              "label": "OrderService.placeOrder(Order, String)",
              "note": "The discount is applied before saving, so the stored total is final."
            },
            {
              "file": "src/main/resources/application.yml",
              "label": "src/main/resources/application.yml",
              "note": "New key; 0 keeps today's behaviour."
            }
          ]
        }
    """.trimIndent()

    private val placeOrderNote = TourNote(
        "src/main/java/shop/order/OrderService.java", "shop.order.OrderService#placeOrder(Order, String)",
        "OrderService.placeOrder(Order, String)", "The discount is applied before saving, so the stored total is final.",
    )
    private val configNote = TourNote("src/main/resources/application.yml", null, "src/main/resources/application.yml", "New key; 0 keeps today's behaviour.")

    @Test
    fun readsTheBranchNoteAndEveryStepNote() {
        assertEquals(
            TourNotes("Orders can take a discount code. Start with placeOrder.", listOf(placeOrderNote, configNote)),
            TourFiles.parse(full),
        )
    }

    /** Written by hand too: a missing label is made from the member, unknown fields and notes with no text are skipped. */
    @Test
    fun aHandWrittenFileIsReadForgivingly() {
        val text = """
            {
              "version": 7,
              "notes": [
                { "file": "src/main/java/shop/Prices.java", "member": "shop.Prices#price()", "note": "Price is now in cents." },
                { "file": "src/main/java/shop/Prices.java", "member": "shop.Prices#round(long)", "note": "   " },
                { "member": "shop.Prices#tax()", "note": "no file: skipped" }
              ]
            }
        """.trimIndent()
        assertEquals(
            TourNotes("", listOf(TourNote("src/main/java/shop/Prices.java", "shop.Prices#price()", "Prices.price()", "Price is now in cents."))),
            TourFiles.parse(text),
        )
        assertEquals(TourNotes(), TourFiles.parse("{}"))
    }

    @Test
    fun aBrokenFileSaysWhyAndHasNoNotes() {
        val read = TourFiles.read("{ \"notes\": [ { \"file\": \"a\", ")
        assertEquals(TourNotes(), read.notes)
        assertTrue(read.error, read.error!!.isNotBlank())

        val array = TourFiles.read("[1, 2]")
        assertEquals(TourNotes(), array.notes)
        assertEquals("expected a JSON object with \"notes\"", array.error)

        assertEquals(ReadNotes(TourNotes()), TourFiles.read(null))
    }

    /**
     * Phase 4j-2's `runIde`: a tour file cut off in the middle said "Couldn't read …: Unterminated string at line 5 column
     * 41 path $.notes[0].file See https://github.com/google/gson/blob/main/Troubleshooting.md#malformed-json". The link
     * is Gson's help for programmers, not for the author fixing their file, and pushed the line past the window's edge.
     */
    @Test
    fun aBrokenFilesReasonSaysWhereWithoutGsonsHelpLink() {
        val cut = "{\r\n  \"about\": \"Why\",\r\n  \"notes\": [\r\n    {\r\n      \"file\": \"src/main/java/shop/order/"
        val error = TourFiles.read(cut).error!!
        assertEquals("Unterminated string at line 5 column 41 path \$.notes[0].file", error)
        assertTrue(error, "http" !in error && "See " !in error)
    }

    /** What the plugin writes is read back unchanged, and is the same text every time: 2 spaces, LF, a final newline. */
    @Test
    fun writingThenReadingGivesTheSameNotesInAStableText() {
        val notes = TourNotes("Orders can take a discount code. Start with placeOrder.", listOf(placeOrderNote, configNote))
        val text = TourFiles.write(notes)
        assertEquals(notes, TourFiles.parse(text))
        assertEquals(full + "\n", text)
        assertFalse("no Windows line endings", '\r' in text)

        val tricky = TourNotes("", listOf(TourNote("a/B.java", "a.B#c()", "B.c()", "Uses <T> & \"quotes\"\nand a second line")))
        val trickyText = TourFiles.write(tricky)
        assertTrue("no \\u003c escapes for <, so the file reads well in a diff: $trickyText", "Uses <T> & \\\"quotes\\\"\\nand a second line" in trickyText)
        assertFalse("an empty branch note isn't written", "about" in trickyText)
        assertEquals(tricky, TourFiles.parse(trickyText))
    }

    @Test
    fun eachBranchHasItsOwnFileAndSlashesAreFolders() {
        assertEquals(".reviewbuddy/tours/feature/order-discount.json", TourFiles.pathFor("feature/order-discount"))
        assertEquals(".reviewbuddy/tours/main.json", TourFiles.pathFor("main"))
        assertEquals("characters Windows can't keep in a file name", ".reviewbuddy/tours/fix/a_b_c_.json", TourFiles.pathFor("fix/a<b|c>"))
        assertTrue(TourFiles.isTourFile(".reviewbuddy/tours/feature/order-discount.json"))
        assertFalse(TourFiles.isTourFile(".reviewbuddy/guide.md"))
        assertFalse(TourFiles.isTourFile("src/.reviewbuddy/tours/x.json"))
    }

    /** The reviewer's copy of the branch may have another name (`pr-7`, or a detached checkout): the branch's one tour file is used. */
    @Test
    fun theTourFileIsTheBranchsOwnElseTheOnlyOneTheBranchChanged() {
        val authors = changed(".reviewbuddy/tours/feature/order-discount.json", FileChangeStatus.ADDED)
        val code = changed("src/main/java/shop/Prices.java", FileChangeStatus.MODIFIED)

        assertEquals(".reviewbuddy/tours/feature/order-discount.json", TourFiles.pick("feature/order-discount", listOf(code, authors)) { false })
        assertEquals(".reviewbuddy/tours/feature/order-discount.json", TourFiles.pick("pr-7", listOf(code, authors)) { false })
        assertEquals("a note the author hasn't committed yet", ".reviewbuddy/tours/pr-7.json", TourFiles.pick("pr-7", listOf(code)) { it == ".reviewbuddy/tours/pr-7.json" })
        assertNull("no tour file", TourFiles.pick("pr-7", listOf(code)) { false })

        val second = changed(".reviewbuddy/tours/feature/other.json", FileChangeStatus.MODIFIED)
        assertNull("two candidates, none named after the branch: don't guess", TourFiles.pick("pr-7", listOf(authors, second)) { false })
        assertNull("a deleted tour file isn't read", TourFiles.pick("pr-7", listOf(changed(".reviewbuddy/tours/old.json", FileChangeStatus.DELETED))) { false })
    }

    /** The reviewer sees the committed notes; notes only on disk are flagged, compared as notes so line endings don't count. */
    @Test
    fun notesOnDiskThatDifferFromTheCommitAreFlagged() {
        val path = ".reviewbuddy/tours/feature/order-discount.json"
        val committed = TourFiles.write(TourNotes("Why", listOf(placeOrderNote)))

        val same = TourNotesState.of(path, committed.replace("\n", "\r\n"), committed)
        assertEquals(TourNotes("Why", listOf(placeOrderNote)), same.notes)
        assertFalse("only the line endings differ", same.uncommitted)
        assertNull(same.error)

        val edited = TourNotesState.of(path, TourFiles.write(TourNotes("Why", listOf(placeOrderNote, configNote))), committed)
        assertEquals("the author sees their own notes at once", listOf(placeOrderNote, configNote), edited.notes.notes)
        assertTrue(edited.uncommitted)

        assertTrue("a new file", TourNotesState.of(path, committed, null).uncommitted)
        assertFalse("no file at all", TourNotesState.of(path, null, null).uncommitted)
        assertFalse("an empty file is nothing to commit", TourNotesState.of(path, "{}", null).uncommitted)

        val deleted = TourNotesState.of(path, null, committed)
        assertEquals("deleted on disk: the committed notes are still what the reviewer gets", TourNotes("Why", listOf(placeOrderNote)), deleted.notes)
        assertTrue(deleted.uncommitted)

        val broken = TourNotesState.of(path, "{ oops", committed)
        assertEquals(TourNotes(), broken.notes)
        assertTrue(broken.error!!.isNotBlank())
        assertTrue(broken.uncommitted)
    }

    private fun changed(path: String, status: FileChangeStatus) = ChangedFile(path, null, status, 1, 0, false)
}
