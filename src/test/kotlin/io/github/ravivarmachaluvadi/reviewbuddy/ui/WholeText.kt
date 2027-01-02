package io.github.ravivarmachaluvadi.reviewbuddy.ui

import com.intellij.ide.ui.UISettings
import com.intellij.openapi.util.registry.Registry
import com.intellij.util.ui.UIUtil
import junit.framework.TestCase.assertEquals
import junit.framework.TestCase.assertTrue
import java.awt.Color
import java.awt.Container
import java.awt.Graphics2D
import java.awt.image.BufferedImage
import javax.swing.JComponent

/** Whether a text above a tab's list shows from its first letter to its last. By the font's own measures: each system has another one. */
internal object WholeText {

    fun find(panel: JComponent, text: String): WrappedText {
        val shown = UIUtil.findComponentsOfType(panel, WrappedText::class.java).filter { it.isVisible && it.text == text }
        assertEquals("a text that wraps: $text", 1, shown.size)
        return shown.single()
    }

    /**
     * Lays [panel] out at each of [widths], one after the other, and checks [text] and every box around it. Returns its lines at the last.
     * The panel is connected as in a window: only then does a new width work its heights out again, as it does for a reader.
     */
    fun assertShown(panel: JComponent, text: String, vararg widths: Int): List<String> {
        val own = !panel.isDisplayable
        if (own) panel.addNotify()
        try {
            for (width in widths) {
                panel.setSize(width, 700)
                panel.validate()
                val found = find(panel, text)
                assertDrawnInside(found)
                var inner: Container = found
                while (inner !== panel) {
                    val outer = inner.parent
                    assertTrue("$inner is inside $outer", inner.x >= 0 && inner.y >= 0 && inner.x + inner.width <= outer.width && inner.y + inner.height <= outer.height)
                    inner = outer
                }
                val spare = found.height - found.preferredHeight(found.width)
                assertTrue("no empty lines at $width px: $spare px", spare < found.getFontMetrics(found.font).height)
            }
            return find(panel, text).drawnLines().map { it.first.trim() }
        } finally {
            if (own) panel.removeNotify()
        }
    }

    /** Every letter of [text] is in a line, and each line is drawn inside the text's box: by the width it is drawn with, and by its pixels. */
    fun assertDrawnInside(text: WrappedText, scale: Double = 1.0) {
        val lines = text.drawnLines().map { it.first }
        fun letters(text: String) = text.filterNot(Char::isWhitespace)
        assertEquals("every letter is there", letters(text.text), letters(lines.joinToString("")))
        assertTrue("$lines need ${text.preferredHeight(text.width)} px of ${text.height}", text.preferredHeight(text.width) <= text.height)
        val picture = BufferedImage(((text.width + BESIDE) * scale).toInt() + 1, (text.height * scale).toInt() + 1, BufferedImage.TYPE_INT_RGB)
        val g = picture.createGraphics()
        try {
            g.color = PAPER
            g.fillRect(0, 0, picture.width, picture.height)
            g.scale(scale, scale)
            (g.create() as Graphics2D).also(text::paint).dispose()
            UISettings.setupAntialiasing(g)
            for (line in lines) {
                val drawn = text.font.getStringBounds(line, g.fontRenderContext).width
                assertTrue("cut off at ${text.width} px: $line is drawn $drawn wide", drawn <= text.width + ROUNDING)
            }
        } finally {
            g.dispose()
        }
        // A letter's soft edge may reach one pixel further than its width
        val end = ((text.width + 1) * scale).toInt()
        val beyond = (end until picture.width).filter { x -> (0 until picture.height).any { y -> picture.getRGB(x, y) != PAPER.rgb } }
        assertTrue("cut off at ${text.width} px: $lines has pixels at $beyond", beyond.isEmpty())
        assertTrue("$lines is drawn", lines.all(String::isBlank) || (0 until end).any { x -> (0 until picture.height).any { y -> picture.getRGB(x, y) != PAPER.rgb } })
    }

    /** Runs [check] with letters placed at parts of a pixel, as on a Mac, and then at whole pixels, as mostly elsewhere: on any system. */
    fun withEachKindOfMetrics(check: (String) -> Unit) {
        val setting = Registry.get("ide.text.fractional.metrics")
        try {
            for (kind in listOf("Enabled", "Disabled")) {
                setting.selectedOption = kind
                check(kind)
            }
        } finally {
            setting.resetToDefault()
        }
    }

    private const val BESIDE = 40
    private const val ROUNDING = 0.001
    private val PAPER = Color(0xF0, 0x80, 0xF0)
}
