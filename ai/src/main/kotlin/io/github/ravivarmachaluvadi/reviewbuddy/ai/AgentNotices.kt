package io.github.ravivarmachaluvadi.reviewbuddy.ai

import com.intellij.notification.Notification
import com.intellij.notification.NotificationAction
import com.intellij.notification.NotificationType
import com.intellij.notification.Notifications
import com.intellij.openapi.components.Service
import com.intellij.openapi.options.ShowSettingsUtil
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.text.StringUtil

/**
 * Shows the user each request of an agent: the first answered one since the project was opened pops up, the later ones are
 * only in IntelliJ's Notifications list. The same request again replaces the line it had there, but never the one that popped
 * up: an agent that asks twice at once must not take it away before it is read.
 */
@Service(Service.Level.PROJECT)
class AgentNotices(private val project: Project) {

    /** The later ones by their text, the oldest first. */
    private val shown = LinkedHashMap<String, Notification>()
    private var poppedUp = false

    /** [branch] is cleaned already. */
    fun answered(client: String?, answer: AgentAnswer, branch: String) =
        show("${name(client)} asked for ${answer.about} of $branch. It got ${"%,d".format(answer.text.length)} characters: names, places and line numbers, no code.", popUp = true)

    fun refused(client: String?) = show("${name(client)} asked for this branch's flows and got nothing: that is switched off for this project.", popUp = false)

    /** What an agent calls itself is not known to be true. */
    private fun name(client: String?): String = client?.let { AgentText.clean(it, 60) }?.takeIf(String::isNotEmpty)?.let { "An agent called \"$it\"" } ?: "An agent without a name"

    @Synchronized
    private fun show(text: String, popUp: Boolean) {
        val group = if (popUp && !poppedUp) FIRST else LATER
        poppedUp = poppedUp || popUp
        shown.remove(text)?.expire()
        if (shown.size >= MOST) shown.remove(shown.keys.first())?.expire()
        val notice = Notification(group, "Review Buddy AI", StringUtil.escapeXmlEntities(text), NotificationType.INFORMATION)
        if (popUp) {
            notice.addAction(NotificationAction.createSimpleExpiring("Switch Off for This Project") { AgentAccess.getInstance().set(project, false) })
        }
        notice.addAction(NotificationAction.createSimple("Settings…") { ShowSettingsUtil.getInstance().showSettingsDialog(project, "AI Agents") })
        if (group == LATER) shown[text] = notice
        Notifications.Bus.notify(notice, project)
    }

    companion object {
        /** The groups in reviewbuddy-ai-mcp.xml. */
        const val FIRST = "Review Buddy AI: agents"
        const val LATER = "Review Buddy AI: agents, later requests"

        /** An agent that asks without end doesn't fill the list. */
        const val MOST = 50
    }
}
