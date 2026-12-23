package io.github.ravivarmachaluvadi.reviewbuddy.ui

import com.intellij.openapi.util.Disposer
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import com.intellij.ui.scale.JBUIScale
import com.intellij.util.ui.JBUI
import io.github.ravivarmachaluvadi.reviewbuddy.changes.ChangeMap
import io.github.ravivarmachaluvadi.reviewbuddy.changes.FileReview
import io.github.ravivarmachaluvadi.reviewbuddy.changes.ImportanceGroups
import io.github.ravivarmachaluvadi.reviewbuddy.diff.BranchDiff
import io.github.ravivarmachaluvadi.reviewbuddy.diff.ChangedFile
import io.github.ravivarmachaluvadi.reviewbuddy.diff.FileChangeStatus
import io.github.ravivarmachaluvadi.reviewbuddy.psi.ChangeKind
import io.github.ravivarmachaluvadi.reviewbuddy.psi.ChangedMember
import io.github.ravivarmachaluvadi.reviewbuddy.psi.MemberType
import io.github.ravivarmachaluvadi.reviewbuddy.sql.MapperStatements
import java.nio.file.Path
import kotlin.math.abs
import kotlin.math.max

/**
 * Phase 4g-3: the Overview table readable with the tool window at 40% of the screen. In runIde on #18919 (phase 4c) the
 * File column got about 280 px there, so `AlertPluginInstanceMapper.xml  dolphinscheduler-dao › mapper` lost its place
 * after "dolphinsched", and since phase 4f-1 the Methods column cut "2 statements chang…". The rows here are #18919's
 * own, and every cell is drawn by the table's real renderers at the table's real column widths.
 */
class OverviewTableTest : BasePlatformTestCase() {

    private lateinit var model: BranchReviewModel
    private lateinit var panel: OverviewPanel

    override fun setUp() {
        super.setUp()
        model = BranchReviewModel(project)
        Disposer.register(testRootDisposable, model)
        panel = OverviewPanel(project, model)
        Disposer.register(testRootDisposable, panel)
    }

    private val mapperFolder = "dolphinscheduler-dao/src/main/resources/org/apache/dolphinscheduler/dao/mapper"

    /** A mapper whose paging query this branch escapes, as #18919 did in 16 of them: one statement changed, a same edit. */
    private fun mapper(name: String, table: String): FileReview {
        val base = """
            |<mapper namespace="org.apache.dolphinscheduler.dao.mapper.$name">
            |    <select id="queryPaging" resultType="map">
            |        select * from $table where name like concat('%', #{searchName}, '%')
            |    </select>
            |</mapper>
            |""".trimMargin()
        val branch = base.replace("like concat('%', #{searchName}, '%')", "like #{searchPattern} ESCAPE '!'")
        val mapping = MapperStatements.map(base, branch)!!
        val path = "$mapperFolder/$name.xml"
        return FileReview(
            ChangedFile(path, null, FileChangeStatus.MODIFIED, 4, 2, false), mapping.members, mapping.mechanical,
            ImportanceGroups.classify(path, emptySet(), mapping.mechanical), mapping.edits, mapper = true,
        )
    }

    private fun java(path: String, classFqn: String, signature: String, kind: ChangeKind = ChangeKind.MODIFIED): FileReview {
        val member = ChangedMember(MemberType.METHOD, classFqn, signature.substringBefore('('), signature, "$classFqn#$signature", kind, 10, 9)
        return FileReview(
            ChangedFile(path, null, FileChangeStatus.MODIFIED, 12, 3, false), listOf(member), false,
            ImportanceGroups.classify(path, emptySet(), mechanical = false),
        )
    }

    private fun doc(path: String) = FileReview(
        ChangedFile(path, null, FileChangeStatus.MODIFIED, 2, 0, false), emptyList(), false,
        ImportanceGroups.classify(path, emptySet(), mechanical = false),
    )

    private val files = listOf(
        java(
            "dolphinscheduler-api/src/main/java/org/apache/dolphinscheduler/api/exceptions/ApiExceptionHandler.java",
            "org.apache.dolphinscheduler.api.exceptions.ApiExceptionHandler", "exceptionHandler(ServiceException, HandlerMethod)",
        ),
        java(
            "dolphinscheduler-api/src/test/java/org/apache/dolphinscheduler/api/controller/WorkflowTaskLineageControllerTest.java",
            "org.apache.dolphinscheduler.api.controller.WorkflowTaskLineageControllerTest", "testQueryWorkFlowLineageByName()",
        ),
        java(
            "dolphinscheduler-task-plugin/dolphinscheduler-task-api/src/main/java/org/apache/dolphinscheduler/plugin/task/api/utils/ParameterUtils.java",
            "org.apache.dolphinscheduler.plugin.task.api.utils.ParameterUtils", "handleEscapes(String)", ChangeKind.DELETED,
        ),
        mapper("AlertPluginInstanceMapper", "t_ds_alert_plugin_instance"),
        mapper("ClusterMapper", "t_ds_cluster"),
        doc("docs/docs/en/guide/upgrade/incompatible.md"),
        doc("docs/docs/zh/guide/upgrade/incompatible.md"),
    )

