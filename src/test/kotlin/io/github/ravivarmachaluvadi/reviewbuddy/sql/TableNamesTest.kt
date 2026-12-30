package io.github.ravivarmachaluvadi.reviewbuddy.sql

import org.junit.Assert.assertEquals
import org.junit.Test

/** Phase 8e: what a migration does to which tables, read from its text ([MigrationTables]). */
class TableNamesTest {

    private fun says(sql: String) = MigrationTables.changes(sql.trimIndent(), "V2__x.sql").sentence().orEmpty()

    @Test
    fun eachKindOfChangeHasItsWord() {
        assertEquals("creates orders", says("CREATE TABLE orders (id BIGINT PRIMARY KEY, customer BIGINT REFERENCES customers (id));"))
        assertEquals("changes orders", says("ALTER TABLE orders ADD discount INT;"))
        assertEquals("drops orders", says("DROP TABLE orders;"))
        assertEquals("changes rows of orders", says("UPDATE orders SET total = 0 WHERE total IS NULL;"))
        assertEquals("renames orders to old_orders", says("ALTER TABLE orders RENAME TO old_orders;"))
    }

    /** The most dangerous first; a table once, under the word that says most. */
    @Test
    fun aTableIsNamedOnceUnderTheStrongestWord() {
        assertEquals(
            "drops carts; changes orders; changes rows of prices; creates refunds",
            says(
                """
                CREATE TABLE refunds (id BIGINT);
                INSERT INTO refunds SELECT id FROM payments;
                UPDATE prices SET amount = 1;
                UPDATE orders SET state = 'NEW';
                ALTER TABLE orders MODIFY state VARCHAR(20) NOT NULL;
                CREATE INDEX idx_state ON orders (state);
                DROP TABLE carts;
                """,
            ),
        )
    }

    @Test
    fun aTableThatIsOnlyReadIsNotNamed() {
        assertEquals("changes rows of a", says("insert into a (id) select b.id from b join c on c.id = b.id where exists (select 1 from d);"))
        assertEquals("", says("SELECT * FROM orders;"))
        assertEquals("", says(""))
    }

    /** `ON UPDATE`, `FOR UPDATE`, `ON DUPLICATE KEY UPDATE`, `ON DELETE`: no table follows. */
    @Test
    fun wordsThatOnlyLookLikeAWrite() {
        assertEquals("creates a", says("CREATE TABLE a (t TIMESTAMP DEFAULT now() ON UPDATE CURRENT_TIMESTAMP, b INT REFERENCES b (id) ON DELETE CASCADE ON UPDATE CASCADE);"))
        assertEquals("changes rows of a", says("INSERT INTO a (id, n) VALUES (1, 2) ON DUPLICATE KEY UPDATE n = VALUES(n);"))
        assertEquals("changes rows of a", says("INSERT INTO a (id) VALUES (1) ON CONFLICT (id) DO UPDATE SET n = 1;"))
        assertEquals("", says("SELECT * FROM a FOR UPDATE; GRANT SELECT, INSERT, UPDATE, DELETE ON a TO app;"))
    }

    @Test
    fun namesInQuotesWithSchemaAndPlaceholders() {
        assertEquals("changes orders", says("ALTER TABLE `orders` ADD COLUMN `table` INT;"))
        assertEquals("changes sales.Orders", says("""ALTER TABLE "sales"."Orders" ADD x INT;"""))
        assertEquals("changes dbo.Orders", says("ALTER TABLE [dbo].[Orders] ADD [x] [nvarchar](MAX);"))
        assertEquals("changes orders", says("ALTER TABLE \${prefix}orders ADD x INT;"))
        assertEquals("changes orders", says("ALTER TABLE \${flyway:defaultSchema}.orders ADD x INT;"))
        assertEquals("one table, however it is written", "changes orders", says("ALTER TABLE orders ADD x INT; ALTER TABLE `ORDERS` ADD y INT; ALTER TABLE Orders ADD z INT;"))
    }

