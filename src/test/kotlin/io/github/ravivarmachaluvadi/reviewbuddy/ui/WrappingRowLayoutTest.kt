package io.github.ravivarmachaluvadi.reviewbuddy.ui

import java.awt.Dimension
import javax.swing.JLabel
import javax.swing.JPanel
import org.junit.Assert.assertEquals
import org.junit.Test

class WrappingRowLayoutTest {

    private fun box(width: Int, height: Int) = JLabel().apply { preferredSize = Dimension(width, height) }

    /** A link beside a button stood at the button's upper edge. */
    @Test
    fun `what is lower than its row stands in the middle of it`() {
        val button = box(50, 30)
        val link = box(40, 16)
        val below = box(60, 10)
        JPanel(WrappingRowLayout(4, 1) { 110 }).apply {
            add(button)
            add(link)
            add(below)
            setSize(110, 60)
            doLayout()
        }
        assertEquals(1, button.y)
        assertEquals(8, link.y)
        assertEquals("a row of its own", 32, below.y)
    }
}
