package io.github.ravivarmachaluvadi.reviewbuddy.ui

import com.intellij.openapi.actionSystem.ActionPlaces
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnAction
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.CommonDataKeys
import com.intellij.openapi.project.Project
import com.intellij.openapi.wm.ToolWindowManager
import com.intellij.util.ui.UIUtil
import io.github.ravivarmachaluvadi.reviewbuddy.sql.TableUses

/**
 * "Who uses this table" in the editor's right-click menu (phase 8e): on an entity's name or annotation, in a query of the code, a mapper's
 * statement or an SQL file. The answer is on the tool window's "Table" tab. From Find Action it also works without a table: the tab asks for one.
 *
 * Not dumb-aware: the search needs IntelliJ's indexes, so it waits until indexing is over.
 */
class TableAction : AnAction() {

    override fun getActionUpdateThread() = ActionUpdateThread.BGT

    override fun update(e: AnActionEvent) {
        e.presentation.isEnabledAndVisible = e.project != null && (!ActionPlaces.isPopupPlace(e.place) || target(e) != null)
    }

    override fun actionPerformed(e: AnActionEvent) {
        show(e.project ?: return, target(e).orEmpty())
    }

    private fun target(e: AnActionEvent): String? {
        val file = e.getData(CommonDataKeys.PSI_FILE) ?: return null
        val editor = e.getData(CommonDataKeys.EDITOR) ?: return null
        return TableUses(file.project).at(file, editor.caretModel.offset)
    }

    companion object {
        const val ID = "ReviewBuddy.WhoUsesTable"

        /** Shows the "Table" tab, which is there from the first question on, and asks it about [table]. On the UI thread. */
        fun show(project: Project, table: String) {
            val window = ToolWindowManager.getInstance(project).getToolWindow(ReviewBuddyToolWindowFactory.ID) ?: return
            val contents = window.contentManager
            val tab = contents.findContent(ReviewBuddyToolWindowFactory.TABLE_TAB) ?: ReviewBuddyToolWindowFactory.tableTab(project).also(contents::addContent)
            contents.setSelectedContent(tab)
            window.show(null)
            UIUtil.findComponentOfType(tab.component, TablePanel::class.java)?.find(table)
        }
    }
}