    @Test
    fun theWordsBetweenAndTheName() {
        assertEquals("creates a", says("CREATE TABLE IF NOT EXISTS a (id INT);"))
        assertEquals("creates a", says("CREATE UNLOGGED TABLE a (id INT);"))
        assertEquals("changes a", says("ALTER TABLE IF EXISTS ONLY a ADD x INT;"))
        assertEquals("changes a", says("CREATE UNIQUE INDEX CONCURRENTLY IF NOT EXISTS idx ON ONLY a (x);"))
        assertEquals("changes a", says("DROP INDEX idx ON a;"))
        assertEquals("changes a", says("CREATE TRIGGER t BEFORE INSERT OR UPDATE ON a FOR EACH ROW EXECUTE FUNCTION f();"))
        assertEquals("changes a, b", says("COMMENT ON TABLE a IS 'x'; COMMENT ON COLUMN b.name IS 'y';"))
        assertEquals("drops a, b, c", says("DROP TABLE IF EXISTS a, b, c CASCADE;"))
        assertEquals("changes rows of a, b, c, d", says("TRUNCATE TABLE a; REPLACE INTO b VALUES (1); MERGE INTO c USING x ON (c.id = x.id) WHEN MATCHED THEN UPDATE SET n = 1; INSERT IGNORE INTO d VALUES (1);"))
        assertEquals("renames a to b, c to d", says("RENAME TABLE a TO b, c TO d;"))
        assertEquals("a column's new name is no table", "changes a", says("ALTER TABLE a RENAME COLUMN x TO y;"))
        assertEquals("nor in H2 (hawkbit)", "changes a", says("ALTER TABLE a ALTER COLUMN x RENAME TO y;"))
        assertEquals("changes a", says("ALTER TABLE a ADD z INT, RENAME INDEX i TO j;"))
        assertEquals("renames a to b", says("ALTER TABLE a ADD z INT, RENAME b;"))
    }

    /** `UPDATE m … FROM member m` and `DELETE d FROM data d`: the name after the word is an alias. */
    @Test
    fun anAliasIsNoTable() {
        assertEquals("changes rows of data_permission", says("DELETE dup FROM data_permission dup JOIN data_permission kept ON dup.id > kept.id;"))
        assertEquals("changes rows of member", says("UPDATE m SET x = 1 FROM member AS m;"))
        assertEquals("changes rows of member_mission", says("update member_mission mm join missions m on m.id = mm.mission_id set mm.period = 1;"))
        assertEquals("changes rows of a", says("DELETE FROM a WHERE id = 1; DELETE a WHERE id = 2;"))
        assertEquals("changes rows of a", says("WITH old AS (SELECT id FROM b) DELETE FROM a USING old WHERE a.id = old.id;"))
    }

    @Test
    fun commentsAndTextInQuotesNameNothing() {
        assertEquals(
            "changes a",
            says(
                """
                -- DROP TABLE x;
                # ALTER TABLE y ADD z INT;
                /* DROP TABLE
                   z; */
                ALTER TABLE a COMMENT 'it''s; DROP TABLE q', ADD n INT; -- UPDATE w SET n = 1
                """,
            ),
        )
        assertEquals("changes rows of a", says("INSERT INTO a VALUES ('DROP TABLE b', 'don\\'t; DROP TABLE c');"))
        assertEquals("changes rows of a, b", says("INSERT INTO a VALUES ('\\'); INSERT INTO b VALUES (1);"))
    }

