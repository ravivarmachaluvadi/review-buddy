package io.github.ravivarmachaluvadi.reviewbuddy.sql

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Phase 4f-2a: which statements of a mapper file use an `<sql>` fragment. By its id or by `namespace.id`, directly or
 * through another fragment; an include inside a comment doesn't count, nor a fragment of another mapper.
 */
class MapperLinksTest {

    private val file = MapperXml.parse(
        """
        <mapper namespace="shop.M">
            <sql id="a">x</sql>
            <sql id="b">y <include refid="a"/></sql>
            <select id="s1">select <include refid="b"/></select>
            <select id="s2">select <include refid="shop.M.a" /></select>
            <select id="s3">select <!-- <include refid="a"/> --> z</select>
            <select id="s4">select <include refid="other.N.a"/></select>
            <update id="s5">update t set <include refid='a'/></update>
        </mapper>
        """.trimIndent(),
    )!!

    @Test
    fun aFragmentIsUsedByTheStatementsThatIncludeItDirectlyOrThroughAnotherFragment() {
        assertEquals(listOf("s1", "s2", "s5"), MapperLinks.including(file, "a").map { it.id })
        assertEquals(listOf("s1"), MapperLinks.including(file, "b").map { it.id })
    }

    @Test
    fun aFragmentNoStatementIncludesIsUsedByNone() {
        assertEquals(emptyList<String>(), MapperLinks.including(file, "nothing").map { it.id })
    }

    /** A fragment for Oracle is in what Oracle runs: the statements for it, and those for every database. */
    @Test
    fun aFragmentForOneDatabase() {
        val file = MapperXml.parse(
            """
            <mapper namespace="shop.M">
                <sql id="page">limit 1</sql>
                <sql id="page" databaseId="oracle">rownum = 1</sql>
                <sql id="more" databaseId="oracle">x <include refid="page"/></sql>
                <select id="s1" databaseId="mysql">select <include refid="page"/></select>
                <select id="s1" databaseId="oracle">select <include refid="page"/></select>
                <select id="s2">select <include refid="page"/></select>
                <select id="s3">select <include refid="more"/></select>
            </mapper>
            """.trimIndent(),
        )!!
        assertEquals(listOf("s1 (oracle)", "s2", "s3"), MapperLinks.including(file, "page (oracle)").map { it.name })
        assertEquals(listOf("s1 (mysql)", "s1 (oracle)", "s2", "s3"), MapperLinks.including(file, "page").map { it.name })
        assertEquals("one that is gone from the file", listOf("s1 (mysql)", "s2"), MapperLinks.including(file, "page (mysql)").map { it.name })
    }
}
