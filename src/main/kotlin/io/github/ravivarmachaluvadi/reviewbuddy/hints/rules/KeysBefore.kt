package io.github.ravivarmachaluvadi.reviewbuddy.hints.rules

import io.github.ravivarmachaluvadi.reviewbuddy.hints.ConfigKeys

/**
 * The keys each application's configuration set before the branch, also in the files the branch didn't touch (phase 8h): a class that begins to
 * read one of them asks for nothing new. A file for one profile doesn't count: the others can still lack the key.
 *
 * An application is the folder with `src/main` in it. One with no such file, as a library has none, takes every application's.
 *
 * @param texts the base version of each file that [counts], by its path
 */
internal class KeysBefore(texts: Map<String, String>) {

    private val keys: Map<String, Set<String>> = texts.entries.groupBy { application(it.key) }.mapValues { (_, files) -> files.flatMap { (path, text) -> read(path, text) }.toSet() }

    /** Whether the code at [path] found [key] set. Asked for `order.max-percent`, Spring takes `order.maxPercent` too, but not the other way round. */
    fun has(path: String, key: String): Boolean {
        val name = key.substringBefore('[')
        val set = keys[application(path)] ?: keys.values.flatten().toSet()
        return name in set || !name.contains(NOT_CANONICAL) && set.any { plain(it) == plain(name) }
    }

    private fun application(path: String) = path.substringBefore(MAIN)

    private fun read(path: String, text: String): Set<String> = (if (path.endsWith(".properties")) ConfigKeys.properties(text) else ConfigKeys.yaml(text)).keys

    private fun plain(key: String) = key.lowercase().filterNot { it == '-' || it == '_' }

    companion object {
        private const val MAIN = "src/main/"
        private val FILE = Regex("""(application|bootstrap)\.(ya?ml|properties)""")
        private val NOT_CANONICAL = Regex("[A-Z_]")

        fun counts(path: String): Boolean = MAIN in path && FILE.matches(path.substringAfterLast('/'))
    }
}
