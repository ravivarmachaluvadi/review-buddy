package io.github.ravivarmachaluvadi.reviewbuddy.graph

import com.intellij.openapi.fileEditor.impl.LoadTextUtil
import com.intellij.openapi.progress.ProgressManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.roots.ProjectFileIndex
import com.intellij.openapi.roots.ProjectRootManager
import com.intellij.openapi.util.Key
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.openapi.vfs.VirtualFileManager
import com.intellij.psi.PsiErrorElement
import com.intellij.psi.PsiFile
import com.intellij.psi.PsiManager
import com.intellij.psi.PsiMethod
import com.intellij.psi.search.FilenameIndex
import com.intellij.psi.search.GlobalSearchScope
import com.intellij.psi.search.PsiSearchHelper
import com.intellij.psi.search.UsageSearchContext
import com.intellij.psi.util.CachedValueProvider
import com.intellij.psi.util.CachedValuesManager
import com.intellij.psi.util.InheritanceUtil
import com.intellij.psi.util.PsiTreeUtil
import com.intellij.util.CommonProcessors
import io.github.ravivarmachaluvadi.reviewbuddy.changes.ChangeMap
import io.github.ravivarmachaluvadi.reviewbuddy.changes.OverviewText.plural

/**
 * The code Review Buddy doesn't read, so that a call in it is not said to be missing (phase 7m): only Java is followed, only in the
 * project's source folders, and a file in the middle of an edit may not say what it calls. Searches the indexes: inside a read action,
 * in smart mode.
 */
internal object NotRead {

    private val languages = mapOf("kt" to "Kotlin", "groovy" to "Groovy", "scala" to "Scala")

    /** Files looked at for syntax errors, for each method: they have to be parsed. */
    private const val MOST_PARSED = 50

    /** Where a call of [method] may be that isn't read, to follow "may be called"; null when no such place is known. */
    fun callsOf(method: PsiMethod): String? {
        method.findDeepestSuperMethods().firstOrNull(CallTargets::isJdk)?.let { return "through ${CallTargets.node(it).display}, whose calls aren't followed" }
        val cls = method.containingClass
        val types = (listOfNotNull(cls) + cls?.let(InheritanceUtil::getSuperClasses).orEmpty().filter(ProjectCode::isSource)).mapNotNull { it.name }
        // Kotlin and Groovy write `audit.name` for `getName()`
        val property = if (method.hasParameters()) null else Regex("(?:get|is)([A-Z].*)").matchEntire(method.name)?.let { it.groupValues[1].replaceFirstChar(Char::lowercase) }
        return uses(method.project, method.name, types, listOfNotNull(property))
    }

    /** The same for a word: the name of a class, or that of a method of one of [types]. */
    fun uses(project: Project, word: String, types: List<String> = emptyList(), others: List<String> = emptyList()): String? {
        val named = filesWith(project, word)
        val outside = outside(project).filter { file -> wordsOf(file).let { words -> word in words || file.extension != "java" && others.any(words::contains) } && isMain(project, file) }
        val foreign = (named + others.flatMap { filesWith(project, it) }).filter { it.extension in languages && isMain(project, it) } + outside.filter { it.extension != "java" }
        if (foreign.isNotEmpty()) return "from ${names(foreign)}: only Java code is read"
        if (outside.isNotEmpty()) return "from ${names(outside)}: ${if (outside.size == 1) "it is" else "they are"} outside the project's source folders"
        val typed = if (types.isEmpty()) named else types.flatMapTo(HashSet()) { filesWith(project, it) }
        val broken = named.asSequence().filter { it.extension == "java" && it in typed && isMain(project, it) }.take(MOST_PARSED)
            .filter { file -> PsiManager.getInstance(project).findFile(file)?.let(::hasSyntaxErrors) == true }.toList()
        return if (broken.isEmpty()) null else "from ${names(broken)}: ${if (broken.size == 1) "it has" else "they have"} syntax errors"
    }

