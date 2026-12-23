package io.github.ravivarmachaluvadi.reviewbuddy.hints.rules

import com.intellij.openapi.project.Project
import com.intellij.openapi.roots.ProjectRootManager
import com.intellij.psi.PsiAnonymousClass
import com.intellij.psi.PsiClass
import com.intellij.psi.PsiField
import com.intellij.psi.PsiJavaFile
import com.intellij.psi.PsiManager
import com.intellij.psi.PsiModifier

/**
 * The classes a class extends, found by the names written in the code (the `extends` clause, the file's imports and
 * package) in the project's source folders, file by file: no index is needed, so it works before IntelliJ has indexed
 * the project, as the rules do (phase 4h-3). A parent in a library jar, or in a repository that isn't the open project,
 * isn't found. The parent is read as it is in the working tree, for the base version of a file too.
 */
internal class ParentClasses(private val project: Project) {

    private val roots by lazy { ProjectRootManager.getInstance(project).contentSourceRoots.toList() }
    private val found = HashMap<String, PsiClass?>()

    /** The field [name] that [cls] inherits (not a private one), from the nearest parent class that declares it. */
    fun inheritedField(cls: PsiClass, name: String): PsiField? {
        val seen = HashSet<PsiClass>()
        var current = cls
        repeat(MAX_DEPTH) {
            val parent = parentOf(current) ?: return null
            if (!seen.add(parent)) return null
            parent.fields.firstOrNull { it.name == name && !it.hasModifierProperty(PsiModifier.PRIVATE) }?.let { return it }
            current = parent
        }
        return null
    }

    private fun parentOf(cls: PsiClass): PsiClass? {
        val reference = (cls as? PsiAnonymousClass)?.baseClassReference ?: cls.extendsList?.referenceElements?.firstOrNull() ?: return null
        val written = reference.text.substringBefore('<').filterNot(Char::isWhitespace)
        val file = cls.containingFile as? PsiJavaFile ?: return null
        return candidates(written, file).firstNotNullOfOrNull(::find)
    }

    /** Where a class written as [written] in [file] can be: imported by name, else in the file's package or a `*` import. */
    private fun candidates(written: String, file: PsiJavaFile): List<String> {
        if ('.' in written) return listOf(written)
        val imports = file.importList?.importStatements.orEmpty().map { it.isOnDemand to it.importReference?.text?.filterNot(Char::isWhitespace).orEmpty() }
        imports.firstOrNull { (onDemand, name) -> !onDemand && name.substringAfterLast('.') == written }?.let { return listOf(it.second) }
        val packages = listOf(file.packageName) + imports.filter { it.first }.map { it.second }
        return packages.map { if (it.isEmpty()) written else "$it.$written" }
    }

    private fun find(qualifiedName: String): PsiClass? {
        if (qualifiedName in found) return found[qualifiedName]
        val path = qualifiedName.replace('.', '/') + ".java"
        val file = roots.firstNotNullOfOrNull { it.findFileByRelativePath(path) }
        val cls = file?.let { PsiManager.getInstance(project).findFile(it) as? PsiJavaFile }?.classes
            ?.firstOrNull { it.name == qualifiedName.substringAfterLast('.') }
        found[qualifiedName] = cls
        return cls
    }

    private companion object {
        const val MAX_DEPTH = 5
    }
}
