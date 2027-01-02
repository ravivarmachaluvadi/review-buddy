package io.github.ravivarmachaluvadi.reviewbuddy.hints.rules

import io.github.ravivarmachaluvadi.reviewbuddy.diff.FileChangeStatus
import io.github.ravivarmachaluvadi.reviewbuddy.hints.Hint
import io.github.ravivarmachaluvadi.reviewbuddy.hints.HintKind
import io.github.ravivarmachaluvadi.reviewbuddy.sql.MigrationTables

/**
 * Database migration files, known by where they are and how they're named; their text says which tables they change
 * ([MigrationTables], phase 8e):
 * - Flyway: in a `db/migration/` folder, or named `V<version>__<name>` / `R__<name>` / `B<version>__<name>` (a
 *   baseline: Flyway runs it only on a database that has run no migration yet);
 * - Liquibase: in a `db/changelog/` or `liquibase/` folder, or a file with "changelog" in its name; an XML file anywhere else when a
 *   `<changeSet>` stands in its `<databaseChangeLog>`, as Liquibase asks for no folder (ORCID's are in `db/updates/`);
 * - (phase 4h-3) a hand-written upgrade script: a `.sql` file under a folder named `upgrade` or `upgrades`, run by the
 *   project's own upgrade tool (apache/dolphinscheduler's `sql/upgrade/3.5.0_schema/mysql/dolphinscheduler_ddl.sql`).
 *
 * A new file runs at the next deploy. An edited, renamed or deleted one is worse: databases that already ran it don't
 * run it again, and Flyway and Liquibase refuse to start when a file they ran has changed. Flyway's undo scripts (`U2__`), callbacks
 * (`afterMigrate.sql`) and files it skips are said to be that (phase 7p).
 */
internal object MigrationRule : HintRule {

    private val flywayName = Regex("""([VUB]\d[\w.]*|R)__.+\.((?i:sql)|java|kt)""")
    private val flywayCallback = Regex("""^(before|after|create)[A-Z]""")
    private val liquibaseExtensions = setOf("xml", "yaml", "yml", "json", "sql")
    private val changeLog = Regex("""<(\w+:)?databaseChangeLog\b[\s\S]*?<(\w+:)?changeSet\b""")
    private val include = Regex("""\binclude(All)?\b""")
    private val upgradeFolder = Regex("""/upgrades?/""", RegexOption.IGNORE_CASE)

    override fun reads(path: String): Boolean {
        val name = path.substringAfterLast('/')
        return "/$path".let { isLiquibase(it, name) || isFlyway(it, name) || isUpgradeScript(it, name) }
    }

    override fun check(file: ChangedText): List<Hint> {
        val path = "/" + file.path.replace('\\', '/')
        val name = file.fileName
        val message = when {
            isLiquibase(path, name) -> liquibase(file, name)
            isFlyway(path, name) -> flyway(file, name)
            isChangeLog(file, name) -> liquibase(file, name)
            else -> return upgradeScript(file, path, name)
        }
        return listOf(withTables(file, "$name $message", runsWhole = name.startsWith("R__")))
    }

    /** The hint, its [message] ending with ". It changes orders", or for an edit with ". The edited part changes orders"; without either when no table is named. */
    private fun withTables(file: ChangedText, message: String, runsWhole: Boolean = false): Hint {
        val old = file.input.baseText
        val new = file.input.branchText
        val isEdit = file.input.status == FileChangeStatus.MODIFIED && !runsWhole && old != null && new != null
        val changes = if (isEdit) MigrationTables.changes(old!!, new!!, file.fileName) else MigrationTables.changes(new ?: old.orEmpty(), file.fileName)
        val said = changes.sentence()?.let { ". ${if (isEdit) "The edited part" else "It"} $it" }.orEmpty()
        return file.fileHint(HintKind.MIGRATION, message + said).copy(tables = changes.tables())
    }

    private fun liquibase(file: ChangedText, name: String): String = when (file.input.status) {
        FileChangeStatus.ADDED -> "added: runs once on every database at the next deploy"
        FileChangeStatus.DELETED -> "deleted: databases that ran it keep its changes"
        FileChangeStatus.RENAMED -> renamed(file, name) + ": " +
            if (onlyListsOthers(file)) "only lists other changelogs, so no changeSet of its own runs again"
            else "Liquibase knows a changeSet by its file path, so it runs them all again"
        FileChangeStatus.MODIFIED -> "edited: " +
            if (onlyListsOthers(file)) "only lists other changelogs; one added to the list runs once on every database at the next deploy"
            else "Liquibase fails on any changeSet that already ran and was changed"
    }

    /** True for a list of other changelogs without a changeSet, before and after: a project edits such a file with every migration. */
    private fun onlyListsOthers(file: ChangedText): Boolean {
        val texts = listOfNotNull(file.input.baseText, file.input.branchText)
        return texts.any(include::containsMatchIn) && texts.none { it.contains("changeSet", ignoreCase = true) }
    }

