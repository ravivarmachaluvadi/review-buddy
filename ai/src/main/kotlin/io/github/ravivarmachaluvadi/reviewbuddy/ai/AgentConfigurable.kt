package io.github.ravivarmachaluvadi.reviewbuddy.ai

import com.intellij.openapi.options.BoundConfigurable
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.DialogPanel
import com.intellij.ui.dsl.builder.panel

/** Settings › Tools › Review Buddy AI › AI Agents, for the open project. Only there with IntelliJ's MCP server plugin. */
class AgentConfigurable(private val project: Project) : BoundConfigurable("AI Agents") {

    override fun createPanel(): DialogPanel = panel {
        val access = AgentAccess.getInstance()
        row {
            checkBox("Let AI agents ask for this project's flows")
                .bindSelected({ access.isOn(project) }, { access.set(project, it) })
        }
        row { text(WHAT) }
        row { text(SERVER) }
        row { text(SEEN) }
    }

    private fun com.intellij.ui.dsl.builder.Cell<com.intellij.ui.components.JBCheckBox>.bindSelected(get: () -> Boolean, set: (Boolean) -> Unit) =
        bind({ it.isSelected }, { box, on -> box.isSelected = on }, com.intellij.ui.dsl.builder.MutableProperty(get, set))

    companion object {
        const val ID = "ReviewBuddyAI.Agents"

        const val WHAT = "An agent then gets: the names of the branch and its base, the entry points it changed, and each flow's method names with " +
            "their relative paths and line numbers. No code and no values from configuration files. The agent may send this to its AI provider, so leave it off for " +
            "code that must not leave this computer."

        const val SERVER = "Agents reach it through IntelliJ's own MCP server, which is off until you enable it in Settings | Tools | MCP Server. " +
            "That server has tools of its own, which let an agent read and change files and run commands. This switch does not limit them."

        const val SEEN = "Each request is shown under Notifications. This choice is for this project on this computer: it is not kept in the repository."
    }
}
