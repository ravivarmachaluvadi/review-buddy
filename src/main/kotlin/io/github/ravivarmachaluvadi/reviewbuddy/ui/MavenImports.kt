package io.github.ravivarmachaluvadi.reviewbuddy.ui

import com.intellij.openapi.components.service
import com.intellij.openapi.project.Project
import org.jetbrains.idea.maven.project.MavenSyncListener

/**
 * Tells [ProjectImports] of a Maven import. The only class that uses IntelliJ's Maven plugin, and declared in
 * reviewbuddy-maven.xml, which is loaded only when that plugin is on: Review Buddy works without it.
 */
internal class MavenImports : MavenSyncListener {

    override fun syncStarted(project: Project) = project.service<ProjectImports>().started(MAVEN)

    override fun syncFinished(project: Project) {
        if (!project.isDisposed) project.service<ProjectImports>().ended(MAVEN)
    }

    private companion object {
        const val MAVEN = "Maven"
    }
}
