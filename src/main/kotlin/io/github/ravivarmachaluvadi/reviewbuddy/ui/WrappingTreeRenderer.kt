package io.github.ravivarmachaluvadi.reviewbuddy.ui

import com.intellij.ui.ColoredTreeCellRenderer
import com.intellij.util.ui.JBUI
import java.awt.Component
import java.awt.Dimension
import java.awt.Graphics
import javax.swing.Icon
import javax.swing.JPanel
import javax.swing.JTree
import javax.swing.JViewport
import javax.swing.plaf.basic.BasicTreeUI
import javax.swing.tree.DefaultMutableTreeNode
import javax.swing.tree.TreeCellRenderer
import kotlin.math.max

/** What a tree row shows. */
internal class TreeRowText(val icon: Icon?, val pieces: List<TextPiece>, val tooltip: String? = null) {
    val text: String get() = pieces.joinToString("") { it.text }
}

/**
 * Tree rows that go on in a second line when the tool window is too narrow for one, instead of being cut off or needing a
 * scroll sideways (phase 7f; the table that went did the same, phase 4g-3). Each row wraps for itself, so the others stay
 * one line tall. The lines sit together, one right under the other, beside the row's icon.
 */
internal class WrappingTreeRenderer(private val describe: (Any?) -> TreeRowText?) : JPanel(null), TreeCellRenderer {

    /** One line, drawn as IntelliJ draws tree text: also in the colour of a selected row. */
    private class Line : ColoredTreeCellRenderer() {
        var pieces: List<TextPiece> = emptyList()

        init {
            ipad = JBUI.emptyInsets()
        }

        override fun customizeCellRenderer(tree: JTree, value: Any?, selected: Boolean, expanded: Boolean, leaf: Boolean, row: Int, hasFocus: Boolean) {
            pieces.forEach { append(it.text, it.style) }
        }

        /** As tall as its text: IntelliJ's least height is for a whole row, and would set the lines of a small font apart. */
        override fun getMinHeight(): Int = 0

        /** The width this line needs to show [pieces]: its own answer, as it can differ from what the font says of each piece. */
        fun widthOf(pieces: List<TextPiece>): Int {
            clear()
            pieces.forEach { append(it.text, it.style) }
            return preferredSize.width
        }
    }

    private val lines = ArrayList<Line>()

    /** Never shown: [TextWrap] tries out on it what fits in a line. */
    private val ruler = Line().also { it.isVisible = false }
    private var icon: Icon? = null

    init {
        isOpaque = false
        add(ruler)
    }

    override fun getTreeCellRendererComponent(tree: JTree, value: Any?, selected: Boolean, expanded: Boolean, leaf: Boolean, row: Int, hasFocus: Boolean): Component {
        val shown = describe(value) ?: TreeRowText(null, listOf(TextPiece("")))
        icon = shown.icon
        font = tree.font // the lines take theirs from this panel, which has the look and feel's own: not always the tree's
        val wrapped = TextWrap.lines(shown.pieces, room(tree, value, row), ruler::widthOf)
        while (lines.size < wrapped.size) lines += Line().also(::add)
        lines.forEachIndexed { i, line ->
            line.isVisible = i < wrapped.size
            line.pieces = wrapped.getOrElse(i) { emptyList() }
            if (line.isVisible) line.getTreeCellRendererComponent(tree, value, selected, expanded, leaf, row, hasFocus)
        }
        toolTipText = plainTooltip(shown.tooltip)
        getAccessibleContext().accessibleName = shown.text
        invalidate()
        return this
    }

    /** The width the text of [value]'s row has, between its icon and the right edge; no limit before the tree has a width. */
    private fun room(tree: JTree, value: Any?, row: Int): Int {
        val width = (tree.parent as? JViewport)?.width ?: tree.width
        if (width <= 0) return Int.MAX_VALUE
        return max(width - tree.insets.left - tree.insets.right - indent(tree, value, row) - textX() - JBUI.scale(END), JBUI.scale(LEAST))
    }

    /** Where the tree starts [value]'s row: asked of the tree, as a wide expand arrow moves the rows further in than its indents say. */
    private fun indent(tree: JTree, value: Any?, row: Int): Int {
        val ui = tree.ui as? BasicTreeUI ?: return 0
        val level = (value as? DefaultMutableTreeNode)?.level ?: 1
        val asked = if (tree.getPathForRow(row)?.lastPathComponent === value) runCatching { ROW_X?.invoke(ui, row, level) as? Int }.getOrNull() else null
        return asked ?: (level * (ui.leftChildIndent + ui.rightChildIndent))
    }

    private fun textX(): Int = JBUI.scale(PAD) + (icon?.let { it.iconWidth + JBUI.scale(GAP) } ?: 0)

    private fun shownLines() = lines.filter { it.isVisible }

    override fun getPreferredSize(): Dimension {
        val sizes = shownLines().map { it.preferredSize }
        // One line is as tall as any tree row; each more adds a line of text
        val height = max(JBUI.CurrentTheme.Tree.rowHeight(), sizes.first().height) + sizes.drop(1).sumOf { it.height }
        return Dimension(textX() + sizes.maxOf { it.width } + JBUI.scale(PAD), height)
    }

    /** Where the first line starts: the lines are centred together. */
    private fun top(): Int = max(0, (height - shownLines().sumOf { it.preferredSize.height }) / 2)

    override fun doLayout() {
        var y = top()
        for (line in shownLines()) {
            val size = line.preferredSize
            line.setBounds(textX(), y, max(size.width, width - textX()), size.height)
            y += size.height
        }
    }

    /** The tree asks for this before it draws a row. Swing's own does nothing for a component that isn't in a window. */
    override fun validate() = doLayout()

    override fun paintComponent(g: Graphics) {
        val first = shownLines().firstOrNull() ?: return
        icon?.let { it.paintIcon(this, g, JBUI.scale(PAD), top() + (first.preferredSize.height - it.iconHeight) / 2) }
    }

    companion object {
        private const val PAD = 2
        private const val GAP = 4

        /** Kept free at the right end. */
        private const val END = 8

        /** Narrower than this the text goes on to the right instead: a letter a line helps nobody. */
        private const val LEAST = 60

        /** Swing's own question for a row's x, which IntelliJ's tree answers its own way. TreeUtil.getNodeRowX asks it too, but is experimental. */
        private val ROW_X = runCatching { BasicTreeUI::class.java.getDeclaredMethod("getRowX", Int::class.java, Int::class.java).apply { isAccessible = true } }.getOrNull()

        /** Lets [tree] draw its rows with [describe], each as tall as it needs, measured again whenever its width changes. */
        fun install(tree: JTree, viewport: JViewport, describe: (Any?) -> TreeRowText?) {
            tree.cellRenderer = WrappingTreeRenderer(describe)
            tree.rowHeight = 0
            var width = -1
            // Told at once, also of the width the scroll bar takes when it appears
            viewport.addChangeListener {
                if (viewport.width == width) return@addChangeListener
                width = viewport.width
                // Setting the indent, also to what it is, makes the tree forget its row heights. IntelliJ's own way is experimental
                (tree.ui as? BasicTreeUI)?.let { it.leftChildIndent = it.leftChildIndent }
                tree.repaint()
            }
        }
    }
}
