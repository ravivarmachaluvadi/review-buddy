package io.github.ravivarmachaluvadi.reviewbuddy.ui

import com.intellij.testFramework.fixtures.BasePlatformTestCase
import com.intellij.util.ui.JBUI
import java.awt.Color
import java.awt.Component
import java.awt.GraphicsConfiguration
import java.awt.GraphicsDevice
import java.awt.Rectangle
import java.awt.geom.AffineTransform
import java.awt.image.BufferedImage
import java.awt.image.ColorModel
import javax.swing.BoxLayout
import javax.swing.JPanel

/**
 * Text is measured as it is drawn. A Mac draws letters at parts of a pixel, and the width of a line was asked in whole pixels a letter: a bold
 * line was drawn up to 8 px wider than its room, and lost part of its last letter (phase 8).
 */
class WrappedTextTest : BasePlatformTestCase() {

    fun testNoLineIsDrawnWiderThanItsRoom() = WholeText.withEachKindOfMetrics { kind ->
        for (bold in listOf(true, false)) for (said in TEXTS) {
            val text = WrappedText(said, bold, code = true) { Color.BLACK }
            for (width in 150..700) {
                text.setSize(width, text.preferredHeight(width))
                runCatching { WholeText.assertDrawnInside(text) }.onFailure { throw AssertionError("$kind, bold $bold: ${it.message}", it) }
            }
        }
    }

    /** The titles of a closed section and the summary's labels get exactly the width they ask for. */
    fun testAtItsOwnWidthATextNeedsNoSecondLine() = WholeText.withEachKindOfMetrics { kind ->
        for (bold in listOf(true, false)) for (said in TEXTS + "Summary" + "Files changed") {
            val text = WrappedText(said, bold, code = true) { Color.BLACK }
            text.size = text.preferredSize
            assertEquals("$kind, bold $bold", listOf(said), text.drawnLines().map { it.first })
            WholeText.assertDrawnInside(text)
        }
    }

    /** A window moved to a screen with another scale: letters are as wide as on that screen, and the rows ask again how tall they are. */
    fun testAnotherScreenMeasuresAgain() = WholeText.withEachKindOfMetrics { kind ->
        val text = WrappedText(TEXTS[0], bold = true, code = true) { Color.BLACK }
        val column = JPanel().apply {
            layout = BoxLayout(this, BoxLayout.Y_AXIS)
            add(WrappedRow(text, border = JBUI.Borders.empty()))
        }
        column.addNotify()
        try {
            for (scale in listOf(2.0, 1.25, 1.0)) {
                column.setSize(300, 400)
                column.validate()
                assertTrue(column.isValid)
                move(column, Screen(scale))
                assertFalse("$kind: laid out again at $scale", column.isValid)
                for (width in 150..700 step 7) {
                    column.setSize(width, 400)
                    column.validate()
                    assertEquals(width, text.width)
                    runCatching { WholeText.assertDrawnInside(text, scale) }.onFailure { throw AssertionError("$kind, $scale: ${it.message}", it) }
                }
            }
        } finally {
            column.removeNotify()
        }
    }

    /** What AWT does to everything in a window that another screen gets. */
    private fun move(component: Component, screen: GraphicsConfiguration) =
        Component::class.java.getDeclaredMethod("setGraphicsConfiguration", GraphicsConfiguration::class.java).apply { isAccessible = true }.invoke(component, screen)

    private class Screen(private val scale: Double) : GraphicsConfiguration() {
        override fun getDevice(): GraphicsDevice? = null
        override fun getColorModel(): ColorModel = ColorModel.getRGBdefault()
        override fun getColorModel(transparency: Int): ColorModel = ColorModel.getRGBdefault()
        override fun getDefaultTransform(): AffineTransform = AffineTransform.getScaleInstance(scale, scale)
        override fun getNormalizingTransform(): AffineTransform = AffineTransform()
        override fun getBounds(): Rectangle = Rectangle(0, 0, 2000, 2000)
        override fun createCompatibleImage(width: Int, height: Int): BufferedImage = BufferedImage(width, height, BufferedImage.TYPE_INT_RGB)
    }

    private companion object {
        /** The four the Mac cut off, and one in the text's plain font. */
        val TEXTS = listOf(
            "api_scenario: 13 places that write it, 78 places that read it found in the code",
            "hzb_monitor: 10 places that write it, 21 places that read it found in the code",
            "2. SystemParameterService.transBaseToDto(List)",
            "7. ProjectApplicationService.getPlatformServiceIntegrationWithSyncOrDemand(String, boolean)",
            "Not committed yet: src/main/resources/tours/möglich–naïve.json, 日本語 and Привет",
        )
    }
}
