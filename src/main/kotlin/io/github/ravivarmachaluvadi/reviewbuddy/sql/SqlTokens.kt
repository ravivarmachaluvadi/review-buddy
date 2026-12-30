package io.github.ravivarmachaluvadi.reviewbuddy.sql

/**
 * A piece of SQL as [TableNames] reads it.
 *
 * @param parts for a [Kind.WORD], its parts without quotes: `[dbo].[Orders]` is `dbo` and `Orders`
 * @param quoted a word in quotes, which is never a keyword
 * @param unit which statement of the text it is in
 */
internal class SqlToken(val kind: Kind, val text: String, val parts: List<String>, val quoted: Boolean, val unit: Int) {

    enum class Kind {
        /** A keyword or a name. */
        WORD,

        /** Text in quotes. */
        TEXT,

        /** Any other sign, or a number. */
        SIGN,

        /** The end of a statement: `;`, MySQL's own `DELIMITER`, a line with only `GO` or `/`. */
        END,

        /** Where the body of a `$$ … $$` starts, and where it ends. */
        BODY, BODY_END,
    }

    /** The word in lower case; null for a name in quotes or in parts, and for anything else. */
    val word: String? = if (kind == Kind.WORD && !quoted && parts.size == 1) text.lowercase() else null
}

/**
 * Cuts SQL into tokens, whatever the database: comments are dropped, names in backticks, double quotes and brackets are
 * names, and text in quotes stays in one piece. Never fails: a quote nobody closes ends with its line.
 */
internal class SqlTokens private constructor(private val text: String, private val java: Boolean, private val escapes: Boolean) {

    private val out = ArrayList<SqlToken>()
    private var i = 0
    private var unit = 0
    private var delimiter = ";"
    private var unclosed = false

    companion object {
        /** Stands for a piece only known when the SQL runs (a variable in the middle of a text). */
        const val VARIABLE = '\u0001'

        /** Stands for `${…}`, which the project's settings fill in before the SQL runs. */
        const val PLACEHOLDER = '\u0002'

        private val delimiterLine = Regex("""delimiter[ \t]+(\S+)[ \t]*(?=\n|$)""", RegexOption.IGNORE_CASE)
        private val bodyMark = Regex("""\$[\p{L}_]*\$""")
        private val javaBody = Regex("""\bthrows\b|\bjava\.|\bimport\s|\b(?:void|String|boolean|int|long)\s+\w+\s*\(""")
        private val statement = Regex("""\s*(?:alter|create|drop|insert|update|delete|truncate|rename|replace|merge)\s""", RegexOption.IGNORE_CASE)

        /**
         * The tokens of [text]. In MySQL `'it\'s'` is one text, elsewhere `'\'` is a whole one: which of the two a file
         * means shows in whether its last quote is closed.
         *
         * @param java Java code: only what is in double quotes can be SQL
         */
        fun of(text: String, java: Boolean = false): List<SqlToken> {
            val source = text.replace("\r\n", "\n").replace('\r', '\n')
            val first = SqlTokens(source, java, escapes = true).apply { run() }
            if (java || !first.unclosed || "\\'" !in source) return first.out
            val second = SqlTokens(source, java, escapes = false).apply { run() }
            return if (second.unclosed) first.out else second.out
        }

        fun isStatement(text: String) = statement.matchesAt(text, 0)
    }

    private fun run() {
        while (i < text.length) if (java) inJava() else inSql()
    }

    private fun add(kind: SqlToken.Kind, text: String, parts: List<String> = emptyList(), quoted: Boolean = false) {
        out += SqlToken(kind, text, parts, quoted, unit)
        if (kind == SqlToken.Kind.END || kind == SqlToken.Kind.BODY || kind == SqlToken.Kind.BODY_END) unit++
    }

    private fun sign(length: Int = 1) {
        add(SqlToken.Kind.SIGN, text.substring(i, i + length))
        i += length
    }

