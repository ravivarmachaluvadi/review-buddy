package io.github.ravivarmachaluvadi.reviewbuddy.ui

import io.github.ravivarmachaluvadi.reviewbuddy.changes.ChangeMap
import io.github.ravivarmachaluvadi.reviewbuddy.changes.FileReview
import io.github.ravivarmachaluvadi.reviewbuddy.changes.ImportanceGroups
import io.github.ravivarmachaluvadi.reviewbuddy.changes.OverviewText
import io.github.ravivarmachaluvadi.reviewbuddy.diff.BranchDiff
import io.github.ravivarmachaluvadi.reviewbuddy.diff.ChangedFile
import io.github.ravivarmachaluvadi.reviewbuddy.diff.FileChangeStatus
import io.github.ravivarmachaluvadi.reviewbuddy.psi.ChangeKind
import io.github.ravivarmachaluvadi.reviewbuddy.psi.ChangedMember
import io.github.ravivarmachaluvadi.reviewbuddy.psi.MemberType
import io.github.ravivarmachaluvadi.reviewbuddy.sql.MapperStatements
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Phase 4f-1: a mapper XML file in the Overview lists its changed statements under its mapper, as a Java file lists its
 * changed methods under its class, instead of "—". The files are #18919's, in small.
 */
class OverviewStatementsTest {

    private val folder = "dolphinscheduler-dao/src/main/resources/org/apache/dolphinscheduler/dao/mapper"

    /** A mapper with a paging query searching [column] by [param], and a lookup by name that this branch doesn't touch. */
    private fun mapper(name: String, table: String, column: String = "name", param: String = "searchName"): String = """
        |<mapper namespace="org.apache.dolphinscheduler.dao.mapper.$name">
        |    <select id="queryPaging" resultType="map">
        |        select * from $table where $column like concat('%', #{$param}, '%')
        |    </select>
        |    <select id="queryByName" resultType="map">select * from $table where name = #{name}</select>
        |</mapper>
        |""".trimMargin()

    private fun escaped(text: String): String = text.replace(Regex("like concat\\('%', #\\{(\\w+)}, '%'\\)"), "like #{searchPattern} ESCAPE '!'")

    private fun review(name: String, base: String, branch: String): FileReview {
        val path = "$folder/$name.xml"
        val mapping = MapperStatements.map(base, branch)!!
        return FileReview(
            ChangedFile(path, null, FileChangeStatus.MODIFIED, 1, 1, false),
            mapping.members,
            mapping.mechanical,
            ImportanceGroups.classify(path, emptySet(), mapping.mechanical),
            mapping.edits,
            mapper = true,
        )
    }

    private fun map(vararg files: FileReview) = ChangeMap(BranchDiff("pr-18919", "master", "b995cec", files.map { it.file }), files.toList())

    private val cluster = mapper("ClusterMapper", "t_ds_cluster").let { review("ClusterMapper", it, escaped(it)) }
    private val queue = mapper("QueueMapper", "t_ds_queue", "queue_name", "searchVal").let { review("QueueMapper", it, escaped(it)) }

    /** TenantMapper: the same edit, and its lookup by name changed too, so it stays under its file. */
    private val tenant = mapper("TenantMapper", "t_ds_tenant").let { review("TenantMapper", it, escaped(it).replace("where name = #{name}", "where name = #{name} limit 1")) }

    /** UserMapper: only a result map changed. */
    private val user = mapper("UserMapper", "t_ds_user").let {
        review("UserMapper", it, it.replace("</mapper>", "    <resultMap id=\"user\" type=\"map\"/>\n</mapper>"))
    }

    @Test
    fun aMapperXmlListsItsChangedStatementsUnderItsMapper() {
        assertEquals(
            """
            Core logic · 2 files
              TenantMapper.xml · dolphinscheduler-dao › mapper · Modified · +1 −1 · 2 statements changed
                TenantMapper
                  select queryPaging · Modified
                  select queryByName · Modified
              UserMapper.xml · dolphinscheduler-dao › mapper · Modified · +1 −1 · no statement changed
                No statement changed: result maps or other parts only. Use Diff to see it.
            """.trimIndent(),
            OverviewTree.lines(OverviewTree.build(map(tenant, user))).joinToString("\n"),
        )
    }

    /** Statements with the same edit get a group row, as methods do (phase 4d-2), worded for statements. */
    @Test
    fun statementsWithTheSameEditGetAGroupRow() {
        assertEquals(
            """
            Core logic · 3 files
              Same edit in 3 statements (2 with other names or values): `select * from t_ds_cluster where name like concat('%', #{searchName}, '%')` → `select * from t_ds_cluster where name like #{searchPattern} ESCAPE '!'`
                ClusterMapper.xml · dolphinscheduler-dao › mapper · Modified · +1 −1 · 1 statement changed, 1 same edit
                  ClusterMapper: select queryPaging · Modified
                QueueMapper.xml · dolphinscheduler-dao › mapper · Modified · +1 −1 · 1 statement changed, 1 same edit
                  QueueMapper: select queryPaging · Modified · other names or values
                TenantMapper: select queryPaging · Modified · other names or values
              TenantMapper.xml · dolphinscheduler-dao › mapper · Modified · +1 −1 · 2 statements changed, 1 same edit
                TenantMapper
                  select queryPaging · Modified · same edit in 3 statements
                  select queryByName · Modified
            """.trimIndent(),
            OverviewTree.lines(OverviewTree.build(map(cluster, queue, tenant))).joinToString("\n"),
        )
    }

    @Test
    fun aFilesCountCountsStatements() {
        val map = map(cluster, tenant, user)
        val grouped = map.sameEdits.flatMap { group -> group.members.map { it.member.key } }.toSet()
        assertEquals("1 statement changed, 1 same edit", OverviewText.methods(cluster, grouped))
        assertEquals("2 statements changed, 1 same edit", OverviewText.methods(tenant, grouped))
        assertEquals("no statement changed", OverviewText.methods(user, grouped))
        val yml = FileReview(ChangedFile("src/main/resources/application.yml", null, FileChangeStatus.MODIFIED, 1, 1, false), emptyList(), false, ImportanceGroups.classify("application.yml", emptySet(), false))
        assertEquals("other files still show a dash", "—", OverviewText.methods(yml, grouped))
    }

    /** The header counts statements beside methods; a statement isn't a method. */
    @Test
    fun theHeaderCountsStatementsApartFromMethods() {
        assertEquals("No Java methods changed; 3 SQL statements changed", OverviewText.methodCounts(map(cluster, tenant, user)))
        val method = ChangedMember(MemberType.METHOD, "shop.A", "a", "a()", "shop.A#a()", ChangeKind.MODIFIED, 3, 3)
        val java = FileReview(ChangedFile("src/main/java/shop/A.java", null, FileChangeStatus.MODIFIED, 1, 1, false), listOf(method), false, ImportanceGroups.classify("src/main/java/shop/A.java", emptySet(), false))
        assertEquals("1 method changed in 1 class; 1 SQL statement changed", OverviewText.methodCounts(map(java, cluster)))
        assertEquals("1 method changed in 1 class", OverviewText.methodCounts(map(java, user)))
    }
}
