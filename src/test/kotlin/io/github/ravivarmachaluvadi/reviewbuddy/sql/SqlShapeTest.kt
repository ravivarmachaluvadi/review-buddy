package io.github.ravivarmachaluvadi.reviewbuddy.sql

import io.github.ravivarmachaluvadi.reviewbuddy.psi.EditLines
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test

/**
 * Phase 4f-1: the shape of an SQL edit. The lines are apache/dolphinscheduler #18919's own (copied from `git diff`): 15
 * mapper files stop building LIKE patterns with `concat` and bind an escaped pattern instead, each on its own table,
 * column and parameter.
 */
class SqlShapeTest {

    private val bind = """<bind name="searchPattern" value="@org.apache.dolphinscheduler.dao.utils.LikeUtils@containsPattern(%s)" />"""

    /** One mapper's edit: `concat` on [column] and [param] → the bound pattern. */
    private fun escaped(column: String, param: String, concat: String = "concat(") = EditLines(
        listOf("and $column like $concat'%', #{$param}, '%')"),
        listOf(bind.format(param), "and $column like #{searchPattern} ESCAPE '!'"),
    )

    @Test
    fun theSameEditOnOtherColumnsAndParametersHasOneShape() {
        val alertGroup = SqlShape.of(escaped("group_name", "groupName"))
        assertEquals("ClusterMapper.xml", alertGroup, SqlShape.of(escaped("name", "searchName")))
        assertEquals("a qualified column is one name: UserMapper.xml", alertGroup, SqlShape.of(escaped("u.user_name", "userName")))
        assertEquals("spacing doesn't count: `concat (` in UserMapper.xml", alertGroup, SqlShape.of(escaped("name", "name", concat = "concat (")))
    }

    /**
     * Columns and tables are `$1`, `$2`…; parameters (inside `#{…}`, and in attribute values, which MyBatis evaluates
     * against the parameters) are `:1`, `:2`… on their own, so `name like #{name}` and `name like #{searchName}` (both on
     * #18919) have one shape.
     */
    @Test
    fun theShapeKeepsKeywordsTagsAndAttributeNamesAndNumbersTheRest() {
        assertEquals(
            EditLines(
                listOf("and $1 like concat ( ? , # { :1 } , ? )"),
                listOf(
                    "<bind name = \" :2 \" value = \" @ :3 @ :4 ( :1 ) \" />",
                    "and $1 like # { :2 } escape ?",
                ),
            ),
            SqlShape.of(escaped("group_name", "groupName")),
        )
        assertEquals("K8sNamespaceMapper.xml's `#{name}`", SqlShape.of(escaped("group_name", "groupName")), SqlShape.of(escaped("name", "name")))
    }

    @Test
    fun keywordsMatchWhateverTheirCase() {
        val numbers = HashMap<String, String>()
        assertEquals(SqlShape.line("SELECT * FROM t WHERE a LIKE #{b} ESCAPE '!'", numbers), SqlShape.line("select * from t where a like #{b} escape '!'", HashMap()))
    }

    @Test
    fun literalValuesAreOneShape() {
        assertEquals(SqlShape.line("where status = 'NEW' and retries < 3", HashMap()), SqlShape.line("where state = 'PAID' and tries < 5", HashMap()))
    }

    /** ProjectMapper.xml's edit spans two lines (name or description): another edit, so another shape. */
    @Test
    fun aTwoLineEditIsNotTheOneLineEdit() {
        val project = EditLines(
            listOf("and (p.name like concat('%', #{searchName}, '%')", "or p.description like concat('%', #{searchName}, '%'))"),
            listOf(bind.format("searchName"), "and (p.name like #{searchPattern} ESCAPE '!'", "or p.description like #{searchPattern} ESCAPE '!')"),
        )
        assertNotEquals(SqlShape.of(escaped("name", "searchName")), SqlShape.of(project))
    }

    @Test
    fun otherSqlIsAnotherShape() {
        assertNotEquals("= is not like", SqlShape.line("and name = #{searchName}", HashMap()), SqlShape.line("and name like #{searchName}", HashMap()))
        assertNotEquals("one name used twice is not two names", SqlShape.line("a = a", HashMap()), SqlShape.line("a = b", HashMap()))
        assertNotEquals("an attribute name is kept", SqlShape.line("<bind name=\"x\"/>", HashMap()), SqlShape.line("<bind value=\"x\"/>", HashMap()))
        assertNotEquals("a tag name is kept", SqlShape.line("<if test=\"x\">", HashMap()), SqlShape.line("<when test=\"x\">", HashMap()))
    }

    /** Phase 7o: a letter outside ASCII threw, and with it the whole review was lost. The line is jeecg-boot #6036's own (`SysUserMapper.xml`). */
    @Test
    fun aCommentInAnotherScriptIsRead() {
        val line = "<!--【QQYUN-8239】用户角色，添加用户 返回2页数据，实际只显示一页 需要将不符合的用户id排除-->"
        assertEquals("< ! - - 【 $1 - ? 】 $2 ， $3 $4 ， $5 $6 - - >", SqlShape.line(line, HashMap()))
    }

    @Test
    fun aNumberInAnotherScriptIsOneNumber() {
        assertEquals("limit ?", SqlShape.line("limit ١٢.٥", HashMap()))
    }

    /** `&lt;` is how XML writes `<`: one sign, and another one than `&gt;`. */
    @Test
    fun anEntityIsOneSign() {
        assertEquals("where $1 &lt; # { :1 }", SqlShape.line("where a &lt; #{b}", HashMap()))
        assertNotEquals(SqlShape.line("where a &lt; #{b}", HashMap()), SqlShape.line("where a &gt; #{b}", HashMap()))
    }

    /** Before 7o `größe` was read as the name after it: the text between was left out, so two edits looked the same. */
    @Test
    fun aNameInAnotherScriptIsOneName() {
        assertEquals("select $1 , $2 from $3 where $1 = ?", SqlShape.line("select größe, 名称 from t where größe = ٣", HashMap()))
        assertNotEquals(SqlShape.line("where größe = größe", HashMap()), SqlShape.line("where größe = höhe", HashMap()))
        assertEquals("a parameter", "# { :1 }", SqlShape.line("#{größe}", HashMap()))
    }
}