    private fun toLineEnd() {
        i = text.indexOf('\n', i).let { if (it < 0) text.length else it }
    }

    private fun pastComment() {
        i = text.indexOf("*/", i + 2).let { if (it < 0) text.length else it + 2 }
    }

    /** Whether only spaces stand before the current place on its line. */
    private fun atLineStart(): Boolean {
        var k = i - 1
        while (k >= 0 && (text[k] == ' ' || text[k] == '\t')) k--
        return k < 0 || text[k] == '\n'
    }

    private fun inSql() {
        val c = text[i]
        when {
            c.isWhitespace() -> i++
            delimiter != ";" && text.startsWith(delimiter, i) -> { add(SqlToken.Kind.END, delimiter); i += delimiter.length }
            c == ';' -> { add(SqlToken.Kind.END, ";"); i++ }
            text.startsWith("--", i) -> toLineEnd()
            c == '#' && (atLineStart() || i + 1 < text.length && text[i + 1].isWhitespace()) -> toLineEnd()
            text.startsWith("/*", i) -> pastComment()
            c == '\'' -> inQuotes(c)?.let { add(SqlToken.Kind.TEXT, it) }
            c == '$' && !isPlaceholder(i) -> body()
            (c == '/' || c == 'g' || c == 'G') && isBatchEnd() -> { add(SqlToken.Kind.END, "GO"); toLineEnd() }
            (c == 'd' || c == 'D') && atLineStart() && delimiterLine.matchesAt(text, i) -> {
                val line = delimiterLine.matchAt(text, i)!!
                add(SqlToken.Kind.END, ";")
                delimiter = line.groupValues[1]
                i = line.range.last + 1
            }
            c.isDigit() -> sign(endOf { it.isLetterOrDigit() || it == '_' || it == '.' } - i)
            else -> name()
        }
    }

    /** Where the run of such characters that starts here ends. */
    private inline fun endOf(isPart: (Char) -> Boolean): Int {
        var k = i
        while (k < text.length && isPart(text[k])) k++
        return k
    }

    /** `GO` (SQL Server) or `/` (Oracle) alone on its line. */
    private fun isBatchEnd(): Boolean {
        if (!atLineStart()) return false
        val end = text.indexOf('\n', i).let { if (it < 0) text.length else it }
        return end - i < 40 && text.substring(i, end).trim().let { it == "/" || it.equals("go", ignoreCase = true) }
    }

    /** `$$ … $$` or `$tag$ … $tag$`: a block of SQL, or (H2) of Java. */
    private fun body() {
        val mark = bodyMark.matchAt(text, i)?.value
        val end = mark?.let { text.indexOf(it, i + it.length) } ?: -1
        if (mark == null || end < 0) return sign()
        val inside = text.substring(i + mark.length, end)
        add(SqlToken.Kind.BODY, mark)
        val tokens = of(inside, java = '{' in inside && javaBody.containsMatchIn(inside))
        val from = unit
        tokens.mapTo(out) { SqlToken(it.kind, it.text, it.parts, it.quoted, from + it.unit) }
        unit = from + (tokens.lastOrNull()?.unit ?: 0) + 1
        add(SqlToken.Kind.BODY_END, mark)
        i = end + mark.length
    }

    /** What stands between the quote here and its closing one; a doubled quote is one. */
    private fun inQuotes(quote: Char): String? {
        val found = StringBuilder()
        var k = i + 1
        while (k < text.length) {
            val c = text[k]
            when {
                c == '\\' && escapes && k + 1 < text.length && (quote != ']') -> { found.append(text[k + 1]); k += 2 }
                c == quote && k + 1 < text.length && text[k + 1] == quote -> { found.append(c); k += 2 }
                c == quote -> { i = k + 1; return found.toString() }
                else -> { found.append(c); k++ }
            }
        }
        unclosed = true
        toLineEnd()
        return null
    }

