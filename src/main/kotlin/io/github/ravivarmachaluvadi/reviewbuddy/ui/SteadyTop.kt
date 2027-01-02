package io.github.ravivarmachaluvadi.reviewbuddy.ui

import com.intellij.util.ui.UIUtil
import java.awt.Dimension
import javax.swing.JComponent
import javax.swing.JPanel
import javax.swing.Timer

/**
 * What stands above a list and tells about the row clicked there. That can take more lines, or fewer, and then the list moves under the mouse:
 * the second click of a double-click met another row, or none. So from a press on the list its height stays as it is until no second click can
 * follow. What [content] says changes at once; what doesn't fit shows a moment later.
 *
 * @param settle lays everything out again, with the height the content needs
 */
internal class SteadyTop(private val content: JComponent, private val settle: () -> Unit) : JPanel(null) {

    private var held: Int? = null

    /** The height waits for a second click. */
    val isHeld: Boolean get() = held != null
    private var down = false
    private val wait = Timer(UIUtil.getMultiClickInterval() + SPARE) { if (!down) letGo() }.apply { isRepeats = false }

    init {
        add(content)
    }

    /** A mouse button went down on the list. */
    fun pressed() {
        if (held == null) held = height
        down = true
        wait.restart()
    }

    /** And up again. Somebody who held it long moved nothing meanwhile. */
    fun released() {
        down = false
        if (!wait.isRunning) letGo()
    }

    fun stop() = wait.stop()

    private fun letGo() {
        if (held == null) return
        held = null
        settle()
    }

    override fun getPreferredSize(): Dimension {
        // As tall as its texts need at this width
        content.setSize(width, content.height)
        val needs = content.preferredSize
        return Dimension(needs.width, held ?: needs.height)
    }

    override fun doLayout() = content.setBounds(0, 0, width, if (held == null) height else content.preferredSize.height)

    private companion object {
        /** A second click that came in time can be waiting behind other work. */
        const val SPARE = 100
    }
}
