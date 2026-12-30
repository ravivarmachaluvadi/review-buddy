package io.github.ravivarmachaluvadi.reviewbuddy.sql

import com.google.gson.JsonArray
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonParseException
import com.google.gson.JsonParser

/**
 * The tables a Liquibase change log is about (phase 8e): XML, YAML, JSON, and its SQL format, which [TableNames] reads as
 * any SQL (its `--rollback` lines are comments). What stands under `rollback` and `preConditions` changes nothing when
 * the log runs. A log that only includes others names no table.
 */
internal object ChangeLogTables {

    /** Null when a file with this [extension] isn't XML, YAML or JSON. */
    fun events(text: String, extension: String): TableEvents? = when (extension) {
        "xml" -> Log().also { xml(text, it) }.events()
        "yaml", "yml" -> Log().also { YamlLog(text, it).read() }.events()
        "json" -> Log().also { json(text, it) }.events()
        else -> null
    }

    private val changesNothing = setOf("rollback", "preconditions", "modifysql")
    private val rowChanges = setOf("insert", "update", "delete", "loaddata", "loadupdatedata", "mergecolumns")

    /** Collects events, changeSet by changeSet; each change's text is kept to see what an edit touched. */
    private class Log {
        private val events = ArrayList<TableEvent>()
        private val units = ArrayList<StringBuilder>()

        fun events() = TableEvents(events, units.map { it.toString() })

        fun changeSet() {
            units += StringBuilder()
        }

        /** Something in the current changeSet's text, whether or not it names a table. */
        fun says(text: String) {
            if (units.isEmpty()) changeSet()
            units.last().append(text.trim()).append('\n')
        }

        /** A change called [change] (`addColumn`) with the names it gives, by attribute in lower case. */
        fun change(change: String, names: Map<String, String>) {
            fun name(vararg keys: String) = keys.firstNotNullOfOrNull { names[it.lowercase()] }?.takeIf { it.isNotBlank() }
            when (val kind = change.lowercase()) {
                "renametable" -> add(TableAction.RENAME, name("oldTableName"), name("newTableName"))
                // Moves a column's values into a table of their own
                "addlookuptable" -> { add(TableAction.CHANGE, name("existingTableName")); add(TableAction.CREATE, name("newTableName")) }
                "createtable" -> add(TableAction.CREATE, name("tableName"))
                "droptable" -> add(TableAction.DROP, name("tableName"))
                in rowChanges -> add(TableAction.ROWS, name("tableName"))
                else -> add(TableAction.CHANGE, name("tableName", "baseTableName"))
            }
        }

        fun sql(sql: String) {
            if (units.isEmpty()) changeSet()
            TableNames.events(sql).events.mapTo(events) { it.copy(unit = units.lastIndex) }
        }

        private fun add(action: TableAction, table: String?, to: String? = null) {
            if (table == null) return
            if (units.isEmpty()) changeSet()
            events += TableEvent(action, known(table), to?.let(::known), units.lastIndex)
        }

        /** `${prefix}orders` is `orders`; null when the settings give the whole name. */
        private fun known(name: String): String? = name.trim().trim('"', '`').replace(placeholder, "").takeIf { it.isNotBlank() }
    }

    private val placeholder = Regex("""\$\{[^}]*}""")
    private val tableKeys = setOf("tablename", "basetablename", "oldtablename", "newtablename", "existingtablename")

    // ---- XML ----

    private val xmlComment = Regex("<!--.*?-->", RegexOption.DOT_MATCHES_ALL)
    private val tag = Regex("""<(/?)([\w:.-]+)((?:\s+[\w:.-]+\s*=\s*(?:"[^"]*"|'[^']*'))*)\s*(/?)>""")
    private val attribute = Regex("""([\w:.-]+)\s*=\s*(?:"([^"]*)"|'([^']*)')""")

    /** Text, not an XML parser: a change log in the middle of an edit may not be well-formed. */
    private fun xml(text: String, log: Log) {
        val source = xmlComment.replace(text, " ")
        var from = 0
        while (true) {
            val match = tag.find(source, from) ?: return
            from = match.range.last + 1
            val name = match.groupValues[2].substringAfterLast(':')
            val isClosed = match.groupValues[4] == "/"
            if (match.groupValues[1] == "/") continue
            if (name == "changeSet") log.changeSet() else log.says(match.value.replace(spaces, " "))
            if (isClosed) {
                log.change(name, attributes(match.groupValues[3]))
                continue
            }
            if (name.lowercase() in changesNothing) {
                from = closing(source, match, from).second
                continue
            }
            if (name == "sql") {
                val (end, after) = closing(source, match, from)
                val sql = unescape(source.substring(from, end))
                log.says(sql.replace(spaces, " "))
                log.sql(sql)
                from = after
                continue
            }
            if (name != "changeSet") log.change(name, attributes(match.groupValues[3]))
        }
    }

    private val spaces = Regex("""\s+""")

