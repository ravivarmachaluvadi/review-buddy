package io.github.ravivarmachaluvadi.reviewbuddy.ai

import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.diagnostic.logger
import com.intellij.openapi.progress.ProgressIndicator
import com.intellij.openapi.progress.Task
import com.intellij.openapi.project.DumbAwareAction
import com.intellij.openapi.ui.Messages
import io.github.ravivarmachaluvadi.reviewbuddy.graph.FlowCode
import io.github.ravivarmachaluvadi.reviewbuddy.graph.MemberCode
import io.github.ravivarmachaluvadi.reviewbuddy.graph.UnchangedCode
import io.github.ravivarmachaluvadi.reviewbuddy.hints.ReviewGuide
import io.github.ravivarmachaluvadi.reviewbuddy.hints.ReviewGuides
import io.github.ravivarmachaluvadi.reviewbuddy.ui.SelectedFlow

/**
 * "Explain This Flow…" in the Flows, Diagram and Flow from here tabs: reads the flow's changed code from git, then shows the
 * question in the preview.
 */
class ExplainFlowAction : DumbAwareAction() {

    override fun getActionUpdateThread() = ActionUpdateThread.BGT

    override fun update(e: AnActionEvent) {
        e.presentation.isEnabled = e.project != null && e.getData(SelectedFlow.KEY) != null
    }

    override fun actionPerformed(e: AnActionEvent) {
        val project = e.project ?: return
        val selected = e.getData(SelectedFlow.KEY) ?: return
        val flow = selected.flow.entryPoint.label
        object : Task.Backgroundable(project, "Review Buddy AI: reading the changed code of $flow", true) {
            private lateinit var questions: Questions
            private var target: Target? = null

            override fun run(indicator: ProgressIndicator) {
                questions = questions(
                    selected,
                    FlowCode.read(project, selected.root, selected.map, selected.flow),
                    FlowCode.readBetween(project, selected.root, selected.map, selected.flow),
                )
                target = AiSettings.getInstance().target() // here, because reading the key can take a while
            }

            override fun onSuccess() = PreviewDialog(project, flow, selected.map.diff.branch, questions, target).show()

            override fun onThrowable(error: Throwable) {
                logger<ExplainFlowAction>().warn("Could not put the question about $flow together", error)
                Messages.showErrorDialog(project, error.message ?: error.toString(), "The Question Could Not Be Put Together")
            }
        }.queue()
    }

    companion object {

        /** With and without the review guide, when the repository has one with points in it, and the unchanged methods in between. */
        internal fun questions(selected: SelectedFlow, code: List<MemberCode>, between: List<UnchangedCode> = emptyList()): Questions {
            val guide = ReviewGuides.find(selected.root)?.takeIf { it.items.isNotEmpty() }
            fun question(guide: ReviewGuide?, between: List<UnchangedCode>) =
                FlowQuestion.of(selected.map.diff, selected.flow, code, reachedFrom = selected.reachedFrom, guide = guide, between = between)
            return Questions(
                question(null, emptyList()),
                guide?.let { question(it, emptyList()) },
                between.takeIf { it.isNotEmpty() }?.let { question(null, it) },
                guide?.takeIf { between.isNotEmpty() }?.let { question(it, between) },
            )
        }
    }
}
