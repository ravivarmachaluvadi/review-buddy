package io.github.ravivarmachaluvadi.reviewbuddy.ui

import com.intellij.ui.components.Magnificator
import com.intellij.ui.components.ZoomableViewport
import java.awt.BorderLayout
import java.awt.Point
import javax.swing.JComponent
import javax.swing.JPanel

/**
 * [content] with a pinch on a Mac's trackpad handed to [zoom]: a factor for each movement, and the point under the fingers.
 *
 * A browser inside IntelliJ gets no pinch from macOS. IntelliJ listens for it on its own window and hands it to the nearest
 * [ZoomableViewport] around the component under the pointer, as it does for its editors (`MacGestureAdapter`, read in 2025.2 and
 * 2026.2). On Windows and Linux nobody calls this.
 */
internal class PinchZoom(content: JComponent, private val zoom: (factor: Double, at: Point) -> Unit) : JPanel(BorderLayout()), ZoomableViewport {

    private var at = Point()

    /** What this pinch has zoomed by so far. */
    private var last = 1.0

    init {
        add(content, BorderLayout.CENTER)
    }

    /** IntelliJ passes a component without one by. Nothing here scrolls, so every point stays where it is. */
    override fun getMagnificator(): Magnificator = Magnificator { _, point -> point }

    override fun magnificationStarted(at: Point) {
        this.at = at
        last = 1.0
    }

    /** [magnification] is the sum since the pinch began, which an editor reads the same way: 0.5 is half as large again, -1 half. */
    override fun magnify(magnification: Double) {
        val now = if (magnification >= 0) 1 + magnification else 1 / (1 - magnification)
        if (now == last) return
        zoom(now / last, at)
        last = now
    }

    override fun magnificationFinished(magnification: Double) = magnify(magnification)
}
