package io.github.ravivarmachaluvadi.reviewbuddy.sql

import io.github.ravivarmachaluvadi.reviewbuddy.sql.SqlToken.Kind

/**
 * Which tables a piece of SQL creates, drops, renames, changes or reads, from its text alone (phase 8e). One reader for
 * every database: a word counts only where a table's name must follow (`alter table`, `insert into`, `update … set`), so
 * `on update`, `for update` or a column named `update` aren't taken for a write.
 *
 * Text that is run (`EXECUTE 'ALTER TABLE …'`) is read, too. A name put together there isn't guessed at, only said to be
 * that.
 */
internal object TableNames {

    /** What [sql] does, statement by statement; with [java], what the SQL in a Java or Kotlin migration does. */
    fun events(sql: String, java: Boolean = false): TableEvents {
        val tokens = SqlTokens.of(sql, java)
        val events = ArrayList<TableEvent>()
        Reader(tokens, events).read()
        val units = Array((tokens.lastOrNull()?.unit ?: -1) + 1) { StringBuilder() }
        for (token in tokens) units[token.unit].append(token.text).append(' ')
        return TableEvents(events, units.map { it.toString() })
    }

    /** The tables [sql] reads and writes: one statement, or a piece of one (`" left join items i on …"`). */
    fun uses(sql: String): TablesOf {
        val events = events(sql).events
        fun names(isWanted: (TableAction) -> Boolean) = events.filter { isWanted(it.action) }.mapNotNull { it.table }.distinctBy { it.lowercase() }
        return TablesOf(names { it == TableAction.READ }, names { it != TableAction.READ && it != TableAction.TEMPORARY }, events.any { it.table == null })
    }

    private fun words(text: String) = text.split(' ').toSet()

    /** Never a table's name unless in quotes. */
    private val reserved = words(
        "select set where values value on left right inner outer full join cross natural using order group limit having union from into update delete as and or " +
            "not null case when then else end dual only lateral table if exists ignore cascade restrict with returning default for begin loop do while " +
            "is in like between partition column index constraint primary foreign unique key references add drop alter create fetch",
    )

    /** Words between `create` and what is created. */
    private val createWords = words(
        "or replace global local temporary temp unlogged external foreign virtual column row unique clustered nonclustered bitmap fulltext spatial " +
            "editionable noneditionable online offline aggregate constraint recursive force no public private",
    )
    private val routines = words("function procedure proc alias package event trigger")

    /** After one of these, `update` and `delete` are no statements: `on update cascade`, `for update`, `before delete`. */
    private val noWriteAfter = words("on for key of or before after instead")
    /** In the brackets of these `from` and `using` are a part of the function: `extract(year from created)`, `convert(name using gbk)`. */
    private val functionsWithFrom = words("extract substring substr trim overlay position ltrim rtrim btrim convert")
    private val nextStatement = words("insert update delete merge exec")
    private val statementsToSkip = words("grant revoke raise print signal lock unlock analyze show")

    /** @param unit for text found inside a statement, the statement it was in */
    private class Reader(private val tokens: List<SqlToken>, private val events: MutableList<TableEvent>, private val unit: Int? = null) {

        /** For each token, where its statement ends (the index of the [Kind.END], or the number of tokens). */
        private val ends = IntArray(tokens.size + 1).also { ends ->
            ends[tokens.size] = tokens.size
            for (k in tokens.indices.reversed()) ends[k] = if (tokens[k].isEnd()) k else ends[k + 1]
        }

        /** The words before the brackets that are open, to know a `concat(…)` or `format(…)` from inside. */
        private val brackets = ArrayList<String?>()

        /** Where each name stands, by its last part in lower case. */
        private val places by lazy { tokens.indices.filter { tokens[it].kind == Kind.WORD }.groupBy { tokens[it].parts.last().lowercase() } }

        /** Whether the statement has named its table: a text in it is then a value, not SQL that is run. */
        private var named = false
        private var skipping = false

        /** The names the statement gives to its `with` parts, and to its tables: neither is a table. */
        private val parts = HashSet<String>()
        private var hasWith = false

        /** `using` names a table: in `merge` and in `delete`. */
        private var hasUsing = false