    /** Procedures, `DO` blocks, prepared statements: what they run is read, too. */
    @Test
    fun statementsInsideBlocksAndStrings() {
        assertEquals("changes a", says("DO $$ BEGIN IF NOT EXISTS (SELECT 1 FROM information_schema.columns) THEN ALTER TABLE a ADD x INT; END IF; END $$;"))
        assertEquals("changes t_ds_alert", says("delimiter d//\nCREATE PROCEDURE p() BEGIN IF 1 THEN ALTER TABLE t_ds_alert ADD sign INT; END IF; END;\nd//\ndelimiter ;\nCALL p;"))
        assertEquals("changes a", says("SET @s = IF(@n = 0, 'ALTER TABLE a ADD x INT', 'SELECT 1'); PREPARE stmt FROM @s; EXECUTE stmt;"))
        assertEquals("changes a", says("EXECUTE 'ALTER TABLE a ADD x INT';"))
        assertEquals("changes HZB_MONITOR", says("CREATE ALIAS f AS $$ void f(Connection c) { // Drop table x\n stmt.execute(\"ALTER TABLE HZB_MONITOR DROP COLUMN host\"); } $$; CALL f();"))
    }

    /** What a function or a trigger writes later isn't done by the migration that makes it. */
    @Test
    fun aRoutineNobodyCallsWritesNothing() {
        assertEquals("changes rows of b", says("CREATE FUNCTION f() RETURNS void AS $$ BEGIN DELETE FROM a; END $$ LANGUAGE plpgsql; DELETE FROM b;"))
        assertEquals("changes rows of a, b", says("CREATE FUNCTION f() RETURNS void AS $$ BEGIN DELETE FROM a; END $$ LANGUAGE plpgsql; SELECT f(); DELETE FROM b;"))
        assertEquals("changes a, c", says("CREATE TRIGGER t AFTER DELETE ON a FOR EACH ROW BEGIN IF 1 THEN DELETE FROM b; END IF; END; ALTER TABLE c ADD x INT;"))
        assertEquals("changes c", says("CREATE PROCEDURE p AS n NUMBER; BEGIN UPDATE a SET n = CASE WHEN 1 THEN 2 END; END;\n/\nALTER TABLE c ADD x INT;\nDROP PROCEDURE IF EXISTS p;"))
    }

    /** Flyway runs Java, too. */
    @Test
    fun aMigrationInJava() {
        val code = "class V2__x { void migrate(Context c) { // drop table x\n s.execute(\"ALTER TABLE \" + \"orders ADD x INT\"); t.update(\"UPDATE prices SET n = 1\"); log(\"update of prices\"); } }"
        assertEquals("changes orders; changes rows of prices", MigrationTables.changes(code, "V2__x.java").sentence())
        val block = "char q = '\"'; s.execute(\"\"\"\n    ALTER TABLE a\n    ADD note TEXT -- say \"hi\"\n    \"\"\"); char e = '\\''; s.execute(\"DROP TABLE \" + name);"
        assertEquals("changes a; changes tables whose names are put together when it runs", MigrationTables.changes(block, "V3__x.kt").sentence())
    }

    @Test
    fun sqlServerRenames() {
        assertEquals("renames dbo.a to b", says("EXEC sp_rename 'dbo.a', 'b';"))
        assertEquals("changes dbo.a", says("EXEC sp_rename 'dbo.a.x', 'y', 'COLUMN';"))
        assertEquals("a column, since the file knows the table (flowable)", "changes a", says("exec sp_rename '[a].[x]', 'y'\nGO\ncreate index i on a(y)"))
    }

    /** SQL Server needs no `;` between statements (flowable's scripts). */
    @Test
    fun statementsWithoutAnEnd() {
        assertEquals("changes rows of b", says("UPDATE STATISTICS a\nUPDATE b SET x = 1"))
        assertEquals("changes rows of a, c", says("UPDATE m SET x = 1 FROM a m\nUPDATE m SET x = 1 FROM c m"))
        assertEquals(
            "drops d; renames a to b; changes c; changes rows of e, f",
            says("exec sp_rename 'a', 'b'\nALTER TABLE [c] ADD [x] int\nUPDATE [e] SET [x] = 1 WHERE [id] = 1\nINSERT INTO [f] ([id]) VALUES (1)\nEXEC('DROP TABLE d')"),
        )
    }

