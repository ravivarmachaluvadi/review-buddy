package io.github.ravivarmachaluvadi.reviewbuddy.ui

import com.intellij.openapi.Disposable
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.service
import com.intellij.openapi.externalSystem.model.task.ExternalSystemTaskId
import com.intellij.openapi.externalSystem.model.task.ExternalSystemTaskNotificationListener
import com.intellij.openapi.externalSystem.model.task.ExternalSystemTaskType
import com.intellij.openapi.externalSystem.service.project.manage.ProjectDataImportListener
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.Disposer
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Whether Gradle or Maven is importing the project now (phase 6a). Until that ends IntelliJ doesn't know the project's
 * modules and libraries, so a call may lead nowhere and an entry point's annotation may be unknown: "No entry point reaches
 * these changes" was shown on shenyu for 16 s and wasn't true.
 *
 * The events come from [GradleImportTasks], [GradleDataImport] and [MavenImports], declared in plugin.xml, because an import
 * can begin before the tool window opens. IntelliJ's own "the project is being set up" signal (`Observation`) also covers git
 * log indexing and saving, and was still on over a minute after an import ended.
 */
@Service(Service.Level.PROJECT)
class ProjectImports {

    /** What runs: a Gradle task, a data import by its path, the Maven sync. A project can have several builds. */
    private val parts = HashSet<Any>()
    private val listeners = CopyOnWriteArrayList<() -> Unit>()

    val running: Boolean get() = synchronized(parts) { parts.isNotEmpty() }

    fun started(part: Any) = change { add(part) }

    /** Ending one that didn't start does nothing. */
    fun ended(part: Any) = change { remove(part) }

    /** Calls [listener] when [running] changed, on the thread that sent the event, until [parent] is disposed. */
    fun addListener(parent: Disposable, listener: () -> Unit) {
        listeners += listener
        Disposer.register(parent) { listeners -= listener }
    }

    private fun change(what: HashSet<Any>.() -> Unit) {
        val changed = synchronized(parts) {
            val before = parts.isNotEmpty()
            parts.what()
            before != parts.isNotEmpty()
        }
        if (changed) listeners.forEach { it() }
    }
}

/** The first part of a Gradle import: running Gradle to read the build. Running a build's tasks isn't an import. */
internal class GradleImportTasks : ExternalSystemTaskNotificationListener {

    override fun onStart(projectPath: String, id: ExternalSystemTaskId) = imports(id) { started(id) }

    override fun onEnd(projectPath: String, id: ExternalSystemTaskId) = imports(id) { ended(id) }

    private fun imports(id: ExternalSystemTaskId, tell: ProjectImports.() -> Unit) {
        if (id.type != ExternalSystemTaskType.RESOLVE_PROJECT) return
        id.findProject()?.takeUnless { it.isDisposed }?.service<ProjectImports>()?.tell()
    }
}

/** The second part, right after the first: setting up the modules and libraries Gradle named. */
internal class GradleDataImport(private val project: Project) : ProjectDataImportListener {

    override fun onImportStarted(projectPath: String?) = project.service<ProjectImports>().started(Data(projectPath))

    override fun onImportFinished(projectPath: String?) = project.service<ProjectImports>().ended(Data(projectPath))

    override fun onImportFailed(projectPath: String?, t: Throwable) = project.service<ProjectImports>().ended(Data(projectPath))

    private data class Data(val projectPath: String?)
}