        private fun SqlToken.isEnd() = kind == Kind.END || kind == Kind.BODY || kind == Kind.BODY_END
        private fun word(at: Int): String? = tokens.getOrNull(at)?.word
        private fun isSign(at: Int, sign: String) = tokens.getOrNull(at)?.let { it.kind == Kind.SIGN && it.text == sign } == true

        fun read() {
            var i = 0
            while (i < tokens.size) {
                val token = tokens[i]
                i = when {
                    token.isEnd() -> { named = false; skipping = false; brackets.clear(); parts.clear(); hasWith = false; hasUsing = false; i + 1 }
                    skipping -> i + 1
                    token.kind == Kind.TEXT -> if (named) i + 1 else text(i)
                    token.kind == Kind.WORD -> word(i)?.let { maxOf(statement(it, i), i + 1) } ?: (i + 1)
                    else -> {
                        if (token.text == "(") brackets += word(i - 1) else if (token.text == ")") brackets.removeLastOrNull()
                        i + 1
                    }
                }
            }
        }

        /** Reads the statement that starts with [word] at [i]; where to go on from. */
        private fun statement(word: String, i: Int): Int = when (word) {
            "create" -> create(i)
            "alter" -> alter(i)
            "drop" -> drop(i)
            "rename" -> if (isStart(i)) rename(i) else i
            "comment" -> if (isStart(i)) comment(i) else i
            "insert", "replace", "merge" -> { if (word == "merge") hasUsing = true; into(word, i) }
            "truncate" -> if (isStart(i) || word(i + 1) == "table") truncate(i) else i
            "update" -> if (canWrite(i)) update(i) else i
            "delete" -> if (canWrite(i)) { hasUsing = true; delete(i) } else i
            "exec", "execute", "call" -> systemRename(i)
            "with" -> { hasWith = true; i }
            "as" -> { if (hasWith) withPart(i); i }
            "from", "join", "using" -> { reads(word, i); i }
            in statementsToSkip -> { if (isStart(i)) skipping = true; i }
            else -> i
        }

        private fun isStart(i: Int): Boolean = i == 0 || tokens[i - 1].isEnd() || word(i - 1) in setOf("begin", "then", "else", "loop", "do")

        private fun canWrite(i: Int) = word(i - 1) !in noWriteAfter && !isSign(i - 1, ",")

        /** Past those of [words] that come next. */
        private fun past(at: Int, vararg words: String): Int {
            var k = at
            while (word(k) in words) k++
            return k
        }

        /** Past the bracket at [at] and everything in it, but not past [end]. */
        private fun pastBrackets(at: Int, end: Int = minOf(at + FAR, tokens.size)): Int {
            var depth = 0
            var k = at
            while (k < end) {
                if (isSign(k, "(")) depth++ else if (isSign(k, ")") && --depth == 0) return k + 1
                k++
            }
            return k
        }

        /** The first of [words] in the statement from [at] on, outside brackets that open after it; -1 when there is none. */
        private fun find(at: Int, vararg words: String): Int {
            var depth = 0
            for (k in at until minOf(ends[at.coerceAtMost(tokens.size)], at + FAR)) {
                if (isSign(k, "(")) depth++ else if (isSign(k, ")")) depth-- else if (depth == 0 && word(k) in words) return k
                if (depth < 0 || depth == 0 && isNext(k)) return -1
            }
            return -1
        }

        /** Another statement starts at [k], though no `;` came before it: SQL Server needs none. */
        private fun isNext(k: Int) = word(k) in nextStatement && canWrite(k)

        /** What stands where a table's name must be. [name] is null when it is put together when the SQL runs. */
        private class Place(val name: String?)

        private fun table(at: Int): Place? {
            val token = tokens.getOrNull(at)
            // `'ALTER TABLE '` and nothing more: the name is added later. `'CREATE TABLE'` without the space is only a word
            if (token == null) return Place(null).takeIf { unit != null && cutShort }
            if (token.kind == Kind.SIGN && (token.text == "?" || token.text == "%")) return Place(null)
            if (token.kind != Kind.WORD) return null
            // `from Order o`: a class, unless `by` comes next
            val isName = (token.word == "order" || token.word == "group") && word(at + 1) != "by"
            if (token.word in reserved && !isName) return null
            return Place(name(token.parts))
        }

        /** Set for a text that ends in a space: what follows wasn't written there. */
        var cutShort = false

