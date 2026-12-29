package io.github.ravivarmachaluvadi.reviewbuddy.diagram

/**
 * A block label ("if discountCode != null", "while items.removeIf(x → x > a)") broken into lines by Review Buddy, so
 * Mermaid never splits a word (phase 4i-2).
 *
 * Mermaid (12.4.1, in Flow Lens) fits a block's label to the block, and any word wider than the block it splits with a
 * hyphen: `items.remov-eIf` in a narrow block (3b-1). A label that already holds a line break (`<br>`) it leaves as it
 * is. So:
 * - a label Mermaid keeps on one line ([mermaidLimit]) is left alone;
 * - any other is broken into lines no wider than the block's [room]: at spaces; inside a code word wider than a line,
 *   only after `.`, `(`, `,` or `_`; inside a name wider than a whole line, before a capital letter (`registryClient` |
 *   `ExistsPath`). Never with a hyphen. A piece with none of these stays whole, and may stand out of the block a little.
 *   A whole label that is one such piece, wider than Mermaid keeps on one line, Mermaid still splits (`WWWWWWWWWWWW` in
 *   the check); a real label starts with a keyword and a space ("if ", "case ", "on ");
 * - the lines are made even: as many as a greedy fill needs, each as short as that count allows;
 * - a label that fits the block on one line but is longer than Mermaid's limit still gets two lines, or Mermaid would
 *   wrap it itself.
 *
 * How wide a block is depends on how many participants its calls span (the leftmost to the rightmost one), so the
 * drawing passes that [span]. Measured in headless Chrome on Flow Lens's own page, 21 Dec 2026: a block across one
 * participant is 170 px wide and each more adds 200 (a block inside another is narrower than it, so these are the
 * smallest); its label is centred right of the 50 px keyword tab ("loop", "alt"); Mermaid keeps a label on one line up
 * to about 80 px for one participant and 200 × (n − 1) − 65 for n. The font as drawn is Arial at 16 px: Flow Lens asks
 * for "Recursive Variable" first, which the page doesn't carry.
 */
object BlockLabels {

    const val BREAK = "<br>"

    /** Each character's width in px, Arial 16 px as Chrome draws Flow Lens's block labels (measured 21 Dec 2026). */
    private val WIDTHS: Map<Char, Double> = HashMap<Char, Double>().apply {
        fun widths(chars: String, px: Double) = chars.forEach { put(it, px) }
        widths("@\uFF03→…", 16.24)
        widths("W", 15.10)
        widths("%", 14.22)
        widths("mM", 13.33)
        widths("QOG", 12.44)
        widths("wURNHDC", 11.55)
        widths("YXVSPKEBA&", 10.67)
        widths("ZTF", 9.77)
        widths("~>=<+", 9.34)
        widths("uqponhgedba_L?023456789$#", 8.90)
        widths("≥≤", 8.78)
        widths("zyxvskcJ", 8.00)
        widths("1", 7.77)
        widths("^", 7.51)
        widths("*", 6.23)
        widths("\"", 5.68)
        widths("}{r`-)(", 5.34)
        widths(";t]\\[I:/.,!\u037E ", 4.45)
        widths("f|", 4.17)
        widths("lji", 3.56)
        widths("'", 3.05)
    }

    /** A character not measured counts as the widest, so a line is never thought shorter than it is. */
    private const val WIDEST = 16.24

    /** Mermaid draws a block label in square brackets: `[while ok]`. */
    private val BRACKETS = width("[]")

    /** The width of [text] as drawn, in px: a Mermaid code (`#lt;`, `#gt;`) counts as the character it stands for. */
    fun width(text: String): Double = text.replace("#lt;", "<").replace("#gt;", ">").sumOf { WIDTHS[it] ?: WIDEST }

    /** The widest label, brackets included, Mermaid keeps on one line in a block across [span] participants (a little under the measured limit). */
    fun mermaidLimit(span: Int): Double = if (span <= 1) 76.0 else 200.0 * (span - 1) - 70

    /** The room a line has in a block across [span] participants: its width, less the keyword tab and 5 px each side. */
    fun room(span: Int): Double = if (span <= 1) 110.0 else 200.0 * (span - 1) - 38

    /** [label] as Mermaid block text: its [lines] joined with `<br>`. */
    fun text(label: String, span: Int): String = lines(label, span).joinToString(BREAK)

