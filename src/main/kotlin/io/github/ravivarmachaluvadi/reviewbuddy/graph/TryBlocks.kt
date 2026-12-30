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
import com.intellij.psi.PsiTypeParameter
import com.intellij.psi.util.CachedValueProvider
import com.intellij.psi.util.CachedValuesManager
import com.intellij.psi.util.InheritanceUtil
import com.intellij.psi.util.PsiModificationTracker
import com.intellij.psi.util.PsiTreeUtil
import com.intellij.psi.util.PsiUtil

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

    /** A `<C extends …>`: which class `try (C kept = …)` closes is said where C gets its type, maybe in another file (phase 7q). */
    private val PARAMETER = Regex("[<,]\\s*(?:@[\\w.]+\\s+)*\\w+\\s+extends\\b")

    /** Stands for the class of such a `C`. */
    private const val ANY = "?"

    /** The files with a `try (…)` that may close something whose class runs [method]: more than do, never fewer. */
    fun filesClosing(method: PsiMethod): List<VirtualFile> {
        if (method.name != "close" || method.hasParameters()) return emptyList()
        val cls = method.containingClass ?: return emptyList()
        val names = (listOf(cls) + CallTargets.inheritorsOf(cls)).filter(::closes).flatMap { listOf(it) + InheritanceUtil.getSuperClasses(it) }
            .filter { ProjectCode.isSource(it) && closes(it) }.mapNotNullTo(HashSet()) { it.name }
        if (names.isEmpty()) return emptyList()
        val blocks = blocks(method.project)
        val named = names.flatMapTo(HashSet()) { NotRead.filesWith(method.project, it) }.filter(blocks.files::contains)
        return (named + blocks.unnamed.filterValues { ANY in it || it.any(names::contains) }.keys).distinct().sortedBy { it.path }
    }

    private fun closes(cls: PsiClass): Boolean = InheritanceUtil.isInheritor(cls, "java.lang.AutoCloseable")

    private fun isParameter(resource: PsiResourceListElement): Boolean = PsiUtil.resolveClassInClassTypeOnly(resource.type) is PsiTypeParameter

    /** [files]: the Java files with a `try`. [unnamed]: for those where one closes something without naming its type there, the names of the classes these are. No parsed code is kept. */
    private class Blocks(val files: Set<VirtualFile>, val unnamed: Map<VirtualFile, Set<String>>)

    private fun blocks(project: Project): Blocks = CachedValuesManager.getManager(project).getCachedValue(project) {
        val files = NotRead.filesWith(project, "try").filterTo(HashSet()) { it.extension == "java" }
        val psi = PsiManager.getInstance(project)
        val unnamed = files.mapNotNull { file ->
            ProgressManager.checkCanceled()
            val text = LoadTextUtil.loadText(file)
            if (!TRY.containsMatchIn(text) || listOf(VAR, KEPT, PARAMETER).none { it.containsMatchIn(text) }) return@mapNotNull null
            val opened = PsiTreeUtil.findChildrenOfType(psi.findFile(file), PsiResourceListElement::class.java).filter { it !is PsiResourceVariable || it.typeElement.isInferredType || isParameter(it) }
            opened.flatMap { resource -> if (isParameter(resource)) listOf(ANY) else Receivers.allOf(resource.type).mapNotNull { it.name } }.toSet().takeIf { it.isNotEmpty() }?.let { file to it }
        }.toMap()
        CachedValueProvider.Result.create(Blocks(files, unnamed), PsiModificationTracker.MODIFICATION_COUNT)
    }
}
