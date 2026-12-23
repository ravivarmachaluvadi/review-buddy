package io.github.ravivarmachaluvadi.reviewbuddy.ai

import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.ModalityState
import com.intellij.openapi.project.DumbAwareAction
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.DialogWrapper
import com.intellij.openapi.ui.Messages
import java.awt.event.ActionEvent
import javax.swing.Action
import javax.swing.JComponent

/** The answers of before, of every project on this computer. Nothing is sent from here. */
class AnswersDialog(private val project: Project?) : DialogWrapper(project, true, IdeModalityType.MODELESS) {

    private val store = AnswerStore.getInstance()
    private val panel = AnswersPanel(store)
    private val copy = button("Copy") { panel.copy() }
    private val delete = button("Delete") { panel.delete() }
    private val deleteAll = button("Delete All…") {
        val question = "Delete every answer kept on this computer, of all projects?"
        if (Messages.showDialog(project, question, "Delete All Answers", arrayOf("Delete All", "Cancel"), 1, Messages.getQuestionIcon()) == 0) panel.deleteAll()
    }

    init {
        title = "Earlier Answers"
        setCancelButtonText("Close")
        panel.onChange = ::showButtons
        showButtons()
        init()
        ApplicationManager.getApplication().executeOnPooledThread {
            val found = store.all()
            ApplicationManager.getApplication().invokeLater({ if (!isDisposed) panel.show(found) }, ModalityState.any())
        }
    }

    private fun showButtons() {
        copy.isEnabled = panel.picked != null
        delete.isEnabled = panel.picked != null
        deleteAll.isEnabled = !panel.isEmpty
    }

    private fun button(name: String, work: () -> Unit) = object : DialogWrapperAction(name) {
        override fun doAction(e: ActionEvent) = work()
    }

    override fun createCenterPanel(): JComponent = panel

    override fun createActions(): Array<Action> = arrayOf(copy, delete, deleteAll, cancelAction)

    override fun getDimensionServiceKey() = "ReviewBuddyAI.Answers"
}

/** Tools | Review Buddy AI: Earlier Answers… */
class EarlierAnswersAction : DumbAwareAction() {

    override fun getActionUpdateThread() = ActionUpdateThread.BGT

    override fun actionPerformed(e: AnActionEvent) = AnswersDialog(e.project).show()
}
