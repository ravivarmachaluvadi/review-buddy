package io.github.ravivarmachaluvadi.reviewbuddy.ui

import com.intellij.openapi.ui.popup.JBPopupFactory
import com.intellij.ui.SimpleListCellRenderer
import com.intellij.ui.components.ActionLink
import com.intellij.ui.components.JBRadioButton
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import io.github.ravivarmachaluvadi.reviewbuddy.diagram.StepNext
import io.github.ravivarmachaluvadi.reviewbuddy.diagram.StepPress
import io.github.ravivarmachaluvadi.reviewbuddy.diagram.StepRun
import io.github.ravivarmachaluvadi.reviewbuddy.diagram.StepWay
import io.github.ravivarmachaluvadi.reviewbuddy.graph.CallSite
import java.awt.Dimension
import java.awt.KeyboardFocusManager
import java.awt.event.ActionEvent
import java.awt.event.KeyEvent
import javax.swing.AbstractAction
import javax.swing.BoxLayout
import javax.swing.ButtonGroup
import javax.swing.JButton
import javax.swing.JComponent
import javax.swing.JList
import javax.swing.JPanel
import javax.swing.KeyStroke
import kotlin.math.max

/**
 * Above the picture of "Flow from here" (phase 9): the switch "Whole picture | Step by step", and while it goes step by step the
 * buttons, where the reader is, and at an `if` a button for each way. Right and Left are Next and Back while the keyboard is in here.
 *
 * @param room the width the bar is about to get, as for [WrappingRowLayout]
 */
