package io.github.ravivarmachaluvadi.reviewbuddy.dependencies

/** A piece of a Gradle script: a word, a text, a sign, or a pair of brackets with what is in them. */
internal sealed interface Node {
    val line: Int
}

internal data class Word(val text: String, override val line: Int) : Node

/** A text without its quotes. [filled]: `$x` and `${x}` in it stand for values. */
internal data class Quoted(val text: String, val filled: Boolean, override val line: Int) : Node

internal data class Sign(val text: String, override val line: Int) : Node

/** [open] is `(`, `[` or `{`. */
internal data class Brackets(val open: Char, val inside: List<Node>, override val line: Int) : Node

/** The end of a line, or a `;`. */
internal data class End(override val line: Int) : Node

/**
 * A `.gradle` or `.gradle.kts` file taken apart from its text alone. It is never run, and it isn't a full Groovy or Kotlin
 * parser: only as much as finding dependencies and versions needs. A file in the middle of an edit gives what can be read.
 */
internal object GradleScript {

    fun parse(text: String, kotlin: Boolean): List<Node> = Reader(text.removePrefix("\uFEFF"), kotlin).nodes(null)

    /** The statements in [nodes]: a line that ends in an open sign, or goes on with a dot, isn't the end of one. */
    fun statements(nodes: List<Node>): List<List<Node>> {
        val found = ArrayList<List<Node>>()
        var current = ArrayList<Node>()
        var next = 0
        for ((index, node) in nodes.withIndex()) {
            if (node !is End) {
                current += node
                continue
            }
            val before = current.lastOrNull() as? Sign
            // Looked for once for all the line ends before it: a file can have a million empty lines
            if (next <= index) next = (index + 1 until nodes.size).firstOrNull { nodes[it] !is End } ?: nodes.size
            val after = nodes.getOrNull(next) as? Sign
            if (before != null && before.text !in endsAStatement || after != null && after.text in goesOn) continue
            if (current.isNotEmpty()) found += current
            current = ArrayList()
        }
        if (current.isNotEmpty()) found += current
        return found
    }

    /** [nodes] split at each [sign] that isn't in brackets, without line ends. */
    fun split(nodes: List<Node>, sign: String): List<List<Node>> {
        val parts = arrayListOf(ArrayList<Node>())
        for (node in nodes) if (node is Sign && node.text == sign) parts += ArrayList<Node>() else if (node !is End) parts.last() += node
        return parts.filter { it.isNotEmpty() }
    }

    private val endsAStatement = setOf("++", "--", "!!")
    private val goesOn = setOf(".", "?.", "?:", "+", "&&", "||")

    private class Reader(private val text: String, private val kotlin: Boolean) {
        private var at = 0
        private var line = 0

        fun nodes(close: Char?, depth: Int = 0): List<Node> {
            val found = ArrayList<Node>()
            while (at < text.length) {
                val c = text[at]
                val start = line
                when {
                    c == '\n' -> { found += End(line); line++; at++ }
                    c == ';' -> { found += End(line); at++ }
                    c.isWhitespace() -> at++
                    c == '\\' -> { at++; if (text.startsWith("\r\n", at)) at++; if (text.getOrNull(at) == '\n') { line++; at++ } }
                    text.startsWith("//", at) -> skipTo("\n", past = false)
                    text.startsWith("/*", at) -> skipTo("*/", past = true)
                    c == '"' || c == '\'' -> found += quoted(c)
                    c == '/' && !kotlin && patternStarts(found.lastOrNull()) -> found += pattern()
                    c == '`' -> { val end = text.indexOf('`', at + 1).takeIf { it > 0 } ?: text.length; found += Word(text.substring(at + 1, end), start); at = end + 1 }
                    c in "([{" -> {
                        at++
                        // Nobody writes this deep; a file made to break the reader does
                        if (depth > DEEPEST) return found
                        found += Brackets(c, nodes(closing.getValue(c), depth + 1), start)
                    }
                    c in ")]}" -> { at++; if (c == close) return found }
                    c.isLetterOrDigit() || c == '_' || c == '$' -> {
                        val from = at
                        while (at < text.length && (text[at].isLetterOrDigit() || text[at] == '_' || text[at] == '$')) at++
                        found += Word(text.substring(from, at), start)
                    }
                    else -> { val sign = signs.firstOrNull { text.startsWith(it, at) } ?: c.toString(); at += sign.length; found += Sign(sign, start) }
                }
            }
            return found
        }

        private fun quoted(quote: Char): Quoted {
            val start = line
            val triple = quote.toString().repeat(3)
            val end = if (text.startsWith(triple, at)) triple else quote.toString()
            at += end.length
            val content = StringBuilder()
            while (at < text.length && !text.startsWith(end, at)) {
                val c = text[at]
                when {
                    // A text that isn't closed ends with its line, so that one slip doesn't swallow the file
                    c == '\n' && end.length == 1 -> return Quoted(content.toString(), quote == '"', start)
                    c == '\\' && at + 1 < text.length && !(kotlin && end.length == 3) -> { content.append(if (text[at + 1] == '$') LITERAL_DOLLAR else text[at + 1]); at += 2; continue }
                    quote == '"' && text.startsWith("\${", at) -> { value(content); continue }
                    c == '\n' -> line++
                }
                content.append(c)
                at++
            }
            at += end.length
            return Quoted(content.toString(), quote == '"', start)
        }

        /** `${…}`, which can hold quotes and brackets of its own. */
        private fun value(content: StringBuilder) {
            var open = 0
            while (at < text.length && text[at] != '\n') {
                val c = text[at++]
                content.append(c)
                if (c == '{') open++
                if (c == '}' && --open == 0) return
            }
        }

        /** Groovy's `/a pattern/`, which can only stand where a value can. */
        private fun patternStarts(before: Node?) = before == null || before is End || before is Sign && before.text != "." && closesOnThisLine()

        private fun closesOnThisLine(): Boolean = text.indexOf('/', at + 1).let { it > 0 && it < (text.indexOf('\n', at).takeIf { end -> end > 0 } ?: text.length) }

        private fun pattern(): Node {
            val from = ++at
            while (at < text.length && text[at] != '\n' && text[at] != '/') at += if (text[at] == '\\') 2 else 1
            at = minOf(at, text.length)
            return Quoted(text.substring(from, at), false, line).also { if (text.getOrNull(at) == '/') at++ }
        }

        private fun skipTo(end: String, past: Boolean) {
            val to = text.indexOf(end, at).takeIf { it >= 0 } ?: text.length
            line += (at until to).count { text[it] == '\n' }
            at = if (past) minOf(to + end.length, text.length) else to
        }
    }

    /** A dollar that stands for itself, so that it isn't taken for a value. */
    const val LITERAL_DOLLAR = '\uFF04'

    private const val DEEPEST = 200
    private val closing = mapOf('(' to ')', '[' to ']', '{' to '}')
    private val signs = listOf("?:", "?.", "!!", "->", "+=", "==", "!=", "&&", "||", "++", "--", "<<", ">=", "<=")
}
