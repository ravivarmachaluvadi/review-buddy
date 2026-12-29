package io.github.ravivarmachaluvadi.reviewbuddy.hints.rules

import com.intellij.psi.PsiClass
import com.intellij.psi.PsiMethod
import io.github.ravivarmachaluvadi.reviewbuddy.hints.Hint
import io.github.ravivarmachaluvadi.reviewbuddy.hints.HintKind
import io.github.ravivarmachaluvadi.reviewbuddy.psi.JavaMembers
import io.github.ravivarmachaluvadi.reviewbuddy.psi.MemberType
import io.github.ravivarmachaluvadi.reviewbuddy.sql.MapperXml

/**
 * Queries the branch adds, changes or removes:
 * - a method written with a query annotation (`@Query`, `@NativeQuery`, MyBatis `@Select`…), in any class;
 * - a method with no body in a Spring Data repository (an interface extending `…Repository`): Spring builds its query
 *   from the method's name;
 * - a method of a `@Repository` class (hand-written data access);
 * - each statement of a MyBatis mapper XML file (phase 4f-1: one hint per statement, about it, so the Hints tab opens it
 *   and a rule's hints on one same edit collapse), or the file once when only its other parts changed.
 */
internal object RepositoryQueryRule : HintRule {

    private val queryAnnotations = setOf(
        "Query", "NativeQuery", "Procedure", "Select", "Insert", "Update", "Delete",
        "SelectProvider", "InsertProvider", "UpdateProvider", "DeleteProvider",
    )

    /** Java files, and any XML file: a mapper is known by its `<mapper namespace>`, wherever it is. */
    override fun reads(path: String) = path.endsWith(".java") || path.endsWith(".xml")

    override fun check(file: ChangedText): List<Hint> = when {
        file.path.endsWith(".xml") -> mapperXml(file)
        file.isJava -> javaQueries(file)
        else -> emptyList()
    }

    private fun javaQueries(file: ChangedText): List<Hint> = file.members
        .filter { it.type == MemberType.METHOD }
        .mapNotNull { member ->
            val method = (file.branchOf(member) ?: file.baseOf(member)) as? PsiMethod ?: return@mapNotNull null
            val source = source(method) ?: return@mapNotNull null
            file.hint(HintKind.REPOSITORY_QUERY, "${Code.describe(member)} ${Code.verb(member)}: $source", member)
        }

    /**
     * What decides [method]'s query, to tell a changed one from the same one (phase 7a): its query annotation, or for a Spring
     * Data method with none its header. Null when it has no query of its own.
     */
    fun query(method: PsiMethod): List<String>? {
        Code.annotation(method, queryAnnotations)?.let { return JavaMembers.tokens(it) }
        return if (method.body == null && method.containingClass?.let(::isSpringDataRepository) == true) listOf(JavaMembers.methodHeader(method), method.name) else null
    }

    private fun source(method: PsiMethod): String? {
        val cls = method.containingClass
        Code.annotation(method, queryAnnotations)?.let { return "query written in @${it.nameReferenceElement?.referenceName}" }
        if (cls != null && isSpringDataRepository(cls) && method.body == null) return "query made from the method name"
        if (cls != null && Code.annotation(cls, setOf("Repository")) != null) return "data access in a @Repository class"
        return null
    }

    private fun isSpringDataRepository(cls: PsiClass): Boolean =
        cls.isInterface && (
            cls.extendsList?.referenceElements.orEmpty().any { it.referenceName?.endsWith("Repository") == true } ||
                Code.annotation(cls, setOf("RepositoryDefinition", "Repository")) != null
            )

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
