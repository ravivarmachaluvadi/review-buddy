package io.github.ravivarmachaluvadi.reviewbuddy.graph

import io.github.ravivarmachaluvadi.reviewbuddy.changes.ChangeMap
import io.github.ravivarmachaluvadi.reviewbuddy.changes.ImportanceGroups
import io.github.ravivarmachaluvadi.reviewbuddy.changes.OverviewText.plural
import java.nio.file.Path

/**
 * Which modules a branch touches, and in which others its flows start (phase 8g): a change in a shared module is met in places its files don't
 * name. A module is the folder before `src`, the same as in a row's short place, so nothing has to be imported or indexed for it.
 */
object ModuleText {

    /** So many are named; the rest are counted. */
    private const val NAMED = 5

    /** "Touches 2: shop-core, shop-rest" and "Its flows start in 1 other: shop-app"; empty for a project of one module. [root]: the repository's folder. */
    fun lines(map: ChangeMap, flows: FlowMap?, root: Path): List<String> {
        val top = root.toString().replace('\\', '/').trimEnd('/') + "/"
        val touched = map.files.map { it.file.path }.filterNot(ImportanceGroups::isTestPath).mapNotNull(::module).toSortedSet()
        val starts = flows?.flows.orEmpty().mapNotNull { it.root.method.filePath }.filter { it.startsWith(top, ignoreCase = true) }.mapNotNull { module(it.substring(top.length)) }.toSortedSet()
        val others = starts - touched
        // A change of none, a script or a document, says nothing here; and with one in all there is nothing to tell apart
        if (touched.isEmpty() || touched.size + others.size < 2) return emptyList()
        val names = names(touched + others, root.fileName?.toString().orEmpty())
        fun list(modules: Collection<String>) = modules.map(names::getValue).sorted().let { all -> all.take(NAMED).joinToString(", ") + if (all.size > NAMED) " and ${all.size - NAMED} more" else "" }
        return listOfNotNull(
            "Touches ${touched.size}: ${list(touched)}",
            "Its flows start in ${others.size} ${plural(others.size, "other")}: ${list(others)}".takeIf { others.isNotEmpty() },
        )
    }

    /** The path before `src`: "" when that is the repository itself; null without one. */
    private fun module(path: String): String? {
        val folders = path.split('/').dropLast(1)
        val src = folders.indexOf("src")
        return if (src < 0) null else folders.take(src).joinToString("/")
    }

    /** Each by its last folder, and by as many before that as it takes to tell two of one name apart. The repository's own by its folder, [top]. */
    private fun names(modules: Set<String>, top: String): Map<String, String> {
        fun last(module: String, folders: Int) = module.split('/').takeLast(folders).joinToString("/").ifEmpty { top }
        return modules.associateWith { module ->
            (1..module.count { it == '/' } + 1).map { last(module, it) to it }.firstOrNull { (name, folders) -> modules.none { it != module && last(it, folders) == name } }?.first ?: module
        }
    }
}
