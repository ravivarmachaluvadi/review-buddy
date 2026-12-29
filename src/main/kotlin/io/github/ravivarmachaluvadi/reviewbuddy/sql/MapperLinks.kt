package io.github.ravivarmachaluvadi.reviewbuddy.sql

import com.intellij.openapi.project.Project
import com.intellij.psi.PsiMethod
import com.intellij.psi.search.GlobalSearchScope
import io.github.ravivarmachaluvadi.reviewbuddy.graph.MethodNode
import io.github.ravivarmachaluvadi.reviewbuddy.graph.ProjectCode
import io.github.ravivarmachaluvadi.reviewbuddy.psi.MemberLocator

/**
 * What ties a mapper XML statement to the Java code (phase 4f-2): MyBatis runs statement `id` of the mapper whose
 * namespace is `shop.OrderMapper` when code calls `OrderMapper.id(…)`; and a statement runs the `<sql>` fragments it
 * `<include>`s.
 */
object MapperLinks {

    private val comment = Regex("<!--.*?-->", setOf(RegexOption.DOT_MATCHES_ALL))
    private val include = Regex("""<include\b[^>]*?\brefid\s*=\s*["']([^"']+)["']""", RegexOption.IGNORE_CASE)

    /**
     * The mapper interface methods statement [id] belongs to: the methods named [id] of the class [namespace] names, in
     * this project's main code. Empty when the class or the method isn't there. Call inside a read action.
     */
    fun methods(project: Project, namespace: String, id: String): List<PsiMethod> {
        val cls = MemberLocator.classes(project, namespace, GlobalSearchScope.projectScope(project)).firstOrNull() ?: return emptyList()
        return cls.findMethodsByName(id, false).filter { ProjectCode.isSource(it) && !ProjectCode.isTest(it) }
    }

    /**
     * The statements of [file] (not fragments) that use fragment [fragmentId]: they include it by its id or by
     * `namespace.id`, or include a fragment that does. An include inside a comment doesn't count; a fragment of another
     * mapper file isn't followed.
     */
    fun including(file: MapperFile, fragmentId: String): List<MapperStatement> {
        val reaching = mutableSetOf(fragmentId)
        val fragments = file.statements.filter { it.tag == "sql" }
        do {
            val more = fragments.filter { it.id !in reaching && includes(file, it).any(reaching::contains) }.map { it.id }
            reaching += more
        } while (more.isNotEmpty())
        return file.statements.filter { it.tag != "sql" && includes(file, it).any(reaching::contains) }
    }

    /** The fragment ids [statement] includes, written as `id` or as `namespace.id` of its own file. */
    private fun includes(file: MapperFile, statement: MapperStatement): Set<String> =
        include.findAll(comment.replace(statement.text, "")).map { it.groupValues[1].trim().removePrefix("${file.namespace}.") }.toSet()

    /**
     * A statement as a step of a flow: "OrderMapper: select findOpen", the same words as the change map's member, opening
     * its line in [filePath] (the local file's full path; null when unknown).
     */
    fun node(namespace: String, statement: MapperStatement, filePath: String?): MethodNode =
        MethodNode(MapperStatements.key(namespace, statement.id), label(namespace, statement.label), filePath, statement.line, sql = true)

    /** "OrderMapper: select findOpen" for [label] "select findOpen" in the mapper of `shop.OrderMapper`. */
    fun label(namespace: String, label: String): String = "${namespace.substringAfterLast('.')}: $label"
}
