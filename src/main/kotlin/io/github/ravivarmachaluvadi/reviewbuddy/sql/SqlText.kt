package io.github.ravivarmachaluvadi.reviewbuddy.sql

/**
 * Whether a text in the code is SQL, or a piece of it, and not a sentence for people: "Update orders failed" and "Deleted 5 rows from orders"
 * have the words, but not the form (phase 8e). A sentence that has it ("Select a date from the calendar") does no harm: it names no table.
 */
internal object SqlText {

    private val options = setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL)

    /** A table's name with its schema and quotes, or a mark for one that is put in when the code runs. */
    private const val NAME = "[\\w$.`\"\\[\\]\\u0001\\u0002{}]+"
    private const val ALIAS = "(?:\\s+(?:as\\s+)?\\w+)?"

    /** What comes after `set`: a column and "=", a bracket, or a piece not known. A plain word is a sentence's: "Update order set type". */
    private const val COLUMN = "\\s+(?:$|[^\\sA-Za-z_]|$NAME\\s*[-+*/%|&^]?=)"

    private val start = Regex(
        "^[\\s(]*(?:" + listOf(
            "select\\b.*\\bfrom\\b",
            "insert\\s+(?:ignore\\s+)?into\\s",
            "replace\\s+into\\s",
            "update\\s+(?:only\\s+)?$NAME$ALIAS(?:\\s+set$COLUMN|\\s*,|\\s+(?:inner\\s+|left\\s+)?join\\s|\\s+$)",
            "delete\\s+(?:$NAME\\s+)?from\\s",
            "merge\\s+into\\s",
            "with\\s+(?:recursive\\s+)?$NAME\\s*(?:\\([^()]*\\)\\s*)?as\\s*(?:(?:not\\s+)?materialized\\s*)?\\(",
            "truncate\\s+(?:table\\s+)?$NAME\\s*;?\\s*$",
            "(?:create|alter|drop)\\s+(?:(?:or|replace|temporary|temp|global|local|external|unlogged|foreign)\\s+){0,3}table\\s",
            // A piece that goes on: " from orders o where "
            ",?\\s*from\\s+$NAME$ALIAS\\s*(?:$|,|(?:where|join|left|right|inner|outer|cross|full|order|group)\\b)",
            ",.*\\bfrom\\s+$NAME",
        ).joinToString("|") + ")",
        options,
    )

    /** " left join items i on i.order_id = o.id", " and exists (select 1 from items)". */
    private val inside = Regex("\\bjoin\\s+$NAME$ALIAS\\s+(?:on(?:\\s*$|\\s*\\(|\\s+$NAME\\s*[=<>]|\\s+\\w+\\.\\w)|using\\s*\\()|\\(\\s*select\\b.*\\bfrom\\s", options)

    fun isSql(text: String): Boolean = start.containsMatchIn(text) || inside.containsMatchIn(text)

    private val sentence = Regex("^\\s*[A-Z][a-z']+\\s+[A-Za-z\\u0001\\u0002]")
    private val words = setOf("select", "insert", "update", "delete", "with", "from", "where", "and", "or", "on", "left", "right", "inner", "outer", "join", "cross", "set", "values", "order", "group", "union", "having")

    /** Whether [text], which isn't SQL, starts as a sentence does: a word with one capital letter, and then another word. */
    fun isSentence(text: String): Boolean = sentence.containsMatchIn(text) && text.trimStart().takeWhile { it.isLetter() }.lowercase() !in words
}
