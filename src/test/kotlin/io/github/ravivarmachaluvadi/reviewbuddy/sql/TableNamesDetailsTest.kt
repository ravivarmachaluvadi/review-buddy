package io.github.ravivarmachaluvadi.reviewbuddy.sql

import org.junit.Assert.assertEquals
import org.junit.Test

/** Phase 8e: rare ways to write a migration, each found by breaking the reader on purpose and seeing no test of [TableNamesTest] fail. */
class TableNamesDetailsTest {

    private fun says(text: String, file: String = "V2__x.sql") = MigrationTables.changes(text.trimIndent(), file).sentence().orEmpty()
    private val some = "tables whose names are put together when it runs"

    // ---- where a statement ends ----

    /** A line with only `/` (Oracle) or `GO` (SQL Server) ends a statement; what `comment` and `grant` say is skipped until then. */
    @Test
    fun aLineThatEndsAStatement() {
        assertEquals("changes a, c", says("COMMENT ON TABLE a IS 'x'\n/\nALTER TABLE c ADD x INT\n/"))
        assertEquals("changes c", says("GRANT SELECT ON a TO b\nGO\nALTER TABLE c ADD x INT\nGO"))
    }

    @Test
    fun mysqlsOwnDelimiter() {
        assertEquals("changes c", says("DELIMITER ;;\nCREATE PROCEDURE p() BEGIN DELETE FROM a; END;;\nDELIMITER ;\nALTER TABLE c ADD x INT;"))
        assertEquals("changes a, c", says("DELIMITER |\nCOMMENT ON TABLE a IS 'x'|\nALTER TABLE c ADD x INT|"))
    }

    /** The body of a routine without quotes ends at its own `end`, not at that of an `if` or a `case`. */
    @Test
    fun theEndOfABody() {
        assertEquals("changes c", says("CREATE PROCEDURE p() BEGIN SET x = CASE WHEN 1 THEN 2 END; DELETE FROM a; END; ALTER TABLE c ADD x INT;"))
        assertEquals("changes c", says("CREATE PROCEDURE p() BEGIN IF 1 THEN SET x = 1; END IF; DELETE FROM a; END; ALTER TABLE c ADD x INT;"))
        assertEquals("changes c", says("CREATE PROCEDURE p() BEGIN CASE x WHEN 1 THEN SET y = 1; END CASE; DELETE FROM a; END; ALTER TABLE c ADD x INT;"))
    }

    /** After a statement with its table, the next one's text is run again. */
    @Test
    fun textThatIsRunAfterAnotherStatement() {
        assertEquals("changes a, b", says("ALTER TABLE a ADD x INT; SET @s = 'ALTER TABLE b ADD x INT'; EXECUTE @s;"))
    }

    // ---- words and names ----

    @Test
    fun onUpdateBeforeACharacterSet() {
        assertEquals("changes a", says("ALTER TABLE a MODIFY t TIMESTAMP ON UPDATE CURRENT_TIMESTAMP, DEFAULT CHARACTER SET utf8;"))
    }

    @Test
    fun aCommentsTextIsNotRun() {
        assertEquals("", says("COMMENT ON FUNCTION f IS 'DROP TABLE b';"))
    }

    /** PostgreSQL's short form, without `column`. */
    @Test
    fun aRenamedColumn() {
        assertEquals("changes a", says("ALTER TABLE a RENAME x TO y;"))
    }

    @Test
    fun aDoubledQuoteIsPartOfTheText() {
        assertEquals("drops b; changes a", says("EXECUTE 'ALTER TABLE a COMMENT ''x'', ADD y INT; DROP TABLE b';"))
    }

    @Test
    fun aWordOfSqlIsNoTable() {
        assertEquals("", says("DELETE FROM WHERE id = 1; INSERT INTO VALUES (1); DROP TABLE; ALTER TABLE ADD x INT;"))
    }

    // ---- which table an alias is ----

    /** The columns say which of the tables is written. */
    @Test
    fun theTableWhoseColumnIsSet() {
        assertEquals("changes rows of b", says("UPDATE a, b SET b.n = a.n;"))
        assertEquals("changes rows of a, b", says("UPDATE a x JOIN b y ON x.id = y.id SET x.n = 1, y.n = f(x.m = 1);"))
        assertEquals("an equals sign in brackets sets nothing", "changes rows of a", says("UPDATE a x JOIN b y ON x.id = y.id SET x.n = (y.n = 1), x.m = (1, y.k = 2);"))
    }

