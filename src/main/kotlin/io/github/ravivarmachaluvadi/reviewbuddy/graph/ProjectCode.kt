package io.github.ravivarmachaluvadi.reviewbuddy.graph

import com.intellij.openapi.roots.ProjectFileIndex
import com.intellij.openapi.roots.ProjectRootManager
import com.intellij.openapi.roots.TestSourcesFilter
import com.intellij.openapi.vfs.VfsUtilCore
import com.intellij.openapi.vfs.VirtualFileManager
import com.intellij.psi.PsiCompiledElement
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiFile
import com.intellij.psi.util.CachedValueProvider
import com.intellij.psi.util.CachedValuesManager
import io.github.ravivarmachaluvadi.reviewbuddy.changes.ImportanceGroups

/** Where a piece of code lives: this project's own files or a library, main code or tests. Call inside a read action. */
internal object ProjectCode {

    /** In one of this project's own files, not a library jar (and not compiled code). */
    fun isSource(element: PsiElement): Boolean {
        if (element is PsiCompiledElement) return false
        val file = element.containingFile?.virtualFile ?: return false
        return ProjectFileIndex.getInstance(element.project).isInContent(file)
    }

    /**
     * Test code: in a folder the build marks as tests, or, when the project has no such folders (opened without its
     * build), by the same path rule as the Overview's Tests group ([ImportanceGroups.isTestPath]: `src/test/`, `tests/`,
     * `*.spec.ts`, `*Test.java` outside `src/main/`, ...). It is asked for every version of a method, so it is kept for each file
     * until one moves or the project's folders change (phase 7p).
     */
    fun isTest(element: PsiElement): Boolean {
        val file = element.containingFile ?: return false
        return CachedValuesManager.getCachedValue(file) {
            CachedValueProvider.Result.create(isTestFile(file), ProjectRootManager.getInstance(file.project), VirtualFileManager.VFS_STRUCTURE_MODIFICATIONS)
        }
    }

    private fun isTestFile(code: PsiFile): Boolean {
        val file = code.virtualFile ?: return false
        val project = code.project
        if (TestSourcesFilter.isTestSources(file, project)) return true
        val root = ProjectFileIndex.getInstance(project).getContentRootForFile(file) ?: return ImportanceGroups.isTestPath(file.path)
        // Gradle's import makes app/src/main a folder of its own; the rule needs to see that part of the path
        val main = "${root.path}/".lastIndexOf(MAIN)
        return ImportanceGroups.isTestPath(if (main >= 0) file.path.substring(main) else VfsUtilCore.getRelativePath(file, root) ?: file.path)
    }

    /** The module [element]'s file is in, or "". Gradle's import names the main code's module "app.main". */
    fun moduleOf(element: PsiElement): String =
        element.containingFile?.virtualFile?.let { ProjectFileIndex.getInstance(element.project).getModuleForFile(it) }?.name?.removeSuffix(".main").orEmpty()

    private const val MAIN = "/src/main/"
}
