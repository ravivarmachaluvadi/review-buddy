package io.github.ravivarmachaluvadi.reviewbuddy.hints

import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path

/**
 * One point of the team's review guide.
 *
 * @param key names the point's tick: the heading above it, its parent points and its own text, e.g.
 *   "Security › Inputs are validated › path variables". A second point with the same key gets " #2".
 * @param text the point as plain text (Markdown's `**`, backticks and link targets dropped)
 */
data class GuideItem(val key: String, val text: String, val children: List<GuideItem> = emptyList())

/** The points under one heading; [heading] is null for points above the first heading. */
data class GuideSection(val heading: String?, val items: List<GuideItem>)

/** The guide read as a checklist. [path] is where it is, relative to the repository, e.g. "REVIEW_GUIDE.md". */
data class ReviewGuide(val path: String, val sections: List<GuideSection>) {

    /** Every point, children included, in the order the file lists them. */
    val items: List<GuideItem>
        get() {
            val out = ArrayList<GuideItem>()
            fun visit(item: GuideItem) {
                out += item
                item.children.forEach(::visit)
            }
            sections.forEach { it.items.forEach(::visit) }
            return out
        }
}

/**
 * Reads the team's review guide, a Markdown file in the repository, as a checklist: every list item (`-`, `*`, `+`,
 * `1.`, `1)`, with or without a `[ ]` box) is one point, grouped under the heading above it; nested items sit under
 * their parent. Paragraphs, tables, code blocks and HTML comments are left out. A `[x]` in the file is ignored: ticks are
 * the reviewer's own, kept per branch in the IDE ([io.github.ravivarmachaluvadi.reviewbuddy.review.ReviewState]).
 */
object ReviewGuides {

    /** Where a guide is looked for, in this order: the first that exists is used. */
    val PATHS = listOf("REVIEW_GUIDE.md", ".reviewbuddy/guide.md")

    private val heading = Regex("""^ {0,3}#{1,6}\s+(.*?)\s*#*\s*$""")
    private val listItem = Regex("""^(\s*)(?:[-*+]|\d{1,9}[.)])\s+(?:\[[ xX]]\s*)?(.*)$""")

    /** The guide in [root] (a repository's top folder), or null when it has none. Reads the file from disk. */
    fun find(root: Path): ReviewGuide? {
        for (path in PATHS) {
            val file = root.resolve(path)
            if (!Files.isRegularFile(file)) continue
            // Not Files.readString: a stray byte that isn't UTF-8 shouldn't hide the whole guide
            return parse(path, String(Files.readAllBytes(file), StandardCharsets.UTF_8))
        }
        return null
    }

    fun parse(path: String, text: String): ReviewGuide {
        val sections = ArrayList<Pair<String?, MutableList<Node>>>()
        var current = ArrayList<Node>().also { sections += null to it }
        val open = ArrayDeque<Node>() // the items a deeper one can nest under, innermost last
        var last: Node? = null // the item a wrapped line belongs to
        var fence: String? = null
        var inComment = false

        for (raw in text.removePrefix("\uFEFF").lines()) {
            val line = raw.replace("\t", "    ")
            val trimmed = line.trim()
            when {
                fence != null -> if (trimmed.startsWith(fence)) fence = null
                inComment -> if ("-->" in trimmed) inComment = false
                trimmed.startsWith("```") || trimmed.startsWith("~~~") -> {
                    fence = trimmed.take(3)
                    last = null
                }
                trimmed.startsWith("<!--") -> {
                    inComment = "-->" !in trimmed.removePrefix("<!--")
                    last = null
                }
                trimmed.isEmpty() -> last = null
                heading.matches(line) -> {
                    current = ArrayList()
                    sections += plain(heading.matchEntire(line)!!.groupValues[1]) to current
                    open.clear()
                    last = null
                }
                listItem.matches(line) -> {
                    val match = listItem.matchEntire(line)!!
                    val indent = match.groupValues[1].length
                    while (open.isNotEmpty() && open.last().indent >= indent) open.removeLast()
                    val itemText = plain(match.groupValues[2])
                    if (itemText.isEmpty()) {
                        last = null
                    } else {
                        val node = Node(indent, itemText)
                        (open.lastOrNull()?.children ?: current) += node
                        open.addLast(node)
                        last = node
                    }
                }
                // A line indented under an item is the item's text wrapped onto the next line
                last != null && line.length - line.trimStart().length > last.indent -> last.text += " " + plain(trimmed)
                // A paragraph, a table, a rule: the list is over
                else -> {
                    open.clear()
                    last = null
                }
            }
        }

        val seen = HashMap<String, Int>()
        fun item(node: Node, parents: List<String>): GuideItem {
            val path = parents + node.text
            val base = path.joinToString(" › ")
            val n = seen.merge(base, 1, Int::plus)!!
            return GuideItem(if (n == 1) base else "$base #$n", node.text, node.children.map { item(it, path) })
        }
        return ReviewGuide(
            path,
            sections.filter { it.second.isNotEmpty() }.map { (title, nodes) -> GuideSection(title, nodes.map { item(it, listOfNotNull(title)) }) },
        )
    }

    private class Node(val indent: Int, var text: String) {
        val children = ArrayList<Node>()
    }

    private val link = Regex("""!?\[([^\]]*)]\([^)]*\)""")
    private val strong = Regex("""(\*\*|__)(.+?)\1""")
    private val starEmphasis = Regex("""\*(\S(?:.*?\S)?)\*""")
    private val underscoreEmphasis = Regex("""(?<![\w])_(\S(?:.*?\S)?)_(?![\w])""")

    /** Markdown's inline markup dropped, as the text appears in a tree: `**Bold** [wiki](url)` → "Bold wiki". */
    private fun plain(markdown: String): String = markdown
        .replace(link, "$1")
        .replace(strong, "$2")
        .replace(starEmphasis, "$1")
        .replace(underscoreEmphasis, "$1")
        .replace("`", "")
        .replace(Regex("""\s+"""), " ")
        .trim()
}
