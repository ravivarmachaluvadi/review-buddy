package io.github.ravivarmachaluvadi.reviewbuddy.ui

import java.awt.Component
import java.awt.event.MouseWheelEvent
import kotlin.math.sign

/**
 * Adds up wheel steps smaller than a tenth of a notch, which two fingers on a touchpad send by the hundred.
 *
 * The built-in browser of IntelliJ 2025.2.6 drops every step under a tenth of a notch, so a gentle pinch did nothing, and
 * 2026.2.5 rounds each one. 2026.3 adds them up itself. Here only whole tenths are handed on, and the rest waits for the
 * next step.
 */
internal class WheelSteps {

    private var rest = 0.0

    /** The part of [rotation], and of what was left before, to hand on now: whole tenths of a notch, or 0. */
    fun add(rotation: Double): Double {
        if (rotation.sign != rest.sign) rest = 0.0
        val total = rest + rotation
        // The small addition: 3 steps of 0.1 make 0.30000000000000004, but 0.7 + 0.1 makes 0.7999999999999999
        val now = (total * 10 + total.sign * 1e-9).toLong() / 10.0
        rest = total - now
        return now
    }

    companion object {
        /** Whether IntelliJ of this version (252 is 2025.2) loses small steps. */
        fun neededIn(baseline: Int): Boolean = baseline < 263

        /** Has [on], the browser's own component, get its wheel steps in whole tenths of a notch. */
        fun collect(on: Component) {
            val steps = WheelSteps()
            var handingOn = false
            on.addMouseWheelListener { e ->
                // A finger on a touch screen comes as a wheel event too, with a scroll type of its own
                if (handingOn || e.scrollType != MouseWheelEvent.WHEEL_UNIT_SCROLL) return@addMouseWheelListener
                e.consume()
                val now = steps.add(e.preciseWheelRotation)
                if (now == 0.0) return@addMouseWheelListener
                handingOn = true
                try {
                    on.dispatchEvent(
                        MouseWheelEvent(
                            on, e.id, e.`when`, e.modifiersEx, e.x, e.y, e.xOnScreen, e.yOnScreen,
                            e.clickCount, e.isPopupTrigger, e.scrollType, e.scrollAmount, now.toInt(), now,
                        ),
                    )
                } finally {
                    handingOn = false
                }
            }
        }
    }
}
