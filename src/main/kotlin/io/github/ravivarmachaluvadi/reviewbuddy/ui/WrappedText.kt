package io.github.ravivarmachaluvadi.reviewbuddy.ui

import com.intellij.ide.ui.UISettings
import com.intellij.ui.SimpleTextAttributes
import com.intellij.ui.components.JBLabel
import com.intellij.util.ui.JBFont
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import java.awt.Color
import java.awt.Dimension
import java.awt.Font
import java.awt.Graphics
import java.awt.RenderingHints
import java.awt.font.FontRenderContext
import java.awt.image.BufferedImage
import javax.accessibility.AccessibleContext
import javax.accessibility.AccessibleRole
import javax.swing.BoxLayout
import javax.swing.Icon
import javax.swing.JComponent
import javax.swing.JPanel
import javax.swing.border.Border
import kotlin.math.ceil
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

    /** Where a name or a path may go on in a new line: `Service.|pay|(Order)`, `src/|main`. Not at the dot that ends a sentence. */
    val IN_CODE = Regex("""(?<=[^\s.,/][.,/])(?=[^\s.,/])|(?<=\S)(?=\()""")
}

/**
 * Text that wraps at its width: [preferredHeight] says how tall it is then. As plain text: a commit's `<b>` is shown as written.
 *
 * @param code the text holds names and paths, which have no spaces: it also wraps after a dot, a comma or a slash and before a bracket
 */
internal class WrappedText(
    text: String = "",
    private val bold: Boolean = false,
    private val code: Boolean = false,
    private val color: () -> Color,
) : JComponent() {

    var text: String = text
        set(value) {
            field = value
            revalidate()
            repaint()
        }

    override fun getFont(): Font = if (bold) JBFont.label().asBold() else JBFont.label()

    init {
        // A screen with another scale has letters of another width: the rows are asked again how tall they are
        addPropertyChangeListener("graphicsConfiguration") { revalidate() }
    }

    /**
     * How [paintComponent] draws letters: with the same settings, on this screen. The component's own font metrics don't know
     * these settings: a Mac places letters at parts of a pixel, and a bold line, measured up to 8 px too short, lost part of its last letter.
     * Asked each time, as the settings can change; it takes a few microseconds.
     */
    private fun drawing(): FontRenderContext {
        val g = SCRATCH.createGraphics()
        try {
            UISettings.setupAntialiasing(g)
            return FontRenderContext(graphicsConfiguration?.defaultTransform, g.getRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING), g.getRenderingHint(RenderingHints.KEY_FRACTIONALMETRICS))
        } finally {
            g.dispose()
        }
    }

    /** The width of a line as drawn, rounded up. Of the whole line: the widths of its pieces, each rounded, don't add up to it. */
    private fun ruler(): (String) -> Int {
        val font = font
        val drawing = drawing()
        return { ceil(font.getStringBounds(it, drawing).width).toInt() }
    }

    private fun lines(width: Int): List<String> {
        val ruler = ruler()
        return text.lines().flatMap { line ->
            TextWrap.lines((if (code) line.split(TextWrap.IN_CODE) else listOf(line)).map { TextPiece(it) }, max(width, 1)) { ruler(together(it)) }.map(::together)
        }
    }

    private fun together(pieces: List<TextPiece>) = pieces.singleOrNull()?.text ?: pieces.joinToString("") { it.text }

    fun preferredHeight(width: Int): Int = lines(width).size * getFontMetrics(font).height

    override fun getPreferredSize(): Dimension = Dimension(text.lines().maxOf(ruler()), text.lines().size * getFontMetrics(font).height)

    override fun paintComponent(g: Graphics) {
        UISettings.setupAntialiasing(g)
        g.font = font
        g.color = color()
        val metrics = getFontMetrics(font)
        lines(width).forEachIndexed { i, line -> g.drawString(line, 0, i * metrics.height + metrics.ascent) }
    }

    /** The room [line] needs in one line, for tests. */
    internal fun widthOf(line: String): Int = ruler()(line)

    /** Each line as drawn, and the width it needs, for tests. */
    internal fun drawnLines(): List<Pair<String, Int>> = lines(width).map { it to widthOf(it) }

    override fun getAccessibleContext(): AccessibleContext {
        if (accessibleContext == null) accessibleContext = object : AccessibleJComponent() {
            override fun getAccessibleRole(): AccessibleRole = AccessibleRole.LABEL
            override fun getAccessibleName(): String = text
        }
        return accessibleContext
    }

    private companion object {
        /** Never shown: its graphics are prepared as those of the screen, to ask what that switches on. */
        val SCRATCH = BufferedImage(1, 1, BufferedImage.TYPE_INT_RGB)
    }
}

/** A [text] that wraps in a column of rows (a vertical BoxLayout): as tall as it needs at the column's width. An [icon] stands before it. */
internal class WrappedRow(val text: WrappedText, icon: Icon? = null, border: Border) : JPanel(null) {

    private val icon = icon?.let(::JBLabel)

    init {
        this.border = border
        isOpaque = false
        this.icon?.let(::add)
        add(text)
    }

    /** Where the text starts, and how wide it is when the row is [width] wide. */
    private fun left() = insets.left + (icon?.let { it.preferredSize.width + it.iconTextGap } ?: 0)
    private fun room(width: Int) = max(width - left() - insets.right, 1)

    override fun getPreferredSize(): Dimension {
        // The column has its new width before it asks its rows how tall they are
        val width = parent?.width?.takeIf { it > 0 } ?: (left() + text.preferredSize.width + insets.right)
        return Dimension(width, insets.top + max(text.preferredHeight(room(width)), icon?.preferredSize?.height ?: 0) + insets.bottom)
    }

    override fun getMaximumSize(): Dimension = Dimension(Int.MAX_VALUE, preferredSize.height)

    override fun doLayout() {
        icon?.let { it.setBounds(insets.left, insets.top, it.preferredSize.width, it.preferredSize.height) }
        text.setBounds(left(), insets.top, room(width), max(height - insets.top - insets.bottom, 0))
    }
}

/**
 * The lines above a tab's list: a bold one, a grey one and a plain one, as [TreeTabs.header] has them, for a tab whose lines hold names of
 * the code. HTML wraps only between words, so in a narrow window it cut a long name off. An empty line is left out.
 */
internal class WrappedHeader : JPanel() {

    private val title = WrappedText(bold = true, code = true) { UIUtil.getLabelForeground() }
    private val detail = WrappedText { UIUtil.getContextHelpForeground() }
    private val note = WrappedText(code = true) { UIUtil.getLabelForeground() }
    private val texts = listOf(title, detail, note)

    /** The lines as shown. */
    val text: String get() = texts.map { it.text }.filter(String::isNotEmpty).joinToString("\n")

    init {
        layout = BoxLayout(this, BoxLayout.Y_AXIS)
        border = JBUI.Borders.empty(6, 0)
        texts.forEach { add(WrappedRow(it, border = JBUI.Borders.empty(0, 8))) }
        show("", "")
    }

    fun show(title: String, detail: String, note: String = "") {
        texts.zip(listOf(title, detail, note)) { text, new ->
            text.text = new
            text.parent.isVisible = new.isNotEmpty()
        }
    }
}