    /** Where the element opened by [open] ends: before its closing tag, and after it. */
    private fun closing(source: String, open: MatchResult, from: Int): Pair<Int, Int> {
        val closing = "</${open.groupValues[2]}"
        val end = source.indexOf(closing, from)
        return if (end < 0) source.length to source.length else end to minOf(end + closing.length + 1, source.length)
    }

    private fun attributes(text: String): Map<String, String> =
        attribute.findAll(text).associate { it.groupValues[1].substringAfterLast(':').lowercase() to unescape(it.groupValues[2] + it.groupValues[3]) }

    private fun unescape(text: String): String = text.replace("<![CDATA[", " ").replace("]]>", " ")
        .replace("&lt;", "<").replace("&gt;", ">").replace("&quot;", "\"").replace("&apos;", "'").replace("&amp;", "&")

    // ---- JSON ----

    private fun json(text: String, log: Log) {
        val root = try {
            JsonParser.parseString(text)
        } catch (_: JsonParseException) {
            return
        } catch (_: StackOverflowError) {
            return
        }
        walk(null, root, log)
    }

    private fun walk(key: String?, element: JsonElement, log: Log) {
        when (element) {
            is JsonArray -> element.forEach { walk(key, it, log) }
            is JsonObject -> {
                if (key?.lowercase() in changesNothing) return
                if (key == "changeSet") log.changeSet()
                val texts = element.entrySet().filter { it.value.isJsonPrimitive }.associate { it.key.lowercase() to it.value.asString }
                if (key != null && key != "changeSet") {
                    log.says("$key $texts")
                    log.change(key, texts)
                }
                texts["sql"]?.let { log.says(it); log.sql(it) }
                element.entrySet().filter { !it.value.isJsonPrimitive }.forEach { walk(it.key, it.value, log) }
            }
        }
    }

    // ---- YAML ----

    private val yamlKey = Regex("""["']?([\w.-]+)["']?\s*:(?:\s+(.*))?""")

    /**
     * Line by line, by indentation, as change logs are written: `- addColumn:` and under it `tableName: orders`, or
     * `- addColumn: {tableName: orders}`. SQL may be on the key's line, or in a block under it.
     */
    private class YamlLog(text: String, private val log: Log) {
        private val lines = text.lines()
        private var next = 0

        /** The keys the current line is under, with their columns, and what each was given. */
        private class Open(val column: Int, val key: String) {
            val names = HashMap<String, String>()
        }

        private val open = ArrayList<Open>()

        fun read() {
            while (next < lines.size) {
                val line = lines[next++]
                var column = line.indexOfFirst { !it.isWhitespace() }
                if (column < 0 || line[column] == '#') continue
                while (line.startsWith("- ", column)) {
                    close(column)
                    column += 2
                    while (column < line.length && line[column] == ' ') column++
                }
                close(column)
                val match = yamlKey.matchEntire(line.substring(column).trimEnd()) ?: continue
                key(match.groupValues[1], match.groupValues[2], column)
            }
            close(0)
        }

        private fun key(name: String, written: String, column: Int) {
            if (name.lowercase() in changesNothing) return skipUnder(column)
            if (name == "changeSet") log.changeSet()
            val value = scalar(written)
            when {
                name == "sql" && value.isNotEmpty() -> {
                    val sql = if (value[0] == '|' || value[0] == '>') under(column) else unquoted(value + " " + under(column))
                    log.says(sql)
                    log.sql(sql)
                }
                value.startsWith("{") -> {
                    log.says("$name $value")
                    log.change(name, flowName.findAll(value).associate { it.groupValues[1].lowercase() to unquoted(it.groupValues[2]) })
                }
                value.isEmpty() -> open += Open(column, name)
                else -> {
                    log.says("$name $value")
                    if (name.lowercase() in tableKeys) open.lastOrNull()?.names?.set(name.lowercase(), unquoted(value))
                }
            }
        }

        /** The keys at [column] or further right are over. */
        private fun close(column: Int) {
            while (open.isNotEmpty() && open.last().column >= column) {
                val done = open.removeLast()
                if (done.names.isNotEmpty()) log.change(done.key, done.names)
            }
        }

        /** The lines under a key at [column], as one text. */
        private fun under(column: Int): String {
            val from = next
            skipUnder(column)
            return lines.subList(from, next).joinToString("\n") { it.trim() }
        }

        private fun skipUnder(column: Int) {
            while (next < lines.size && (lines[next].isBlank() || lines[next].indexOfFirst { !it.isWhitespace() } > column)) next++
        }

        private fun scalar(written: String): String = written.trim().let { value ->
            if (value.startsWith("#")) "" else if (value.isEmpty() || value[0] in "\"'") value else value.substringBefore(" #").trim()
        }

        private fun unquoted(value: String): String = value.trim().let { text ->
            if (text.isEmpty() || text[0] !in "\"'") text else text.drop(1).substringBeforeLast(text[0]).replace("''", "'")
        }

        private companion object {
            val flowName = Regex("""["']?([\w.-]+)["']?\s*:\s*("[^"]*"|'[^']*'|[^,}{]+)""")
        }
    }
}
