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
    }

    private val lines = ArrayList<Line>()
    private var icon: Icon? = null

    init {
        isOpaque = false
    }

    override fun getTreeCellRendererComponent(tree: JTree, value: Any?, selected: Boolean, expanded: Boolean, leaf: Boolean, row: Int, hasFocus: Boolean): Component {
        val shown = describe(value) ?: TreeRowText(null, listOf(TextPiece("")))
        icon = shown.icon
        val wrapped = TextWrap.lines(shown.pieces, room(tree, value)) { tree.getFontMetrics(tree.font.deriveFont(it.style.fontStyle)).stringWidth(it.text) }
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
    private fun room(tree: JTree, value: Any?): Int {
        val width = (tree.parent as? JViewport)?.width ?: tree.width
        if (width <= 0) return Int.MAX_VALUE
        val ui = tree.ui as? BasicTreeUI
        val indent = ((value as? DefaultMutableTreeNode)?.level ?: 1) * ((ui?.leftChildIndent ?: 0) + (ui?.rightChildIndent ?: 0))
        return max(width - tree.insets.left - tree.insets.right - indent - textX() - JBUI.scale(END), JBUI.scale(LEAST))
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
