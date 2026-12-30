package io.github.ravivarmachaluvadi.reviewbuddy.sql

/** What a statement does with a table. A migration that only reads one ([READ]) says nothing about it. */
internal enum class TableAction { CREATE, DROP, RENAME, CHANGE, ROWS, TEMPORARY, READ }

/**
 * One table a statement names.
 *
 * @param table its name as written (`sales.orders`); null when the name is put together when the migration runs
 * @param to for a [TableAction.RENAME], the new name
 * @param unit the statement (or Liquibase changeSet) it is in, an index into [TableEvents.units]
 */
internal data class TableEvent(val action: TableAction, val table: String?, val to: String?, val unit: Int)

/** All of a migration's events in file order, and its statements' texts, to see which of them an edit touched. */
internal class TableEvents(val events: List<TableEvent>, val units: List<String>)

/**
 * What a migration does to which tables, once it has run (phase 8e): a table is named once, under the word that says
 * most, and one that doesn't outlive the migration (a temporary one, a helper it drops again) isn't named at all.
 */
internal class TableChanges private constructor(private val found: List<Found>, private val unknown: Boolean) {

    /** In the order they are said: what can't be undone first. */
    private enum class Kind(val words: String) {
        DROPPED("drops"), ANEW("drops and creates anew"), RENAMED("renames"), CHANGED("changes"), ROWS("changes rows of"), CREATED("creates")
    }

    private class Found(val kind: Kind, val name: String, val to: String? = null)

    /** "drops carts; changes orders, payments; creates refunds"; null when no table is named. */
    fun sentence(): String? {
        val said = Kind.entries.mapNotNull { kind ->
            val names = found.filter { it.kind == kind }.map { if (it.to == null) it.name else "${it.name} to ${it.to}" }
            if (names.isEmpty()) null else "${kind.words} ${names.take(SHOWN).joinToString(", ")}" + if (names.size > SHOWN) " and ${names.size - SHOWN} more" else ""
        }
        return (said + listOfNotNull(PUT_TOGETHER.takeIf { unknown })).joinToString("; ").ifEmpty { null }
    }

    /** Every table named, in the order of [sentence]; a renamed one by both its names. */
    fun tables(): List<String> = found.sortedBy { it.kind }.flatMap { listOfNotNull(it.name, it.to) }.distinctBy { it.lowercase() }

    /** Both together; a table in both keeps the word that says more. */
    private operator fun plus(other: TableChanges): TableChanges {
        val byName = (found + other.found).groupBy { it.name.lowercase() }
        return TableChanges(byName.values.map { same -> same.minBy { it.kind } }, unknown || other.unknown)
    }

    /** A table while the migration runs: the name it had before (null: it wasn't there), and the one it has now (null: gone). */
    private class Table(val before: String?, var now: String?) {
        var changed = false
        var rows = false
    }

    companion object {
        private const val SHOWN = 5
        private const val PUT_TOGETHER = "changes tables whose names are put together when it runs"

        fun of(all: TableEvents): TableChanges = run(all.events)

        /** What an edit is about: only the statements the two versions don't share, on both sides. */
        fun ofEdit(old: TableEvents, new: TableEvents): TableChanges = edited(old, new.units) + edited(new, old.units)

        private fun edited(all: TableEvents, others: List<String>): TableChanges {
            val left = others.groupingBy { it }.eachCount().toMutableMap()
            val same = all.units.map { unit -> (left[unit] ?: 0).let { count -> if (count > 0) left[unit] = count - 1; count > 0 } }
            // A helper table is known from the whole file, not from the edited part alone
            val lasting = run(all.events).found.flatMap { listOfNotNull(it.name, it.to) }.groupBy(::key)
            return run(all.events.filter { event -> !same[event.unit] && (event.table == null || lasting[key(event.table)].orEmpty().any { isSame(it, event.table) }) })
        }

        private fun run(all: List<TableEvent>): TableChanges {
            val events = all.filter { it.action != TableAction.READ }
            val temporary = events.filter { it.action == TableAction.TEMPORARY }.mapNotNull { it.table }.groupBy(::key)
            val tables = Tables()
            for (event in events) {
                val name = event.table ?: continue
                if (key(name).let { it.startsWith('#') || it.startsWith('@') } || temporary[key(name)].orEmpty().any { isSame(it, name) }) continue
                step(tables, event, name)
            }
            val found = ArrayList<Found>()
            val new = LinkedHashSet(tables.all.filter { it.before == null })
            for (table in tables.all) {
                val before = table.before ?: continue
                val now = table.now
                val again = if (now == null) tables.now(before)?.takeIf(new::remove) else null
                found += when {
                    again != null -> Found(Kind.ANEW, before)
                    now == null -> Found(Kind.DROPPED, before)
                    !isSame(before, now) -> Found(Kind.RENAMED, before, now)
                    table.changed -> Found(Kind.CHANGED, before)
                    else -> Found(Kind.ROWS, before)
                }
            }
            new.mapTo(found) { Found(Kind.CREATED, it.now!!) }
            return TableChanges(found, events.any { it.table == null })
        }

        private fun step(tables: Tables, event: TableEvent, name: String) {
            val there = tables.now(name)
            fun existing() = there ?: Table(name, name).also(tables::add)
            when (event.action) {
                TableAction.CREATE -> if (there == null) tables.add(Table(null, name))
                TableAction.DROP -> when {
                    there == null -> if (!tables.isGone(name)) tables.add(Table(name, null))
                    there.before == null -> tables.remove(there)
                    else -> tables.rename(there, null)
                }
                TableAction.RENAME -> existing().let { it.changed = true; if (event.to != null) tables.rename(it, event.to) }
                TableAction.CHANGE -> existing().changed = true
                TableAction.ROWS -> existing().rows = true
                TableAction.TEMPORARY, TableAction.READ -> {}
            }
        }

        /** A migration's tables, found by name without looking at all of them: a script may have thousands. */
        private class Tables {
            val all = LinkedHashSet<Table>()
            private val byName = HashMap<String, MutableList<Table>>()
            private val gone = HashMap<String, MutableList<String>>()

            fun now(name: String): Table? = byName[key(name)]?.lastOrNull { isSame(it.now!!, name) }

            fun isGone(name: String): Boolean = gone[key(name)].orEmpty().any { isSame(it, name) }

            fun add(table: Table) {
                all += table
                place(table)
            }

            fun remove(table: Table) {
                all -= table
                byName[key(table.now!!)]?.remove(table)
            }

            fun rename(table: Table, to: String?) {
                byName[key(table.now!!)]?.remove(table)
                table.now = to
                place(table)
            }

            private fun place(table: Table) {
                val now = table.now
                if (now != null) byName.getOrPut(key(now)) { ArrayList() } += table else gone.getOrPut(key(table.before!!)) { ArrayList() } += table.before
            }
        }

        private fun key(name: String): String = name.substringAfterLast('.').lowercase()

        /** `Orders` and `sales.orders` are the same table; `sales.orders` and `old.orders` aren't. */
        private fun isSame(a: String, b: String): Boolean {
            if (key(a) != key(b)) return false
            return '.' !in a || '.' !in b || a.equals(b, ignoreCase = true)
        }
    }
}

/**
 * The tables one statement reads and writes, each as written, once.
 *
 * @param unknown a name in it is put together when the statement runs
 */
internal class TablesOf(val reads: List<String>, val writes: List<String>, val unknown: Boolean) {

    operator fun plus(other: TablesOf) = TablesOf((reads + other.reads).distinct(), (writes + other.writes).distinct(), unknown || other.unknown)
}