        /**
         * The name in [parts]. What the settings fill in is left out where it can only be a schema or a prefix
         * (`${schema}.orders`, `${prefix}orders`); a name with any other unknown piece isn't known.
         */
        private fun name(parts: List<String>): String? {
            val last = parts.last().trimStart(SqlTokens.PLACEHOLDER)
            if (last.isBlank() || last.any { it == SqlTokens.VARIABLE || it == SqlTokens.PLACEHOLDER }) return null
            val before = parts.dropLast(1).filter { part -> part.isNotBlank() && part.none { it == SqlTokens.VARIABLE || it == SqlTokens.PLACEHOLDER } }
            return (before + last).joinToString(".")
        }

        private fun record(action: TableAction, name: String?, to: String? = null, at: Int) {
            events += TableEvent(action, name, to, unit ?: tokens[minOf(at, tokens.size - 1)].unit)
            named = true
        }

        /** `x as (select …)` or `x (a, b) as (select …)`: from here on `x` is no table. */
        private fun withPart(i: Int) {
            if (!isSign(past(i + 1, "not", "materialized"), "(")) return
            var k = i - 1
            if (isSign(k, ")")) {
                while (k > 0 && !isSign(k, "(")) k--
                k--
            }
            tokens.getOrNull(k)?.takeIf { it.kind == Kind.WORD }?.let { parts += it.parts.last().lowercase() }
        }

        /** `from a x, b as y`, `join a on …`, `merge … using a`. What stands in brackets is read when its own `from` comes. */
        private fun reads(word: String, i: Int) {
            if (brackets.lastOrNull() in functionsWithFrom || word == "using" && !hasUsing) return
            if (word == "from" && word(i - 1) == "distinct" && word(i - 2) in setOf("is", "not")) return
            var at = past(i + 1, "only", "lateral", "fetch")
            while (true) {
                if (isSign(at, "(")) {
                    if (word == "using") return // `join b using (id)`
                    at = pastBrackets(at)
                } else {
                    val table = table(at) ?: return
                    at++
                    if (isSign(at, "(")) at = pastBrackets(at) // a function's rows
                    else if (!isNoTable(tokens[minOf(at, tokens.size) - 1])) events += TableEvent(TableAction.READ, table.name, null, unit ?: tokens[i].unit)
                }
                at = past(at, "as")
                if (tokens.getOrNull(at)?.let { it.kind == Kind.WORD && it.word !in reserved } == true) {
                    parts += "${tokens[at].parts.last().lowercase()}."
                    at++
                    if (isSign(at, "(")) at = pastBrackets(at) // `as t (a, b)`
                }
                if (!isSign(at, ",")) return
                at = past(at + 1, "only", "lateral")
            }
        }

        /** A `with` part, or in JPA's queries a field of what was named before: `join o.items`. */
        private fun isNoTable(token: SqlToken): Boolean = when (token.parts.size) {
            0 -> false // a sign: the name is put in when the SQL runs
            1 -> token.parts[0].lowercase() in parts
            else -> "${token.parts[0].lowercase()}." in parts
        }

        private fun create(i: Int): Int {
            var k = i + 1
            var isTemporary = false
            var isGlobal = false
            while (word(k) in createWords || word(k) == "definer") {
                when (word(k)) {
                    "temporary", "temp" -> isTemporary = true
                    // In Oracle, H2 and DB2 a `global temporary` table stays; only its rows go
                    "global" -> isGlobal = true
                    "definer" -> while (k + 1 < ends[i] && word(k + 1) !in routines && word(k + 1) !in setOf("sql", "view")) k++
                }
                k++
            }
            return when (val what = word(k)) {
                "table" -> {
                    val at = past(k + 1, "if", "not", "exists")
                    val table = table(at) ?: return at
                    record(if (isTemporary && !isGlobal) TableAction.TEMPORARY else TableAction.CREATE, table.name, at = i)
                    at + 1
                }
                "index" -> onTable(k + 1, i)
                // Its index isn't one of a table
                "materialized" -> past(k + 1, "view", "if", "not", "exists").also { at -> table(at)?.name?.let { record(TableAction.TEMPORARY, it, at = i) } }
                in routines -> routine(what!!, k, i)
                else -> k
            }
        }