    /** Never a half name, and never silence about it. */
    @Test
    fun aNamePutTogetherWhenItRunsIsSaidToBeThat() {
        val some = "changes tables whose names are put together when it runs"
        assertEquals(some, says("SET @s = CONCAT('ALTER TABLE ', target, ' ADD x INT');"))
        assertEquals(some, says("EXECUTE 'ALTER TABLE t_' || suffix || ' ADD x INT';"))
        assertEquals(some, says("EXEC('DROP TABLE ' + @name);"))
        assertEquals("changes a; $some", says("ALTER TABLE a ADD x INT; EXECUTE format('ALTER TABLE %I ADD x INT', t);"))
    }

    @Test
    fun tablesThatDoNotStay() {
        assertEquals("changes rows of a", says("CREATE TEMPORARY TABLE tmp (id INT); INSERT INTO tmp SELECT id FROM b; UPDATE a SET n = 1; DROP TABLE tmp;"))
        assertEquals("a helper: made and dropped again", "", says("CREATE TABLE helper (id INT); INSERT INTO helper VALUES (1); DROP TABLE helper;"))
        assertEquals("changes rows of a", says("CREATE TABLE #t (id INT); INSERT INTO #t VALUES (1); INSERT INTO a SELECT id FROM #t;"))
    }

    @Test
    fun aViewWithRowsOfItsOwnIsNoTable() {
        assertEquals("creates a", says("CREATE TABLE a (id INT); CREATE MATERIALIZED VIEW m AS SELECT * FROM a; CREATE UNIQUE INDEX i ON m (id); REFRESH MATERIALIZED VIEW m;"))
    }

    /** The rows that were there are gone. */
    @Test
    fun droppedAndMadeAnew() {
        assertEquals("drops and creates anew a", says("DROP TABLE IF EXISTS a; CREATE TABLE a (id INT);"))
        assertEquals(
            "drops and creates anew orders",
            says("CREATE TABLE orders_new (id INT); INSERT INTO orders_new SELECT id FROM orders; DROP TABLE orders; ALTER TABLE orders_new RENAME TO orders;"),
        )
    }

    @Test
    fun aLongListIsCut() {
        assertEquals("creates t1, t2, t3, t4, t5 and 3 more", says((1..8).joinToString("\n") { "CREATE TABLE t$it (id INT);" }))
    }

    /** Text in MySQL may stand in double quotes; a quote nobody closes ends with its line. */
    @Test
    fun quotesOfAllKinds() {
        assertEquals("changes a", says("""SET @s = "ALTER TABLE a ADD x INT"; PREPARE p FROM @s;"""))
        assertEquals("changes b; changes rows of a", says("INSERT INTO a VALUES ('x);\nALTER TABLE b ADD y INT;"))
        assertEquals("changes shop.orders", says("ALTER TABLE shop..orders ADD x INT;"))
        assertEquals("changes orders", says("ALTER TABLE \"\${prefix}orders\" ADD x INT;"))
        assertEquals("a name the settings give whole", "changes tables whose names are put together when it runs", says("ALTER TABLE \${table} ADD x INT;"))
    }

    /** A stranger's file must not hold up the review: a long script without `;`, open brackets, thousands of tables and helpers. */
    @Test(timeout = 20_000)
    fun hostileScriptsTakeSeconds() {
        val n = 40_000
        assertEquals("changes rows of a", says("UPDATE m SET x = 1 FROM a m\n".repeat(n)))
        assertEquals("changes rows of a", says("DELETE FROM a WHERE (((\n".repeat(n)))
        assertEquals("creates t1, t2, t3, t4, t5 and ${n - 5} more", says((1..n).joinToString("") { "CREATE TABLE t$it (id INT);\n" }))
        assertEquals("", says((1..n).joinToString("") { "CREATE TABLE t$it (id INT);\nDROP TABLE t$it;\n" }))
        assertEquals("", says((1..n).joinToString("") { "CREATE FUNCTION f$it() RETURNS int AS $$ BEGIN DELETE FROM a; END $$;\n" }))
        assertEquals("", says("SET @s = '" + "''".repeat(n) + "';" + "CONCAT(".repeat(n) + "'x', "))
        assertEquals("changes b", says("CREATE VIEW v AS SELECT '1' || $".plus("{x;\nALTER TABLE b ADD y INT;")))
        assertEquals("", says("\${".repeat(n) + "[a".repeat(n) + "$".repeat(n)))
        val rows = (1..n).joinToString("") { "INSERT INTO a VALUES ($it);\n" }
        assertEquals("changes rows of a", MigrationTables.changes(rows, rows.replace("(7", "(8"), "V2__x.sql").sentence())
    }

