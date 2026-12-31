package io.github.ravivarmachaluvadi.reviewbuddy.ui

import com.intellij.openapi.Disposable
import com.intellij.openapi.components.service
import com.intellij.openapi.project.DumbAware
import com.intellij.openapi.project.Project
import com.intellij.openapi.wm.ToolWindow
import com.intellij.openapi.wm.ToolWindowFactory
import com.intellij.ui.content.Content
import com.intellij.ui.content.ContentFactory
import javax.swing.JComponent

/**
 * The "Review Buddy" tool window. Its tabs are fed by the project's one [BranchReviewModel], which the editor's gutter markers
 * share, so the branch is compared once:
 * - Overview: the changed files and members, and how much there is to review;
 * - Flows: the ways from the entry points to the changes; Diagram: one of them, drawn with Flow Lens;
 * - Hints: the risk hints and the team's review-guide checklist;
 * - What to test: the tests that reach each changed method, and what to try;
 * - Tour: the changes one step at a time, with the author's notes;
 * - Flow from here: any method picked from the editor's right-click menu; Entry points: every place in the project where work
 *   comes in. These two need no branch;
 * - Table: who uses a table. It comes with the first question ([TableAction]), and can be closed.
 */
class ReviewBuddyToolWindowFactory : ToolWindowFactory, DumbAware {

    override fun createToolWindowContent(project: Project, toolWindow: ToolWindow) {
        // A project service: the gutter markers may have started the comparison already, and outlive the tool window
        val model = project.service<BranchReviewModel>()
        addTab(toolWindow, model, OverviewPanel(project, model), "Overview")
        addTab(toolWindow, model, FlowsPanel(project, model), "Flows")
        addTab(toolWindow, model, DiagramPanel(project, model), "Diagram")
        addTab(toolWindow, model, HintsPanel(project, model), "Hints")
        addTab(toolWindow, model, WhatToTestPanel(project, model), "What to test")
        addTab(toolWindow, model, TourPanel(project, model), "Tour")
        addTab(toolWindow, model, FromHerePanel(project, model), FROM_HERE_TAB)
        addTab(toolWindow, model, EntryPointsPanel(project, model), "Entry points")
        model.ensureStarted()
    }

    private fun <T> addTab(toolWindow: ToolWindow, model: BranchReviewModel, panel: T, title: String) where T : JComponent, T : Disposable {
        toolWindow.contentManager.addContent(content(model, panel, title))
    }

    companion object {
        const val ID = "Review Buddy"

        /** The tab [FlowFromHereAction] draws on. */
        const val FROM_HERE_TAB = "Flow from here"

        /** The tab [TableAction] asks. */
        const val TABLE_TAB = "Table"

        internal fun tableTab(project: Project): Content {
            val model = project.service<BranchReviewModel>()
            return content(model, TablePanel(project, model), TABLE_TAB).apply { isCloseable = true } // the only one that can
        }

        private fun <T> content(model: BranchReviewModel, panel: T, title: String): Content where T : JComponent, T : Disposable =
            ContentFactory.getInstance().createContent(ScopeBar(panel, model, panel), title, false).apply {
                setDisposer(panel)
                isCloseable = false
            }

        fun emptyStateText(): String = "Check out a feature branch to compare it with master"
    }
}