    /** Each of these was put to Flyway 12.4.0 itself, on a database in memory (phase 7p); it knows a migration by its version, its name and its text. */
    private fun flyway(file: ChangedText, name: String): String {
        val status = file.input.status
        val old = file.input.basePath.substringAfterLast('/')
        val happened = when (status) {
            FileChangeStatus.ADDED -> "added"
            FileChangeStatus.DELETED -> "deleted"
            FileChangeStatus.RENAMED -> renamed(file, name)
            FileChangeStatus.MODIFIED -> "edited"
        }
        val isBaseline = name.startsWith("B")
        val isRepeatable = name.startsWith("R")
        val neverRan = status == FileChangeStatus.ADDED || status == FileChangeStatus.RENAMED && !flywayName.matches(old)
        return when {
            !flywayName.matches(name) ->
                if (flywayCallback.containsMatchIn(name)) "$happened: a Flyway callback, runs each time Flyway gets to that step, not once"
                else "$happened: Flyway skips a file with such a name (it wants V2__name.sql), unless the project has set other names"
            name.startsWith("U") -> "$happened: a Flyway undo script, runs only when somebody starts Flyway's undo"
            isBaseline && (neverRan || status == FileChangeStatus.RENAMED && old.substringBefore("__") == name.substringBefore("__")) ->
                "$happened: a Flyway baseline, runs only on a new database; existing ones skip it"
            neverRan -> "$happened: runs once on every database at the next deploy"
            status == FileChangeStatus.DELETED -> "$happened: databases that ran it keep its changes, and Flyway reports it as missing"
            status == FileChangeStatus.RENAMED && old != name -> "$happened: databases that already ran it fail Flyway's validation"
            status == FileChangeStatus.RENAMED ->
                "$happened: Flyway goes by the name, not the folder; ${if (isRepeatable) "it runs again" else "databases that already ran it fail"} only if its text changed too"
            isRepeatable -> "changed: runs again on every database at the next deploy"
            isBaseline -> "$happened: a Flyway baseline, runs only on a new database; existing ones don't get this change"
            else -> "$happened: databases that already ran it fail Flyway's checksum check"
        }
    }

    private fun renamed(file: ChangedText, name: String): String {
        val old = file.input.basePath.substringAfterLast('/')
        return if (old == name) "moved from ${file.input.basePath.substringBeforeLast('/')}" else "renamed from $old"
    }

    /**
     * An upgrade script, named from its version folder on (`3.5.0_schema/mysql/dolphinscheduler_ddl.sql`): the same file
     * name sits in every version and database folder. Such a tool runs the scripts of every version newer than the
     * database's, so whether an edit reaches a database depends on whether that version was already released.
     */
    private fun upgradeScript(file: ChangedText, path: String, name: String): List<Hint> {
        if (!isUpgradeScript(path, name)) return emptyList()
        val label = upgradeLabel(path)
        val message = when (file.input.status) {
            FileChangeStatus.ADDED -> "$label added: an upgrade script, runs once on each database when it is upgraded to this version"
            FileChangeStatus.MODIFIED -> "$label edited: if this version is already released, databases upgraded past it don't run it again and miss this change"
            FileChangeStatus.DELETED -> "$label deleted: databases upgraded past it keep its changes; databases upgraded later don't get them"
            FileChangeStatus.RENAMED ->
                "$label moved from ${upgradeLabel("/" + file.input.basePath.replace('\\', '/'))}: a database runs it again or never, depending on the version it was upgraded to"
        }
        return listOf(withTables(file, message))
    }

    /** The path after the last `upgrade/` folder; the file name alone when there is none (a script moved out of it). */
    private fun upgradeLabel(path: String): String =
        upgradeFolder.findAll(path).lastOrNull()?.let { path.substring(it.range.last + 1) } ?: path.substringAfterLast('/')

    private fun isUpgradeScript(path: String, name: String): Boolean = name.endsWith(".sql", ignoreCase = true) && upgradeFolder.containsMatchIn(path)

    private fun isFlyway(path: String, name: String): Boolean =
        path.contains("/db/migration/") && name.endsWith(".sql", ignoreCase = true) || flywayName.matches(name)

    /** By its text, for a folder of the project's own choice; XML only, as those texts are read anyway. A file that only lists others changes nothing itself. */
    private fun isChangeLog(file: ChangedText, name: String): Boolean =
        name.endsWith(".xml", ignoreCase = true) && listOfNotNull(file.input.branchText, file.input.baseText).any(changeLog::containsMatchIn)

    private fun isLiquibase(path: String, name: String): Boolean =
        name.substringAfterLast('.', "").lowercase() in liquibaseExtensions &&
            (path.contains("/db/changelog/") || path.contains("/liquibase/") || name.contains("changelog", ignoreCase = true))
}
