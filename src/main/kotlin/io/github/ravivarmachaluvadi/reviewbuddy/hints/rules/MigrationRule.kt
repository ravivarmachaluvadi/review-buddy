package io.github.ravivarmachaluvadi.reviewbuddy.hints.rules

import io.github.ravivarmachaluvadi.reviewbuddy.diff.FileChangeStatus
import io.github.ravivarmachaluvadi.reviewbuddy.hints.Hint
import io.github.ravivarmachaluvadi.reviewbuddy.hints.HintKind

/**
 * Database migration files, by where they are and how they're named (the text isn't needed):
 * - Flyway: in a `db/migration/` folder, or named `V<version>__<name>` / `R__<name>` / `B<version>__<name>` (a
 *   baseline: Flyway runs it only on a database that has run no migration yet);
 * - Liquibase: in a `db/changelog/` or `liquibase/` folder, or a file with "changelog" in its name;
 * - (phase 4h-3) a hand-written upgrade script: a `.sql` file under a folder named `upgrade` or `upgrades`, run by the
 *   project's own upgrade tool (apache/dolphinscheduler's `sql/upgrade/3.5.0_schema/mysql/dolphinscheduler_ddl.sql`).
 *
 * A new file runs at the next deploy. An edited, renamed or deleted one is worse: databases that already ran it don't
 * run it again, and Flyway and Liquibase refuse to start when a file they ran has changed.
 */
internal object MigrationRule : HintRule {

    private val flywayName = Regex("""([VUB]\d[\w.]*|R)__.+\.(sql|java|kt)""")
    private val flywayBaseline = Regex("""^B\d[\w.]*__""")
    private val liquibaseExtensions = setOf("xml", "yaml", "yml", "json", "sql")
    private val upgradeFolder = Regex("""/upgrades?/""", RegexOption.IGNORE_CASE)

    override fun reads(path: String) = false

    override fun check(file: ChangedText): List<Hint> {
        val path = "/" + file.path.replace('\\', '/')
        val name = file.fileName
        val liquibase = isLiquibase(path, name)
        if (!liquibase && !isFlyway(path, name)) return upgradeScript(file, path, name)
        val repeatable = !liquibase && name.startsWith("R__")
        val tool = if (liquibase) "Liquibase" else "Flyway"
        val message = when (file.input.status) {
            FileChangeStatus.ADDED ->
                if (!liquibase && flywayBaseline.containsMatchIn(name)) "$name added: a Flyway baseline, runs only on a new database; existing ones skip it"
                else "$name added: runs once on every database at the next deploy"
            FileChangeStatus.DELETED -> if (liquibase) "$name deleted: databases that ran it keep its changes" else "$name deleted: databases that ran it keep its changes, and Flyway reports it as missing"
            FileChangeStatus.RENAMED -> {
                val from = file.input.basePath.substringAfterLast('/')
                if (liquibase) "$name renamed from $from: Liquibase knows a changeSet by its file path, so it runs them all again"
                else "$name renamed from $from: databases that already ran it fail $tool's validation"
            }
            FileChangeStatus.MODIFIED -> when {
                repeatable -> "$name changed: runs again on every database at the next deploy"
                liquibase -> "$name edited: Liquibase fails on any changeSet that already ran and was changed"
                else -> "$name edited: databases that already ran it fail Flyway's checksum check"
            }
        }
        return listOf(file.fileHint(HintKind.MIGRATION, message))
    }

    /**
     * An upgrade script, named from its version folder on (`3.5.0_schema/mysql/dolphinscheduler_ddl.sql`): the same file
     * name sits in every version and database folder. Such a tool runs the scripts of every version newer than the
     * database's, so whether an edit reaches a database depends on whether that version was already released.
     */
    private fun upgradeScript(file: ChangedText, path: String, name: String): List<Hint> {
        if (!name.endsWith(".sql", ignoreCase = true) || !upgradeFolder.containsMatchIn(path)) return emptyList()
        val label = upgradeLabel(path)
        val message = when (file.input.status) {
            FileChangeStatus.ADDED -> "$label added: an upgrade script, runs once on each database when it is upgraded to this version"
            FileChangeStatus.MODIFIED -> "$label edited: if this version is already released, databases upgraded past it don't run it again and miss this change"
            FileChangeStatus.DELETED -> "$label deleted: databases upgraded past it keep its changes; databases upgraded later don't get them"
            FileChangeStatus.RENAMED ->
                "$label moved from ${upgradeLabel("/" + file.input.basePath.replace('\\', '/'))}: a database runs it again or never, depending on the version it was upgraded to"
        }
        return listOf(file.fileHint(HintKind.MIGRATION, message))
    }

    /** The path after the last `upgrade/` folder; the file name alone when there is none (a script moved out of it). */
    private fun upgradeLabel(path: String): String =
        upgradeFolder.findAll(path).lastOrNull()?.let { path.substring(it.range.last + 1) } ?: path.substringAfterLast('/')

    private fun isFlyway(path: String, name: String): Boolean =
        (path.contains("/db/migration/") && name.substringAfterLast('.', "") in setOf("sql", "java", "kt")) || flywayName.matches(name)

    private fun isLiquibase(path: String, name: String): Boolean =
        name.substringAfterLast('.', "").lowercase() in liquibaseExtensions &&
            (path.contains("/db/changelog/") || path.contains("/liquibase/") || name.contains("changelog", ignoreCase = true))
}
