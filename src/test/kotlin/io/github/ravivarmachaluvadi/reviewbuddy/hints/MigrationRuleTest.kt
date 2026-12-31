package io.github.ravivarmachaluvadi.reviewbuddy.hints

/** Flyway and Liquibase files: a new one runs at deploy; an edited, renamed or deleted one breaks databases that ran it. */
class MigrationRuleTest : HintTestCase() {

    private val v1 = "src/main/resources/db/migration/V1__create_orders.sql"

    /** Names no table, for the tests about how a file is run; which tables it changes has tests of its own below. */
    private val sql = "CREATE VIEW open_orders AS SELECT * FROM orders;"
    private val create = "CREATE TABLE orders (id BIGINT PRIMARY KEY);"

    private fun run(vararg files: HintInput) = hints(HintKind.MIGRATION, *files)

    fun testNewFlywayMigration() {
        assertEquals(
            listOf("V2__add_discount.sql added: runs once on every database at the next deploy. It changes orders"),
            run(changed("src/main/resources/db/migration/V2__add_discount.sql", null, "ALTER TABLE orders ADD discount INT;")),
        )
    }

    /** The Hints tab asks about them by a right-click: all of them, also those the text leaves out, and a renamed one by both its names. */
    fun testAHintKnowsItsTables() {
        fun tables(vararg files: HintInput) = all(*files).filter { it.kind == HintKind.MIGRATION }.map { it.tables }
        val path = "src/main/resources/db/migration/V2__more.sql"
        assertEquals(
            listOf(listOf("carts", "old_orders", "orders", "a", "b", "c", "d", "e", "f")),
            tables(changed(path, null, "ALTER TABLE old_orders RENAME TO orders; DROP TABLE carts;" + "abcdef".toList().joinToString("") { "CREATE TABLE $it (id INT);" })),
        )
        assertEquals("made anew", listOf(listOf("Orders")), tables(changed(path, null, "DROP TABLE Orders; CREATE TABLE orders (id INT);")))
        assertEquals(
            "kept aside, and made anew: once each", listOf(listOf("orders", "orders_old")),
            tables(changed(path, null, "ALTER TABLE orders RENAME TO orders_old; CREATE TABLE orders (id INT);")),
        )
        assertEquals("only what the edit is about", listOf(listOf("refunds")), tables(changed(path, create, "$create CREATE TABLE refunds (id INT);")))
        assertEquals("no table named", listOf(emptyList<String>()), tables(changed(path, null, "SELECT 1;")))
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
            "Flyway never runs it again and accepts another text (phase 7p)",
            listOf("B200__current_schema.sql edited: a Flyway baseline, runs only on a new database; existing ones don't get this change"),
            run(changed("src/main/resources/db/migration/h2/B200__current_schema.sql", "$sql ", sql)),
        )
    }

    fun testEditedFlywayMigration() {
        assertEquals(
            listOf("V1__create_orders.sql edited: databases that already ran it fail Flyway's checksum check. The edited part creates orders"),
            run(changed(v1, create, "CREATE TABLE orders (id BIGINT PRIMARY KEY, total INT);")),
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

    /** Phase 7p: Flyway itself (12.4.0) accepts a file in another folder, as long as its name and its text are the same. */
    fun testMovedFlywayMigration() {
        fun moved(name: String) = run(changed("src/main/resources/db/migration/h2/$name", sql, sql, basePath = "src/main/resources/db/migration/$name"))
        val from = "moved from src/main/resources/db/migration: Flyway goes by the name, not the folder;"
        assertEquals(listOf("V1__a.sql $from databases that already ran it fail only if its text changed too"), moved("V1__a.sql"))
        assertEquals(listOf("R__views.sql $from it runs again only if its text changed too"), moved("R__views.sql"))
    }

    fun testRenamedBaselineAndRepeatable() {
        fun renamed(from: String, to: String) = run(changed("src/main/resources/db/migration/$to", sql, sql, basePath = "src/main/resources/db/migration/$from")).single()
        assertEquals("B2__all.sql renamed from B2__schema.sql: a Flyway baseline, runs only on a new database; existing ones skip it", renamed("B2__schema.sql", "B2__all.sql"))
        assertEquals("B3__schema.sql renamed from B2__schema.sql: databases that already ran it fail Flyway's validation", renamed("B2__schema.sql", "B3__schema.sql"))
        assertEquals("R__v.sql renamed from R__w.sql: databases that already ran it fail Flyway's validation", renamed("R__w.sql", "R__v.sql"))
        assertEquals("nobody ran it under a name that Flyway skips", "V2__init.sql renamed from init.sql: runs once on every database at the next deploy", renamed("init.sql", "V2__init.sql"))
    }

    /** Phase 7p: an undo script, a callback and a name without a version don't run once at the next deploy, and Flyway doesn't check their text. */
    fun testFilesThatFlywayDoesNotRunOnce() {
        val folder = "src/main/resources/db/migration"
        val undo = "a Flyway undo script, runs only when somebody starts Flyway's undo"
        assertEquals(listOf("U1__a.sql added: $undo"), run(changed("$folder/U1__a.sql", null, sql)))
        assertEquals(listOf("U1__a.sql edited: $undo"), run(changed("$folder/U1__a.sql", "$sql ", sql)))
        assertEquals(listOf("U1__a.sql deleted: $undo"), run(changed("$folder/U1__a.sql", sql, null)))
        val callback = "a Flyway callback, runs each time Flyway gets to that step, not once"
        assertEquals(listOf("afterMigrate.sql added: $callback"), run(changed("$folder/afterMigrate.sql", null, sql)))
        assertEquals(listOf("beforeEachMigrate__log.sql edited: $callback"), run(changed("$folder/beforeEachMigrate__log.sql", "$sql ", sql)))
        val skipped = "Flyway skips a file with such a name (it wants V2__name.sql), unless the project has set other names"
        assertEquals(listOf("V2_add.sql added: $skipped"), run(changed("$folder/V2_add.sql", null, sql)))
        assertEquals(listOf("init.sql edited: $skipped"), run(changed("$folder/init.sql", "$sql ", sql)))
        assertEquals("a helper class of the migrations", emptyList<String>(), run(changed("src/main/java/db/migration/Tables.java", null, "package db.migration; class Tables { }")))
        assertEquals(listOf("V2__add.SQL added: runs once on every database at the next deploy"), run(changed("$folder/V2__add.SQL", null, sql)))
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
            listOf("orders.yaml edited: Liquibase fails on any changeSet that already ran and was changed"),
            run(changed("src/main/resources/db/changelog/orders.yaml", "databaseChangeLog: []", "databaseChangeLog:\n  - changeSet: {id: 1, author: a}")),
        )
    }

    /** OpenELIS adds a line to such a list with every migration: no changeSet stands in it, so none of its own can fail or run again. */
    fun testALiquibaseFileThatOnlyListsOthers() {
        val folder = "src/main/resources/liquibase/3.6.x.x"
        fun list(vararg files: String) = "<databaseChangeLog>" + files.joinToString("") { "<include file=\"$it\"/>" } + "</databaseChangeLog>"
        val edited = "edited: only lists other changelogs; one added to the list runs once on every database at the next deploy"
        assertEquals(listOf("base.xml $edited"), run(changed("$folder/base.xml", list("a.xml"), list("a.xml", "b.xml"))))
        assertEquals(
            listOf("db.changelog-master.yaml $edited"),
            run(changed("src/main/resources/db/changelog/db.changelog-master.yaml", "databaseChangeLog: []", "databaseChangeLog:\n  - includeAll: {path: sql/}")),
        )
        assertEquals(
            listOf("base.xml moved from $folder: only lists other changelogs, so no changeSet of its own runs again"),
            run(changed("$folder/new/base.xml", list("a.xml"), list("a.xml"), basePath = "$folder/base.xml")),
        )
        val both = "<databaseChangeLog><include file='a.xml'/><changeSet id='1' author='a'/></databaseChangeLog>"
        val fails = "base.xml edited: Liquibase fails on any changeSet that already ran and was changed"
        assertEquals("it has a changeSet too", listOf(fails), run(changed("$folder/base.xml", both, "$both ")))
        assertEquals("its changeSet was taken out", listOf(fails), run(changed("$folder/base.xml", both, list("a.xml"))))
    }

    fun testMovedLiquibaseChangelog() {
        assertEquals(
            listOf("orders.xml moved from src/main/resources/db/changelog: Liquibase knows a changeSet by its file path, so it runs them all again"),
            run(changed("src/main/resources/db/changelog/v2/orders.xml", "<databaseChangeLog/>", "<databaseChangeLog/>", basePath = "src/main/resources/db/changelog/orders.xml")),
        )
    }

    /** ORCID keeps its changelogs in `db/updates/`: Liquibase asks for no folder, so the text says what the file is. A list of other files changes nothing by itself. */
    fun testAChangelogInAFolderOfItsOwnName() {
        fun log(inside: String) = "<?xml version='1.0'?>\n<databaseChangeLog xmlns='http://www.liquibase.org/xml/ns/dbchangelog'>$inside</databaseChangeLog>"
        val phone = log("<changeSet id='1' author='a'><createTable tableName='recovery_phone'><column name='id' type='bigint'/></createTable></changeSet>")
        val path = "orcid-persistence/src/main/resources/db/updates/create_phone_table.xml"
        assertEquals(
            listOf("create_phone_table.xml added: runs once on every database at the next deploy. It creates recovery_phone"),
            run(changed(path, null, phone)),
        )
        assertEquals("deleted", listOf("create_phone_table.xml deleted: databases that ran it keep its changes. It creates recovery_phone"), run(changed(path, phone, null)))
        assertEquals(
            "a list of others", emptyList<String>(),
            run(changed("orcid-persistence/src/main/resources/db-master.xml", log("<include file='/db/updates/a.xml'/>"), log("<include file='/db/updates/a.xml'/><include file='/db/updates/b.xml'/>"))),
        )
        assertEquals("another XML file", emptyList<String>(), run(changed("src/main/resources/db/updates/beans.xml", null, "<beans><bean id='changeSet' class='databaseChangeLog'/></beans>")))
    }

    fun testSqlOutsideTheMigrationFoldersIsQuiet() {
        assertEquals(emptyList<String>(), run(changed("src/main/resources/sql/monthly-report.sql", "SELECT 1;", "SELECT 2;")))
    }

    fun testTestDataMigrationIsQuiet() {
        assertEquals(emptyList<String>(), run(changed("src/test/resources/db/migration/V9__test_orders.sql", null, "INSERT INTO orders VALUES (1);")))
    }

    // Phase 8e: the tables a migration is about. How SQL is read is in TableNamesTest.

    /** A deleted file is told by what it did; a repeatable one runs whole again, however small the edit. */
    fun testTheTablesOfADeletedMovedAndRepeatableMigration() {
        val folder = "src/main/resources/db/migration"
        assertEquals(
            listOf("V1__create_orders.sql deleted: databases that ran it keep its changes, and Flyway reports it as missing. It creates orders"),
            run(changed(v1, create, null)),
        )
        assertEquals(
            listOf("V1__a.sql renamed from V1__b.sql: databases that already ran it fail Flyway's validation. It creates orders"),
            run(changed("$folder/V1__a.sql", create, create, basePath = "$folder/V1__b.sql")),
        )
        val rates = "DELETE FROM rates;\nINSERT INTO taxes VALUES (1);"
        assertEquals(
            listOf("R__rates.sql changed: runs again on every database at the next deploy. It changes rows of rates, taxes"),
            run(changed("$folder/R__rates.sql", rates, rates.replace("1", "2"))),
        )
    }

    fun testAnEditOfACommentNamesNoTable() {
        assertEquals(
            listOf("V1__create_orders.sql edited: databases that already ran it fail Flyway's checksum check"),
            run(changed(v1, create, "-- the shop's orders\n$create")),
        )
    }

    fun testTheTablesOfALiquibaseChangelogAndAJavaMigration() {
        val log = "<databaseChangeLog><changeSet id='1' author='a'><addColumn tableName='orders'><column name='x' type='int'/></addColumn></changeSet></databaseChangeLog>"
        assertEquals(
            listOf("orders.xml added: runs once on every database at the next deploy. It changes orders"),
            run(changed("src/main/resources/db/changelog/orders.xml", null, log)),
        )
        val java = "package db.migration; class V2__x { void migrate(Context c) throws Exception { c.statement().execute(\"DROP TABLE carts\"); } }"
        assertEquals(
            listOf("V2__x.java added: runs once on every database at the next deploy. It drops carts"),
            run(changed("src/main/java/db/migration/V2__x.java", null, java)),
        )
    }

    // Phase 4h-3: hand-written upgrade scripts (apache/dolphinscheduler's `sql/upgrade/<version>_schema/<database>/`), run
    // by the project's own upgrade tool. The message names the path from the version folder on: the same file name is in
    // every version and database folder.

    private val upgrade = "dolphinscheduler-dao/src/main/resources/sql/upgrade"
    private val ddl = "ALTER TABLE t_ds_task_instance ADD COLUMN cpu_quota INT;"

    fun testUpgradeScriptAdded() {
        assertEquals(
            listOf(
                "3.5.0_schema/mysql/dolphinscheduler_ddl.sql added: an upgrade script, runs once on each database when it is upgraded to this version. It changes t_ds_task_instance",
                "3.5.0_schema/postgresql/dolphinscheduler_ddl.sql added: an upgrade script, runs once on each database when it is upgraded to this version. It changes t_ds_task_instance",
            ),
            run(
                changed("$upgrade/3.5.0_schema/mysql/dolphinscheduler_ddl.sql", null, ddl),
                changed("$upgrade/3.5.0_schema/postgresql/dolphinscheduler_ddl.sql", null, ddl),
            ),
        )
    }

    fun testUpgradeScriptEdited() {
        assertEquals(
            listOf("3.5.0_schema/mysql/dolphinscheduler_dml.sql edited: if this version is already released, databases upgraded past it don't run it again and miss this change. The edited part changes rows of t"),
            run(changed("$upgrade/3.5.0_schema/mysql/dolphinscheduler_dml.sql", "UPDATE t SET a = 1;", "UPDATE t SET a = 2;")),
        )
    }

    fun testUpgradeScriptDeletedOrMoved() {
        assertEquals(
            listOf(
                "3.4.0_schema/mysql/dolphinscheduler_dml.sql deleted: databases upgraded past it keep its changes; databases upgraded later don't get them. It changes rows of t",
                "3.5.0_schema/mysql/dolphinscheduler_ddl.sql moved from 3.4.0_schema/mysql/dolphinscheduler_ddl.sql: a database runs it again or never, depending on the version it was upgraded to. It changes t_ds_task_instance",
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
            listOf("V3__orders.sql added: runs once on every database at the next deploy. It changes t_ds_task_instance"),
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
