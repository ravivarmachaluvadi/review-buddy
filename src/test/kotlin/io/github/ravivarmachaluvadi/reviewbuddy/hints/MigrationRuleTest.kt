package io.github.ravivarmachaluvadi.reviewbuddy.hints

/** Flyway and Liquibase files: a new one runs at deploy; an edited, renamed or deleted one breaks databases that ran it. */
class MigrationRuleTest : HintTestCase() {

    private val v1 = "src/main/resources/db/migration/V1__create_orders.sql"
    private val sql = "CREATE TABLE orders (id BIGINT PRIMARY KEY);"

    private fun run(vararg files: HintInput) = hints(HintKind.MIGRATION, *files)

    fun testNewFlywayMigration() {
        assertEquals(
            listOf("V2__add_discount.sql added: runs once on every database at the next deploy"),
            run(changed("src/main/resources/db/migration/V2__add_discount.sql", null, "ALTER TABLE orders ADD discount INT;")),
        )
    }

    /**
     * A baseline (`B<version>__`) builds a new database in one step; a database that already ran migrations skips it.
     * hertzbeat keeps one per database (phase 4j-1).
     */
    fun testNewFlywayBaseline() {
        val message = "B200__current_schema.sql added: a Flyway baseline, runs only on a new database; existing ones skip it"
        assertEquals(listOf(message), run(changed("src/main/resources/db/migration/h2/B200__current_schema.sql", null, sql)))
        assertEquals("known by its name in any folder", listOf(message), run(changed("sql/B200__current_schema.sql", null, sql)))
        assertEquals(
            listOf("B200__current_schema.sql edited: databases that already ran it fail Flyway's checksum check"),
            run(changed("src/main/resources/db/migration/h2/B200__current_schema.sql", "$sql ", sql)),
        )
    }

    fun testEditedFlywayMigration() {
        assertEquals(
            listOf("V1__create_orders.sql edited: databases that already ran it fail Flyway's checksum check"),
            run(changed(v1, sql, "CREATE TABLE orders (id BIGINT PRIMARY KEY, total INT);")),
        )
    }

    fun testDeletedFlywayMigration() {
        assertEquals(
            listOf("V1__create_orders.sql deleted: databases that ran it keep its changes, and Flyway reports it as missing"),
            run(changed(v1, sql, null)),
        )
    }

    fun testRenamedFlywayMigration() {
        assertEquals(
            listOf("V1__create_orders.sql renamed from V1__init.sql: databases that already ran it fail Flyway's validation"),
            run(changed(v1, sql, sql, basePath = "src/main/resources/db/migration/V1__init.sql")),
        )
    }

    /** Flyway runs a repeatable migration again whenever it changes: expected, but it still runs at deploy. */
    fun testChangedRepeatableMigration() {
        assertEquals(
            listOf("R__order_views.sql changed: runs again on every database at the next deploy"),
            run(changed("src/main/resources/db/migration/R__order_views.sql", "CREATE VIEW v AS SELECT 1;", "CREATE VIEW v AS SELECT 2;")),
        )
    }

    fun testEditedLiquibaseChangelog() {
        assertEquals(
            listOf("db.changelog-master.yaml edited: Liquibase fails on any changeSet that already ran and was changed"),
            run(changed("src/main/resources/db/changelog/db.changelog-master.yaml", "databaseChangeLog: []", "databaseChangeLog:\n  - include: {file: a.sql}")),
        )
    }

    fun testSqlOutsideTheMigrationFoldersIsQuiet() {
        assertEquals(emptyList<String>(), run(changed("src/main/resources/sql/monthly-report.sql", "SELECT 1;", "SELECT 2;")))
    }

    fun testTestDataMigrationIsQuiet() {
        assertEquals(emptyList<String>(), run(changed("src/test/resources/db/migration/V9__test_orders.sql", null, "INSERT INTO orders VALUES (1);")))
    }

    // Phase 4h-3: hand-written upgrade scripts (apache/dolphinscheduler's `sql/upgrade/<version>_schema/<database>/`), run
    // by the project's own upgrade tool. The message names the path from the version folder on: the same file name is in
    // every version and database folder.