    /** SQL Server deletes doubled rows through a `with` part. */
    @Test
    fun rowsOfAWithPart() {
        assertEquals("changes rows of orders", says("WITH dup AS (SELECT id, ROW_NUMBER() OVER (PARTITION BY n ORDER BY id) AS rn FROM orders) DELETE FROM dup WHERE rn > 1;"))
        assertEquals("changes rows of orders", says("WITH dup AS (SELECT id FROM orders) UPDATE dup SET n = 1;"))
    }

    /** The `b` in brackets has nothing to do with the table that is written. */
    @Test
    fun anAliasInsideBrackets() {
        assertEquals("changes rows of x", says("UPDATE x SET n = (SELECT 1 FROM b x WHERE x.id = 1);"))
        assertEquals("changes rows of x", says("DELETE FROM x WHERE id IN (SELECT id FROM b x);"))
    }

    // ---- names put together ----

    @Test
    fun concatAndFormat() {
        assertEquals("changes a", says("SET @s = CONCAT('ALTER TABLE ', 'a', ' ADD x INT'); PREPARE p FROM @s;"))
        assertEquals("changes $some", says("EXECUTE format('ALTER TABLE t_%s ADD x INT', n);"))
    }

    @Test
    fun wordsOfJavaAreNotSql() {
        assertEquals("changes a", says("class V2__x { Truncate orders = new Truncate(); void migrate() { s.execute(\"ALTER TABLE a ADD x INT\"); } }", "V2__x.java"))
        assertEquals("changes a", says("// s.execute(\"DROP TABLE x\");\ns.execute(\"ALTER TABLE a ADD x INT\");", "V2__x.java"))
    }

    // ---- what is left at the end ----

    @Test
    fun temporaryTables() {
        assertEquals("changes rows of a", says("CREATE TEMPORARY TABLE tmp (id INT); INSERT INTO tmp SELECT 1; UPDATE a SET n = 1;"))
        assertEquals("Oracle's stay, only their rows go", "creates a", says("CREATE GLOBAL TEMPORARY TABLE a (id INT);"))
    }

    @Test
    fun oneNameInTwoSchemas() {
        assertEquals("changes x.a, y.a", says("ALTER TABLE x.a ADD n INT; ALTER TABLE y.a ADD n INT;"))
        assertEquals("changes x.a", says("ALTER TABLE x.a ADD n INT; UPDATE a SET n = 1;"))
    }

    @Test
    fun droppedTwice() {
        assertEquals("drops a", says("DROP TABLE a; DROP TABLE IF EXISTS a;"))
    }

    // ---- an edited file ----

    @Test
    fun anEditInsideABlock() {
        val old = "DO $$ BEGIN ALTER TABLE a ADD x INT; ALTER TABLE b ADD x INT; END $$;"
        assertEquals("changes b", MigrationTables.changes(old, old.replace("b ADD x", "b ADD y"), "V2__x.sql").sentence())
    }

    /** The old statement changed the table, the new one drops it: the word that says more. */
    @Test
    fun anEditThatDropsWhatItChangedBefore() {
        assertEquals("drops a", MigrationTables.changes("ALTER TABLE a ADD x INT;", "DROP TABLE a;", "V2__x.sql").sentence())
        assertEquals("drops a", MigrationTables.changes("DROP TABLE a;", "ALTER TABLE a ADD x INT;", "V2__x.sql").sentence())
    }

    @Test
    fun anEditedHelper() {
        val old = "CREATE TABLE helper (id INT);\nINSERT INTO helper VALUES (1);\nUPDATE a SET n = 1;\nDROP TABLE helper;"
        assertEquals("changes rows of a", MigrationTables.changes(old, old.replace("(1)", "(2)").replace("n = 1", "n = 2"), "V2__x.sql").sentence())
    }

    // ---- Liquibase ----

    @Test
    fun liquibaseSql() {
        assertEquals("changes rows of a, b", says("""{"databaseChangeLog": [{"changeSet": {"changes": [{"sql": "UPDATE a SET n = 1"}, {"sql": {"sql": "UPDATE b SET n = 1"}}]}}]}""", "changelog.json"))
        assertEquals("changes a; changes rows of b", says("databaseChangeLog:\n- changeSet:\n    changes:\n    - addColumn: {tableName: a, columns: []}\n    - sql: >\n        UPDATE b\n        SET n = 1\n", "changelog.yaml"))
    }
}