        /** `… on [only] orders`: an index or a trigger is a change of its table. */
        private fun onTable(from: Int, i: Int): Int {
            val on = find(from, "on")
            if (on < 0) return from
            val at = past(on + 1, "only")
            val table = table(at) ?: return at
            record(TableAction.CHANGE, table.name, at = i)
            return at + 1
        }

        /**
         * A function or procedure does nothing by itself: what it writes counts only when the migration calls it, as the
         * helpers of upgrade scripts are. A trigger's body never counts.
         */
        private fun routine(what: String, at: Int, i: Int): Int {
            val nameAt = past(at + 1, "if", "not", "exists")
            if (what == "trigger") onTable(nameAt, i)
            val end = bodyEnd(nameAt)
            if (what == "trigger") return end
            val name = tokens.getOrNull(nameAt)?.takeIf { it.kind == Kind.WORD }?.parts?.last()?.lowercase() ?: return nameAt
            val isCalled = places.getValue(name).any { k -> (k < i || k >= end) && word(k - 1).let { it !in routines && it != "exists" && it != "replace" } }
            return if (isCalled) nameAt + 1 else end
        }

        /** Where the body of the routine named at [from] ends: `$$ … $$`, `begin … end`, or else its statement. */
        private fun bodyEnd(from: Int): Int {
            val end = ends[from.coerceAtMost(tokens.size)]
            if (tokens.getOrNull(end)?.kind == Kind.BODY) return (end until tokens.size).firstOrNull { tokens[it].kind == Kind.BODY_END } ?: tokens.size
            var begin = (from until end).firstOrNull { word(it) == "begin" }
            // Oracle: `create procedure p is n number; begin … end;`
            if (begin == null && (from until end).any { word(it) == "is" || word(it) == "as" }) {
                begin = (end until tokens.size).takeWhile { tokens[it].text != "GO" && word(it) != "create" }.firstOrNull { word(it) == "begin" }
            }
            var depth = 0
            for (k in (begin ?: return end) until tokens.size) {
                when (word(k)) {
                    "begin" -> depth++
                    "case" -> if (word(k - 1) != "end") depth++
                    "end" -> if (word(k + 1) !in setOf("if", "loop", "while", "repeat", "for") && --depth == 0) return k + 1
                }
            }
            return tokens.size
        }

        private fun alter(i: Int): Int {
            val k = past(i + 1, "foreign", "online", "offline", "ignore")
            if (word(k) == "index") return if (word(k + 2) == "on") onTable(k + 2, i) else k
            if (word(k) != "table") return i
            val at = past(k + 1, "if", "exists", "only")
            val table = table(at) ?: return at
            val rename = find(at + 1, "rename")
            // Right after the table's name or a comma: in H2 `alter table a alter column x rename to y` renames the column
            val to = if (rename < 0 || rename != at + 1 && !isSign(rename - 1, ",")) null else when {
                word(rename + 1) == "to" || word(rename + 1) == "as" -> table(rename + 2)
                word(rename + 1) in setOf("column", "index", "key", "constraint", "partition") || word(rename + 2) == "to" -> null
                else -> table(rename + 1) // MySQL: `rename new_name`
            }
            record(if (to == null) TableAction.CHANGE else TableAction.RENAME, table.name, to?.name, i)
            return at + 1
        }

        private fun drop(i: Int): Int {
            val k = past(i + 1, "temporary", "foreign", "external")
            return when (word(k)) {
                "table" -> list(past(k + 1, "if", "exists"), if (word(i + 1) == "temporary") TableAction.TEMPORARY else TableAction.DROP, i)
                "index", "trigger" -> past(k + 1, "concurrently", "if", "exists").let { if (word(it + 1) == "on") onTable(it + 1, i) else it }
                else -> i
            }
        }

        /** `a, b, c` from [from] on, each with [action]. */
        private fun list(from: Int, action: TableAction, i: Int): Int {
            var at = from
            while (true) {
                val table = table(at) ?: return at
                record(action, table.name, at = i)
                if (!isSign(at + 1, ",")) return at + 1
                at += 2
            }
        }

        private fun rename(i: Int): Int {
            var at = past(i + 1, "table", "tables", "if", "exists")
            while (true) {
                val table = table(at) ?: return at
                if (word(at + 1) != "to") return at
                val to = table(at + 2) ?: return at
                record(TableAction.RENAME, table.name, to.name, i)
                if (!isSign(at + 3, ",")) return at + 3
                at += 4
            }
        }