    private val upgrade = "dolphinscheduler-dao/src/main/resources/sql/upgrade"
    private val ddl = "ALTER TABLE t_ds_task_instance ADD COLUMN cpu_quota INT;"

    fun testUpgradeScriptAdded() {
        assertEquals(
            listOf(
                "3.5.0_schema/mysql/dolphinscheduler_ddl.sql added: an upgrade script, runs once on each database when it is upgraded to this version",
                "3.5.0_schema/postgresql/dolphinscheduler_ddl.sql added: an upgrade script, runs once on each database when it is upgraded to this version",
            ),
            run(
                changed("$upgrade/3.5.0_schema/mysql/dolphinscheduler_ddl.sql", null, ddl),
                changed("$upgrade/3.5.0_schema/postgresql/dolphinscheduler_ddl.sql", null, ddl),
            ),
        )
    }

    fun testUpgradeScriptEdited() {
        assertEquals(
            listOf("3.5.0_schema/mysql/dolphinscheduler_dml.sql edited: if this version is already released, databases upgraded past it don't run it again and miss this change"),
            run(changed("$upgrade/3.5.0_schema/mysql/dolphinscheduler_dml.sql", "UPDATE t SET a = 1;", "UPDATE t SET a = 2;")),
        )
    }

    fun testUpgradeScriptDeletedOrMoved() {
        assertEquals(
            listOf(
                "3.4.0_schema/mysql/dolphinscheduler_dml.sql deleted: databases upgraded past it keep its changes; databases upgraded later don't get them",
                "3.5.0_schema/mysql/dolphinscheduler_ddl.sql moved from 3.4.0_schema/mysql/dolphinscheduler_ddl.sql: a database runs it again or never, depending on the version it was upgraded to",
            ),
            run(
                changed("$upgrade/3.4.0_schema/mysql/dolphinscheduler_dml.sql", "UPDATE t SET a = 1;", null),
                changed("$upgrade/3.5.0_schema/mysql/dolphinscheduler_ddl.sql", ddl, ddl, basePath = "$upgrade/3.4.0_schema/mysql/dolphinscheduler_ddl.sql"),
            ),
        )
    }

    /** Flyway's naming wins over the folder: Flyway runs that file, not the project's upgrade tool. */
    fun testAFlywayFileInAnUpgradeFolderStaysFlyway() {
        assertEquals(
            listOf("V3__orders.sql added: runs once on every database at the next deploy"),
            run(changed("src/main/resources/upgrade/V3__orders.sql", null, ddl)),
        )
    }

    /**
     * Quiet: the full schema that new installs start from (`sql/dolphinscheduler_mysql.sql`), upgrade notes in the docs,
     * Java upgrade code in an `upgrade` package, a script whose name only starts with "upgrade", and test data.
     */
    fun testFullSchemaAndOtherUpgradeFilesAreQuiet() {
        assertEquals(
            emptyList<String>(),
            run(
                changed("dolphinscheduler-dao/src/main/resources/sql/dolphinscheduler_mysql.sql", ddl, "$ddl\n$ddl"),
                changed("docs/docs/en/guide/upgrade/incompatible.md", "# Incompatible", "# Incompatible\n\n- a change"),
                changed(
                    "dolphinscheduler-tools/src/main/java/org/apache/dolphinscheduler/tools/upgrade/v350/V350Upgrader.java",
                    "package org.apache.dolphinscheduler.tools.upgrade.v350;\npublic class V350Upgrader {\n    void run() {\n    }\n}\n",
                    "package org.apache.dolphinscheduler.tools.upgrade.v350;\npublic class V350Upgrader {\n    void run() {\n        migrate();\n    }\n}\n",
                ),
                changed("dolphinscheduler-dao/src/main/resources/sql/upgrade-notes.sql", null, ddl),
                changed("dolphinscheduler-dao/src/test/resources/sql/upgrade/3.5.0_schema/mysql/dolphinscheduler_ddl.sql", null, ddl),
            ),
        )
    }
}
