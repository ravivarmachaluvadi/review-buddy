package io.github.ravivarmachaluvadi.reviewbuddy.ai

import com.intellij.mcpserver.McpToolset
import com.intellij.mcpserver.annotations.McpDescription
import com.intellij.mcpserver.annotations.McpTool
import com.intellij.mcpserver.mcpCallInfoOrNull
import com.intellij.openapi.components.service
import com.intellij.openapi.project.Project
import com.intellij.openapi.project.ProjectManager
import io.github.ravivarmachaluvadi.reviewbuddy.ui.BranchReviewModel
import io.github.ravivarmachaluvadi.reviewbuddy.ui.ReviewSnapshot
import kotlinx.coroutines.currentCoroutineContext

/**
 * The two tools for AI agents (phase 6e), offered through IntelliJ's own MCP server: Review Buddy has no server. IntelliJ
 * finds them by reflection and adds a `projectPath` to each. The only class that needs the MCP server plugin, so without that
 * plugin the add-on loads all the same (reviewbuddy-ai-mcp.xml).
 *
 * @param waitMillis for the comparison; well under the minute after which most agents give up
 */
class FlowToolset(private val model: (Project) -> BranchReviewModel = { it.service() }, private val waitMillis: Long = 25_000) : McpToolset {

    @McpTool(name = "reviewbuddy_list_flows")
    @McpDescription(
        """
        |Lists the flows the checked-out branch changed, compared with its base branch: each entry point (HTTP endpoint, message listener, scheduled job) that reaches a changed method, with the number of changed methods and where it starts. Also lists the changes that are on no flow.
        |Use it first when you review a branch, to see where its changes are reached from without reading the source files.
        |Read-only. The answer has names, relative paths and line numbers, no code. It works only when the user has switched it on for the project.
        """,
    )
    suspend fun listFlows(): String = answer { AgentText.list(it) }

    @McpTool(name = "reviewbuddy_get_flow")
    @McpDescription(
        """
        |Gives one flow of the checked-out branch: its steps from the entry point on, in the order they run, each with its file and line, and whether the branch added or modified it, calls it newly or no longer calls it.
        |Read-only. The answer has names, relative paths and line numbers, no code. It works only when the user has switched it on for the project.
        """,
    )
    suspend fun getFlow(
        @McpDescription("The flow's number in the list reviewbuddy_list_flows gives, for example 1, or its name exactly as listed, for example POST /orders")
        flow: String,
    ): String = answer { AgentText.flow(it, flow) }

    private suspend fun answer(make: (ReviewSnapshot.Ready) -> AgentAnswer): String {
        val call = currentCoroutineContext().mcpCallInfoOrNull
        return AgentRequests.answer(AgentRequests.project(call?.project, ProjectManager.getInstance().openProjects.toList()), call?.clientInfo?.name, model, waitMillis, make)
    }
}
