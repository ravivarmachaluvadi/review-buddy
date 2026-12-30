package io.github.ravivarmachaluvadi.reviewbuddy.ui

import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnAction
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.CommonDataKeys
import com.intellij.openapi.project.Project
import com.intellij.openapi.wm.ToolWindowManager
import com.intellij.psi.PsiFile
import com.intellij.psi.PsiJavaFile
import com.intellij.psi.PsiMethod
import com.intellij.util.ui.UIUtil
import io.github.ravivarmachaluvadi.reviewbuddy.psi.CaretMethod

/**
 * "Flow from here" in the editor's right-click menu: draws the method around the caret (its name, parameters or body; a
 * lambda or anonymous class counts as the method around it) on Review Buddy's "Flow from here" tab.
 *
 * Shown only in a Java method. Not dumb-aware: the walk needs IntelliJ's indexes, so it waits until indexing is over.
 */
class FlowFromHereAction : AnAction() {

    override fun getActionUpdateThread() = ActionUpdateThread.BGT

    override fun update(e: AnActionEvent) {
        e.presentation.isEnabledAndVisible = target(e) != null
    }

    override fun actionPerformed(e: AnActionEvent) {
        val project = e.project ?: return
        draw(project, target(e) ?: return)
    }

    private fun target(e: AnActionEvent): PsiMethod? {
        val file = e.getData(CommonDataKeys.PSI_FILE) ?: return null
        val editor = e.getData(CommonDataKeys.EDITOR) ?: return null
        return methodAt(file, editor.caretModel.offset)
    }

    companion object {
        const val ID = "ReviewBuddy.FlowFromHere"

        /** Draws [method] on the "Flow from here" tab and shows it: for this action, and for the "Entry points" tab. On the UI thread. */
        fun draw(project: Project, method: PsiMethod) {
            val window = ToolWindowManager.getInstance(project).getToolWindow(ReviewBuddyToolWindowFactory.ID) ?: return
            // Asking for the content manager makes the tool window build its tabs, if it hasn't yet
            val contents = window.contentManager
            val tab = contents.findContent(ReviewBuddyToolWindowFactory.FROM_HERE_TAB) ?: return
            val panel = UIUtil.findComponentOfType(tab.component, FromHerePanel::class.java) ?: return
            contents.setSelectedContent(tab)
            panel.drawFrom(method)
            window.show(null)
        }

        /** The Java method to draw from at [offset] in [file], or null when the caret isn't in one. Inside a read action. */
        fun methodAt(file: PsiFile, offset: Int): PsiMethod? {
            if (file !is PsiJavaFile) return null
            val method = CaretMethod.methodAt(file, offset) ?: return null
            return method.takeIf { it.containingClass?.qualifiedName != null }
        }
    }
}
