package io.github.ravivarmachaluvadi.reviewbuddy.sql

/**
 * One statement of a MyBatis mapper XML file, e.g. `<select id="findOpen">…</select>`, or an `<sql id="…">` fragment that
 * statements `<include>`.
 *
 * @param tag `select`, `insert`, `update`, `delete` or `sql`, in lower case
 * @param line 0-based line of its opening tag
 * @param offset where its opening tag starts in the text (with Windows line ends turned into `\n`)
 * @param text the whole element, from its opening tag to its closing one
 */
data class MapperStatement(val tag: String, val id: String, val line: Int, val offset: Int, val text: String) {

    /** What the reviewer reads: "select findOpen". */
    val label: String get() = "$tag $id"
}

/** A mapper XML file: the interface it belongs to ([namespace], a full class name) and its statements in file order. */
data class MapperFile(val namespace: String, val statements: List<MapperStatement>) {

    fun statement(id: String): MapperStatement? = statements.firstOrNull { it.id == id }
}

/**
 * Reads MyBatis mapper XML from its text alone (nothing is resolved). The change map, the query rule, the ticks and the
 * editor all read statements with it, so they agree on what a statement is.
 *
 * Text, not an XML parser: a file in the middle of an edit may not be well-formed, and the lines and offsets must be the
 * file's own. Comments are blanked out first (same length, line ends kept), so a commented-out statement isn't one.
 */
object MapperXml {

    private val options = setOf(RegexOption.DOT_MATCHES_ALL, RegexOption.IGNORE_CASE)
    private val comment = Regex("<!--.*?-->", setOf(RegexOption.DOT_MATCHES_ALL))
    private val mapper = Regex("""<mapper\b([^>]*)>""", options)
    private val namespace = Regex("""\bnamespace\s*=\s*["']([^"']*)["']""")
    private val statement = Regex("""<(select|insert|update|delete|sql)\b([^>]*)>.*?</\1\s*>""", options)
    private val id = Regex("""\bid\s*=\s*["']([^"']+)["']""")

    /** Null when [text] isn't a MyBatis mapper: it has no `<mapper namespace="…">` (MyBatis itself requires one). */
    fun parse(text: String?): MapperFile? {
        if (text == null) return null
        val source = text.replace("\r\n", "\n").replace('\r', '\n')
        val blanked = comment.replace(source) { match -> match.value.replace(Regex("[^\n]"), " ") }
        val root = mapper.find(blanked) ?: return null
        val name = namespace.find(root.groupValues[1])?.groupValues?.get(1)?.trim()?.takeIf(String::isNotEmpty) ?: return null

        val found = LinkedHashMap<String, MapperStatement>()
        for (match in statement.findAll(blanked, root.range.last + 1)) {
            val statementId = id.find(match.groupValues[2])?.groupValues?.get(1) ?: continue
            val start = match.range.first
            val line = source.substring(0, start).count { it == '\n' }
            // The first statement with an id wins, as MyBatis reports a duplicate rather than picking the second
            found.putIfAbsent(statementId, MapperStatement(match.groupValues[1].lowercase(), statementId, line, start, source.substring(match.range)))
        }
        return MapperFile(name, found.values.toList())
    }
}
