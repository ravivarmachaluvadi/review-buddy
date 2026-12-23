package io.github.ravivarmachaluvadi.reviewbuddy.changes

import com.intellij.testFramework.fixtures.LightJavaCodeInsightFixtureTestCase
import io.github.ravivarmachaluvadi.reviewbuddy.diff.BranchDiff
import io.github.ravivarmachaluvadi.reviewbuddy.diff.ChangedFile
import io.github.ravivarmachaluvadi.reviewbuddy.diff.FileChangeStatus
import io.github.ravivarmachaluvadi.reviewbuddy.psi.ChangeKind
import io.github.ravivarmachaluvadi.reviewbuddy.psi.ChangedMember
import io.github.ravivarmachaluvadi.reviewbuddy.psi.ChangedSymbolMapper
import io.github.ravivarmachaluvadi.reviewbuddy.psi.EditLines
import io.github.ravivarmachaluvadi.reviewbuddy.psi.MemberEdit
import io.github.ravivarmachaluvadi.reviewbuddy.psi.FileMapping
import io.github.ravivarmachaluvadi.reviewbuddy.psi.MemberType
import io.github.ravivarmachaluvadi.reviewbuddy.sql.MapperStatements

/**
 * Phase 4d: changed methods that got the same edit form one group, read once. The fixture is apache/dolphinscheduler
 * #18919 in small: controllers that each stop escaping their search value. Each file goes through the real mapper.
 */
class SameEditsTest : LightJavaCodeInsightFixtureTestCase() {

    private class Version(val path: String, val base: String, val branch: String)

    private fun map(vararg versions: Version): ChangeMap {
        val files = versions.map { v ->
            // A mapper XML file through the statement comparison (phase 4f-1), a Java file through the mapper
            val xml = v.path.endsWith(".xml")
            val mapping = if (xml) MapperStatements.map(v.base, v.branch) ?: FileMapping(emptyList(), false, emptySet())
            else ChangedSymbolMapper(project).map(v.path.substringAfterLast('/'), v.base, v.branch)
            FileReview(
                ChangedFile(v.path, null, FileChangeStatus.MODIFIED, 1, 1, false),
                mapping.members,
                mapping.mechanical,
                ImportanceGroups.classify(v.path, mapping.classAnnotations, mapping.mechanical),
                mapping.edits,
                mapper = xml,
            )
        }
        return ChangeMap(BranchDiff("feature/like", "master", "1a2b3c4d", files.map { it.file }), files)
    }

    /** A controller whose `list` loses (or, with [added], also gains) one line; [indent] lays its body out. */
    private fun controller(cls: String, param: String, removed: String, added: String = "", test: Boolean = false, indent: String = "        "): Version {
        fun text(line: String) = """
            |package shop.api;
            |
            |public class $cls {
            |    public Object list(String $param, int page) {
            |$indent$line
            |${indent}return service.list($param, page);
            |    }
            |}
            |""".trimMargin()
        val folder = if (test) "src/test/java/shop/api" else "src/main/java/shop/api"
        return Version("$folder/$cls.java", text(removed), text(added))
    }

    private fun escapes(cls: String, param: String = "searchVal", test: Boolean = false, indent: String = "        ") =
        controller(cls, param, "$param = ParameterUtils.handleEscapes($param);", test = test, indent = indent)

    /** One line per group, then a line per member: "+" identical, "~" same shape with other names or values. */
    private fun ChangeMap.summary(): List<String> = sameEdits.flatMap { group ->
        listOf("${group.title}: ${group.summary}${if (group.test) " [tests]" else ""}") +
            group.members.map { "  ${if (it.identical) "+" else "~"} ${it.path.substringAfterLast('/')} ${it.member.signature}" }
    }