internal class StepBar(
    private val switch: (Boolean) -> Unit,
    private val press: (StepPress) -> Unit,
    private val showLine: (CallSite) -> Unit,
    private val room: () -> Int,
) : JPanel() {

    private val whole = mode("Whole picture", "All calls at once", steps = false)
    private val steps = mode("Step by step", "Draws one call after the other, and only the ways you choose", steps = true)
    private val pressed = listOf(
        "Next" to StepPress.Next, "Go into" to StepPress.Into, "Return" to StepPress.Return, "Back" to StepPress.Back, "Start again" to StepPress.Again,
    ).map { (text, what) -> button(text) { press(what) } to what }
    private val switchRow = row().apply {
        add(whole)
        add(steps)
    }
    private val buttonRow = row().apply { pressed.forEach { add(it.first) } }
    private val lineText = WrappedText(code = true) { UIUtil.getLabelForeground() }
    private val questionText = WrappedText(bold = true) { UIUtil.getLabelForeground() }
    private val lineRow = TextRow(lineText)
    private val questionRow = TextRow(questionText)
    private val wayRow = row()
    private var filling = false

    /** What is on it, for the tests. */
    val line: String get() = if (lineRow.isVisible) lineText.text else ""
    val question: String get() = if (questionRow.isVisible) questionText.text else ""
    var ways: List<String> = emptyList()
        private set
    val wayButtons: List<String> get() = wayRow.components.filter { it !is ActionLink }.filterIsInstance<JButton>().map { it.text }
    val buttons: List<String> get() = if (buttonRow.isVisible) pressed.map { it.first.text } else emptyList()
    val canPress: List<String> get() = if (buttonRow.isVisible) pressed.filter { it.first.isEnabled }.map { it.first.text } else emptyList()

    init {
        layout = BoxLayout(this, BoxLayout.Y_AXIS)
        border = JBUI.Borders.empty(0, 2, 4, 2)
        ButtonGroup().apply {
            add(whole)
            add(steps)
        }
        listOf(switchRow, buttonRow, lineRow, questionRow, wayRow).forEach {
            it.alignmentX = LEFT_ALIGNMENT
            add(it)
        }
        key(KeyEvent.VK_RIGHT, StepPress.Next)
        key(KeyEvent.VK_LEFT, StepPress.Back)
        show(false, null)
    }

    /** [run]: where the reader is; only drawn with [stepByStep]. */
    fun show(stepByStep: Boolean, run: StepRun?) {
        val focused = KeyboardFocusManager.getCurrentKeyboardFocusManager().focusOwner?.takeIf { it is JButton && isAncestorOf(it) }
        filling = true
        (if (stepByStep) steps else whole).isSelected = true
        filling = false
        val shown = run.takeIf { stepByStep }
        buttonRow.isVisible = shown != null
        lineRow.isVisible = shown != null
        pressed.forEach { (button, what) -> button.isEnabled = shown?.can(what) == true }
        val into = shown?.last?.method?.display
        pressed[1].first.toolTipText = plainTooltip(if (into == null) "Opens the call just drawn" else "Opens $into and draws its first call")
        lineText.text = shown?.let(::lineOf).orEmpty()
        val asked = shown?.next as? StepNext.Question
        questionRow.isVisible = asked != null
        questionText.text = (if (asked?.oneRuns == true) "Which one runs" else "Which way") + (if (asked == null || asked.within.key == shown.within.key) "" else " in ${asked.within.display}") + "?"
        ways = asked?.ways?.map { it.label }.orEmpty()
        wayRow.removeAll()
        when {
            asked == null -> Unit
            asked.ways.size <= MOST_BUTTONS -> asked.ways.forEachIndexed { i, way -> wayRow.add(button(way.label) { press(StepPress.Choose(i)) }.apply { toolTipText = plainTooltip(way.full) }) }
            else -> wayRow.add(JButton("Choose one of ${asked.ways.size}…").apply { addActionListener { list(asked.ways, this) } })
        }
        val line = asked?.site?.line
        if (line != null) wayRow.add(ActionLink("Show line ${line + 1}") { showLine(asked.site) })
        wayRow.isVisible = asked != null
        revalidate()
        repaint()
        // The keyboard stays in the bar when the button just pressed is gone, or can't be pressed again
        if (focused != null && (!focused.isEnabled || !isAncestorOf(focused))) {
            (wayRow.components.firstOrNull() ?: pressed.firstOrNull { it.first.isEnabled }?.first)?.requestFocusInWindow()
        }
    }

    private fun list(ways: List<StepWay>, under: JComponent) {
        JBPopupFactory.getInstance().createPopupChooserBuilder(ways)
            .setRenderer(object : SimpleListCellRenderer<StepWay>() {
                override fun customize(list: JList<out StepWay>, way: StepWay, index: Int, selected: Boolean, hasFocus: Boolean) {
                    putClientProperty("html.disable", true) // conditions are the repository's text
                    text = way.label
                    toolTipText = plainTooltip(way.full)
                }
            })
            .setNamerForFiltering { it.full }
            .setItemChosenCallback { way -> press(StepPress.Choose(ways.indexOf(way))) }
            .createPopup()
            .showUnderneathOf(under)
    }

    private fun mode(text: String, tooltip: String, steps: Boolean) = JBRadioButton(text).apply {
        toolTipText = tooltip
        addActionListener { if (!filling) switch(steps) }
    }

    private fun button(text: String, action: () -> Unit) = JButton().apply {
        putClientProperty("html.disable", true)
        this.text = text
        addActionListener { action() }
    }

    private fun row() = JPanel(WrappingRowLayout(JBUI.scale(4), JBUI.scale(1)) { room() - 2 * JBUI.scale(2) }).apply { isOpaque = false }

    private fun key(code: Int, what: StepPress) {
        getInputMap(WHEN_ANCESTOR_OF_FOCUSED_COMPONENT).put(KeyStroke.getKeyStroke(code, 0), what.toString())
        actionMap.put(what.toString(), object : AbstractAction() {
            override fun actionPerformed(event: ActionEvent) = press(what)
            // On the switch itself the arrows choose between its two ends
            override fun isEnabled() = buttonRow.isVisible && KeyboardFocusManager.getCurrentKeyboardFocusManager().focusOwner !is JBRadioButton
        })
    }

    /** As tall as its text needs at the width the bar is about to get. */
    private inner class TextRow(private val text: WrappedText) : JPanel(null) {
        init {
            border = JBUI.Borders.empty(2, 6)
            isOpaque = false
            add(text)
        }

        private fun inner(width: Int) = max(width - insets.left - insets.right, 1)

        override fun getPreferredSize(): Dimension {
            val width = (room() - 2 * JBUI.scale(2)).takeIf { it > 0 } ?: text.preferredSize.width
            return Dimension(width, text.preferredHeight(inner(width)) + insets.top + insets.bottom)
        }

        override fun getMinimumSize(): Dimension = Dimension(0, preferredSize.height)
        override fun getMaximumSize(): Dimension = Dimension(Int.MAX_VALUE, preferredSize.height)

        override fun doLayout() = text.setBounds(insets.left, insets.top, inner(width), max(height - insets.top - insets.bottom, 0))
    }

    companion object {
        /** More ways than this are a list to choose from, not buttons. */
        const val MOST_BUTTONS = 4

        /** "Step 7 · in OrderService.placeOrder · 2 other ways not drawn". */
        fun lineOf(run: StepRun): String {
            val parts = ArrayList<String>()
            val end = run.next as? StepNext.End
            if (run.step == 0) {
                val start = run.within.display
                parts += when {
                    end != null -> "$start calls nothing that is shown"
                    run.next is StepNext.Question -> "Start of $start"
                    else -> "Start of $start. Next draws its first call"
                }
            } else {
                parts += "Step ${run.step}"
                parts += "in ${run.within.display}"
            }
            when (val others = run.otherWays) {
                0 -> Unit
                1 -> parts += "1 other way not drawn"
                else -> parts += "$others other ways not drawn"
            }
            if (run.passed.isNotEmpty()) parts += "not the case: " + run.passed.joinToString(", ")
            run.note?.let { parts += it }
            if (end != null && run.step > 0) parts += end.text
            if (end != null && run.truncated) parts += "stopped, as there are too many calls"
            return parts.joinToString(" · ")
        }
    }
}