    private fun isNameStart(at: Int): Boolean {
        val c = text.getOrNull(at) ?: return false
        return c.isLetter() || c in "_@#`\"$VARIABLE$PLACEHOLDER" || isPlaceholder(at) || c == '[' && text.getOrNull(at + 1)?.let { it.isLetter() || it in "_#" } == true
    }

    /** A word or a name with all its parts, `a.b.c`. */
    private fun name() {
        if (!isNameStart(i)) return sign()
        val start = i
        val parts = ArrayList<String>()
        var quoted = false
        while (true) {
            val c = text[i]
            if (c == '`' || c == '"' || c == '[') {
                val part = inQuotes(if (c == '[') ']' else c)
                if (part == null) { if (parts.isEmpty()) return else break }
                // In MySQL "…" is a text, too
                if (c == '"' && parts.isEmpty() && isStatement(part)) return add(SqlToken.Kind.TEXT, part)
                parts += withPlaceholders(part)
                quoted = true
            } else parts += plainPart()
            while (i < text.length && text[i] == '.' && text.getOrNull(i + 1) == '.') i++ // dbo..orders
            if (i < text.length && text[i] == '.' && isNameStart(i + 1)) i++ else break
        }
        add(SqlToken.Kind.WORD, text.substring(start, i), parts, quoted)
    }

    private fun plainPart(): String {
        val part = StringBuilder()
        while (i < text.length) {
            val c = text[i]
            when {
                isPlaceholder(i) -> {
                    part.append(PLACEHOLDER)
                    i = text.indexOf('}', i) + 1
                }
                c.isLetterOrDigit() || c in "_@#$VARIABLE$PLACEHOLDER" || c == '$' && text.getOrNull(i + 1) != '$' || c.category == CharCategory.NON_SPACING_MARK -> { part.append(c); i++ }
                else -> break
            }
        }
        return part.toString()
    }

    /** `${…}`: closed on its line, and not longer than a name can be. */
    private fun isPlaceholder(at: Int): Boolean {
        if (!text.startsWith("\${", at)) return false
        for (k in at + 2 until minOf(at + 200, text.length)) if (text[k] == '}') return true else if (text[k] == '\n') return false
        return false
    }

    private val placeholder = Regex("""\$\{[^}]*}""")

    private fun withPlaceholders(part: String) = if ("\${" in part) placeholder.replace(part, PLACEHOLDER.toString()) else part

    /** Java: its texts are kept, and enough of the rest to see how they are joined. No word of it is an SQL keyword. */
    private fun inJava() {
        val c = text[i]
        when {
            c.isWhitespace() -> i++
            text.startsWith("//", i) -> toLineEnd()
            text.startsWith("/*", i) -> pastComment()
            c == ';' -> { add(SqlToken.Kind.END, ";"); i++ }
            text.startsWith("\"\"\"", i) -> {
                val end = text.indexOf("\"\"\"", i + 3).let { if (it < 0) text.length else it }
                add(SqlToken.Kind.TEXT, text.substring(i + 3, end))
                i = minOf(end + 3, text.length)
            }
            c == '"' -> javaText()
            c == '\'' -> i = text.indexOf('\'', i + (if (text.startsWith("'\\", i)) 3 else 2)).let { if (it < 0) i + 1 else it + 1 }
            c.isLetterOrDigit() || c == '_' -> {
                val word = text.substring(i, endOf { it.isLetterOrDigit() || it == '_' })
                add(SqlToken.Kind.WORD, word, listOf(word), quoted = true)
                i += word.length
            }
            else -> sign()
        }
    }

    private fun javaText() {
        val found = StringBuilder()
        var k = i + 1
        while (k < text.length && text[k] != '"' && text[k] != '\n') {
            if (text[k] == '\\' && k + 1 < text.length) {
                found.append(if (text[k + 1] == 'n' || text[k + 1] == 't') ' ' else text[k + 1])
                k += 2
            } else found.append(text[k++])
        }
        add(SqlToken.Kind.TEXT, found.toString())
        i = minOf(k + 1, text.length)
    }
}
