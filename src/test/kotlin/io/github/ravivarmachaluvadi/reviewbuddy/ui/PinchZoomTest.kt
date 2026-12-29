package io.github.ravivarmachaluvadi.reviewbuddy.ui

import com.intellij.ui.components.ZoomableViewport
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.awt.Point
import javax.swing.JPanel
import javax.swing.SwingUtilities

/**
 * Phase 8g: a pinch on a Mac's trackpad never reached the diagram. IntelliJ hands it to the nearest [ZoomableViewport]
 * around the component under the pointer; here its calls are made as `MacGestureAdapter` makes them (2025.2 and 2026.2):
 * started with a point, the sum of the pinch so far for each movement, finished with the whole sum.
 */
class PinchZoomTest {

    private val content = JPanel()
    private val sent = ArrayList<Pair<Double, Point>>()
    private val pinch = PinchZoom(content) { factor, at -> sent += factor to Point(at) }

    private fun pinch(vararg sums: Double, at: Point = Point(30, 40)) {
        pinch.magnificationStarted(at)
        sums.forEach(pinch::magnify)
        pinch.magnificationFinished(sums.last())
    }

    private fun zoomed() = sent.fold(1.0) { all, (factor, _) -> all * factor }

    /** The sum so far comes each time; handed on as it is, 0.1 then 0.2 then 0.4 would zoom by 1.1 × 1.2 × 1.4. */
    @Test
    fun eachStepIsTheRatioToTheLastOne() {
        pinch(0.1, 0.2, 0.4)
        assertEquals(listOf(1.1, 1.2 / 1.1, 1.4 / 1.2), sent.map { it.first })
        assertEquals(1.4, zoomed(), 1e-9)
    }

    @Test
    fun inwardsItGetsSmallerAndNeverNegative() {
        pinch(-0.5, -1.0, -3.0)
        assertTrue(sent.toString(), sent.all { it.first > 0 && it.first < 1 })
        assertEquals(0.25, zoomed(), 1e-9)
    }

    /** Out by a half and back in: the diagram is as large as before. */
    @Test
    fun thereAndBackIsWhereItWas() {
        pinch(0.5, 0.2, 0.0, -0.4, 0.0)
        assertEquals(1.0, zoomed(), 1e-9)
    }

    @Test
    fun theNextPinchStartsFresh() {
        pinch(1.0)
        pinch(0.5, at = Point(7, 8))
        assertEquals(listOf(2.0 to Point(30, 40), 1.5 to Point(7, 8)), sent)
    }

    /** The end repeats the last sum; a sum that was never told before still counts. */
    @Test
    fun theEndAddsNothingUnlessItKnowsMore() {
        pinch.magnificationStarted(Point(1, 2))
        pinch.magnify(0.5)
        pinch.magnificationFinished(0.5)
        assertEquals(1, sent.size)
        pinch.magnificationStarted(Point(1, 2))
        pinch.magnificationFinished(0.25)
        assertEquals(1.25, sent.last().first, 1e-9)
    }

    /** Without one, `MacGestureAdapter` passes the component by, and says nothing. */
    @Test
    fun itHasAMagnificatorSoIntelliJDoesNotPassItBy() {
        val it = pinch.magnificator
        assertNotNull(it)
        assertEquals("nothing in it scrolls", Point(3, 4), it!!.magnify(2.0, Point(3, 4)))
    }

    /** IntelliJ looks upwards from the component under the pointer. */
    @Test
    fun itIsFoundFromTheDiagramAndTheDiagramFillsIt() {
        assertSame(pinch, SwingUtilities.getAncestorOfClass(ZoomableViewport::class.java, content))
        pinch.setSize(300, 200)
        pinch.doLayout()
        assertEquals("so a point in one is the same point in the other", java.awt.Rectangle(0, 0, 300, 200), content.bounds)
    }
}
