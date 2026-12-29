package io.github.ravivarmachaluvadi.reviewbuddy.sql

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** Phase 4f-1: a MyBatis mapper XML file read from its text: its namespace and its statements, each with its line. */
class MapperXmlTest {

    private val mapper = """
        |<?xml version="1.0" encoding="UTF-8" ?>
        |<!DOCTYPE mapper PUBLIC "-//mybatis.org//DTD Mapper 3.0//EN" "http://mybatis.org/dtd/mybatis-3-mapper.dtd">
        |<mapper namespace="org.apache.dolphinscheduler.dao.mapper.ClusterMapper">
        |    <sql id="baseSql">
        |        id, code, name
        |    </sql>
        |    <!-- <select id="oldQuery">select 1</select> -->
        |    <select id="queryClusterListPaging" resultType="org.apache.dolphinscheduler.dao.entity.Cluster">
        |        select
        |        <include refid="baseSql"/>
        |        from t_ds_cluster
        |        where 1=1
        |        <if test="searchName!=null and searchName != ''">
        |            and name like concat('%', #{searchName}, '%')
        |        </if>
        |    </select>
        |    <DELETE id='deleteByCode'>delete from t_ds_cluster where code = #{code}</DELETE>
        |    <update
        |        id="updateName">update t_ds_cluster set name = #{name}</update>
        |    <insert id="insertOne">insert into t_ds_cluster (name) values (#{name})</insert>
        |</mapper>
        |""".trimMargin()

    @Test
    fun readsTheNamespaceAndEachStatementWithItsLineInFileOrder() {
        val file = MapperXml.parse(mapper)!!
        assertEquals("org.apache.dolphinscheduler.dao.mapper.ClusterMapper", file.namespace)
        assertEquals(
            listOf(
                "sql baseSql @ line 3",
                "select queryClusterListPaging @ line 7",
                "delete deleteByCode @ line 16",
                "update updateName @ line 17",
                "insert insertOne @ line 19",
            ),
            file.statements.map { "${it.label} @ line ${it.line}" },
        )
    }

    @Test
    fun aStatementsTextIsTheWholeElementAndItsOffsetIsItsOpeningTag() {
        val file = MapperXml.parse(mapper)!!
        val select = file.statement("queryClusterListPaging")!!
        assertEquals(mapper.indexOf("<select id=\"queryClusterListPaging\""), select.offset)
        assertEquals(true, select.text.startsWith("<select id=\"queryClusterListPaging\""))
        assertEquals(true, select.text.endsWith("</select>"))
        assertEquals(true, "and name like concat('%', #{searchName}, '%')" in select.text)
        assertEquals("<DELETE id='deleteByCode'>delete from t_ds_cluster where code = #{code}</DELETE>", file.statement("deleteByCode")!!.text)
    }

    @Test
    fun aCommentedOutStatementIsNotAStatement() {
        assertNull(MapperXml.parse(mapper)!!.statement("oldQuery"))
    }

    @Test
    fun windowsLineEndsGiveTheSameLines() {
        val file = MapperXml.parse(mapper.replace("\n", "\r\n"))!!
        assertEquals(listOf(3, 7, 16, 17, 19), file.statements.map { it.line })
    }

    @Test
    fun onlyAMapperWithANamespaceIsAMapper() {
        assertNull(MapperXml.parse(null))
        assertNull(MapperXml.parse("<configuration><root level=\"DEBUG\"/></configuration>"))
        assertNull("MyBatis refuses a mapper without a namespace", MapperXml.parse("<mapper><select id=\"a\">select 1</select></mapper>"))
        assertEquals(emptyList<MapperStatement>(), MapperXml.parse("<mapper namespace=\"shop.EmptyMapper\"></mapper>")!!.statements)
    }

    @Test
    fun theFirstOfTwoStatementsWithOneIdWins() {
        val file = MapperXml.parse("<mapper namespace=\"shop.M\">\n<select id=\"a\">select 1</select>\n<select id=\"a\">select 2</select>\n</mapper>")!!
        assertEquals(listOf("select a"), file.statements.map { it.label })
        assertEquals("<select id=\"a\">select 1</select>", file.statement("a")!!.text)
    }

    /** MyBatis takes the version written for the database it runs on (`databaseId`), so a mapper has one statement several times. */
    @Test
    fun aStatementWrittenOncePerDatabaseIsOneForEach() {
        val file = MapperXml.parse(
            """
            <mapper namespace="shop.M">
            <select id="a" databaseId="mysql">select 1</select>
            <select databaseId='oracle' id="a">select 1 from dual</select>
            <select id="a">select 2</select>
            <select id="a" databaseId="oracle">select 3</select>
            </mapper>
            """.trimIndent(),
        )!!
        assertEquals(listOf("select a (mysql) 1", "select a (oracle) 2", "select a 3"), file.statements.map { "${it.label} ${it.line}" })
        assertEquals(listOf("a", "a", "a"), file.statements.map { it.id })
        assertEquals("<select id=\"a\">select 2</select>", file.statement("a")!!.text)
        assertEquals(2, file.statement("a (oracle)")!!.line)
        assertNull(file.statement("a (h2)"))
    }
}
