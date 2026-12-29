package io.github.ravivarmachaluvadi.reviewbuddy.hints.rules

import com.intellij.openapi.project.Project
import com.intellij.openapi.roots.ProjectRootManager
import com.intellij.psi.PsiAnonymousClass
import com.intellij.psi.PsiClass
import com.intellij.psi.PsiField
import com.intellij.psi.PsiJavaCodeReferenceElement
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

    /**
     * What the interface [cls] extends outside the project's source folders, also through its parents inside them: for each, the names it can have in full
     * (phase 7p). gravitee's `UserRepository extends CrudRepository` means an interface of gravitee, not Spring Data's.
     */
    fun outside(cls: PsiClass): List<List<String>> {
        val outside = ArrayList<List<String>>()
        val inside = linkedSetOf(cls)
        var next = 0
        while (next < inside.size) {
            for (reference in inside.elementAt(next++).extendsList?.referenceElements.orEmpty()) {
                val names = names(reference)
                names.firstNotNullOfOrNull(::find)?.let(inside::add) ?: outside.add(names)
            }
        }
        return outside
    }

    private fun parentOf(cls: PsiClass): PsiClass? {
        val reference = (cls as? PsiAnonymousClass)?.baseClassReference ?: cls.extendsList?.referenceElements?.firstOrNull() ?: return null
        return names(reference).firstNotNullOfOrNull(::find)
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

    companion object {
        private const val MAX_DEPTH = 5

        /** The full names that the class or annotation at [reference] can have: imported by name, else in the file's package or a `*` import. */
        fun names(reference: PsiJavaCodeReferenceElement): List<String> {
            val written = reference.text.substringBefore('<').filterNot(Char::isWhitespace)
            val file = reference.containingFile as? PsiJavaFile
            if ('.' in written || file == null) return listOf(written)
            val imports = file.importList?.importStatements.orEmpty().map { it.isOnDemand to it.importReference?.text?.filterNot(Char::isWhitespace).orEmpty() }
            imports.firstOrNull { (onDemand, name) -> !onDemand && name.substringAfterLast('.') == written }?.let { return listOf(it.second) }
            val packages = listOf(file.packageName) + imports.filter { it.first }.map { it.second }
            return packages.map { if (it.isEmpty()) written else "$it.$written" }
        }
    }
}
