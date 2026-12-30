package io.github.ravivarmachaluvadi.reviewbuddy.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.awt.event.InputEvent
import java.awt.event.MouseWheelEvent
import javax.swing.JPanel

/**
 * Phase 7i: two fingers on a touchpad send many wheel steps far smaller than a notch. IntelliJ 2025.2.6 dropped each one
 * under a tenth of a notch, so a gentle pinch did nothing; 2026.2.5 rounded each. [WheelSteps] hands them on in whole tenths.
 */
class WheelStepsTest {

    /** Takes a tenth of a notch as its smallest step and drops the rest, as IntelliJ 2025.2.6 does. */
    private class LikeIntelliJ : JPanel() {
        val events = ArrayList<MouseWheelEvent>()
        val tenths get() = events.sumOf { (it.preciseWheelRotation * 10).toInt() }

        init {
            setSize(100, 100)
            enableEvents(java.awt.AWTEvent.MOUSE_WHEEL_EVENT_MASK)
        }

        override fun processMouseWheelEvent(e: MouseWheelEvent) {
            super.processMouseWheelEvent(e)
            if (!e.isConsumed) events += e
        }

        fun wheel(rotation: Double, type: Int = MouseWheelEvent.WHEEL_UNIT_SCROLL) = dispatchEvent(
            MouseWheelEvent(this, MouseWheelEvent.MOUSE_WHEEL, 5L, InputEvent.CTRL_DOWN_MASK, 30, 40, 130, 140, 0, false, type, 3, rotation.toInt(), rotation),
        )
    }

    @Test
    fun withoutCollectingAGentlePinchDoesNothing() {
        val browser = LikeIntelliJ()
        repeat(100) { browser.wheel(-0.05) }
        assertEquals(0, browser.tenths)
    }

    @Test
    fun aGentlePinchCountsInFullBothWays() {
        for (sign in listOf(-1, 1)) for (raw in listOf(3, 6, 7, 11, 20, 50)) {
            val browser = LikeIntelliJ().also(WheelSteps::collect)
            repeat(120) { browser.wheel(sign * raw / 120.0) }
            assertEquals("120 steps of ${sign * raw}", sign * raw * 10.0, browser.tenths.toDouble(), 1.0)
            assertTrue("one direction", browser.events.all { it.preciseWheelRotation * sign > 0 })
        }
    }

    @Test
    fun aNotchOfAWheelIsUnchangedAndAStepKeepsItsPlaceAndKeys() {
        val browser = LikeIntelliJ().also(WheelSteps::collect)
        browser.wheel(1.0)
        browser.wheel(-2.0)
        assertEquals(listOf(1.0, -2.0), browser.events.map { it.preciseWheelRotation })
        assertEquals(listOf(1, -2), browser.events.map { it.wheelRotation })
        with(browser.events[0]) {
            assertEquals(listOf(30, 40, 130, 140, 3), listOf(x, y, xOnScreen, yOnScreen, scrollAmount))
            assertEquals(InputEvent.CTRL_DOWN_MASK, modifiersEx)
            assertEquals(MouseWheelEvent.WHEEL_UNIT_SCROLL, scrollType)
        }
    }

    /** What is left of a step in one direction must not hold back or push the first step in the other. */
    @Test
    fun turningRoundStartsFresh() {
        val steps = WheelSteps()
        assertEquals(0.0, steps.add(0.09), 0.0)
        assertEquals(-0.1, steps.add(-0.1), 1e-9)
        assertEquals(0.0, steps.add(-0.05), 0.0)
        assertEquals(0.0, steps.add(0.09), 0.0)
        assertEquals(0.1, steps.add(0.02), 1e-9)
    }

    @Test
    fun aFingerOnATouchScreenIsLeftAlone() {
        val browser = LikeIntelliJ().also(WheelSteps::collect)
        browser.wheel(0.03, type = 3)
        assertEquals(1, browser.events.size)
    }

    @Test
    fun onlyVersionsBefore20263NeedIt() {
        assertEquals(listOf(true, true, false, false), listOf(252, 262, 263, 271).map(WheelSteps::neededIn))
    }
}
