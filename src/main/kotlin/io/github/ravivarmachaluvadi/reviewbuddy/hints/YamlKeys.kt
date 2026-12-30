package io.github.ravivarmachaluvadi.reviewbuddy.hints

/**
 * One pass over a YAML text for [ConfigKeys.yaml]: block maps line by line, flow maps (`{...}`) and flow lists (`[...]`)
 * character by character from where they start, wherever they end. Anchors, aliases and merge keys are resolved as
 * SnakeYAML (Spring's YAML reader) resolves them, so the keys are the ones Spring binds.
 *
 * A stranger's file must not stop the IDE: past [MOST_LOOKED_AT] an alias copies nothing more, and a flow map deeper than
 * [DEEPEST] is one key.
 */
internal class YamlKeys(private val lines: List<String>) {

    private val keys = LinkedHashMap<String, Int>()
    private val parents = HashSet<String>()

    /** Every value a key is given, whichever document it is in ([ConfigKeys.yamlValues]). */
    val values = LinkedHashMap<String, LinkedHashSet<String?>>()

    /** Keys that came in by a merge or an alias, until the map writes them itself (the written line wins). */
    private val copied = HashSet<String>()

    /** Anchor name → the full key of the node it is on (a document's anchors are its own). */
    private val anchors = HashMap<String, String>()

    /** How many keys the aliases have looked at so far. */
    private var lookedAt = 0L

    fun read(): Map<String, Int> {
        val open = ArrayList<Pair<Int, String>>() // (indent, full key) of the keys whose children may follow
        var skipDeeperThan = -1 // the lines inside a list item or a block of text are skipped
        var i = 0
        while (i < lines.size) {
            val index = i++
            val line = lines[index].trimEnd()
            if (line.isBlank()) continue
            val content = line.trimStart()
            val indent = line.length - content.length
            if (skipDeeperThan >= 0) {
                if (indent > skipDeeperThan) continue
                skipDeeperThan = -1
            }
            if (content.startsWith("#")) continue
            if (indent == 0 && (content == "---" || content.startsWith("--- ") || content == "...")) {
                open.clear()
                anchors.clear()
                copied.clear()
                continue
            }
            if (content == "-" || content.startsWith("- ")) {
                skipDeeperThan = indent
                continue
            }
            val match = ConfigKeys.yamlKey.matchEntire(content) ?: continue
            val name = match.groupValues[1].trimEnd().removeSurrounding("\"").removeSurrounding("'")
            var value = withoutComment(match.groupValues[2].trim())
            val valueFrom = indent + (match.groups[2]?.range?.first ?: content.length)

            while (open.isNotEmpty() && open.last().first >= indent) open.removeAt(open.lastIndex)
            val parent = open.lastOrNull()?.second
            var anchor: String? = null
            if (value.startsWith("&")) {
                anchor = value.drop(1).takeWhile { !it.isWhitespace() }
                value = withoutComment(value.drop(1 + anchor.length).trim())
            }
            // Where the value starts, for a flow map, a flow list or a merge read with a cursor
            val cursor = { Cursor(lines, index, lines[index].indexOf(value, valueFrom).coerceAtLeast(valueFrom)) }

            if (name == "<<") {
                val c = cursor()
                merge(c, parent, index)
                i = maxOf(i, c.line + 1)
                continue
            }
            parent?.let(parents::add)
            val full = if (parent == null) name else "$parent.$name"
            anchor?.let { anchors[it] = full }
            when {
                value.startsWith("*") -> alias(value.drop(1).takeWhile { !it.isWhitespace() }, full, index)
                value.startsWith("{") -> {
                    val c = cursor()
                    flowMap(c, full)
                    i = maxOf(i, c.line + 1)
                }
                value.startsWith("[") -> {
                    put(full, index)
                    val c = cursor()
                    skipFlow(c)
                    i = maxOf(i, c.line + 1)
                }
                value.isEmpty() -> {
                    put(full, index)
                    open += indent to full
                }
                value.startsWith("|") || value.startsWith(">") -> {
                    put(full, index)
                    skipDeeperThan = indent
                }
                else -> {
                    val c = cursor()
                    put(full, index, if (value[0] == '"' || value[0] == '\'') c.scalar(inKey = false) else plain(value))
                }
            }
        }
        values.keys.removeAll(parents)
        return keys.filterKeys { it !in parents }
    }

    /** A value without quotes ends at its comment. */
    private fun plain(value: String): String = value.substringBefore(" #").trimEnd()

    private fun withoutComment(value: String): String = if (value.startsWith("#")) "" else value

    /** A key written in the text: it takes the place of a copied one; otherwise the first line wins. */
    private fun put(full: String, line: Int, value: String? = null) {
        if (full in copied) values.remove(full)
        values.getOrPut(full) { LinkedHashSet() } += value
        if (copied.remove(full)) keys[full] = line else keys.putIfAbsent(full, line)
    }

    /** A key copied in by a merge or an alias: a key the map already has wins. */
    private fun putCopy(full: String, line: Int, source: String?) {
        if (full !in keys) {
            keys[full] = line
            copied += full
            values.getOrPut(full) { LinkedHashSet() } += source?.let(values::get) ?: setOf(null)
        } else {
            // Written by the map itself, or in another document: no certain value
            values.getOrPut(full) { LinkedHashSet() } += null
        }
    }

