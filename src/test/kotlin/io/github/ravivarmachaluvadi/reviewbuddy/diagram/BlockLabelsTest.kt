package io.github.ravivarmachaluvadi.reviewbuddy.diagram

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Block labels broken into lines by Review Buddy (phase 4i-2). Mermaid fits a block's label to the block and splits any
 * word wider than the block with a hyphen (3b-1: `items.remov-eIf`); a label that already holds a line break it leaves as
 * it is. So a label Mermaid would wrap is broken here, at spaces, and inside a code word only after `.`, `(`, `,` or `_`, or,
 * for a name wider than the whole line, before a capital letter: never with a hyphen.
 *
 * The widths were measured in headless Chrome on Flow Lens's own page (21 Dec 2026): a block across one participant is
 * 170 px, each more adds 200; its label sits right of the 50 px keyword tab; Mermaid keeps a label on one line up to
 * about 80 px for one participant and 200 × (n − 1) − 65 for n.
 */
class BlockLabelsTest {

    private fun lines(label: String, span: Int) = BlockLabels.lines(label, span)

    @Test
    fun theLimitsAreTheMeasuredOnes() {
        assertEquals(76.0, BlockLabels.mermaidLimit(1), 0.0)
        assertEquals(130.0, BlockLabels.mermaidLimit(2), 0.0)
        assertEquals(530.0, BlockLabels.mermaidLimit(4), 0.0)
        assertEquals(110.0, BlockLabels.room(1), 0.0)
        assertEquals(162.0, BlockLabels.room(2), 0.0)
        assertEquals(362.0, BlockLabels.room(3), 0.0)
        // Arial at 16 px, Flow Lens's font as drawn; a Mermaid code counts as the character it stands for
        assertEquals(BlockLabels.width("a <"), BlockLabels.width("a #lt;"), 0.0)
        assertEquals(8.9, BlockLabels.width("[]"), 0.01)
        assertEquals("a character not measured counts as the widest", 16.24, BlockLabels.width("\u4E2D"), 0.0)
    }

    /** What Mermaid keeps on one line is left alone: no line break, so the label draws as before. */
    @Test
    fun aLabelMermaidKeepsOnOneLineIsLeftAlone() {
        assertEquals(listOf("while ok"), lines("while ok", 1))
        assertEquals("while ok", BlockLabels.text("while ok", 1))
        assertEquals(listOf("unless a"), lines("unless a", 1))
        assertEquals(listOf("unless deadline - System.nanoTime() ≤ 0"), lines("unless deadline - System.nanoTime() ≤ 0", 3))
        assertEquals(listOf("one of these runs: Cached"), lines("one of these runs: Cached", 4))
        assertEquals(listOf(""), lines("", 1))
    }

    /** A longer label is broken between words into lines of even width, joined with `<br>`. */
    @Test
    fun aLongLabelBreaksBetweenWordsIntoEvenLines() {
        assertEquals(listOf("if heartbeat", "!= null"), lines("if heartbeat != null", 1))
        assertEquals(listOf("for each n", "in names"), lines("for each n in names", 1))
        assertEquals(listOf("unless deadline -", "System.nanoTime()", "≤ 0"), lines("unless deadline - System.nanoTime() ≤ 0", 2))
        assertEquals(listOf("if discountCode", "!= null"), lines("if discountCode != null", 2))
        assertEquals("if discountCode<br>!= null", BlockLabels.text("if discountCode != null", 2))
    }

    /** A code word wider than a line breaks after `.`, `(`, `,` or `_`: never inside a name. */
    @Test
    fun aCodeWordWiderThanALineBreaksAfterAPointOrABracket() {
        // Found by the headless Chrome check: a constant wider than a line had no place to break, and Mermaid split it
        assertEquals(listOf("case MAX_", "RETRIES_", "EXCEEDED"), lines("case MAX_RETRIES_EXCEEDED", 1))
        assertEquals(listOf("while items.", "removeIf(x", "→ x #gt; a)"), lines("while items.removeIf(x → x #gt; a)", 1))
        assertEquals(listOf("unless", "deadline", "- System.", "nanoTime()", "≤ 0"), lines("unless deadline - System.nanoTime() ≤ 0", 1))
        assertEquals("the same label across three participants fits one line", listOf("while items.removeIf(x → x #gt; a)"), lines("while items.removeIf(x → x #gt; a)", 3))
    }