        private fun comment(i: Int): Int {
            skipping = true // what is said about a table is only text
            val what = word(i + 2)
            val token = tokens.getOrNull(i + 3) ?: return i
            if (word(i + 1) != "on" || token.kind != Kind.WORD) return i
            val parts = if (what == "table") token.parts else if (what == "column") token.parts.dropLast(1) else emptyList()
            if (parts.isNotEmpty()) record(TableAction.CHANGE, name(parts), at = i)
            return i + 3
        }

        private fun into(word: String, i: Int): Int {
            var at = past(i + 1, "low_priority", "delayed", "high_priority", "ignore", "overwrite", "or", "replace", "abort", "fail", "rollback")
            val hasInto = word(at) == "into" || word(at) == "table"
            if (hasInto) at = past(at + 1, "table", "only") else if (word != "merge" || !isStart(i) || find(at, "using") < 0) return i
            val table = table(at) ?: return at
            record(TableAction.ROWS, table.name, at = i)
            return at + 1
        }

        private fun truncate(i: Int): Int = list(past(i + 1, "table", "only"), TableAction.ROWS, i)

        /** `update a set …`, `update a join b … set b.x = 1`, `update m set … from member m`. */
        private fun update(i: Int): Int {
            val at = pastTop(past(i + 1, "low_priority", "ignore", "only"))
            val table = table(at) ?: return i
            val set = find(at + 1, "set")
            if (set < 0) return i
            val from = aliases(i)
            // The columns say which table it is: `set b.x = 1`
            val end = find(set + 1, "where", "from", "order", "limit", "returning", "output").let { if (it < 0) minOf(ends[set], set + FAR) else it }
            val written = LinkedHashSet<String?>()
            var depth = 0
            for (k in set + 1 until end) {
                if (isSign(k, "(")) depth++ else if (isSign(k, ")")) depth--
                val parts = tokens[k].parts
                if (depth == 0 && parts.size > 1 && isSign(k + 1, "=") && (k == set + 1 || isSign(k - 1, ","))) {
                    from[parts[parts.size - 2].lowercase()]?.let { written += it.name }
                }
            }
            if (written.isEmpty()) written += resolve(table, from)
            written.forEach { record(TableAction.ROWS, it, at = i) }
            from.values.map { it.name }.distinct().filter { it != null && it !in written }.forEach { events += TableEvent(TableAction.READ, it, null, unit ?: tokens[i].unit) }
            return set + 1
        }

        /** `delete from a`, `delete dup from data dup join …`, `delete a where …`. */
        private fun delete(i: Int): Int {
            var at = pastTop(past(i + 1, "low_priority", "quick", "ignore"))
            if (word(at) == "from") at = past(at + 1, "only") else if (!isStart(i) && find(at, "from") < 0) return i
            var from: Map<String, Place>? = null
            while (true) {
                val table = table(at) ?: return at
                from = from ?: aliases(i)
                record(TableAction.ROWS, resolve(table, from), at = i)
                at++
                if (isSign(at, ".") && isSign(at + 1, "*")) at += 2
                if (!isSign(at, ",")) return at
                at++
            }
        }

        /** SQL Server's `top (5)`. */
        private fun pastTop(at: Int): Int = if (word(at) != "top") at else if (isSign(at + 1, "(")) pastBrackets(at + 1) else at + 2

        private fun resolve(table: Place, from: Map<String, Place>): String? = if (table.name == null) null else (from[table.name.lowercase()] ?: table).name

