package io.github.ravivarmachaluvadi.reviewbuddy.sql

/** The SQL of a MyBatis mapper statement as one text, for the tables in it (phase 8e): its fragments put in, its tags taken out. */
internal object MapperSql {

    private val options = setOf(RegexOption.DOT_MATCHES_ALL, RegexOption.IGNORE_CASE)
    private val comment = Regex("<!--.*?-->", RegexOption.DOT_MATCHES_ALL)
    private val include = Regex("""<include\b[^>]*?\brefid\s*=\s*["']([^"']+)["'][^>]*?(?:/>|>.*?</include\s*>)""", options)
    private val selectKey = Regex("""<selectKey\b[^>]*>(.*?)</selectKey\s*>""", options)
    private val prefix = Regex("""\bprefix\s*=\s*["']([^"']*)["']""", RegexOption.IGNORE_CASE)
    /** A value put in when the statement runs: `#{id, jdbcType=VARCHAR}`. */
    private val parameter = Regex("""#\{[^}]*}""")
    private val tag = Regex("""</?([A-Za-z][\w:.-]*)((?:[^>"']|"[^"]*"|'[^']*')*)>""")

    /** The tables [statement] of [file] reads and writes; what its `<selectKey>` reads is among them. */
    fun uses(file: MapperFile, statement: MapperStatement): TablesOf {
        val whole = withFragments(file, statement, emptySet())
        val keys = selectKey.findAll(whole).map { TableNames.uses(plain(it.groupValues[1])) }.toList()
        return keys.fold(TableNames.uses(plain(selectKey.replace(whole, " ")))) { all, key -> all + key }
    }

    /** A fragment of another file, or one that isn't there, stands as an unknown piece; one that includes itself ends there. */
    private fun withFragments(file: MapperFile, statement: MapperStatement, inside: Set<String>): String = include.replace(comment.replace(statement.text, " ")) { match ->
        val id = match.groupValues[1].trim().removePrefix("${file.namespace}.")
        val fragments = file.statements.filter { it.tag == "sql" && it.id == id && it.name !in inside && MapperStatement.runTogether(it.database, statement.database) }
        val fragment = fragments.firstOrNull { it.database == statement.database } ?: fragments.firstOrNull()
        val put = if (fragment == null) SqlTokens.VARIABLE.toString() else withFragments(file, fragment, inside + fragment.name)
        " $put "
    }

    /** `<set>` and `<where>` are SQL's own words, and `<trim prefix="SET">` puts one in; any other tag is only a gap. */
    private fun plain(xml: String): String = tag.replace(parameter.replace(xml, "?").replace("<![CDATA[", " ").replace("]]>", " ")) { match ->
        val name = match.groupValues[1].lowercase()
        when {
            match.value.startsWith("</") -> " "
            name == "set" || name == "where" -> " $name "
            name == "trim" -> " ${prefix.find(match.groupValues[2])?.groupValues?.get(1).orEmpty()} "
            else -> " "
        }
    }.replace("&lt;", "<").replace("&gt;", ">").replace("&quot;", "\"").replace("&apos;", "'").replace("&amp;", "&")
}