    /** A name wider than the whole line breaks before a capital letter (no hyphen); with no capital, it stays whole. */
    @Test
    fun aNameWiderThanALineBreaksBeforeACapital() {
        assertEquals(listOf("unless", "registryClient", "ExistsPath"), lines("unless registryClientExistsPath", 1))
        assertEquals(listOf("on Registry", "Exception"), lines("on RegistryException", 1))
        assertEquals(
            listOf("if aVeryLong", "Identifier", "WithoutAny", "Break", "Pointsatallreallyreally"),
            lines("if aVeryLongIdentifierWithoutAnyBreakPointsatallreallyreally", 1),
        )
    }

    /**
     * A label that fits the block but is longer than Mermaid keeps on one line still needs a line break, or Mermaid wraps
     * it itself: two even lines, at a space if there is one.
     */
    @Test
    fun aLabelThatFitsTheBlockButNotMermaidsLimitStillGetsTwoLines() {
        assertEquals(listOf("case", "\"a\", \"b\""), lines("case \"a\", \"b\"", 1))
        assertEquals(listOf("getServer", "List"), lines("getServerList", 1))
    }

    /**
     * Every label from the tests and from apache/dolphinscheduler, at 1 to 4 participants: no character lost or added (so
     * no hyphen), no line wider than the block's room unless it is one piece that can't break, codes kept whole, and a
     * label Mermaid would wrap always holds a line break.
     */
    @Test
    fun everyLabelKeepsItsTextFitsItsBlockAndKeepsCodesWhole() {
        val labels = listOf(
            "if a #lt; b && s.equals(\"x\u037E\uFF03\")",
            "if a #gt; 1000000 && b #gt; 2000000 && s.length() #gt; 30…",
            "if a #lt; b || a≥b || a≤b",
            "while items.removeIf(x → x #gt; a)",
            "case \"a\", \"b\"",
            "unless deadline ≤ 0",
            "unless kind == 3 or kind == 4",
            "on RuntimeException",
            "for each server in servers",
            "if heartbeat != null",
            "unless deadline - System.nanoTime() ≤ 0",
            "one of these runs: EtcdRegistry",
            "one of these runs: getServerListOrThrowFromRegistry",
            "only when !failOnReadError",
            "do … while retries #lt; MAX_RETRIES && !done",
            "case WORKER_SERVER, MASTER_SERVER",
            "for each entry in registry.getServerMaps(type).entrySet()",
            "if aVeryLongIdentifierWithoutAnyBreakPointsatallreallyreally",
            "x",
        )
        for (span in 1..4) {
            for (label in labels) {
                val lines = lines(label, span)
                val what = "$label at $span: $lines"
                assertEquals(what, label.replace(" ", ""), lines.joinToString("").replace(" ", ""))
                assertTrue(what, lines.all { it.isNotEmpty() && it == it.trim() })
                assertTrue(what, lines.none { line -> Regex("#(?!lt;|gt;)").containsMatchIn(line) })
                if (lines.size == 1) {
                    assertTrue(what, BlockLabels.width("[$label]") <= BlockLabels.mermaidLimit(span) || !breakable(label))
                } else {
                    assertTrue(what, BlockLabels.text(label, span).contains("<br>"))
                    val room = BlockLabels.room(span) - BlockLabels.width("[]")
                    assertTrue(what, lines.all { BlockLabels.width(it) <= room || !breakable(it) })
                }
            }
        }
    }

    /** Whether [text] has a place it may break: a space, after `.`, `(`, `,` or `_`, or before a capital after a small letter. */
    private fun breakable(text: String) = (1 until text.length).any { i ->
        text[i] == ' ' || (text[i - 1] in ".(,_" && text[i] != ')') || (text[i].isUpperCase() && (text[i - 1].isLowerCase() || text[i - 1].isDigit()))
    }
}