    /** [label] (Mermaid text: codes stand as words of their own) in the lines it is drawn in, in a block across [span] participants. */
    fun lines(label: String, span: Int): List<String> {
        if (label.isEmpty() || width(label) + BRACKETS <= mermaidLimit(span)) return listOf(label)
        return broken(label, room(span) - BRACKETS)
    }

    /** The lines of an arrow's label (phase 7d), none wider than [room] unless a piece of it can't be broken. */
    fun wrap(label: String, room: Double): List<String> = if (width(label) <= room) listOf(label) else broken(label, room)

    /** [label] in at least two lines, broken as described above. */
    private fun broken(label: String, room: Double): List<String> {
        val chunks = chunks(label, room)
        val greedy = pack(chunks, room)
        val wanted = maxOf(2, greedy.size)
        // As many lines as a greedy fill needs (two at least), each as short as that count allows
        var even = greedy.takeIf { it.size == wanted }
        var narrower = room
        while (narrower > 1) {
            narrower -= 1
            val tighter = pack(chunks, narrower)
            if (tighter.size > wanted) break
            if (tighter.size == wanted) even = tighter
        }
        return even ?: halves(label) ?: greedy
    }

    /** A piece of a line: a word, or part of one too wide for a line, which goes on right after the part before it ([joined]). */
    private class Chunk(val text: String, val joined: Boolean)

    private fun chunks(label: String, room: Double): List<Chunk> = label.split(' ').filter { it.isNotEmpty() }.flatMap { word ->
        val pieces = if (width(word) <= room) listOf(word) else pieces(word, room)
        pieces.mapIndexed { i, piece -> Chunk(piece, joined = i > 0) }
    }

    /** A word too wide for a line, cut after `.`, `(`, `,` and `_`; a piece still too wide is cut before its capitals. */
    private fun pieces(word: String, room: Double): List<String> =
        cut(word, ::breaksAfter).flatMap { piece -> if (width(piece) <= room) listOf(piece) else cut(piece, ::isHump) }

    /** Fills lines no wider than [room], greedily. A piece wider than a line takes a line of its own. */
    private fun pack(chunks: List<Chunk>, room: Double): List<String> {
        val lines = ArrayList<String>()
        var line = ""
        for (chunk in chunks) {
            val next = when {
                line.isEmpty() -> chunk.text
                chunk.joined -> line + chunk.text
                else -> "$line ${chunk.text}"
            }
            if (line.isEmpty() || width(next) <= room) {
                line = next
            } else {
                lines += line
                line = chunk.text
            }
        }
        if (line.isNotEmpty()) lines += line
        return lines
    }

    /** [label] cut in two even halves: at a space if it has one, else inside a word as [pieces] would. Null if it can't be cut. */
    private fun halves(label: String): List<String>? {
        for (atSpaces in listOf(true, false)) {
            var best: List<String>? = null
            var widest = Double.MAX_VALUE
            for (i in 1 until label.length) {
                val (left, right) = when {
                    atSpaces && label[i] == ' ' -> label.substring(0, i).trimEnd() to label.substring(i + 1).trimStart()
                    !atSpaces && label[i - 1] != ' ' && label[i] != ' ' && (breaksAfter(label, i) || isHump(label, i)) -> label.substring(0, i) to label.substring(i)
                    else -> continue
                }
                if (left.isEmpty() || right.isEmpty()) continue
                val wider = maxOf(width(left), width(right))
                if (wider < widest) {
                    widest = wider
                    best = listOf(left, right)
                }
            }
            if (best != null) return best
        }
        return null
    }

    /** [text] cut before each index where [at] says so. */
    private fun cut(text: String, at: (String, Int) -> Boolean): List<String> {
        val pieces = ArrayList<String>()
        var start = 0
        for (i in 1 until text.length) {
            if (at(text, i)) {
                pieces += text.substring(start, i)
                start = i
            }
        }
        pieces += text.substring(start)
        return pieces
    }

    /** A line may break before [i] when the character before is `.`, `(`, `,` or `_` (`MAX_` | `RETRIES`), not inside an empty `()`. */
    private fun breaksAfter(text: String, i: Int): Boolean = text[i - 1] in ".(,_" && !(text[i - 1] == '(' && text[i] == ')')

    /** A capital letter after a small letter or a digit: where a name too wide for a line may break (`registry|Client`). */
    private fun isHump(text: String, i: Int): Boolean = text[i].isUpperCase() && (text[i - 1].isLowerCase() || text[i - 1].isDigit())
}
