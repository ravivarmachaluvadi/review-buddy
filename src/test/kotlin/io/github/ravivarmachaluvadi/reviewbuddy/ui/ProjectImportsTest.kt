package io.github.ravivarmachaluvadi.reviewbuddy.ui

import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.components.service
import com.intellij.openapi.externalSystem.model.ProjectSystemId
import com.intellij.openapi.externalSystem.model.task.ExternalSystemTaskId
import com.intellij.openapi.externalSystem.model.task.ExternalSystemTaskNotificationListener
import com.intellij.openapi.externalSystem.model.task.ExternalSystemTaskType
import com.intellij.openapi.externalSystem.service.project.manage.ProjectDataImportListener
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import org.jetbrains.idea.maven.project.MavenSyncListener

/** Phase 6a: Review Buddy knows while Gradle or Maven imports the project, from the events IntelliJ itself sends. */
class ProjectImportsTest : BasePlatformTestCase() {

    private val imports get() = project.service<ProjectImports>()
    private val gradle = ProjectSystemId("GRADLE")

    private fun tell(what: ExternalSystemTaskNotificationListener.() -> Unit) = ExternalSystemTaskNotificationListener.EP_NAME.extensionList.forEach(what)

    fun testAGradleImportIsItsTaskAndThenTheDataItFound() {
        val id = ExternalSystemTaskId.create(gradle, ExternalSystemTaskType.RESOLVE_PROJECT, project)
        assertFalse(imports.running)
        tell { onStart("C:/shop", id) }
        assertTrue("reading the build files", imports.running)
        tell { onEnd("C:/shop", id) }
        assertFalse(imports.running)
        val data = project.messageBus.syncPublisher(ProjectDataImportListener.TOPIC)
        data.onImportStarted("C:/shop")
        assertTrue("setting the modules up", imports.running)
        data.onImportFinished("C:/shop")
        assertFalse(imports.running)
        data.onImportStarted("C:/shop")
        data.onImportFailed("C:/shop", RuntimeException("test"))
        assertFalse("a failed import has ended too", imports.running)
    }

    /** Running `gradle test` isn't an import. */
    fun testARunGradleTaskIsNoImport() {
        val id = ExternalSystemTaskId.create(gradle, ExternalSystemTaskType.EXECUTE_TASK, project)
        tell { onStart("C:/shop", id) }
        try {
            assertFalse(imports.running)
        } finally {
            tell { onEnd("C:/shop", id) }
        }
    }

    fun testAMavenSyncIsAnImport() {
        val maven = ApplicationManager.getApplication().messageBus.syncPublisher(MavenSyncListener.TOPIC)
        maven.syncStarted(project)
        assertTrue(imports.running)
        maven.syncFinished(project)
        assertFalse(imports.running)
    }

    /** Two Gradle builds in one project: it is imported when both are. */
    fun testTwoImportsAtOnceEndWithTheLast() {
        imports.started("a")
        imports.started("b")
        imports.ended("a")
        assertTrue(imports.running)
        imports.ended("b")
        assertFalse(imports.running)
        imports.ended("b")
        imports.started("a")
        assertTrue("an end without a start doesn't count", imports.running)
        imports.ended("a")
    }
}
