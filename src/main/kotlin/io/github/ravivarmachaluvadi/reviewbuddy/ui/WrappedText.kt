package io.github.ravivarmachaluvadi.reviewbuddy.ui

import com.intellij.ide.ui.UISettings
import com.intellij.ui.SimpleTextAttributes
import com.intellij.util.ui.JBFont
import java.awt.Color
import java.awt.Dimension
import java.awt.Font
import java.awt.Graphics
import javax.accessibility.AccessibleContext
import javax.accessibility.AccessibleRole
import javax.swing.JComponent
import kotlin.math.max

/** A part of a row with a look of its own. A row that wraps does so between two pieces if it can. */
internal data class TextPiece(val text: String, val style: SimpleTextAttributes = SimpleTextAttributes.REGULAR_ATTRIBUTES)

internal object TextWrap {

    /**
     * [pieces] in lines at most [room] wide, by the [width] of a line's pieces together. A piece that doesn't fit on the
     * rest of a line starts the next one; one wider than a whole line is divided between words, and a word wider than that
     * between letters. Nothing is left out but the spaces at the start of a line.
     */
    fun lines(pieces: List<TextPiece>, room: Int, width: (List<TextPiece>) -> Int): List<List<TextPiece>> {
        val lines = arrayListOf(ArrayList<TextPiece>())
        fun add(piece: TextPiece) {
            lines.last() += piece
        }
        fun next() {
            lines += ArrayList<TextPiece>()
        }
        fun fits(piece: TextPiece) = width(lines.last() + piece) <= room
        for (piece in pieces) {
            val start = piece.copy(text = piece.text.trimStart())
            if (fits(piece)) add(piece)
            else if (lines.last().isNotEmpty() && width(listOf(start)) <= room) {
                next()
                add(start)
            } else {
                var rest = piece.text
                while (rest.isNotBlank()) {
                    if (lines.last().isEmpty()) rest = rest.trimStart()
                    fun fits(length: Int) = fits(piece.copy(text = rest.substring(0, length)))
                    val words = WORD.findAll(rest).map { it.range.last + 1 }.takeWhile(::fits).lastOrNull() ?: 0
                    val length = when {
                        words > 0 -> words
                        lines.last().isNotEmpty() -> 0
                        else -> letters(rest, ::fits)
                    }
                    if (length > 0) add(piece.copy(text = rest.substring(0, length)))
                    rest = rest.substring(length)
                    if (rest.isNotBlank()) next()
                }
            }
        }
        return lines
    }

    /** How many letters fit, at least one, never half of a character written as two. */
    private fun letters(text: String, fits: (Int) -> Boolean): Int {
        val ends = generateSequence(0) { if (it < text.length) text.offsetByCodePoints(it, 1) else null }.drop(1)
        return ends.takeWhile(fits).lastOrNull() ?: ends.first()
    }

    private val WORD = Regex("""\s*\S+""")
}

/** Text that wraps at its width: [preferredHeight] says how tall it is then. As plain text: a commit's `<b>` is shown as written. */
internal class WrappedText(text: String = "", private val bold: Boolean = false, private val color: () -> Color) : JComponent() {

    var text: String = text
        set(value) {
            field = value
            revalidate()
            repaint()
        }

    override fun getFont(): Font = if (bold) JBFont.label().asBold() else JBFont.label()

    private fun lines(width: Int): List<String> {
        val metrics = getFontMetrics(font)
        return text.lines().flatMap { line ->
            TextWrap.lines(listOf(TextPiece(line)), max(width, 1)) { it.sumOf { piece -> metrics.stringWidth(piece.text) } }.map { pieces -> pieces.joinToString("") { it.text } }
        }
    }

    fun preferredHeight(width: Int): Int = lines(width).size * getFontMetrics(font).height

    override fun getPreferredSize(): Dimension {
        val metrics = getFontMetrics(font)
        return Dimension(text.lines().maxOf(metrics::stringWidth), text.lines().size * metrics.height)
    }

    override fun paintComponent(g: Graphics) {
        UISettings.setupAntialiasing(g)
        g.font = font
        g.color = color()
        val metrics = g.getFontMetrics(font)
        lines(width).forEachIndexed { i, line -> g.drawString(line, 0, i * metrics.height + metrics.ascent) }
    }

    /** Each line as drawn, and the width it needs, for tests. */
    internal fun drawnLines(): List<Pair<String, Int>> = lines(width).map { it to getFontMetrics(font).stringWidth(it) }

    override fun getAccessibleContext(): AccessibleContext {
        if (accessibleContext == null) accessibleContext = object : AccessibleJComponent() {
            override fun getAccessibleRole(): AccessibleRole = AccessibleRole.LABEL
            override fun getAccessibleName(): String = text
        }
        return accessibleContext
    }
}