    /**
     * The anchored node's keys under [into] (null: the top level), at [line]. An anchor on a single value, a list or an
     * empty map gives one key, [into] itself; an unknown anchor too (YAML refuses it; Spring wouldn't start).
     */
    private fun alias(name: String, into: String?, line: Int, merging: Boolean = false) {
        val source = anchors[name]
        lookedAt += keys.size
        val leaves = source?.takeIf { lookedAt <= MOST_LOOKED_AT }?.let { s -> keys.keys.filter { it.startsWith("$s.") && it !in parents } }.orEmpty()
        if (leaves.isEmpty()) {
            if (!merging && into != null) put(into, line, source?.let(values::get)?.singleOrNull())
            return
        }
        for (leaf in leaves) {
            val relative = leaf.removePrefix("$source.")
            into?.let(parents::add)
            relative.indices.filter { relative[it] == '.' }.forEach { parents += join(into, relative.substring(0, it)) }
            putCopy(join(into, relative), line, leaf)
        }
    }

    private fun join(parent: String?, key: String) = if (parent == null) key else "$parent.$key"

    /** `<<: *a` or `<<: [*a, *b]` at the cursor: the anchored maps' keys into [into]; the first map listed wins. */
    private fun merge(c: Cursor, into: String?, line: Int) {
        when (c.next()) {
            '*' -> {
                c.take()
                alias(c.name(), into, line, merging = true)
            }
            '[' -> {
                c.take()
                while (true) {
                    when (c.next()) {
                        null -> return
                        ']' -> {
                            c.take()
                            return
                        }
                        '*' -> {
                            c.take()
                            alias(c.name(), into, line, merging = true)
                        }
                        else -> c.take()
                    }
                }
            }
        }
    }

    /** A flow map at the cursor (on its `{`): its keys under [into], each at the line it is on; `{}` is [into] itself. */
    private fun flowMap(c: Cursor, into: String, depth: Int = 1) {
        val startLine = c.line
        if (depth > DEEPEST) {
            put(into, startLine)
            return skipFlow(c)
        }
        c.take()
        var entries = 0
        while (true) {
            when (c.next()) {
                null -> break
                '}' -> {
                    c.take()
                    break
                }
                ',' -> {
                    c.take()
                    continue
                }
            }
            val keyLine = c.line
            val key = c.scalar(inKey = true)
            entries++
            if (c.next() == ':') c.take()
            if (key == "<<") {
                parents += into
                merge(c, into, keyLine)
                continue
            }
            parents += into
            val full = "$into.$key"
            var next = c.next()
            if (next == '&') {
                c.take()
                anchors[c.name()] = full
                next = c.next()
            }
            when (next) {
                '{' -> flowMap(c, full, depth + 1)
                '[' -> {
                    put(full, keyLine)
                    skipFlow(c)
                }
                '*' -> {
                    c.take()
                    alias(c.name(), full, keyLine)
                }
                ',', '}', null -> put(full, keyLine) // a key with no value
                else -> put(full, keyLine, c.scalar(inKey = false))
            }
        }
        if (entries == 0) put(into, startLine)
    }

    /** Steps over a flow list or map at the cursor, with everything inside it, wherever it ends. */
    private fun skipFlow(c: Cursor) {
        var depth = 0
        while (true) {
            when (c.next()) {
                null -> return
                '"', '\'' -> c.scalar(inKey = false)
                '[', '{' -> {
                    c.take()
                    depth++
                }
                ']', '}' -> {
                    c.take()
                    if (--depth <= 0) return
                }
                else -> c.take()
            }
        }
    }

    private companion object {
        const val MOST_LOOKED_AT = 1_000_000L
        const val DEEPEST = 100
    }

    /** A position in the text that moves past line ends, for what flow style spreads over several lines. */
    private class Cursor(private val lines: List<String>, var line: Int, private var col: Int) {

        /** The next character after spaces, line ends and comments, without taking it; null at the end of the text. */
        fun next(): Char? {
            while (line < lines.size) {
                val text = lines[line]
                while (col < text.length && text[col].isWhitespace()) col++
                if (col < text.length && !(text[col] == '#' && (col == 0 || text[col - 1].isWhitespace()))) return text[col]
                line++
                col = 0
            }
            return null
        }

        fun take(): Char = lines[line][col++]

        /** An anchor's or an alias's name, right after its `&` or `*`. */
        fun name(): String {
            val text = lines.getOrNull(line) ?: return ""
            val start = col
            while (col < text.length && !text[col].isWhitespace() && text[col] !in ",[]{}") col++
            return text.substring(start, col)
        }

        /**
         * A quoted or plain scalar from the next character on. A plain one ends at a `,`, `]` or `}`, at the line's end or
         * a comment, and, in a key, at a `:` followed by a space or a flow character (`url: http://x:80` keeps its `:`).
         */
        fun scalar(inKey: Boolean): String {
            val quote = next() ?: return ""
            if (quote == '"' || quote == '\'') return quoted(quote)
            val text = lines[line]
            val start = col
            while (col < text.length) {
                val ch = text[col]
                if (ch in ",]}") break
                if (ch == '#' && col > start && text[col - 1].isWhitespace()) break
                if (inKey && ch == ':' && (col + 1 == text.length || text[col + 1].isWhitespace() || text[col + 1] in ",[]{}")) break
                col++
            }
            return text.substring(start, col).trim()
        }

        /** A quoted scalar, which may go on over several lines: `''` in single quotes and `\"` in double quotes. */
        private fun quoted(quote: Char): String {
            take()
            val out = StringBuilder()
            while (line < lines.size) {
                val text = lines[line]
                while (col < text.length) {
                    val ch = text[col++]
                    when {
                        quote == '"' && ch == '\\' && col < text.length -> out.append(text[col++])
                        ch == quote && quote == '\'' && col < text.length && text[col] == '\'' -> {
                            out.append('\'')
                            col++
                        }
                        ch == quote -> return out.toString()
                        else -> out.append(ch)
                    }
                }
                out.append(' ')
                line++
                col = 0
            }
            return out.toString()
        }
    }
}
