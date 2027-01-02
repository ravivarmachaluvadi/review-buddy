package io.github.ravivarmachaluvadi.reviewbuddy.ui

import com.intellij.icons.AllIcons
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnAction
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.ToggleAction
import com.intellij.openapi.project.DumbAware
import com.intellij.openapi.project.DumbAwareAction
import com.intellij.ui.ScrollPaneFactory
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBTextArea
import com.intellij.util.ui.JBFont
import com.intellij.util.ui.JBUI
import io.github.ravivarmachaluvadi.reviewbuddy.diagram.Diagram
import io.github.ravivarmachaluvadi.reviewbuddy.diagram.DiagramStep
import java.awt.BorderLayout
import java.awt.CardLayout
import java.awt.Font
import javax.swing.Icon
import javax.swing.JPanel
import javax.swing.SwingConstants

/**
 * The middle of the Diagram and "Flow from here" tabs: the diagram in [browser], its Mermaid text where there is none, or one
 * line that says why nothing is drawn.
 */
internal class DiagramCards(private val browser: DiagramView?) : JPanel(CardLayout()) {

    private val status = JBLabel("", SwingConstants.CENTER)
    private val text = JBTextArea().apply {
        isEditable = false
        font = JBFont.create(Font(Font.MONOSPACED, Font.PLAIN, 12))
        border = JBUI.Borders.empty(6, 8)
    }

    init {
        add(status, STATUS)
        if (browser != null) {
            add(browser.component, DIAGRAM)
        } else {
            add(JPanel(BorderLayout()).apply {
                add(JBLabel("<html>${DiagramPages.FALLBACK_NOTE}</html>").apply { border = JBUI.Borders.empty(6, 8) }, BorderLayout.NORTH)
                add(ScrollPaneFactory.createScrollPane(text), BorderLayout.CENTER)
            }, DIAGRAM)
        }
    }

    /** Hands [diagram] over, without showing it yet; [keepView] and [step] as in [DiagramView.load]. */
    fun load(diagram: Diagram, keepView: Boolean, step: DiagramStep? = null) {
        if (browser != null) {
            browser.load(diagram.source, keepView, diagram.tips, step)
        } else {
            text.text = diagram.source
            text.caretPosition = 0
        }
    }

    fun showDiagram() = (layout as CardLayout).show(this, DIAGRAM)

    fun showStatus(line: String) {
        status.text = line
        (layout as CardLayout).show(this, STATUS)
    }

    private companion object {
        const val STATUS = "status"
        const val DIAGRAM = "diagram"
    }
}

/** The toolbar buttons that more than one tab has. */
internal object DiagramActions {

    /** The switch for the conditions on a flowchart's arrows (phase 7d): one setting for both tabs. */
    fun conditions(model: BranchReviewModel): AnAction = toggle(
        "Show Conditions", "On a flowchart's arrows, when each call runs, e.g. \"if code != null\". Hovering an arrow shows all of it",
        AllIcons.Vcs.Branch, { model.showConditions }, { model.showConditions = it },
    )

    fun toggle(text: String, description: String, icon: Icon, get: () -> Boolean, set: (Boolean) -> Unit): AnAction = object : ToggleAction(text, description, icon), DumbAware {
        override fun getActionUpdateThread() = ActionUpdateThread.EDT
        override fun isSelected(e: AnActionEvent) = get()
        override fun setSelected(e: AnActionEvent, state: Boolean) = set(state)
    }

    /** A button that can only be pressed while [enabled] says so. */
    fun button(text: String, description: String, icon: Icon, enabled: () -> Boolean, press: () -> Unit): AnAction = object : DumbAwareAction(text, description, icon) {
        override fun getActionUpdateThread() = ActionUpdateThread.EDT
        override fun update(e: AnActionEvent) {
            e.presentation.isEnabled = enabled()
        }
        override fun actionPerformed(e: AnActionEvent) = press()
    }
}
