package io.github.ravivarmachaluvadi.reviewbuddy.sql

import io.github.ravivarmachaluvadi.reviewbuddy.psi.EditLines

/**
 * The shape of SQL, looser than a Java method's (phase 4d): the same edit made to queries on other tables and columns
 * has one shape. SQL keywords and functions stay (in lower case), and so do XML tag and attribute names; every other
 * name (a column, a table, an alias, `p.name` as one) becomes `$1`, `$2`… in order of first use, and every parameter name
 * (inside `#{…}` or `${…}`, or in an attribute value, which MyBatis evaluates against the parameters) `:1`, `:2`… on its
 * own; literals become `?`; spacing doesn't count.
 *
 * Text only, one line at a time: a line that starts inside a tag spread over lines is read as SQL, which is the same for
 * every copy of an edit, so copies still match.
 */
object SqlShape {

    /** Keywords, functions and the words MyBatis's test expressions use: kept, in lower case. */
    private val keywords = setOf(
        "select", "from", "where", "and", "or", "not", "like", "ilike", "in", "is", "null", "as", "on", "join", "inner", "left",
        "right", "full", "outer", "cross", "group", "by", "order", "having", "limit", "offset", "asc", "desc", "distinct",
        "union", "all", "exists", "between", "case", "when", "then", "else", "end", "insert", "into", "values", "update", "set",
        "delete", "escape", "true", "false", "with", "returning", "default", "any", "some", "interval", "count", "sum", "avg",
        "min", "max", "concat", "coalesce", "ifnull", "nvl", "lower", "upper", "trim", "substr", "substring", "length", "now",
        "cast", "replace", "if", "date", "current_timestamp", "for", "fetch", "first", "next", "rows", "only", "lock", "share",
        "nowait", "skip", "locked", "duplicate", "key", "ignore", "conflict", "do", "nothing", "over", "partition", "row_number",
    )

    /** A name, possibly qualified (`p.name`, `org.example.LikeUtils`): one name. */
    private val name = Regex("""[A-Za-z_][\w$]*(?:\.[A-Za-z_][\w$]*)*""")
    private val number = Regex("""\d+(?:\.\d+)?""")
    private val entity = Regex("""&(?:lt|gt|amp|quot|apos);""")

    /** [line]'s shape; [numbers] carries the names already numbered, so one edit's lines share their numbers. */
    fun line(line: String, numbers: MutableMap<String, String>): String = Shaper(line, numbers).run()

    /** The shape of an edit: its removed lines, then its added ones, numbered together. */
    fun of(edit: EditLines): EditLines {
        val numbers = HashMap<String, String>()
        return EditLines(edit.removed.map { line(it, numbers) }, edit.added.map { line(it, numbers) })
    }

    /** Reads one line left to right: SQL text, tags with their attributes, quoted values. */
    private class Shaper(private val text: String, private val numbers: MutableMap<String, String>) {
        private val out = ArrayList<String>()
        private var i = 0

        fun run(): String {
            while (i < text.length) {
                val c = text[i]
                when {
                    c.isWhitespace() -> i++
                    c == '<' && i + 1 < text.length && (text[i + 1].isLetter() || text[i + 1] == '/') -> tag()
                    else -> sql(parameters = false, stop = null)
                }
            }
            return out.joinToString(" ")
        }

        /** `<tag attr="value" …>` or `</tag>`: names kept, each value shaped as parameter text. */
        private fun tag() {
            val start = i
            i++ // <
            if (text[i] == '/') i++
            while (i < text.length && (text[i].isLetterOrDigit() || text[i] in ":_.-")) i++
            out += text.substring(start, i)
            while (i < text.length) {
                val c = text[i]
                when {
                    c.isWhitespace() -> i++
                    c == '>' -> { out += ">"; i++; return }
                    c == '/' && text.startsWith("/>", i) -> { out += "/>"; i += 2; return }
                    c == '"' || c == '\'' -> {
                        out += "\""
                        i++
                        sql(parameters = true, stop = c)
                        out += "\""
                        if (i < text.length) i++ // the closing quote
                    }
                    c.isLetter() || c == '_' -> {
                        val begin = i
                        while (i < text.length && (text[i].isLetterOrDigit() || text[i] in ":_.-")) i++
                        out += text.substring(begin, i) // an attribute name
                    }
                    else -> { out += c.toString(); i++ }
                }
            }
        }

        /**
         * SQL (or, with [parameters], a parameter expression) up to [stop], or to the next tag when [stop] is null.
         * Inside `#{…}` and `${…}` names are always parameters.
         */
        private fun sql(parameters: Boolean, stop: Char?) {
            var braces = 0
            while (i < text.length) {
                val c = text[i]
                if (c == stop) return
                if (stop == null && c == '<' && i + 1 < text.length && (text[i + 1].isLetter() || text[i + 1] == '/')) return
                when {
                    c.isWhitespace() -> i++
                    (c == '#' || c == '$') && text.startsWith("{", i + 1) -> { out += c.toString(); out += "{"; i += 2; braces++ }
                    c == '}' && braces > 0 -> { out += "}"; i++; braces-- }
                    // In a quoted attribute value, the other kind of quote opens a literal; in SQL either does
                    (c == '\'' || c == '"') && c != stop -> literal(c)
                    c == '&' && entity.find(text, i)?.range?.first == i -> { val match = entity.find(text, i)!!; out += match.value; i = match.range.last + 1 }
                    c.isDigit() -> { i = number.find(text, i)!!.range.last + 1; out += "?" }
                    c.isLetter() || c == '_' -> {
                        val match = name.find(text, i)!!
                        i = match.range.last + 1
                        out += word(match.value, parameter = parameters || braces > 0)
                    }
                    else -> { out += c.toString(); i++ }
                }
            }
        }

        private fun literal(quote: Char) {
            i++
            while (i < text.length && text[i] != quote) i += if (text[i] == '\\') 2 else 1
            i++ // the closing quote
            out += "?"
        }

        private fun word(word: String, parameter: Boolean): String {
            val lower = word.lowercase()
            if (lower in keywords) return lower
            val kind = if (parameter) ":" else "$"
            return numbers.getOrPut(kind + word) { kind + (numbers.keys.count { it.startsWith(kind) } + 1) }
        }
    }
}