    /** The fixture the roadmap asks for: three identical edits, one same-shape edit and one different edit. */
    fun testThreeIdenticalEditsAndOneSameShapeMakeOneGroupTheDifferentEditStaysOut() {
        val map = map(
            escapes("AccessTokenController"),
            escapes("ClusterController"),
            controller("TenantController", "searchVal", "searchVal = searchVal.trim();"),
            escapes("UsersController", param = "userName"),
            escapes("QueueController"),
        )
        assertEquals(
            listOf(
                "Same edit in 4 methods (1 with other names or values): removed `searchVal = ParameterUtils.handleEscapes(searchVal);`",
                "  + AccessTokenController.java list(String, int)",
                "  + ClusterController.java list(String, int)",
                "  + QueueController.java list(String, int)",
                "  ~ UsersController.java list(String, int)",
            ),
            map.summary(),
        )
        assertTrue("TenantController.list is in no group", map.sameEdits.none { "shop.api.TenantController#list(String,int)" in it })
        assertTrue("AccessTokenController.list is", map.sameEdits.single().contains("shop.api.AccessTokenController#list(String,int)"))
    }

    fun testIndentationDoesNotSplitIdenticalEdits() {
        val map = map(escapes("AccessTokenController"), escapes("ClusterController", indent = "\t\t"))
        assertEquals(
            listOf(
                "Same edit in 2 methods: removed `searchVal = ParameterUtils.handleEscapes(searchVal);`",
                "  + AccessTokenController.java list(String, int)",
                "  + ClusterController.java list(String, int)",
            ),
            map.summary(),
        )
    }

    /**
     * Two methods added with the same body, two methods given the same new parameter and body edit, and two methods that
     * each lost a block's braces: none of these is "the same edit".
     */
    fun testAddedSignatureChangedAndBraceOnlyEditsNeverGroup() {
        fun added(cls: String) = Version(
            "src/main/java/shop/$cls.java",
            "package shop;\npublic class $cls {\n}\n",
            "package shop;\npublic class $cls {\n    public void reset() {\n        cache.clear();\n    }\n}\n",
        )
        fun newParameter(cls: String) = Version(
            "src/main/java/shop/$cls.java",
            "package shop;\npublic class $cls {\n    public int count(String q) {\n        return 1;\n    }\n}\n",
            "package shop;\npublic class $cls {\n    public int count(String q, int max) {\n        return max;\n    }\n}\n",
        )
        fun lostBraces(cls: String) = Version(
            "src/main/java/shop/$cls.java",
            "package shop;\npublic class $cls {\n    void run() {\n        {\n            work();\n        }\n    }\n}\n",
            "package shop;\npublic class $cls {\n    void run() {\n            work();\n    }\n}\n",
        )
        val map = map(added("A"), added("B"), newParameter("C"), newParameter("D"), lostBraces("E"), lostBraces("F"))
        val kinds = map.files.flatMap { file -> file.members.filter { it.isMethod }.map { it.kind } }
        assertEquals(
            "the fixture must hold two of each kind",
            listOf(ChangeKind.ADDED, ChangeKind.ADDED, ChangeKind.SIGNATURE_CHANGED, ChangeKind.SIGNATURE_CHANGED, ChangeKind.MODIFIED, ChangeKind.MODIFIED),
            kinds,
        )
        assertEquals(emptyList<String>(), map.summary())
    }

    /** A test method and a main-code method weigh differently in the effort score, so they never share a group. */
    fun testMainCodeAndTestsAreGroupedApart() {
        val alone = map(escapes("AccessTokenController"), escapes("AccessTokenControllerTest", test = true))
        assertEquals(emptyList<String>(), alone.summary())

        val both = map(
            escapes("AccessTokenControllerTest", test = true),
            escapes("AccessTokenController"),
            escapes("ClusterControllerTest", test = true),
            escapes("ClusterController"),
            escapes("QueueController"),
        )
        assertEquals(
            listOf(
                "Same edit in 3 methods: removed `searchVal = ParameterUtils.handleEscapes(searchVal);`",
                "  + AccessTokenController.java list(String, int)",
                "  + ClusterController.java list(String, int)",
                "  + QueueController.java list(String, int)",
                "Same edit in 2 methods: removed `searchVal = ParameterUtils.handleEscapes(searchVal);` [tests]",
                "  + AccessTokenControllerTest.java list(String, int)",
                "  + ClusterControllerTest.java list(String, int)",
            ),
            both.summary(),
        )
    }

