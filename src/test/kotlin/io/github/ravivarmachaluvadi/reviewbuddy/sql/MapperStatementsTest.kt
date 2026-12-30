package io.github.ravivarmachaluvadi.reviewbuddy.sql

import io.github.ravivarmachaluvadi.reviewbuddy.psi.ChangedMember
import io.github.ravivarmachaluvadi.reviewbuddy.psi.EditLines
import io.github.ravivarmachaluvadi.reviewbuddy.psi.FileMapping
import io.github.ravivarmachaluvadi.reviewbuddy.psi.MemberType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Phase 4f-1: the two versions of a mapper XML file compared statement by statement, by id. Each changed statement is a
 * member of the mapper interface its namespace names, as the Overview lists it.
 */
class MapperStatementsTest {

    private val base = """
        |<mapper namespace="shop.OrderMapper">
        |    <sql id="columns">id, status</sql>
        |    <select id="findOpen" resultType="shop.Order">
        |        select <include refid="columns"/> from orders where status = 'NEW'
        |    </select>
        |    <select id="countAll" resultType="int">select count(*) from orders</select>
        |    <delete id="purge">delete from orders where status = 'CANCELLED'</delete>
        |    <update id="touch">update orders set updated = now()</update>
        |</mapper>
        |""".trimMargin()

    /** findOpen's query changed, countAll only re-laid out, purge removed, markPaid added, columns gained a column, touch kept. */
    private val branch = """
        |<mapper namespace="shop.OrderMapper">
        |    <sql id="columns">id, status, total</sql>
        |    <select id="findOpen" resultType="shop.Order">
        |        select <include refid="columns"/> from orders where status in ('NEW', 'PAID')
        |    </select>
        |    <select id="countAll" resultType="int">
        |        select count(*)
        |        from orders
        |    </select>
        |    <update id="touch">update orders set updated = now()</update>
        |    <update id="markPaid">update orders set status = 'PAID' where id = #{id}</update>
        |</mapper>
        |""".trimMargin()

    private fun describe(member: ChangedMember) =
        "${member.kind.label} ${member.signature} · ${member.key} · line ${member.line} · base line ${member.baseLine}"

    @Test
    fun eachChangedStatementIsAMemberOfItsNamespacesInterfaceInLineOrder() {
        val mapping = MapperStatements.map(base, branch)!!
        assertEquals(
            listOf(
                "Modified sql columns · shop.OrderMapper#sql:columns · line 1 · base line 1",
                "Modified select findOpen · shop.OrderMapper#sql:findOpen · line 2 · base line 2",
                "Mechanical select countAll · shop.OrderMapper#sql:countAll · line 5 · base line 5",
                // Sorted as Java members are: by the branch's line, or the base's for a deleted one
                "Deleted delete purge · shop.OrderMapper#sql:purge · line null · base line 6",
                "Added update markPaid · shop.OrderMapper#sql:markPaid · line 10 · base line null",
            ),
            mapping.members.map(::describe),
        )
        assertTrue(mapping.members.all { it.type == MemberType.STATEMENT && it.classFqn == "shop.OrderMapper" && it.isStatement && !it.isMethod })
        assertEquals(listOf("columns", "findOpen", "countAll", "purge", "markPaid"), mapping.members.map { it.name })
        assertFalse(mapping.mechanical)
    }

    @Test
    fun aModifiedStatementHasItsEditExactAndAsAnSqlShape() {
        val mapping = MapperStatements.map(base, branch)!!
        assertEquals(setOf("shop.OrderMapper#sql:columns", "shop.OrderMapper#sql:findOpen"), mapping.edits.keys)
        val findOpen = mapping.edits.getValue("shop.OrderMapper#sql:findOpen")
        assertEquals(
            EditLines(
                listOf("select <include refid=\"columns\"/> from orders where status = 'NEW'"),
                listOf("select <include refid=\"columns\"/> from orders where status in ('NEW', 'PAID')"),
            ),
            findOpen.exact,
        )
        assertEquals(SqlShape.of(findOpen.exact), findOpen.shape)
    }

    @Test
    fun aNewOrDeletedMapperFileHasEveryStatement() {
        assertEquals(
            listOf("Added sql columns", "Added select findOpen", "Added select countAll", "Added update touch", "Added update markPaid"),
            MapperStatements.map(null, branch)!!.members.map { "${it.kind.label} ${it.signature}" },
        )
        assertEquals(
            listOf("Deleted sql columns", "Deleted select findOpen", "Deleted select countAll", "Deleted delete purge", "Deleted update touch"),
            MapperStatements.map(base, null)!!.members.map { "${it.kind.label} ${it.signature}" },
        )
    }

