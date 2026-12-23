package io.github.ravivarmachaluvadi.reviewbuddy.ai

import com.intellij.openapi.components.BaseState
import com.intellij.openapi.components.RoamingType
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.SimplePersistentStateComponent
import com.intellij.openapi.components.State
import com.intellij.openapi.components.Storage
import com.intellij.openapi.components.service
import com.intellij.openapi.project.Project

/**
 * The projects whose flows AI agents may ask for; none until the user switches one on. In IntelliJ's own settings and not in
 * the project's `.idea`: a repository can bring its own `.idea`, and would then switch it on by itself.
 */
@Service(Service.Level.APP)
@State(name = "ReviewBuddyAgents", storages = [Storage("reviewBuddyAi.xml", roamingType = RoamingType.DISABLED)])
class AgentAccess : SimplePersistentStateComponent<AgentAccess.Options>(Options()) {

    class Options : BaseState() {
        /** Their folders. */
        var projects by stringSet()

        fun changed() = incrementModificationCount()
    }

    fun isOn(project: Project): Boolean = folder(project)?.let { it in state.projects } == true

    fun set(project: Project, on: Boolean) {
        val folder = folder(project) ?: return
        if (on) state.projects.add(folder) else state.projects.remove(folder)
        state.changed() // a set doesn't tell of its own changes, and the switch must not come back after a restart
    }

    private fun folder(project: Project): String? = project.basePath

    companion object {
        fun getInstance(): AgentAccess = service()
    }
}