    /** Bigger groups first; two groups of one shape can't happen, so two groups are two different edits. */
    fun testBiggerGroupsComeFirst() {
        val map = map(
            controller("A", "q", "q = q.trim();"),
            escapes("B"),
            controller("C", "q", "q = q.trim();"),
            escapes("D"),
            escapes("E"),
        )
        assertEquals(listOf(3, 2), map.sameEdits.map { it.members.size })
        assertEquals("Same edit in 2 methods: removed `q = q.trim();`", map.sameEdits[1].let { "${it.title}: ${it.summary}" })
    }

    /** What the edit is, in words, for each shape of edit. */
    fun testTheSummarySaysWhatTheEditIs() {
        fun summary(removed: List<String>, added: List<String>) = EditGroup(emptyList(), EditLines(removed, added), test = false).summary
        assertEquals("removed `a();`", summary(listOf("a();"), emptyList()))
        assertEquals("added `b();`", summary(emptyList(), listOf("b();")))
        assertEquals("`a();` → `b();`", summary(listOf("a();"), listOf("b();")))
        assertEquals("removed `a();` and 2 more lines, added `b();`", summary(listOf("a();", "c();", "d();"), listOf("b();")))
        assertEquals("removed `a();` and 1 more line, added `b();` and 1 more line", summary(listOf("a();", "c();"), listOf("b();", "e();")))
    }

    // ---- phase 4f-1: SQL statements, and queries written in annotations ----

    /** A mapper XML file whose `queryPaging` stops building a LIKE pattern with `concat` (#18919's edit, in small). */
    private fun mapperXml(name: String, table: String, column: String, param: String): Version {
        fun text(where: String) = """
            |<mapper namespace="shop.dao.$name">
            |    <select id="queryPaging" resultType="map">
            |        select * from $table
            |        <if test="$param != null and $param != ''">
            |            $where
            |        </if>
            |    </select>
            |</mapper>
            |""".trimMargin()
        return Version(
            "src/main/resources/shop/dao/$name.xml",
            text("and $column like concat('%', #{$param}, '%')"),
            text("<bind name=\"searchPattern\" value=\"@shop.LikeUtils@containsPattern($param)\" />\n            and $column like #{searchPattern} ESCAPE '!'"),
        )
    }

    /**
     * Statements that got the same edit make a group of statements, worded so, and never join a group of methods: on
     * #18919 the controllers' edit and the mappers' edit are two ideas.
     */
    fun testStatementsWithTheSameEditMakeAGroupOfTheirOwn() {
        val map = map(
            escapes("AccessTokenController"),
            mapperXml("ClusterMapper", "t_ds_cluster", "name", "searchVal"),
            mapperXml("AlertGroupMapper", "t_ds_alertgroup", "group_name", "groupName"),
            escapes("ClusterController"),
            mapperXml("QueueMapper", "t_ds_queue", "name", "searchVal"),
        )
        assertEquals(
            listOf(
                "Same edit in 3 statements (1 with other names or values): removed `and name like concat('%', #{searchVal}, '%')`, " +
                    "added `<bind name=\"searchPattern\" value=\"@shop.LikeUtils@containsPattern(searchVal)\" />` and 1 more line",
                "  ~ AlertGroupMapper.xml select queryPaging",
                "  + ClusterMapper.xml select queryPaging",
                "  + QueueMapper.xml select queryPaging",
                "Same edit in 2 methods: removed `searchVal = ParameterUtils.handleEscapes(searchVal);`",
                "  + AccessTokenController.java list(String, int)",
                "  + ClusterController.java list(String, int)",
            ),
            map.summary(),
        )
        assertEquals(listOf(true, false), map.sameEdits.map { it.statements })
        assertEquals(listOf("statements", "methods"), map.sameEdits.map { it.noun })
    }