    @Test
    fun aFileWhoseOnlyChangeIsLayoutIsMechanicalAndAnUnchangedStatementIsNotListed() {
        val relaid = MapperStatements.map(base, base.replace("    ", "\t"))!!
        assertTrue(relaid.mechanical)
        assertEquals("only the multi-line statement's text changed", listOf("Mechanical select findOpen"), relaid.members.map { "${it.kind.label} ${it.signature}" })

        val resultMapOnly = MapperStatements.map(base, base.replace("</mapper>", "    <resultMap id=\"order\" type=\"shop.Order\"/>\n</mapper>"))!!
        assertEquals("a change outside the statements changes none of them", emptyList<ChangedMember>(), resultMapOnly.members)
        assertFalse(resultMapOnly.mechanical)
    }

    /** An odd apostrophe pairs with the next one, however far away; flowable's mapper files have thousands of characters between (phase 7m). */
    @Test
    fun aLongTextBetweenTwoQuotesIsRead() {
        val columns = (1..5_000).joinToString(", ") { "COLUMN_${it}_" }
        fun mapper(status: String) = "<mapper namespace=\"shop.OrderMapper\">\n<!-- the buyer's orders -->\n" +
            "<insert id=\"add\">insert into orders ($columns) values ('$status', 'it\\'s')</insert>\n<select id=\"find\">select '$columns' from orders</select>\n</mapper>\n"
        val changed = MapperStatements.map(mapper("NEW"), mapper("PAID"))!!
        assertEquals(listOf("Modified insert add"), changed.members.map { "${it.kind.label} ${it.signature}" })
        assertEquals("a quote inside quotes ends nothing", listOf("'it\\'s'", ",", "'\\\\'", "x", "\"a'b\"", "'"), MapperStatements.tokens("'it\\'s', '\\\\' x \"a'b\" '"))
    }

    @Test
    fun otherXmlIsNotAMapper() {
        assertNull(MapperStatements.map("<configuration/>", "<configuration><root/></configuration>"))
        assertNull(MapperStatements.map(null, "<beans/>"))
    }

    private fun changes(before: String, after: String) =
        MapperStatements.map("<mapper namespace=\"shop.M\">\n$before\n</mapper>", "<mapper namespace=\"shop.M\">\n$after\n</mapper>")!!

    private fun said(mapping: FileMapping) = mapping.members.map { "${it.kind.label} ${it.signature} · ${it.key} · line ${it.line} · base line ${it.baseLine}" }

    @Test
    fun aChangeInTheVersionForOneDatabase() {
        val mysql = "<select id=\"a\" databaseId=\"mysql\">select 1</select>\n"
        val mapping = changes("$mysql<select id=\"a\" databaseId=\"oracle\">select 1 from dual</select>", "$mysql<select id=\"a\" databaseId=\"oracle\">select 2 from dual</select>")
        assertEquals(listOf("Modified select a (oracle) · shop.M#sql:a (oracle) · line 2 · base line 2"), said(mapping))
        assertEquals(setOf("shop.M#sql:a (oracle)"), mapping.edits.keys)
    }

    /** One statement for all databases becomes one for MySQL and one for Oracle: the first is still the same statement. */
    @Test
    fun aStatementThatGetsADatabaseIsStillTheSame() {
        val both = "<select id=\"a\" databaseId=\"oracle\">select 1 from dual</select>\n<select id=\"a\" databaseId=\"mysql\">select 1</select>"
        assertEquals(
            "the one with the same text",
            listOf("Added select a (oracle) · shop.M#sql:a (oracle) · line 1 · base line null", "Modified select a (mysql) · shop.M#sql:a (mysql) · line 2 · base line 1"),
            said(changes("<select id=\"a\">select 1</select>", both)),
        )
        assertEquals(
            "none has it: the first",
            listOf("Modified select a (oracle) · shop.M#sql:a (oracle) · line 1 · base line 1", "Added select a (mysql) · shop.M#sql:a (mysql) · line 2 · base line null"),
            said(changes("<select id=\"a\">select 7</select>", both)),
        )
        assertEquals(
            "back to one",
            listOf("Modified select a · shop.M#sql:a · line 1 · base line 2", "Deleted select a (oracle) · shop.M#sql:a (oracle) · line null · base line 1"),
            said(changes(both, "<select id=\"a\">select 1</select>")),
        )
        assertEquals(
            "back to one, the same text first",
            listOf("Modified select a · shop.M#sql:a · line 1 · base line 1", "Deleted select a (oracle) · shop.M#sql:a (oracle) · line null · base line 2"),
            said(changes("<select id=\"a\" databaseId=\"mysql\">select 1</select>\n<select id=\"a\" databaseId=\"oracle\">select 1 from dual</select>", "<select id=\"a\">select 1</select>")),
        )
        assertEquals(
            "another statement is another",
            listOf("Deleted select a · shop.M#sql:a · line null · base line 1", "Added select b (mysql) · shop.M#sql:b (mysql) · line 1 · base line null"),
            said(changes("<select id=\"a\">select 1</select>", "<select id=\"b\" databaseId=\"mysql\">select 1</select>")),
        )
    }
}
