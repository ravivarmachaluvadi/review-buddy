package io.github.ravivarmachaluvadi.reviewbuddy.sql

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Phase 8e: rare ways to read a table, each found by breaking the readers on purpose and seeing no test of [TablesOfTest] fail. */
class TablesOfDetailsTest {

    /** "a, b / c": read / written. */
    private fun says(uses: TablesOf) = uses.reads.joinToString() + " / " + uses.writes.joinToString()
    private fun check(expected: String, sql: String) = assertEquals(sql, expected, says(TableNames.uses(sql)))

    // ---- one statement doesn't change how the next one is read ----

    @Test
    fun theNextStatementStartsAnew() {
        check("a, x / ", "with x as (select 1 from a) select 1 from x; select 1 from x")
        check("a, b, c / ", "with x as (select 1 from a) select 1 from x; select 1 from b window c as (order by n) union select 1 from c")
        check("b / a, c", "delete from a using b; alter table c alter column n type int using y")
        check("b / ", "select trim(x; select 1 from b")
    }

    // ---- words that only look like the start of a table ----

    @Test
    fun usingWithoutATable() {
        check(" / a", "alter table a alter column n type int using x")
        check("b, c, d / a", "delete from a using b join c using (id), d")
    }

    @Test
    fun aWindowIsNoPart() = check("a, orders / ", "select sum(n) over orders from a window orders as (order by n) union select 1 from orders")

    /** `n as total` names a column, not a part of the `with`. */
    @Test
    fun aColumnsNameIsNoPart() = check("a, n / ", "with x as (select 1 from a) select y.n as total from x y join n on 1 = 1")

    @Test
    fun aPartThatIsNotKept() = check("a / ", "with x as not materialized (select 1 from a) select * from x")

    @Test
    fun functionsWithFrom() = check("a / ", "select overlay(name placing 'x' from start for 3) from a")

    @Test
    fun wordsBeforeATable() {
        check("a, b / ", "select * from only a, b")
        check("a, c, b / ", "select * from a cross join lateral (select 1 from b) x, c")
        check("a, b / ", "select * from a as t (x, y), b")
    }

    /** JPA's queries name classes, which can be called like a word of SQL. */
    @Test
    fun classesCalledGroupAndOrder() {
        check("Group / ", "select g from Group g where g.n = 1")
        check("Order / ", "select o from Order o order by o.n")
        check(" / ", "select 1 from order by n")
    }

    /** It is made, but isn't a table of the database afterwards. */
    @Test
    fun aTemporaryTable() = check("b, t / a", "create temporary table t (n int); insert into a select * from b, t")

    // ---- mapper files ----

    private fun mapper(statements: String, id: String = "find"): TablesOf {
        val file = MapperXml.parse("<mapper namespace=\"shop.M\">\n$statements\n</mapper>")!!
        return MapperSql.uses(file, file.statements.first { it.tag != "sql" && it.id == id })
    }

    @Test
    fun aCommentOverSeveralLines() = assertEquals("a / ", says(mapper("<select id=\"find\">select * from a\n<!-- was\n join b on 1 = 1\n-->\nwhere n = 1</select>")))

    @Test
    fun signsWrittenForXml() {
        assertEquals("a, b / ", says(mapper("<select id=\"find\">with x as (select 1 from a) select * from b where n &lt; 5 and id in (select id from x)</select>")))
        assertEquals("Order Items / ", says(mapper("<select id=\"find\">select * from &quot;Order Items&quot;</select>")))
        assertEquals("a, b / ", says(mapper("<select id=\"find\"><![CDATA[ select * from a ]]>, b</select>")))
    }

    @Test
    fun includes() {
        assertEquals("orders / ", says(mapper("<sql id=\"t\">orders</sql><select id=\"find\">select * from <include refid=\"t\"></include> where n = 1</select>")))
        val other = mapper("<select id=\"find\">select * from <include refid=\"shop.Other.t\"/> where n = 1</select>")
        assertEquals("a fragment of another file", " / ", says(other))
        assertTrue("it is known that a name is missing", other.unknown)
        val statement = mapper("<update id=\"other\">orders</update><select id=\"find\">select * from <include refid=\"other\"/></select>")
        assertEquals("a statement is no fragment", " / ", says(statement))
    }

    /** MySQL has no fragment of its own here, so the one for every database counts, not Oracle's. */
    @Test
    fun aFragmentForAnotherDatabase() = assertEquals(
        "orders / ",
        says(mapper("<sql id=\"t\" databaseId=\"oracle\">old_orders</sql><sql id=\"t\">orders</sql><select id=\"find\" databaseId=\"mysql\">select * from <include refid=\"t\"/></select>")),
    )

    /** The key is a statement of its own: a name that one of the two makes up for itself is a table in the other. */
    @Test
    fun aKeyIsReadApart() {
        val after = "<insert id=\"find\">insert into a with x as (select 1 from b) select * from x <selectKey order=\"AFTER\">select max(id) from x</selectKey></insert>"
        assertEquals("b, x / a", says(mapper(after)))
        val before = "<insert id=\"find\"><selectKey order=\"BEFORE\">with x as (select 1 from k) select n from x</selectKey> insert into a select * from x</insert>"
        assertEquals("x, k / a", says(mapper(before)))
    }

    /** `sales` is a column there, and a schema in the next line. */
    @Test
    fun theWhereTag() = assertEquals("a, sales.orders / ", says(mapper("<select id=\"find\">select * from a <where>sales = 1 and id in (select id from sales.orders)</where></select>")))

    // ---- which texts are SQL ----

    @Test
    fun aPartBeforeTheStatement() = assertTrue(SqlText.isSql("with t (n) as (values (1)) delete from orders using t"))

    // ---- migrations ----

    /** `truncate` without `table` counts only at the start of a statement, so the `|` before it must be gone. */
    @Test
    fun sqlOverSeveralLinesInYaml() {
        val log = "databaseChangeLog:\n  - changeSet:\n      id: 1\n      changes:\n        - sql:\n            sql: |\n              TRUNCATE plans"
        assertEquals("changes rows of plans", MigrationTables.changes(log, "db/changelog/1.yaml").sentence())
    }

    /** Kotlin lets a project write `drop table orders` as code. */
    @Test
    fun wordsOfTheCodeAreNoSql() = assertEquals(null, MigrationTables.changes("class V2__x { fun migrate() { drop table orders } }", "V2__x.kt").sentence())
}
