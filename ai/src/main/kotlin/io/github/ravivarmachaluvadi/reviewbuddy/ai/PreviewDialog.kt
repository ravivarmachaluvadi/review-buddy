package io.github.ravivarmachaluvadi.reviewbuddy.ai

import com.intellij.ide.util.PropertiesComponent
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.ModalityState
import com.intellij.openapi.options.ShowSettingsUtil
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.DialogWrapper
import com.intellij.openapi.ui.Messages
import java.awt.event.ActionEvent
import javax.swing.Action
import javax.swing.JComponent

/**
 * Shows a question before anything is done with it. Copy and Send leave it open, and it doesn't block the IDE: the code
 * can be read while a slow model writes. Closing it stops the request.
 */
class PreviewDialog(private val project: Project, private val flow: String, private val branch: String, questions: Questions, target: Target?) :
    DialogWrapper(project, true, IdeModalityType.MODELESS) {

    private val panel = PropertiesComponent.getInstance(project).let { remembered ->
        PreviewPanel(
            questions, target, remembered.getBoolean(WITH_GUIDE, true), remembered.getBoolean(WITH_UNCHANGED, true),
            onGuide = { remembered.setValue(WITH_GUIDE, it, true) },
            onUnchanged = { remembered.setValue(WITH_UNCHANGED, it, true) },
            keep = { text, model, cutOff -> AnswerStore.getInstance().keep(SavedAnswer(System.currentTimeMillis(), project.name, branch, flow, model, cutOff, text)) },
            // "Don't Send" is the default, so that a quick Enter sends nothing
            sendAnyway = { Messages.showDialog(project, it, "Send This Text?", arrayOf("Send Anyway", "Don't Send"), 1, Messages.getWarningIcon()) == 0 },
        )
    }

    private val send = button("Send") { if (panel.running) panel.cancel() else panel.send() }
    private val settings = button("Settings…") { ShowSettingsUtil.getInstance().showSettingsDialog(project, AiConfigurable::class.java) }
    private val copy = button("Copy") { panel.copy(); it.putValue(Action.NAME, "Copied") }
    private val copyAnswer = button("Copy Answer") { panel.copyAnswer() }
    private val earlier = button("Earlier Answers…") { AnswersDialog(project).show() }

    init {
        title = "Explain $flow"
        setCancelButtonText("Close")
        panel.onChange = { showButtons(); copy.putValue(Action.NAME, "Copy") }
        showButtons()
        ApplicationManager.getApplication().messageBus.connect(disposable).subscribe(AiSettings.CHANGED, Runnable {
            val changed = AiSettings.getInstance().target()
            ApplicationManager.getApplication().invokeLater({ if (!isDisposed) panel.use(changed) }, ModalityState.any())
        })
        init()
    }

    private fun showButtons() {
        send.putValue(Action.NAME, if (panel.running) "Cancel" else if (panel.answer.isEmpty()) "Send" else "Send Again")
        send.isEnabled = panel.running || panel.canSend
        settings.putValue(Action.NAME, if (panel.hasTarget) "Settings…" else "Set Up…")
        copyAnswer.isEnabled = panel.answer.isNotEmpty()
    }

    private fun button(name: String, work: (Action) -> Unit) = object : DialogWrapperAction(name) {
        override fun doAction(e: ActionEvent) = work(this)
    }

    override fun createCenterPanel(): JComponent = panel

    override fun getPreferredFocusedComponent(): JComponent = panel.preferredFocus

    override fun createActions(): Array<Action> = arrayOf(send, copy, copyAnswer, earlier, settings, cancelAction)

    override fun getDimensionServiceKey() = "ReviewBuddyAI.Preview"

    override fun dispose() {
        panel.dispose()
        super.dispose()
    }

    private companion object {
        /** The review guide's switch, for the project. */
        const val WITH_GUIDE = "reviewbuddy.ai.withGuide"

        /** The switch of the unchanged methods in between, for the project. */
        const val WITH_UNCHANGED = "reviewbuddy.ai.withUnchanged"
    }
}