    /** An edited file: only what its edited statements are about. */
    @Test
    fun ofAnEditOnlyTheStatementsThatDiffer() {
        val old = "CREATE TABLE a (id INT);\nCREATE TABLE b (id INT);\nUPDATE c SET n = 1;\nUPDATE d SET n = 1;"
        val new = "CREATE TABLE a (id INT);\n\n-- a word\nCREATE TABLE b (id BIGINT);\nUPDATE d   SET n = 1;"
        assertEquals("changes rows of c; creates b", MigrationTables.changes(old, new, "V2__x.sql").sentence())
        assertEquals("only a comment and spaces", null, MigrationTables.changes(old, old.replace("\n", "\n  -- x\n"), "V2__x.sql").sentence())
    }

    private fun changeLog(text: String, name: String) = MigrationTables.changes(text.trimIndent(), name).sentence().orEmpty()

    @Test
    fun liquibaseXml() {
        assertEquals(
            "drops carts; renames orders to orders_old; changes payments, items; changes rows of prices, users; creates refunds",
            changeLog(
                """
                <databaseChangeLog>
                  <!-- <dropTable tableName="no"/> -->
                  <changeSet id="1" author="x">
                    <preConditions><not><tableExists tableName="seen"/></not></preConditions>
                    <createTable tableName="refunds"><column name="id" type="bigint"><constraints foreignKeyName="fk" references="other(id)"/></column></createTable>
                    <addColumn tableName="payments"><column name="x" type="int"/></addColumn>
                    <addForeignKeyConstraint baseTableName="items" baseColumnNames="a" constraintName="c" referencedTableName="parents" referencedColumnNames="id"/>
                    <renameTable oldTableName="orders" newTableName="orders_old"/>
                    <update tableName="prices"><column name="n" value="1"/></update>
                    <sql><![CDATA[ UPDATE users SET n = 1 WHERE n < 0; ]]></sql>
                    <dropTable tableName="carts"/>
                    <rollback><dropTable tableName="undone"/></rollback>
                  </changeSet>
                </databaseChangeLog>
                """,
                "changelog.xml",
            ),
        )
    }

    @Test
    fun liquibaseYamlAndJson() {
        assertEquals(
            "changes apis; changes rows of plans, users; creates refunds",
            changeLog(
                """
                databaseChangeLog:
                  - changeSet:
                      id: 1
                      preConditions:
                        - not:
                            - tableExists:
                                tableName: seen
                      changes:
                        - createTable:
                            tableName: "${'$'}{gravitee_prefix}refunds"
                            columns:
                              - column: {name: id, type: bigint}
                        - addColumn:
                            tableName: ${'$'}{gravitee_prefix}apis  # a comment
                        - sql: UPDATE plans SET n = 1
                        - sql:
                            sql: |
                              UPDATE users
                              SET n = 1
                      rollback:
                        - dropTable:
                            tableName: undone
                """,
                "changelog.yml",
            ),
        )
        assertEquals(
            "changes payments; creates refunds",
            changeLog(
                """
                {"databaseChangeLog": [
                  {"changeSet": {"changes": [
                    {
                      "createTable": {
                        "tableName": "refunds"
                      }
                    },
                    {
                      "addColumn": {
                        "tableName": "payments",
                        "columns": []
                      }
                    }
                  ]}}
                ]}
                """,
                "changelog.json",
            ),
        )
    }
}
