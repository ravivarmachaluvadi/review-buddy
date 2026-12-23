package io.github.ravivarmachaluvadi.reviewbuddy.settings

import com.intellij.ide.util.PropertiesComponent
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.service
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.io.FileUtil
import java.nio.file.Path

/**
 * What Review Buddy compares (phase 4g-2), remembered per project in `.idea/workspace.xml`, so never in git:
 * - [compareWith]: the base branch per repository ("Compare with"), null for Automatic (the first of master, main,
 *   origin/master, origin/main). Per repository, because two repositories in one project can use different names;
 * - [repository]: the git root picked in a project with several.
 */
@Service(Service.Level.PROJECT)
class CompareSettings(private val project: Project) {

    private val properties get() = PropertiesComponent.getInstance(project)

    fun compareWith(root: Path): String? = properties.getValue(compareWithKey(root))?.takeIf(String::isNotBlank)

    fun setCompareWith(root: Path, name: String?) {
        if (name.isNullOrBlank()) properties.unsetValue(compareWithKey(root)) else properties.setValue(compareWithKey(root), name.trim())
    }

    var repository: Path?
        get() = properties.getValue(REPOSITORY)?.takeIf(String::isNotBlank)?.let { Path.of(it) }
        set(value) {
            if (value == null) properties.unsetValue(REPOSITORY) else properties.setValue(REPOSITORY, key(value))
        }

    companion object {
        private const val REPOSITORY = "reviewbuddy.repository"

        fun getInstance(project: Project): CompareSettings = project.service()

        private fun compareWithKey(root: Path) = "reviewbuddy.compareWith.${key(root)}"

        /** The same folder written the same way, however the path was spelled. */
        private fun key(root: Path): String = FileUtil.toSystemIndependentName(root.toAbsolutePath().normalize().toString())
    }
}
