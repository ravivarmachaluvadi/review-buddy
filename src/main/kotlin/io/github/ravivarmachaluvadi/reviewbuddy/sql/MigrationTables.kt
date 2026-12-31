package io.github.ravivarmachaluvadi.reviewbuddy.sql

/** The tables a migration file is about, whatever it is written in: SQL, a Liquibase change log, or Java or Kotlin code. */
internal object MigrationTables {

    fun changes(text: String, fileName: String): TableChanges = TableChanges.of(events(text, fileName))

    /** What an edit of the file from [old] to [new] is about. */
    fun changes(old: String, new: String, fileName: String): TableChanges = TableChanges.ofEdit(events(old, fileName), events(new, fileName))

    private fun events(text: String, fileName: String): TableEvents {
        val extension = fileName.substringAfterLast('.', "").lowercase()
        return when {
            text.length > LONGEST -> TableEvents(emptyList(), emptyList())
            extension == "java" || extension == "kt" -> TableNames.events(text, java = true)
            else -> ChangeLogTables.events(text, extension) ?: TableNames.events(text)
        }
    }

    /** A longer file is a dump of data; reading it would hold up the review. */
    private const val LONGEST = 5_000_000
}