    private fun show() {
        val map = ChangeMap(BranchDiff("pr-18919", "master", "b995cec4", files.map { it.file }), files)
        assertEquals("the fixture needs the mappers' same edit", 1, map.sameEdits.size)
        model.showForTests(ReviewSnapshot.Ready(Path.of("C:/review-buddy-test/dolphinscheduler"), map, flows = null))
    }

    /** Every cell's lines, "File: a | b", for messages. */
    private fun describe(rows: List<List<DrawnCell>>): String =
        rows.joinToString("\n") { row -> row.joinToString("   ") { "${it.column}[${it.width}]: ${it.lines.zip(it.needed).joinToString(" | ") { (l, n) -> "$l($n)" }}" } }

    /** About 570 px: the tool window's width at 40% of a 2880 px screen in the phase 4c screenshot, less the scroll bar. */
    private val narrow = 560

    fun testAt40PercentEveryCellShowsItsWholeText() {
        show()
        val table = panel.tableForTests()
        table.layOutForTests(narrow)
        val rows = table.drawnCells()
        assertEquals(files.size, rows.size)
        val cut = rows.flatten().filter { !it.fits }
        assertTrue("cut off at $narrow px:\n${describe(rows)}", cut.isEmpty())
        rows.forEachIndexed { i, row ->
            row.forEach { assertTrue("row $i ${it.column} is ${it.height} px tall, the row ${table.getRowHeight(i)}:\n${describe(rows)}", it.height <= table.getRowHeight(i)) }
        }
        val fileCells = rows.map { it.first() }
        // Two lines: the place under the name, and the same-edit count under the change count, which narrows Methods
        assertTrue(describe(rows), fileCells.any { it.lines == listOf("ClusterMapper.xml", "dolphinscheduler-dao › mapper") })
        assertTrue(describe(rows), rows.flatten().any { cell -> cell.column == "Methods" && cell.lines == listOf("1 statement changed", "1 same edit") })
        assertEquals(
            "the two same-name upgrade notes are told apart",
            listOf("incompatible.md docs › en › upgrade", "incompatible.md docs › zh › upgrade"),
            fileCells.map { it.lines.joinToString(" ").replace("  ", " ") }.filter { it.startsWith("incompatible.md") },
        )
    }

    /** With room to spare every row stays on one line, and the three small columns take only what their text needs. */
    fun testWideTheRowsStayOnOneLineAndTheSmallColumnsFitTheirText() {
        show()
        val table = panel.tableForTests()
        table.layOutForTests(1400)
        val rows = table.drawnCells()
        assertTrue(describe(rows), rows.flatten().all { it.fits })
        assertTrue("one line per cell:\n${describe(rows)}", rows.flatten().all { it.lines.size == 1 })
        val slack = JBUI.scale(16)
        for (column in 1..3) {
            val cells = rows.map { it[column] }
            val widest = maxOf(cells.maxOf { it.needed.max() }, table.headerNeeded(column))
            assertTrue("${cells.first().column} is ${cells.first().width} px for $widest px of text:\n${describe(rows)}", cells.first().width - widest <= slack)
        }
    }

    /**
     * A cell's two lines sit together, one line of text apart and centred, and the row grows by one line of text. Found
     * in `runIde` at 40%: each line was a whole padded cell (25 px), so a name was as far from its place as from the next
     * row, and only 3 of #18919's 46 rows were in view.
     */
    fun testTheTwoLinesOfACellSitTogether() {
        show()
        val table = panel.tableForTests()
        table.layOutForTests(1400)
        val oneLine = table.getRowHeight(0)
        table.layOutForTests(narrow)
        val lines = table.drawnLines(0, 0)
        assertEquals("two lines in the File cell", 2, lines.size)
        val (first, second) = lines
        val text = max(JBUIScale.scale(16), table.getFontMetrics(table.font).height)
        assertEquals("each line is one line of text tall", listOf(text, text), lines.map { it.height })
        assertEquals("the second line right under the first", first.y + first.height, second.y)
        assertEquals("the row grows by one line of text", oneLine + text, table.getRowHeight(0))
        val above = first.y
        val below = table.getCellRect(0, 0, false).height - (second.y + second.height)
        assertTrue("centred: $above px above, $below px below", abs(above - below) <= 1)
    }

    /** Narrowing and widening again switches the rows to two lines and back. */
    fun testRowsGoBackToOneLineWhenWidenedAgain() {
        show()
        val table = panel.tableForTests()
        table.layOutForTests(1400)
        val oneLine = table.getRowHeight(0)
        table.layOutForTests(narrow)
        assertTrue("two lines at $narrow px", table.getRowHeight(0) > oneLine)
        table.layOutForTests(1400)
        assertEquals(oneLine, table.getRowHeight(0))
        assertTrue(table.drawnCells().flatten().all { it.lines.size == 1 })
    }
}
