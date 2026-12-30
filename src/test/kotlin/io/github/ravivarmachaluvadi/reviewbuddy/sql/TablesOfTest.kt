package io.github.ravivarmachaluvadi.reviewbuddy.sql

import org.junit.Assert.assertEquals
import org.junit.Test

/** Phase 8e: which tables one statement reads and writes, for "Who uses this table" ([TableNames.uses], [MapperSql]). */
class TablesOfTest {

    /** "reads a, b · writes c", names in the order they come. */
    private fun says(uses: TablesOf) = listOf("reads" to uses.reads, "writes" to uses.writes)
        .filter { it.second.isNotEmpty() }.joinToString(" · ") { (word, names) -> "$word ${names.joinToString(", ")}" } + if (uses.unknown) " · unknown" else ""

    private fun sql(text: String) = says(TableNames.uses(text.trimIndent()))

    @Test
    fun readsAndWrites() {
        assertEquals("reads b · writes a", sql("insert into a (id) select id from b"))
        assertEquals("reads a", sql("SELECT * FROM a WHERE id = 1"))
        assertEquals("writes a", sql("UPDATE a SET n = 1"))
        assertEquals("reads b · writes a", sql("UPDATE a JOIN b ON a.id = b.id SET a.n = b.n"))
        assertEquals("reads b · writes a", sql("UPDATE a SET n = b.n FROM b WHERE a.id = b.id"))
        assertEquals("reads a, b · writes a", sql("DELETE x FROM a x JOIN b ON x.id = b.id"))
        assertEquals("reads b · writes a", sql("MERGE INTO a USING b ON (a.id = b.id) WHEN MATCHED THEN UPDATE SET n = 1"))
        assertEquals("a piece of a query", "reads a, b", sql(" from a x left join b on x.id = b.id "))
    }

    @Test
    fun listsJoinsAndSubselects() {
        assertEquals("reads a, b, c", sql("select * from a x, b as y, c where x.id = y.id"))
        assertEquals("reads a, b, c, d", sql("select * from (select * from b) x, a left outer join c on 1 = 1 where exists (select 1 from d)"))
        assertEquals("reads a, b", sql("select * from a union all select * from b"))
        assertEquals("reads a, b", sql("select * from a join b using (id)"))
        assertEquals("reads s.a, b", sql("select * from s.a cross join lateral (select * from b) x"))
    }

    @Test
    fun aWithPartIsNoTable() {
        assertEquals("reads a, b", sql("with x as (select * from a), y (n) as (select n from x) select * from x join y on 1 = 1 join b on 1 = 1"))
        assertEquals("reads a", sql("with recursive t(n) as (select n from a union all select n + 1 from t) select * from t"))
    }

    /** `from` that no table follows. */
    @Test
    fun otherFroms() {
        assertEquals("reads a", sql("select extract(year from created), substring(name from 2), trim(both ' ' from name) from a"))
        assertEquals("reads a", sql("select * from a where x is distinct from y and z is not distinct from w"))
        assertEquals("reads a", sql("select * from generate_series(1, 5) g, unnest(array[1]) u, a"))
        assertEquals("reads a", sql("select * from a for update of a"))
        assertEquals("reads a", sql("select * from a order by convert(name using gbk), x using >"))
        assertEquals("writes a", sql("delete from a where convert(name using gbk) = 'x'"))
        assertEquals("reads b · writes a", sql("delete from a using b where a.id = b.id"))
    }

    @Test
    fun wordsInCommentsAndTexts() {
        assertEquals("reads a", sql("select 'from b' /* from c */ from a -- join d"))
    }

    /** JPA's queries name classes, and what they join are fields. */
    @Test
    fun jpqlNamesClassesAndJoinsFields() {
        assertEquals("reads Order", sql("select o from Order o join fetch o.items i left join i.product p where o.state = :s"))
        assertEquals("reads Order, Customer", sql("select new shop.Row(o.id) from Order o join Customer c on c.id = o.customerId"))
        assertEquals("writes Order", sql("update Order o set o.state = 'NEW' where o.id in :ids"))
        assertEquals("writes Order", sql("delete Order o where o.id = ?1"))
    }

    @Test
    fun aNameThatIsNotAllThere() {
        assertEquals("reads ACT_RU_TASK", sql("select * from \${prefix}ACT_RU_TASK T"))
        assertEquals(" · unknown", sql("select * from \${table}"))
    }

    private fun mapper(statements: String) = MapperXml.parse("<mapper namespace=\"shop.M\">\n$statements\n</mapper>")!!
        .let { file -> file.statements.filter { it.tag != "sql" }.joinToString("\n") { "${it.name}: ${says(MapperSql.uses(file, it))}" } }

    @Test
    fun mapperStatements() {
        assertEquals(
            """
            find: reads orders, items
            save: writes orders
            change: writes orders
            trimmed: writes orders
            many: writes items
            """.trimIndent(),
            mapper(
                """
                <sql id="from">from orders o <include refid="shop.M.more"/></sql>
                <sql id="more">join items i on i.order_id = o.id and i.n &gt; 0</sql>
                <select id="find">select * <include refid="from"/> <where><if test="id != null and a &lt; b">id = #{id}</if></where></select>
                <insert id="save"><selectKey keyProperty="id" resultType="long">select last_insert_id()</selectKey><![CDATA[ insert into orders (id) values (#{id}) ]]></insert>
                <update id="change">update orders <set><if test="n != null">n = #{n},</if></set> where id = #{id}</update>
                <update id="trimmed">update orders <trim prefix="SET" suffixOverrides=",">n = 1,</trim> <!-- from x --> where id = 1</update>
                <delete id="many"><foreach collection="ids" item="id" separator=";">delete from items where id = #{id}</foreach></delete>
                """,
            ),
        )
    }

    @Test
    fun aNumberFromATableIsRead() {
        assertEquals("save: reads counters · writes orders", mapper("<insert id=\"save\"><selectKey>select max(n) from counters</selectKey>insert into orders values (1)</insert>"))
    }

    /** Each version of a statement has its own tables, with the fragment for its database. */
    @Test
    fun aStatementWrittenOncePerDatabase() {
        val text = """
            <sql id="t">a</sql><sql id="t" databaseId="oracle">b</sql>
            <select id="find">select * from <include refid="t"/></select>
            <select id="find" databaseId="oracle">select * from <include refid="t"/></select>
            <select id="find" databaseId="mysql">select * from <include refid="t"/>, c</select>
        """
        assertEquals("find: reads a\nfind (oracle): reads b\nfind (mysql): reads a, c", mapper(text))
    }

    @Test
    fun aValueIsNoTable() {
        assertEquals("reads a · unknown", sql("select * from a, ? x"))
        assertEquals("find: reads a · unknown", mapper("<select id=\"find\">select * from a, <if test=\"x\">#{y, jdbcType=INTEGER}, #{z, jdbcType=INTEGER}</if> where 1 = 1</select>"))
    }

    /** A fragment that includes itself must end. */
    @Test
    fun includesInACircle() {
        assertEquals("find: reads a", mapper("<sql id=\"x\">a <include refid=\"y\"/></sql><sql id=\"y\"><include refid=\"x\"/></sql><select id=\"find\">select * from <include refid=\"x\"/></select>"))
    }
}
