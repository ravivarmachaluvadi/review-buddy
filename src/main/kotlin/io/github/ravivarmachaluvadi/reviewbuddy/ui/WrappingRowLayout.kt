package io.github.ravivarmachaluvadi.reviewbuddy.ui

import java.awt.Component
import java.awt.Container
import java.awt.Dimension
import java.awt.LayoutManager

/**
 * Lays its components out left to right, as FlowLayout does (gaps before, between and after, lower ones in the middle of the row), going on to a new row
 * when the next one doesn't fit; a component wider than a whole row is narrowed to it.
 *
 * Its preferred height is worked out for [room], the width the container is about to get: Swing asks a container for
 * its preferred size before it hands out the new width.
 *
 * Phase 4i-3: the Diagram tab's pickers were in a FlowLayout, always one row high, so at the tool window's default width
 * the kind and part pickers couldn't be seen at all and nothing said there was a part 2. IntelliJ's WrapLayout wraps,
 * but like FlowLayout it doesn't narrow a component wider than the row: the flow picker of a long entry point (394 px
 * in a 337 px row) lost its right end, arrow included.
 *
 * @param room the width the container will be given, insets included; 0 or less when that isn't known yet
 */
internal class WrappingRowLayout(private val hgap: Int, private val vgap: Int, private val room: (Container) -> Int) : LayoutManager {

    override fun preferredLayoutSize(target: Container): Dimension = arrange(target, room(target).takeIf { it > 0 } ?: Int.MAX_VALUE, place = false)

    override fun minimumLayoutSize(target: Container): Dimension = Dimension(0, preferredLayoutSize(target).height)

    override fun layoutContainer(target: Container) {
        arrange(target, target.width, place = true)
    }

    override fun addLayoutComponent(name: String?, comp: Component?) = Unit

    override fun removeLayoutComponent(comp: Component?) = Unit

    /** Rows for a container [width] wide: their size, and with [place] the components' bounds. */
    private fun arrange(target: Container, width: Int, place: Boolean): Dimension {
        val insets = target.insets
        val inner = (width.toLong() - insets.left - insets.right - 2L * hgap).coerceIn(0, Int.MAX_VALUE.toLong()).toInt()
        var x = 0 // in the row, from its left gap
        var y = insets.top + vgap
        var rowHeight = 0
        var widest = 0
        val row = ArrayList<Component>()
        fun endRow() {
            if (place) row.forEach { it.setLocation(it.x, y + (rowHeight - it.height) / 2) }
            row.clear()
        }
        for (component in target.components.filter { it.isVisible }) {
            val size = component.preferredSize
            val w = minOf(size.width, inner)
            if (x > 0 && x + hgap + w > inner) {
                endRow()
                y += rowHeight + vgap
                x = 0
                rowHeight = 0
            }
            if (x > 0) x += hgap
            if (place) component.setBounds(insets.left + hgap + x, y, w, size.height)
            x += w
            widest = maxOf(widest, x)
            rowHeight = maxOf(rowHeight, size.height)
            row += component
        }
        endRow()
        val height = if (rowHeight == 0) insets.top + insets.bottom else y + rowHeight + vgap + insets.bottom
        return Dimension(insets.left + insets.right + 2 * hgap + widest, height)
    }
}
