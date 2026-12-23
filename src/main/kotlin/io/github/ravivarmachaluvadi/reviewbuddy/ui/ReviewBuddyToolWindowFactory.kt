package io.github.ravivarmachaluvadi.reviewbuddy.ui

import com.intellij.openapi.Disposable
import com.intellij.openapi.components.service
import com.intellij.openapi.project.DumbAware
import com.intellij.openapi.project.Project
import com.intellij.openapi.wm.ToolWindow
import com.intellij.openapi.wm.ToolWindowFactory
import com.intellij.ui.content.ContentFactory
import javax.swing.JComponent

/**
 * The "Review Buddy" tool window: the Overview, Flows and Hints tabs, all fed by the project's one [BranchReviewModel]
 * (which the editor's gutter markers share) so the branch is compared once; the Diagram tab, which draws one flow with Flow Lens; and "Flow from here", which draws any method
 * picked from the editor's right-click menu; Hints, the branch's risk hints and the team's review-guide checklist; Tour,
 * the changes one step at a time with the author's notes.
 */
class ReviewBuddyToolWindowFactory : ToolWindowFactory, DumbAware {

    override fun createToolWindowContent(project: Project, toolWindow: ToolWindow) {
        // A project service: the gutter markers may have started the comparison already, and outlive the tool window
        val model = project.service<BranchReviewModel>()
        addTab(toolWindow, OverviewPanel(project, model), "Overview")
        addTab(toolWindow, FlowsPanel(project, model), "Flows")
        addTab(toolWindow, DiagramPanel(project, model), "Diagram")
        addTab(toolWindow, HintsPanel(project, model), "Hints")
        addTab(toolWindow, TourPanel(project, model), "Tour")
        addTab(toolWindow, FromHerePanel(project, model), FROM_HERE_TAB)
        model.ensureStarted()
    }

    private fun <T> addTab(toolWindow: ToolWindow, panel: T, title: String) where T : JComponent, T : Disposable {
        val content = ContentFactory.getInstance().createContent(panel, title, false)
        content.setDisposer(panel)
        toolWindow.contentManager.addContent(content)
    }

    companion object {
        const val ID = "Review Buddy"

        /** The tab [FlowFromHereAction] draws on. */
        const val FROM_HERE_TAB = "Flow from here"

        fun emptyStateText(): String = "Check out a feature branch to compare it with master"
    }
}
