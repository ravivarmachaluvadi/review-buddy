package io.github.ravivarmachaluvadi.reviewbuddy.graph

import com.intellij.openapi.fileEditor.impl.LoadTextUtil
import com.intellij.openapi.progress.ProgressManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.psi.PsiClass
import com.intellij.psi.PsiManager
import com.intellij.psi.PsiMethod
import com.intellij.psi.PsiResourceListElement
import com.intellij.psi.PsiResourceVariable
import com.intellij.psi.util.CachedValueProvider
import com.intellij.psi.util.CachedValuesManager
import com.intellij.psi.util.InheritanceUtil
import com.intellij.psi.util.PsiModificationTracker
import com.intellij.psi.util.PsiTreeUtil

/**
 * Where a `try (…)` may end by running a `close()` (phase 7p). Nobody writes that call, so no search finds it, and the file may not name the
 * class that has the `close()`: `try (Worker w = …)` closes an `Agent`, which has it from its parent `Base`; `try (var w = open())` and
 * `try (pool.kept)` name nothing at all. So the files are looked up by every type the resource can be written as, and those with such a
 * `try` are read once. Searches the indexes: inside a read action, in smart mode.
 */
internal object TryBlocks {

    private val TRY = Regex("\\btry\\s*\\(")

    /** A variable without its type, in a `try (…)` or a `for (…)`. */
    private val VAR = Regex("[(;]\\s*(?:@\\w+\\s+|final\\s+)*var\\s")

    /** One that was there before: the first of a `try (kept)`, or a later one. */
    private val KEPT = "(?:[\\w$]+\\s*\\.\\s*)*[\\w$]+".let { name -> Regex("\\btry\\s*\\(\\s*$name\\s*[;)]|;\\s*(?!(?:return|break|continue)\\b)$name\\s*(?:;|\\)\\s*\\{)") }

    /** The files with a `try (…)` that may close something whose class runs [method]: more than do, never fewer. */
    fun filesClosing(method: PsiMethod): List<VirtualFile> {
        if (method.name != "close" || method.hasParameters()) return emptyList()
        val cls = method.containingClass ?: return emptyList()
        val names = (listOf(cls) + CallTargets.inheritorsOf(cls)).filter(::closes).flatMap { listOf(it) + InheritanceUtil.getSuperClasses(it) }
            .filter { ProjectCode.isSource(it) && closes(it) }.mapNotNullTo(HashSet()) { it.name }
        if (names.isEmpty()) return emptyList()
        val blocks = blocks(method.project)
        val named = names.flatMapTo(HashSet()) { NotRead.filesWith(method.project, it) }.filter(blocks.files::contains)
        return (named + blocks.unnamed.filterValues { it.any(names::contains) }.keys).distinct().sortedBy { it.path }
    }

    private fun closes(cls: PsiClass): Boolean = InheritanceUtil.isInheritor(cls, "java.lang.AutoCloseable")

    /** [files]: the Java files with a `try`. [unnamed]: for those where one closes something without naming its type there, the names of the classes these are. No parsed code is kept. */
    private class Blocks(val files: Set<VirtualFile>, val unnamed: Map<VirtualFile, Set<String>>)

    private fun blocks(project: Project): Blocks = CachedValuesManager.getManager(project).getCachedValue(project) {
        val files = NotRead.filesWith(project, "try").filterTo(HashSet()) { it.extension == "java" }
        val psi = PsiManager.getInstance(project)
        val unnamed = files.mapNotNull { file ->
            ProgressManager.checkCanceled()
            val text = LoadTextUtil.loadText(file)
            if (!TRY.containsMatchIn(text) || !VAR.containsMatchIn(text) && !KEPT.containsMatchIn(text)) return@mapNotNull null
            val opened = PsiTreeUtil.findChildrenOfType(psi.findFile(file), PsiResourceListElement::class.java).filter { it !is PsiResourceVariable || it.typeElement.isInferredType }
            opened.flatMap { Receivers.allOf(it.type) }.mapNotNullTo(HashSet()) { it.name }.takeIf { it.isNotEmpty() }?.let { file to it }
        }.toMap()
        CachedValueProvider.Result.create(Blocks(files, unnamed), PsiModificationTracker.MODIFICATION_COUNT)
    }
}