        /**
         * The tables the statement at [i] reads or writes, by the names it gives them: `from member m` is `m` and `member`.
         * Only outside brackets, where the written table is; a `with x as (select … from a)` part is `x`.
         */
        private fun aliases(i: Int): Map<String, Place> {
            var start = i
            if (hasWith) while (start > 0 && !tokens[start - 1].isEnd() && i - start < FAR) start--
            val end = minOf(ends[i], i + FAR)
            val found = HashMap<String, Place>()
            val parts = HashMap<String, Place>()
            var k = start
            while (k < end) {
                if (isSign(k, "(")) { k = pastBrackets(k, end); continue }
                if (k > i && isNext(k)) break
                if (word(k) == "as" && k > start) {
                    val open = past(k + 1, "not", "materialized")
                    val inside = if (isSign(open, "(")) find(open + 1, "from") else -1
                    if (inside >= 0) table(inside + 1)?.let { parts[tokens[k - 1].text.lowercase()] = it }
                }
                if (word(k) !in setOf("from", "join", "using", "update")) { k++; continue }
                var at = past(k + 1, "only", "lateral")
                while (at < end) {
                    val table = table(at) ?: break
                    val alias = past(at + 1, "as")
                    table.name?.let { found.putIfAbsent(it.substringAfterLast('.').lowercase(), table) }
                    if (tokens.getOrNull(alias)?.let { it.kind == Kind.WORD && it.parts.size == 1 && it.word !in reserved } == true) {
                        found[tokens[alias].parts[0].lowercase()] = table
                        at = alias
                    }
                    at++
                    if (isSign(at, ",")) at++ else break
                }
                k = maxOf(k + 1, at)
            }
            return found + parts
        }

        /**
         * SQL Server's `exec sp_rename 'old', 'new'`, and with `'column'` or `'index'` the renaming of a part. Without that
         * word `'a.b'` is a table or a column: a column when the script itself names a table `a`.
         */
        private fun systemRename(i: Int): Int {
            named = false // SQL Server's scripts often have no `;` before it
            if (tokens.getOrNull(i + 1)?.parts?.lastOrNull()?.equals("sp_rename", ignoreCase = true) != true) return i
            val texts = ArrayList<String>()
            var k = i + 2
            while (k < ends[i] && (tokens[k].kind == Kind.TEXT || isSign(k, ",") || isSign(k, "=") || tokens[k].text.let { it.startsWith("@") || it == "N" })) {
                if (tokens[k].kind == Kind.TEXT) texts += tokens[k].text
                k++
            }
            if (texts.size < 2) return i
            val parts = SqlTokens.of(texts[0]).firstOrNull { it.kind == Kind.WORD }?.parts ?: return k
            val isPart = when (texts.getOrNull(2)?.lowercase()) {
                "column", "index" -> true
                else -> parts.size > 1 && places[parts[parts.size - 2].lowercase()].orEmpty().any { tokens[it].parts.size == 1 }
            }
            if (!isPart) record(TableAction.RENAME, name(parts), texts[1], i) else if (parts.size > 1) record(TableAction.CHANGE, name(parts.dropLast(1)), at = i)
            return k
        }

        /**
         * SQL in a text that is run: `execute 'alter table …'`, also when it is joined from pieces with `||`, `+` or
         * `concat(…)`; a piece that isn't a text itself stands in it as [SqlTokens.VARIABLE].
         */
        private fun text(i: Int): Int {
            val sql = StringBuilder(tokens[i].text)
            val call = brackets.lastOrNull()
            var k = i + 1
            while (k < tokens.size) {
                k += if (isSign(k, "|") && isSign(k + 1, "|")) 2 else if (isSign(k, "+") || isSign(k, ",") && call?.startsWith("concat") == true) 1 else break
                if (word(k) in setOf("n", "e") && tokens.getOrNull(k + 1)?.kind == Kind.TEXT) k++
                if (tokens.getOrNull(k)?.kind == Kind.TEXT) sql.append(tokens[k++].text) else {
                    sql.append(SqlTokens.VARIABLE)
                    k = pastOperand(k)
                }
            }
            val whole = if (call == "format" || call == "sprintf") formatted.replace(sql, SqlTokens.VARIABLE.toString()) else sql.toString()
            if (SqlTokens.isStatement(whole)) Reader(SqlTokens.of(whole), events, unit ?: tokens[i].unit).also { it.cutShort = whole.last().isWhitespace() }.read()
            return k
        }

        private fun pastOperand(at: Int): Int {
            var k = if (isSign(at, "(")) pastBrackets(at) else at + 1
            while (true) k = when {
                isSign(k, "(") -> pastBrackets(k)
                isSign(k, ".") -> k + 2
                isSign(k, ":") && isSign(k + 1, ":") -> k + 3
                else -> return k
            }
        }
    }

    private val formatted = Regex("""%(?:\d+\$)?[-\d]*[A-Za-z]""")

    /** How far a statement is followed, in tokens: a long script without a single `;` must not hold up the review. */
    private const val FAR = 1_000
}