    fun hasSyntaxErrors(file: PsiFile): Boolean = PsiTreeUtil.findChildOfType(file, PsiErrorElement::class.java) != null

    /** What the Overview says isn't read at all, a line each. */
    fun lines(project: Project, map: ChangeMap): List<String> {
        val scope = GlobalSearchScope.projectScope(project)
        val foreign = languages.mapNotNull { (extension, language) -> FilenameIndex.getAllFilesByExt(project, extension, scope).size.takeIf { it > 0 }?.let { language to it } }
        val outside = outside(project).count { it.extension == "java" }
        val broken = map.files.filter { it.syntaxErrors }.map { it.file.path.substringAfterLast('/') }
        val binary = map.files.filter { it.file.binary && it.isJava }.map { it.file.path.substringAfterLast('/') }
        val failed = map.files.filter { it.failed }.map { it.file.path.substringAfterLast('/') }
        return listOfNotNull(
            foreign.takeIf { it.isNotEmpty() }?.let { found ->
                val last = found.last().second
                "${found.joinToString(", ") { (language, files) -> "$files $language" }} ${plural(last, "file")}: calls and tests in ${if (found.size == 1 && last == 1) "it" else "them"} aren't found"
            },
            outside.takeIf { it > 0 }?.let { "$it Java ${plural(it, "file")} outside the project's source folders: calls in ${if (it == 1) "it" else "them"} aren't found" },
            broken.takeIf { it.isNotEmpty() }?.let { "Syntax errors in ${listed(it)}: what changed there may be wrong" },
            binary.takeIf { it.isNotEmpty() }?.let { "${listed(it)}: binary to git, so not compared" },
            failed.takeIf { it.isNotEmpty() }?.let { "${listed(it)} couldn't be compared, so what changed there isn't shown (IntelliJ's log says why)" },
        )
    }

    /** Files no source folder holds, as in a module that isn't imported. IntelliJ's index of words leaves them out. */
    private fun outside(project: Project): List<VirtualFile> = CachedValuesManager.getManager(project).getCachedValue(project) {
        val scope = GlobalSearchScope.projectScope(project)
        val index = ProjectFileIndex.getInstance(project)
        val files = (languages.keys + "java").flatMap { FilenameIndex.getAllFilesByExt(project, it, scope) }
            .filter { (it.extension != "java" || "/src/main/java/" in it.path) && !index.isInSourceContent(it) }
        CachedValueProvider.Result.create(files, VirtualFileManager.VFS_STRUCTURE_MODIFICATIONS, ProjectRootManager.getInstance(project))
    }

    private val WORDS = Key.create<Pair<Long, Set<String>>>("reviewbuddy.words")

    /** The words of a file that no index has: read once, and again when the file changes. */
    private fun wordsOf(file: VirtualFile): Set<String> {
        file.getUserData(WORDS)?.let { (stamp, words) -> if (stamp == file.modificationStamp) return words }
        ProgressManager.checkCanceled()
        val words = Regex("[\\p{L}\\p{N}_$]+").findAll(LoadTextUtil.loadText(file)).mapTo(HashSet()) { it.value }
        file.putUserData(WORDS, file.modificationStamp to words)
        return words
    }

    /** By the index of words: no file is opened. */
    private fun filesWith(project: Project, word: String): Set<VirtualFile> {
        val found = LinkedHashSet<VirtualFile>()
        PsiSearchHelper.getInstance(project).processCandidateFilesForText(GlobalSearchScope.projectScope(project), UsageSearchContext.ANY, true, word, CommonProcessors.CollectProcessor(found))
        return found
    }

    private fun isMain(project: Project, file: VirtualFile): Boolean = PsiManager.getInstance(project).findFile(file)?.let(ProjectCode::isTest) == false

    private fun names(files: List<VirtualFile>): String = listed(files.map { it.name }.distinct().sorted())

    private fun listed(names: List<String>): String = if (names.size <= 2) names.joinToString(" and ") else "${names[0]} and ${names.size - 1} more"
}
