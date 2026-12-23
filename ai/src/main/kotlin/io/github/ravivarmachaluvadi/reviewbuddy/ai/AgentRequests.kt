package io.github.ravivarmachaluvadi.reviewbuddy.ai

import com.intellij.openapi.components.service
import com.intellij.openapi.diagnostic.logger
import com.intellij.openapi.project.Project
import io.github.ravivarmachaluvadi.reviewbuddy.ui.BranchReviewModel
import io.github.ravivarmachaluvadi.reviewbuddy.ui.ReviewSnapshot
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay

/**
 * One request of an AI agent: refused unless the user switched the project on, else answered from the comparison Review Buddy
 * has for its own tabs (it starts one when there is none), and shown to the user. It only reads.
 */
object AgentRequests {

    const val OFF = "Review Buddy is switched off for AI agents in this project. Only the user can switch it on: Settings | Tools | Review Buddy AI | AI Agents."

    /** Not IntelliJ's own message for this, which lists the folders of all open projects. */
    const val WHICH_PROJECT = "It isn't clear which open project is meant. Pass the project's folder as projectPath."

    const val NOT_READY = "Review Buddy is still comparing the branch, or IntelliJ is still indexing. Ask again in a minute."

    /** Why is only shown in the IDE: the reason can have a folder of this computer in it. */
    const val NOTHING = "Review Buddy has no flows for this project. Its tool window in IntelliJ says why."

    const val FAILED = "Review Buddy could not answer. IntelliJ's log says why."

    /** The project the agent named, else the only one open. */
    fun project(named: Project?, open: List<Project>): Project? = named ?: open.singleOrNull()

    /** [answer] is made from a finished comparison only. [client]: what the agent calls itself. */
    suspend fun answer(project: Project?, client: String?, model: (Project) -> BranchReviewModel, waitMillis: Long, answer: (ReviewSnapshot.Ready) -> AgentAnswer): String {
        if (project == null) return WHICH_PROJECT
        val access = AgentAccess.getInstance()
        val notices = project.service<AgentNotices>()
        if (!access.isOn(project)) {
            notices.refused(client)
            return OFF
        }
        return try {
            val shown = finished(model(project), waitMillis)
            // The user may have switched it off meanwhile
            if (!access.isOn(project)) return OFF
            when (shown) {
                null -> NOT_READY
                is ReviewSnapshot.Ready -> if (shown.flows == null) NOTHING else {
                    val made = answer(shown)
                    notices.answered(client, made, AgentText.clean(shown.map.diff.branch, 100))
                    made.text
                }
                else -> NOTHING
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logger<AgentRequests>().warn("Review Buddy AI: an agent's request failed", e)
            FAILED
        }
    }

    /** Waits until the comparison has its flows, or an answer why there are none; null when that takes longer. */
    private suspend fun finished(model: BranchReviewModel, waitMillis: Long): ReviewSnapshot? {
        model.ensureStarted()
        val until = System.nanoTime() + waitMillis * 1_000_000
        while (true) {
            val now = model.snapshot
            if (now is ReviewSnapshot.Message || now is ReviewSnapshot.Ready && (now.flows != null || now.flowError != null)) return now
            if (System.nanoTime() >= until) return null
            delay(100)
        }
    }
}
