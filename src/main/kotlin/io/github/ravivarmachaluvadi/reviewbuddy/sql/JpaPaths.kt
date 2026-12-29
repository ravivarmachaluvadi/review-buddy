package io.github.ravivarmachaluvadi.reviewbuddy.sql

/**
 * One way a query in JPA's own language goes through the fields of entities (phase 8e): `from Loan l join l.client c where c.office.city = 'x'`
 * goes from `Loan` through `client`, and through `client`, `office` and `city`.
 *
 * @param entity as the query names it, with its package if it does
 * @param isRead the last field itself is read: it is joined or selected. In `where l.client = :who` only its key is
 */
internal data class JpaPath(val entity: String, val fields: List<String>, val isRead: Boolean)

internal object JpaPaths {

    private const val WORD = "[A-Za-z_$][\\w$]*"
    private val text = Regex("'(?:[^']|'')*'")

    /** "from Order o", "join o.items i", ", Item i"; the second name is looked at only, as the next match may start there. */
    private val called = Regex("(?:\\b(?:from|join|update)\\s+(?:fetch\\s+)?|,\\s*)($WORD(?:\\.$WORD)*)(?=\\s+(?:as\\s+)?($WORD))", RegexOption.IGNORE_CASE)

    /** The older way to write a join: `from Order o, in(o.items) i`. */
    private val listed = Regex("\\bin\\s*\\(\\s*($WORD(?:\\.$WORD)+)\\s*\\)(?=\\s+(?:as\\s+)?($WORD))", RegexOption.IGNORE_CASE)
    private val path = Regex("(?<![\\w$.:#])($WORD)((?:\\.$WORD)+)(?![\\w$]|\\s*\\()")
    private val joining = Regex("(?:\\bjoin\\s+(?:fetch\\s+)?|,\\s*in\\s*\\(\\s*)$", RegexOption.IGNORE_CASE)
    private val from = Regex("\\bfrom\\b", RegexOption.IGNORE_CASE)

    /** What may stand where a name does, when there is none. */
    private val words = setOf(
        "where", "join", "left", "right", "inner", "outer", "cross", "full", "on", "with", "order", "group", "having", "set", "fetch", "from", "select", "union", "limit", "and", "or", "as", "in",
        "asc", "desc", "is", "not", "then", "else", "end", "when",
    )

    fun of(query: String): List<JpaPath> {
        val plain = text.replace(query, "''")
        val names = HashMap<String, String>()
        for (match in called.findAll(plain) + listed.findAll(plain)) {
            val (what, name) = match.destructured
            if (!isWord(name) && !isWord(what)) names.putIfAbsent(name, what)
        }
        val selected = from.find(plain)?.range?.first ?: 0
        return path.findAll(plain).mapNotNull { match ->
            val (name, rest) = match.destructured
            val start = meaning(name, names, HashSet()) ?: return@mapNotNull null
            val isJoined = joining.containsMatchIn(plain.substring((match.range.first - LOOK_BACK).coerceAtLeast(0), match.range.first))
            JpaPath(start.first, start.second + rest.drop(1).split('.'), isJoined || match.range.first < selected)
        }.distinct().toList()
    }

    /** `order` and `ORDER`; `Order` is an entity. */
    private fun isWord(name: String): Boolean = name.lowercase().let { it in words && (name == it || name == name.uppercase()) }

    /** The entity a [name] of the query stands for, and the fields that lead to it from there. */
    private fun meaning(name: String, names: Map<String, String>, seen: MutableSet<String>): Pair<String, List<String>>? {
        val what = names[name] ?: return null
        if (!seen.add(name)) return null
        val first = what.substringBefore('.')
        if ('.' !in what || first !in names) return what to emptyList()
        return meaning(first, names, seen)?.let { (entity, fields) -> entity to fields + what.substringAfter('.').split('.') }
    }

    private const val LOOK_BACK = 40
}
