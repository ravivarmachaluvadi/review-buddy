package io.github.ravivarmachaluvadi.reviewbuddy.hints.rules

import com.intellij.psi.PsiAnnotation
import com.intellij.psi.PsiMethod
import io.github.ravivarmachaluvadi.reviewbuddy.hints.Hint
import io.github.ravivarmachaluvadi.reviewbuddy.hints.HintKind
import io.github.ravivarmachaluvadi.reviewbuddy.psi.JavaMembers
import io.github.ravivarmachaluvadi.reviewbuddy.psi.MemberType
import io.github.ravivarmachaluvadi.reviewbuddy.sql.MapperXml

/**
 * Queries the branch adds, changes or removes:
 * - a method written with a query annotation (`@Query`, `@NativeQuery`, MyBatis `@Select`…), in any class;
 * - a method with no body in a Spring Data repository (an interface below one of Spring Data's or Micronaut Data's, also through parents
 *   in the project's source folders, phase 7p): the query is made from the method's name;
 * - a method of a `@Repository` class or interface (hand-written data access);
 * - each statement of a MyBatis mapper XML file (phase 4f-1: one hint per statement, about it, so the Hints tab opens it
 *   and a rule's hints on one same edit collapse), or the file once when only its other parts changed.
 */
internal object RepositoryQueryRule : HintRule {

    private val queryAnnotations = setOf(
        "Query", "NativeQuery", "Procedure", "Select", "Insert", "Update", "Delete",
        "SelectProvider", "InsertProvider", "UpdateProvider", "DeleteProvider",
    )

    /** Packages with annotations of the same names that are no query. */
    private val entryPoints = listOf("io.micronaut.http.", "org.eclipse.microprofile.graphql.")

    /** Packages whose repositories make a query from a method's name. */
    private val springData = listOf("org.springframework.data.", "io.micronaut.data.")

    /** Java files, and any XML file: a mapper is known by its `<mapper namespace>`, wherever it is. */
    override fun reads(path: String) = path.endsWith(".java") || path.endsWith(".xml")

    override fun check(file: ChangedText): List<Hint> = when {
        file.path.endsWith(".xml") -> mapperXml(file)
        file.isJava -> javaQueries(file)
        else -> emptyList()
    }

    private fun javaQueries(file: ChangedText): List<Hint> = file.compared
        .filter { it.type == MemberType.METHOD }
        .mapNotNull { member ->
            val method = (file.branchOf(member) ?: file.baseOf(member)) as? PsiMethod ?: return@mapNotNull null
            val source = source(method, file.parents) ?: return@mapNotNull null
            file.hint(HintKind.REPOSITORY_QUERY, "${Code.describe(member)} ${Code.verb(member)}: $source", member)
        }

    /**
     * What decides [method]'s query, to tell a changed one from the same one (phase 7a): its query annotation, or for a Spring
     * Data method with none its header. Null when it has no query of its own.
     */
    fun query(method: PsiMethod): List<String>? {
        written(method)?.let { return JavaMembers.tokens(it) }
        return madeFromTheName(method, ParentClasses(method.project))?.let { listOf(JavaMembers.methodHeader(method), method.name) }
    }

    private fun source(method: PsiMethod, parents: ParentClasses): String? {
        written(method)?.let { return "query written in @${it.nameReferenceElement?.referenceName}" }
        madeFromTheName(method, parents)?.let { return it }
        val cls = method.containingClass?.takeIf { Code.annotation(it, setOf("Repository")) != null } ?: return null
        return "data access in a @Repository ${if (cls.isInterface) "interface" else "class"}"
    }

    /** The annotation with [method]'s query; not Micronaut's `@Delete` above a controller's method, nor a GraphQL `@Query` (phase 7p). */
    private fun written(method: PsiMethod): PsiAnnotation? = method.modifierList.annotations.firstOrNull { annotation ->
        val reference = annotation.nameReferenceElement
        reference?.referenceName in queryAnnotations && ParentClasses.names(reference!!).none { name -> entryPoints.any(name::startsWith) }
    }

    /** Says that Spring Data makes [method]'s query from its name, and what that depends on when a parent is in a library; null: it doesn't. */
    private fun madeFromTheName(method: PsiMethod, parents: ParentClasses): String? {
        val cls = method.containingClass?.takeIf { it.isInterface && method.body == null } ?: return null
        val made = "query made from the method name"
        if (Code.annotation(cls, setOf("RepositoryDefinition")) != null) return made
        val above = parents.outside(cls).filter { it.first().endsWith("Repository") }
        if (above.any { names -> names.any { name -> springData.any(name::startsWith) } }) return made
        return above.firstOrNull { names -> names.none { it.startsWith("org.springframework.") } }?.let { "$made, if ${it.first().substringAfterLast('.')} is one of Spring Data's" }
    }

    /**
     * "OrderMapper.xml: select findOpen changed" for each statement the change map found added, changed or removed
     * (whitespace-only changes left out). When none did but the file did, one hint on the file: a result map or the
     * namespace changed.
     */
    private fun mapperXml(file: ChangedText): List<Hint> {
        if (MapperXml.parse(file.input.baseText) == null && MapperXml.parse(file.input.branchText) == null) return emptyList()
        val statements = file.members.filter { it.isStatement }
        if (statements.isEmpty()) {
            if (file.input.baseText == file.input.branchText) return emptyList()
            return listOf(file.fileHint(HintKind.REPOSITORY_QUERY, "${file.fileName} changed outside its statements (result maps, namespace)"))
        }
        return statements.map { file.hint(HintKind.REPOSITORY_QUERY, "${file.fileName}: ${it.signature} ${Code.verb(it)}", it) }
    }
}