    /** A mapper interface method whose `@Select` query changes from [query] to [newQuery]. */
    private fun annotated(cls: String, param: String, query: String, newQuery: String): Version {
        fun text(q: String) = "package shop.dao;\n\nimport org.apache.ibatis.annotations.Select;\n\npublic interface $cls {\n    @Select(\"$q\")\n    Object find(String $param);\n}\n"
        return Version("src/main/java/shop/dao/$cls.java", text(query), text(newQuery))
    }

    /** Two unrelated query edits: before 4f-1 both had the shape `@Select(?)` → `@Select(?)` and grouped. */
    fun testUnrelatedEditsOfAnnotatedQueriesDoNotGroup() {
        val map = map(
            annotated("OrderMapper", "id", "select * from orders where id = #{id}", "select * from orders where id = #{id} and deleted = false"),
            annotated("UserMapper", "name", "select count(*) from users", "select count(*) from users where active = true"),
        )
        assertEquals(emptyList<String>(), map.summary())
    }

    fun testTheSameEditOfAnnotatedQueriesOnOtherTablesGroups() {
        val map = map(
            annotated("OrderMapper", "name", "select * from orders where name like concat('%', #{name}, '%')", "select * from orders where name like #{name} escape '!'"),
            annotated("UserMapper", "userName", "select * from users where user_name like concat('%', #{userName}, '%')", "select * from users where user_name like #{userName} escape '!'"),
        )
        assertEquals(
            listOf(
                "Same edit in 2 methods (1 with other names or values): " +
                    "`@Select(\"select * from orders where name like concat('%', #{name}, '%')\")` → `@Select(\"select * from orders where name like #{name} escape '!'\")`",
                "  + OrderMapper.java find(String)",
                "  ~ UserMapper.java find(String)",
            ),
            map.summary(),
        )
    }

    /**
     * Java and SQL are shaped differently, so their shapes hardly ever meet; when they do, a method and a statement are
     * still not one edit: statements are grouped apart, as tests are from main code.
     */
    fun testAMethodAndAStatementWithOneShapeAreGroupedApart() {
        fun review(path: String, member: ChangedMember) = FileReview(
            ChangedFile(path, null, FileChangeStatus.MODIFIED, 1, 1, false), listOf(member), false, ImportanceGroups.classify(path, emptySet(), false),
            mapOf(member.key to MemberEdit(EditLines(listOf("set x = 1"), emptyList()), EditLines(listOf("set $1 = ?"), emptyList()))), mapper = path.endsWith(".xml"),
        )
        fun method(cls: String) = ChangedMember(MemberType.METHOD, "shop.$cls", "run", "run()", "shop.$cls#run()", ChangeKind.MODIFIED, 1, 1)
        fun statement(mapper: String) = ChangedMember(MemberType.STATEMENT, "shop.$mapper", "touch", "update touch", "shop.$mapper#sql:touch", ChangeKind.MODIFIED, 1, 1)
        val files = listOf(
            review("src/main/java/shop/A.java", method("A")),
            review("src/main/java/shop/B.java", method("B")),
            review("src/main/resources/shop/AMapper.xml", statement("AMapper")),
            review("src/main/resources/shop/BMapper.xml", statement("BMapper")),
        )
        val groups = SameEdits.find(ChangeMap(BranchDiff("feature/x", "master", "1a2b3c4d", files.map { it.file }), files))
        assertEquals(listOf("Same edit in 2 methods", "Same edit in 2 statements"), groups.map { it.title })
    }

    fun testTheTitleCountsMethodsWithOtherNames() {
        fun member(name: String) = ChangedMember(MemberType.METHOD, "shop.A", name, "$name()", "shop.A#$name()", ChangeKind.MODIFIED, 1, 1)
        val edit = EditLines(listOf("a();"), emptyList())
        assertEquals("Same edit in 2 methods", EditGroup(listOf(EditMember(member("x"), "A.java", true), EditMember(member("y"), "A.java", true)), edit, false).title)
        assertEquals(
            "Same edit in 3 methods (2 with other names or values)",
            EditGroup(listOf(EditMember(member("x"), "A.java", true), EditMember(member("y"), "A.java", false), EditMember(member("z"), "A.java", false)), edit, false).title,
        )
    }
}
