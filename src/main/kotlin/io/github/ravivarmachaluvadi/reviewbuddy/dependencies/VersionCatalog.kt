package io.github.ravivarmachaluvadi.reviewbuddy.dependencies

/** A library or plugin of a version catalog. [ref] is the key in `[versions]` its version comes from, [version] one of its own. */
internal class CatalogEntry(val alias: String, val name: String, val ref: String?, val version: String?, val line: Int)

internal class CatalogVersion(val key: String, val text: String, val line: Int)

/**
 * A Gradle version catalog (`gradle/libs.versions.toml`) read from its text. Scripts write an alias with dots, `libs.jackson.core`
 * for `jackson-core`, so the maps are by [accessor].
 */
internal class VersionCatalog(
    val versions: Map<String, CatalogVersion>,
    val libraries: Map<String, CatalogEntry>,
    val plugins: Map<String, CatalogEntry>,
    val bundles: Map<String, List<String>>,
) {
    companion object {

        fun accessor(alias: String): String = alias.replace('-', '.').replace('_', '.')

        fun parse(text: String): VersionCatalog {
            val toml = Toml.parse(text)
            fun table(name: String) = (toml.values[name] as? Toml.Table)?.values.orEmpty()
            fun entries(table: String, name: (Toml.Value) -> String?) = table(table).mapNotNull { (alias, value) ->
                val named = name(value) ?: return@mapNotNull null
                val version = (value as? Toml.Table)?.values?.get("version")
                val ref = ((version as? Toml.Table)?.values?.get("ref") as? Toml.Text)?.text
                accessor(alias) to CatalogEntry(alias, named, ref, if (ref == null) version(version) ?: short(value, table) else null, value.line)
            }.toMap()
            return VersionCatalog(
                table("versions").mapNotNull { (key, value) -> version(value)?.let { accessor(key) to CatalogVersion(key, it, value.line) } }.toMap(),
                entries("libraries") { value ->
                    if (value is Toml.Text) value.text.split(':').takeIf { it.size >= 2 }?.let { "${it[0]}:${it[1]}" }
                    else value.text("module") ?: value.text("group")?.let { group -> value.text("name")?.let { "$group:$it" } }
                },
                entries("plugins") { value -> if (value is Toml.Text) value.text.substringBefore(':') else value.text("id") },
                table("bundles").mapNotNull { (name, value) -> (value as? Toml.Items)?.let { items -> accessor(name) to items.items.filterIsInstance<Toml.Text>().map { accessor(it.text) } } }.toMap(),
            )
        }

        /** `"1.0"`, or a rich version: the one Gradle prefers. */
        private fun version(value: Toml.Value?): String? = if (value is Toml.Text) value.text else listOf("prefer", "require", "strictly").firstNotNullOfOrNull { value?.text(it) }

        /** The version in `"group:name:version"` or `"plugin:version"`. */
        private fun short(value: Toml.Value, table: String): String? = (value as? Toml.Text)?.text?.split(':')?.getOrNull(if (table == "plugins") 1 else 2)

        private fun Toml.Value.text(key: String): String? = ((this as? Toml.Table)?.values?.get(key) as? Toml.Text)?.text
    }
}

/** As much of TOML as version catalogs use: tables, texts, lists and `{ inline = "tables" }`. Lines that can't be read are left out. */
internal object Toml {

    sealed interface Value {
        val line: Int
    }

    class Text(val text: String, override val line: Int) : Value
    class Items(val items: List<Value>, override val line: Int) : Value
    class Table(override val line: Int) : Value {
        val values = LinkedHashMap<String, Value>()
    }

    fun parse(text: String): Table = Reader(text.removePrefix("\uFEFF")).file()

    private const val DEEPEST = 50

    private class Reader(private val text: String) {
        private var at = 0
        private var line = 0

        fun file(): Table {
            val top = Table(0)
            var table = top
            while (skipBlank(lines = true)) {
                if (text[at] == '[') {
                    while (at < text.length && text[at] == '[') at++
                    table = below(top, key())
                } else {
                    pair(table)
                }
                skipLine()
            }
            return top
        }

        private fun pair(table: Table, depth: Int = 0): Boolean {
            val key = key()
            if (key.isEmpty() || !skipBlank(lines = false) || text[at] != '=') return false
            at++
            val value = value(depth) ?: return false
            below(table, key.dropLast(1)).values[key.last()] = value
            return true
        }

        private fun below(table: Table, key: List<String>): Table = key.fold(table) { up, part -> up.values[part] as? Table ?: Table(line).also { up.values[part] = it } }

        /** `a`, `"a"` or `a.b`. */
        private fun key(): List<String> {
            val parts = ArrayList<String>()
            while (skipBlank(lines = false)) {
                val c = text[at]
                if (c == '"' || c == '\'') {
                    parts += quoted(c)
                } else {
                    val from = at
                    while (at < text.length && (text[at].isLetterOrDigit() || text[at] == '-' || text[at] == '_')) at++
                    if (from == at) return emptyList()
                    parts += text.substring(from, at)
                }
                if (!skipBlank(lines = false) || text[at] != '.') return parts
                at++
            }
            return parts
        }

        private fun value(depth: Int = 0): Value? {
            if (depth > DEEPEST || !skipBlank(lines = false)) return null
            val start = line
            when (val c = text[at]) {
                '"', '\'' -> return Text(quoted(c), start)
                '[' -> {
                    at++
                    val items = ArrayList<Value>()
                    while (skipBlank(lines = true) && text[at] != ']') if (text[at] == ',') at++ else items += value(depth + 1) ?: return null
                    at++
                    return Items(items, start)
                }
                '{' -> {
                    at++
                    val table = Table(start)
                    while (skipBlank(lines = true) && text[at] != '}') if (text[at] == ',') at++ else if (!pair(table, depth + 1)) return null
                    at++
                    return table
                }
                else -> { // a number, true or false: no version, but the line goes on
                    val from = at
                    while (at < text.length && text[at] !in ",]}#\r\n") at++
                    return if (from == at) null else Items(emptyList(), start)
                }
            }
        }

        private fun quoted(quote: Char): String {
            val from = ++at
            while (at < text.length && text[at] != quote && text[at] != '\n') at++
            return text.substring(from, at).also { if (text.getOrNull(at) == quote) at++ }
        }

        /** Past spaces and comments, and line ends if [lines]. False at the end of the text. */
        private fun skipBlank(lines: Boolean): Boolean {
            while (at < text.length) {
                val c = text[at]
                when {
                    c == '#' && lines -> while (at < text.length && text[at] != '\n') at++
                    c == '\n' && lines -> { line++; at++ }
                    c != '\n' && c.isWhitespace() -> at++
                    else -> return true
                }
            }
            return false
        }

        private fun skipLine() {
            while (at < text.length && text[at] != '\n') at++
        }
    }
}
