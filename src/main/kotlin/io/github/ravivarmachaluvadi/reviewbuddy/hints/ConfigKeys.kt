package io.github.ravivarmachaluvadi.reviewbuddy.hints

import java.io.StringReader
import java.util.Properties

/**
 * The keys a Spring config file sets, each with the 0-based line it first appears on, e.g. `discount.max-percent` → 6.
 * Mostly the keys matter, so this is a small line reader rather than a full YAML parser (no new library). The values are
 * read only to find the names of topics and queues (phase 7c), and never leave the project:
 *
 * - YAML: nested keys joined with dots; a key holding a list or a block of text (`|`, `>`) is one key, and whatever is
 *   inside it is skipped; several documents (`---`) give the keys of all of them. Since phase 4h-3, as Spring (SnakeYAML)
 *   reads them: anchors, aliases and merge keys (`<<: *defaults`, `<<: [*a, *b]`), a merged key under every map that
 *   merges it, at the `<<` line, unless that map writes the key itself; flow maps (`retry: {max: 3}` is `retry.max`), on
 *   one line or spread over several, each key at its own line; `{}` and flow lists (`[a, b]`, also over several lines)
 *   are one key. Not handled: keys holding `:`, complex keys (`? `), a flow map on the line after its key.
 * - Properties: `key=value`, `key: value`, `key value`, `\` line continuations, `#` and `!` comments.
 */
object ConfigKeys {

    /** `key:` or `key: value`; the key may be quoted, else spaces can follow it. A `:` inside a value (`url: jdbc:x`) is part of the value. */
    internal val yamlKey = Regex("""("[^"]*"|'[^']*'|[^\s#'"][^:#]*+)\s*:(?:\s+(.*))?""")

    /** `orders-placed`, `ordersPlaced` and `ORDERS_PLACED` are one key to Spring. */
    fun plain(key: String): String = key.lowercase().filterNot { it == '-' || it == '_' }

    fun yaml(text: String): Map<String, Int> = YamlKeys(text.lines()).read()

    /**
     * Every value each key has, over all documents of the file; null for one that isn't a single value on one line (a list, a
     * block of text, nothing).
     */
    fun yamlValues(text: String): Map<String, Set<String?>> = YamlKeys(text.lines()).also { it.read() }.values

    /** The same for a properties file, read as Java reads it. */
    fun propertyValues(text: String): Map<String, Set<String?>> {
        val found = LinkedHashMap<String, LinkedHashSet<String?>>()
        val reader = object : Properties() {
            override fun put(key: Any?, value: Any?): Any? {
                found.getOrPut(key.toString()) { LinkedHashSet() } += value?.toString()
                return null
            }
        }
        try {
            reader.load(StringReader(text))
        } catch (_: IllegalArgumentException) {
            // A broken \uXXXX: what was read before it counts
        }
        return found
    }

    fun properties(text: String): Map<String, Int> {
        val keys = LinkedHashMap<String, Int>()
        var continued = false
        text.lines().forEachIndexed { index, raw ->
            if (continued) {
                continued = endsWithContinuation(raw)
                return@forEachIndexed
            }
            val line = raw.trimStart()
            if (line.isEmpty() || line.startsWith("#") || line.startsWith("!")) return@forEachIndexed
            val key = StringBuilder()
            var i = 0
            while (i < line.length) {
                val c = line[i]
                if (c == '\\' && i + 1 < line.length) {
                    key.append(line[i + 1])
                    i += 2
                    continue
                }
                if (c == '=' || c == ':' || c.isWhitespace()) break
                key.append(c)
                i++
            }
            if (key.isNotEmpty()) keys.putIfAbsent(key.toString(), index)
            continued = endsWithContinuation(raw)
        }
        return keys
    }

    /** An odd number of backslashes at the end: the value goes on on the next line. */
    private fun endsWithContinuation(line: String): Boolean = line.trimEnd().takeLastWhile { it == '\\' }.length % 2 == 1
}
