package io.github.ravivarmachaluvadi.reviewbuddy.diagram

import java.awt.Dimension
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * About how large Flow Lens will draw a diagram of [FlowFromHere], from its text alone (phase 9c): drawing a large one only to
 * find that it is too large takes up to seconds. Measured on 2026's flows of public projects, the widths are within a third.
 */
internal object PictureSize {

    /** The size of the text both kinds of picture are written in. */
    private const val TEXT = 16.0

    /** Smaller text can't be read: Flow Lens doesn't open a sequence smaller than this either. */
    private const val READABLE = 9.0

    /** A flow with no more calls than this is whole in any window. */
    private const val FEW_CALLS = 5

    /** How many windows wide a picture may be and still be one to look at, and how tall: a sequence is read down the page. */
    private const val WIDE = 1.5
    private const val TALL = 1.5
    private const val TALL_SEQUENCE = 2.5

    /** The width of a letter. */
    private const val LETTER = 7.6

    private val PARTICIPANT = Regex("""\s*(?:participant|actor) (\S+) as (.*)""")
    private val MESSAGE = Regex("""\s*(\w+)--?>>(\w+): (.*)""")
    private val BOX = Regex("""\s*(\w+)[\[({]+"(.*)"[\])}]+\s*""")
    private val ARROW = Regex("""\s*(\w+) -\S*-?>?(?:\|.*\|)? ?(\w+)\s*""")
    private val CODE = Regex("#\\w+;")

    /** Whether all of [diagram] can be taken in, in a window of this size, with text large enough to read. */
    fun readable(diagram: Diagram, width: Int, height: Int): Boolean {
        val sequence = diagram.kind == DiagramKind.SEQUENCE
        if (diagram.source.lineSequence().count { (if (sequence) MESSAGE else ARROW).matches(it) } <= FEW_CALLS) return true
        val size = of(diagram)
        val scale = READABLE / TEXT
        return size.width * scale <= width * WIDE && size.height * scale <= height * if (sequence) TALL_SEQUENCE else TALL
    }

    fun of(diagram: Diagram): Dimension = if (diagram.kind == DiagramKind.SEQUENCE) sequence(diagram.source) else flowchart(diagram.source)

    private fun width(text: String): Double = LETTER * text.replace(CODE, "x").split("<br>").maxOf { it.length }

    /** The classes beside each other, pushed apart by what is written between two of them; below each other the messages and blocks. */
    private fun sequence(source: String): Dimension {
        val place = HashMap<String, Int>()
        val widths = ArrayList<Double>()
        val messages = ArrayList<Triple<Int, Int, Double>>()
        var height = 174.0
        for (line in source.lineSequence()) {
            val participant = PARTICIPANT.matchEntire(line)
            val message = if (participant == null) MESSAGE.matchEntire(line) else null
            val word = line.trim()
            when {
                participant != null -> {
                    place[participant.groupValues[1]] = widths.size
                    widths += max(150.0, width(participant.groupValues[2]) + 20)
                }
                message != null -> {
                    val (from, to, text) = message.destructured
                    messages += Triple(place[from] ?: continue, place[to] ?: continue, width(text))
                    height += if (from == to) 65 else 55
                }
                word.startsWith("rect") || word == "end" -> height += 10
                word.startsWith("alt") || word.startsWith("opt") || word.startsWith("loop") || word.startsWith("else") -> height += 45 + 20 * word.split("<br>").lastIndex
                word.startsWith("Note") -> height += 50
            }
        }
        if (widths.isEmpty()) return Dimension(0, 0)
        val gaps = DoubleArray(widths.size - 1) { 50 + (widths[it] + widths[it + 1]) / 2 }
        var right = widths.last() / 2
        for ((from, to, text) in messages) {
            when {
                from == to && from < gaps.size -> gaps[from] = max(gaps[from], text / 2 + 50)
                from == to -> right = max(right, text / 2)
                abs(from - to) == 1 -> minOf(from, to).let { gaps[it] = max(gaps[it], text + 20) }
            }
        }
        return Dimension((widths.first() / 2 + gaps.sum() + right).roundToInt(), height.roundToInt())
    }

    /** As wide as the fullest row: each box is a row below the lowest one that calls it. */
    private fun flowchart(source: String): Dimension {
        val boxes = LinkedHashMap<String, Pair<Double, Double>>()
        val calls = HashMap<String, MutableSet<String>>()
        for (line in source.lineSequence()) {
            val box = BOX.matchEntire(line)
            if (box != null) {
                val text = box.groupValues[2]
                boxes[box.groupValues[1]] = width(text) + 60 to 24.0 * text.split("<br>").size + 30
            } else ARROW.matchEntire(line)?.let { calls.getOrPut(it.groupValues[1]) { LinkedHashSet() } += it.groupValues[2] }
        }
        if (boxes.isEmpty()) return Dimension(0, 0)
        // Boxes are written in the order they are first called, so an arrow to an earlier one goes back up
        val order = boxes.keys.withIndex().associate { (i, id) -> id to i }
        val rows = HashMap<String, Int>()
        for (id in boxes.keys) {
            val row = rows.getOrPut(id) { 0 }
            calls[id]?.forEach { to -> if ((order[to] ?: -1) > order.getValue(id)) rows.merge(to, row + 1, ::maxOf) }
        }
        val wide = HashMap<Int, Double>()
        val tall = HashMap<Int, Double>()
        for ((id, size) in boxes) {
            val row = rows.getValue(id)
            wide.merge(row, size.first + 50, Double::plus)
            tall.merge(row, size.second, ::maxOf)
        }
        return Dimension((wide.values.max() - 50).roundToInt(), (tall.values.sum() + 50 * (tall.size - 1)).roundToInt())
    }
}
