package io.github.ravivarmachaluvadi.reviewbuddy.sql

import com.intellij.icons.AllIcons
import com.intellij.openapi.components.service
import com.intellij.openapi.util.Disposer
import com.intellij.openapi.util.io.FileUtil
import com.intellij.testFramework.PlatformTestUtil
import com.intellij.testFramework.fixtures.LightJavaCodeInsightFixtureTestCase
import io.github.ravivarmachaluvadi.reviewbuddy.changes.ChangeMap
import io.github.ravivarmachaluvadi.reviewbuddy.changes.FileReview
import io.github.ravivarmachaluvadi.reviewbuddy.changes.ImportanceGroups
import io.github.ravivarmachaluvadi.reviewbuddy.diagram.MermaidGenerator
import io.github.ravivarmachaluvadi.reviewbuddy.diff.BranchDiff
import io.github.ravivarmachaluvadi.reviewbuddy.diff.ChangedFile
import io.github.ravivarmachaluvadi.reviewbuddy.diff.FileChangeStatus
import io.github.ravivarmachaluvadi.reviewbuddy.graph.FlowBuilder
import io.github.ravivarmachaluvadi.reviewbuddy.graph.FlowMap
import io.github.ravivarmachaluvadi.reviewbuddy.graph.FlowStep
import io.github.ravivarmachaluvadi.reviewbuddy.graph.FlowText
import io.github.ravivarmachaluvadi.reviewbuddy.graph.SpringStubs
import io.github.ravivarmachaluvadi.reviewbuddy.hints.Hint
import io.github.ravivarmachaluvadi.reviewbuddy.hints.HintKind
import io.github.ravivarmachaluvadi.reviewbuddy.psi.ChangeKind
import io.github.ravivarmachaluvadi.reviewbuddy.psi.ChangedSymbolMapper
import io.github.ravivarmachaluvadi.reviewbuddy.psi.MemberType
import io.github.ravivarmachaluvadi.reviewbuddy.review.ReviewState
import io.github.ravivarmachaluvadi.reviewbuddy.ui.BranchReviewModel
import io.github.ravivarmachaluvadi.reviewbuddy.ui.DrawnRow
import io.github.ravivarmachaluvadi.reviewbuddy.ui.FlowsPanel
import io.github.ravivarmachaluvadi.reviewbuddy.ui.FlowsRow
import io.github.ravivarmachaluvadi.reviewbuddy.ui.FlowsTree
import io.github.ravivarmachaluvadi.reviewbuddy.ui.HintsPanel
import io.github.ravivarmachaluvadi.reviewbuddy.ui.OverviewPanel
import io.github.ravivarmachaluvadi.reviewbuddy.ui.ReviewSnapshot
import io.github.ravivarmachaluvadi.reviewbuddy.ui.TourPanel
import java.nio.file.Path
import javax.swing.Icon

/**
 * Phase 4f-2a: a changed SQL statement of a mapper XML file is walked up from its mapper interface method (the class its
 * namespace names, the method its id names), so its flow ends entry point → … → mapper method → SQL step. A changed
 * `<sql>` fragment is reached through the statements of its file that `<include>` it. A changed method written with
 * `@Select` is an SQL step too. Flows whose changes all belong to the same same-edit groups count once in the effort, and
 * fold into those groups' rows in the Flows tab.
 *
 * The fixture is #18919 in small: controller → DAO → mapper interface → mapper XML.
 */
class StatementFlowsTest : LightJavaCodeInsightFixtureTestCase() {

    override fun getProjectDescriptor() = SpringStubs.projectDescriptor

    private val root = Path.of("C:/repo")
    private val xmlPath = "src/main/resources/mapper/OrderMapper.xml"
    private val missingPath = "src/main/resources/mapper/MissingMapper.xml"
    private val controllerPath = "src/main/java/shop/OrderController.java"
    private val mapperJavaPath = "src/main/java/shop/OrderMapper.java"

    private val mapperJava = """
        package shop;
        import java.util.List;
        public interface OrderMapper {
            List<String> findOpen(String status);
            int markPaid(long id);
            int countAll();
            @Select("select id from orders where total > #{min}")
            List<Long> findBig(long min);
        }
    """.trimIndent()

    private val dao = """
        package shop;
        import java.util.List;
        public class OrderDao {
            private OrderMapper mapper;
            public List<String> open(String status) { return mapper.findOpen(status); }
            public void pay(long id) { mapper.markPaid(id); }
            public List<Long> big(long min) { return mapper.findBig(min); }
        }
    """.trimIndent()

    private val controller = """
        package shop;
        import org.springframework.web.bind.annotation.*;
        @RestController
        public class OrderController {
            private OrderDao dao;
            @GetMapping("/orders/open")
            public Object open(String s) {
                int version = 1;
                return dao.open(s);
            }
            @PostMapping("/orders/{id}/pay")
            public void pay(long id) {
                int version = 1;
                dao.pay(id);
            }
            @GetMapping("/orders/big")
            public Object big(long min) { return dao.big(min); }
        }
    """.trimIndent()

    /** Line numbers (0-based) matter: `<select id="findOpen">` is on line 3, `<update id="markPaid">` on line 7. */
    private val xml = """
        <mapper namespace="shop.OrderMapper">
            <sql id="columns">id, status</sql>
            <sql id="unused">total</sql>
            <select id="findOpen" resultType="string">
                select <include refid="columns"/> from orders where status = #{status}
                and tenant = 1
            </select>
            <update id="markPaid">
                update orders set status = 'PAID' where id = #{id}
                and tenant = 1
            </update>
            <select id="countAll" resultType="int">
                select count(*) from orders
            </select>
        </mapper>
    """.trimIndent()

    private val missingXml = """
        <mapper namespace="shop.MissingMapper">
            <select id="gone">select 1</select>
            <delete id="old">delete from t</delete>
        </mapper>
    """.trimIndent()

    private data class Changed(val path: String, val base: String?, val branch: String?)

    /** Adds the Java files to the project (the branch's version of a changed one) and makes the change map. */
    private fun map(vararg changed: Changed): ChangeMap {
        val changedPaths = changed.map { it.path }.toSet()
        mapOf(mapperJavaPath to mapperJava, "src/main/java/shop/OrderDao.java" to dao, controllerPath to controller)
            .filterKeys { it !in changedPaths }
            .forEach { (path, text) -> myFixture.addFileToProject(path.removePrefix("src/main/java/"), text) }
        val reviews = changed.map { file ->
            val status = when {
                file.base == null -> FileChangeStatus.ADDED
                file.branch == null -> FileChangeStatus.DELETED
                else -> FileChangeStatus.MODIFIED
            }
            val changedFile = ChangedFile(file.path, null, status, 1, 1, false)
            if (file.path.endsWith(".xml")) {
                val mapping = MapperStatements.map(file.base, file.branch)!!
                FileReview(changedFile, mapping.members, mapping.mechanical, ImportanceGroups.classify(file.path, emptySet(), mapping.mechanical),
                    mapping.edits, mapper = true, mapperFile = MapperXml.parse(file.branch))
            } else {
                file.branch?.let { myFixture.addFileToProject(file.path.removePrefix("src/main/java/"), it) }
                val mapping = ChangedSymbolMapper(project).map(file.path.substringAfterLast('/'), file.base, file.branch)
                FileReview(changedFile, mapping.members, mapping.mechanical, ImportanceGroups.classify(file.path, mapping.classAnnotations, mapping.mechanical),
                    mapping.edits, mapping.calls)
            }
        }
        return ChangeMap(BranchDiff("feature/sql", "master", "1a2b3c4d", reviews.map { it.file }), reviews)
    }

    private fun flows(map: ChangeMap): FlowMap = FlowBuilder(project).build(map, root = root)

    private fun last(step: FlowStep): FlowStep = step.children.lastOrNull()?.let(::last) ?: step

    private fun find(step: FlowStep, display: String): FlowStep? =
        if (step.method.display == display) step else step.children.firstNotNullOfOrNull { find(it, display) }

    fun testAChangedStatementsFlowGoesOnFromItsMapperMethodToIt() {
        val map = map(Changed(xmlPath, xml, xml.replace("set status = 'PAID'", "set status = 'PAID', paid_at = now()")))
        val flows = flows(map)

        assertEquals(listOf("POST /orders/{id}/pay"), flows.flows.map { it.entryPoint.label })
        assertEquals(listOf("POST /orders/{id}/pay → OrderDao.pay → OrderMapper.markPaid → OrderMapper: update markPaid"), FlowText.paths(flows.flows[0]))
        assertEquals(listOf("On a flow · POST /orders/{id}/pay · OrderMapper: update markPaid"), FlowText.readingOrder(flows))

        val sql = last(flows.flows[0].root)
        assertEquals(ChangeKind.MODIFIED, sql.change)
        assertTrue("the statement is an SQL step", sql.method.sql)
        assertFalse("its mapper method isn't", find(flows.flows[0].root, "OrderMapper.markPaid")!!.method.sql)
        assertEquals("C:/repo/$xmlPath", sql.method.filePath)
        assertEquals(7, sql.method.line)

        assertEquals(
            listOf(
                "POST /orders/{id}/pay · 1 changed",
                "  OrderController.pay",
                "    OrderDao.pay",
                "      OrderMapper.markPaid",
                "        [ ] 1. OrderMapper: update markPaid · Modified · SQL",
            ),
            FlowsTree.lines(FlowsTree.build(flows, groups = map.sameEdits)),
        )
    }

    fun testAChangedFragmentIsReachedThroughTheStatementThatIncludesIt() {
        val map = map(Changed(xmlPath, xml, xml.replace("id, status</sql>", "id, status, total</sql>")))
        val flows = flows(map)

        assertEquals(
            listOf("GET /orders/open → OrderDao.open → OrderMapper.findOpen → OrderMapper: select findOpen → OrderMapper: sql columns"),
            flows.flows.flatMap(FlowText::paths),
        )
        assertEquals(listOf("On a flow · GET /orders/open · OrderMapper: sql columns"), FlowText.readingOrder(flows))

        val including = find(flows.flows[0].root, "OrderMapper: select findOpen")!!
        assertNull("the statement that includes it didn't change", including.change)
        assertTrue(including.method.sql)
        assertEquals("C:/repo/$xmlPath", including.method.filePath)
        assertEquals(3, including.method.line)
        assertEquals(
            listOf(
                "GET /orders/open · 1 changed",
                "  OrderController.open",
                "    OrderDao.open",
                "      OrderMapper.findOpen",
                "        OrderMapper: select findOpen · SQL",
                "          [ ] 1. OrderMapper: sql columns · Modified · SQL",
            ),
            FlowsTree.lines(FlowsTree.build(flows, groups = map.sameEdits)),
        )
    }

    fun testAChangedMethodWrittenWithSelectIsAnSqlStep() {
        val map = map(Changed(mapperJavaPath, mapperJava, mapperJava.replace("total > #{min}", "total >= #{min}")))
        val flows = flows(map)

        assertEquals(listOf("GET /orders/big → OrderDao.big → OrderMapper.findBig"), flows.flows.flatMap(FlowText::paths))
        val findBig = last(flows.flows[0].root)
        assertEquals(ChangeKind.MODIFIED, findBig.change)
        assertTrue("@Select makes it an SQL step", findBig.method.sql)
        assertFalse(find(flows.flows[0].root, "OrderDao.big")!!.method.sql)
        assertTrue(
            FlowsTree.lines(FlowsTree.build(flows, groups = map.sameEdits)).toString(),
            "      [ ] 1. OrderMapper.findBig(long) · Modified · SQL" in FlowsTree.lines(FlowsTree.build(flows, groups = map.sameEdits)),
        )
    }

    fun testStatementsOnNoFlowSayWhy() {
        val map = map(
            Changed(xmlPath, xml, xml.replace(">total<", ">total, tax<").replace("count(*)", "count(id)")),
            Changed(missingPath, missingXml, missingXml.replace("select 1", "select 2").replace(Regex(".*<delete.*\n"), "")),
        )
        assertEquals(
            listOf(
                "Not on any flow · MissingMapper: select gone · its mapper method MissingMapper.gone isn't in the project",
                "Not on any flow · MissingMapper: delete old · deleted on this branch",
                "Not on any flow · OrderMapper: sql unused · no statement in its file includes it",
                "Not on any flow · OrderMapper: select countAll · may be called dynamically (nothing in the code calls OrderMapper.countAll)",
            ),
            FlowText.readingOrder(flows(map)),
        )
    }

    fun testAChangedControllerMethodAndAChangedStatementShareOneFlow() {
        val map = map(
            Changed(controllerPath, controller, controller.replace("dao.pay(id);", "if (id > 0) dao.pay(id);")),
            Changed(xmlPath, xml, xml.replace("set status = 'PAID'", "set status = 'PAID', paid_at = now()")),
        )
        val flows = flows(map)
        assertEquals(listOf("POST /orders/{id}/pay"), flows.flows.map { it.entryPoint.label })
        assertEquals(
            listOf(
                "On a flow · POST /orders/{id}/pay · OrderController.pay(long)",
                "On a flow · POST /orders/{id}/pay · OrderMapper: update markPaid",
            ),
            FlowText.readingOrder(flows),
        )
        assertEquals("a path from the endpoint through other methods to a change", 1, FlowBuilder.multiStepFlows(flows.flows))
    }

    // ---- phase 4f-2b: what is drawn ----

    private fun flat(rows: List<FlowsRow>): List<FlowsRow> = rows.flatMap { listOf(it) + flat(it.children) }

    /** The rows the Flows tab draws with the SQL icon, by label. */
    private fun sqlRows(map: ChangeMap): List<String> =
        flat(FlowsTree.build(flows(map), groups = map.sameEdits)).filter(FlowsTree::isSql).map { it.label }

    /** The real flow of a changed statement, drawn: a cylinder in the flowchart, and `OrderMapper.xml` in the sequence. */
    fun testTheDiagramsDrawTheStatementAsACylinderAndItsXmlFile() {
        val flow = flows(map(Changed(xmlPath, xml, xml.replace("set status = 'PAID'", "set status = 'PAID', paid_at = now()")))).flows.single()

        val chart = MermaidGenerator.flowchart(flow)
        assertTrue(chart.source, """  n4[("OrderMapper: update markPaid<br>Modified")]""" in chart.source.lines())
        assertEquals("the box opens the XML at the statement", "C:/repo/$xmlPath" to 7, chart.targets.getValue("n4").let { it.filePath to it.line })

        val part = MermaidGenerator.sequence(flow).single()
        assertTrue(part.source, "  participant p4 as OrderMapper.xml" in part.source.lines())
        assertTrue(part.source, "    p3->>p4: update markPaid · Modified" in part.source.lines())
        assertEquals("C:/repo/$xmlPath" to 7, part.targets.getValue("p4").let { it.filePath to it.line })
    }

    /**
     * The Flows tab draws SQL steps with the statement icon, changed or not: a statement, a fragment, the statement that
     * includes it, a method written with `@Select`. Not the mapper method an XML statement belongs to, nor its callers.
     */
    fun testSqlRowsAreTheSqlStepsChangedOrNot() {
        assertEquals(
            listOf("OrderMapper: select findOpen", "OrderMapper: sql columns"),
            sqlRows(map(Changed(xmlPath, xml, xml.replace("id, status</sql>", "id, status, total</sql>")))),
        )
    }

    fun testAMethodWrittenWithSelectIsAnSqlRow() {
        assertEquals(
            listOf("OrderMapper.findBig(long)"),
            sqlRows(map(Changed(mapperJavaPath, mapperJava, mapperJava.replace("total > #{min}", "total >= #{min}")))),
        )
    }

    /** A statement in a same-edit group, and one on no flow, are SQL rows too. */
    fun testGroupedAndUnflowedStatementsAreSqlRows() {
        val grouped = map(
            Changed(controllerPath, controller, controller.replace("int version = 1;", "int version = 2;")),
            Changed(xmlPath, xml, xml.replace("and tenant = 1", "and tenant = 2").replace("count(*)", "count(id)")),
        )
        assertEquals(
            listOf("OrderMapper: select findOpen", "OrderMapper: update markPaid", "OrderMapper: select countAll"),
            sqlRows(grouped),
        )
    }

    /** #18919's shape: each endpoint changes its controller method and its query the same way as the others. */
    fun testFlowsMadeOfTheSameEditsCountOnceAndFoldIntoTheirGroupsRows() {
        val map = map(
            Changed(controllerPath, controller, controller.replace("int version = 1;", "int version = 2;")),
            Changed(xmlPath, xml, xml.replace("and tenant = 1", "and tenant = 2")),
        )
        assertEquals(listOf("Same edit in 2 methods", "Same edit in 2 statements"), map.sameEdits.map { it.title })
        val flows = flows(map)

        assertEquals(listOf("GET /orders/open", "POST /orders/{id}/pay"), flows.flows.map { it.entryPoint.label })
        assertEquals(2, FlowBuilder.multiStepFlows(flows.flows))
        assertEquals(1, FlowBuilder.multiStepFlows(flows.flows, map.sameEdits))
        assertTrue(flows.effort.breakdown, "1 multi-step flow × 2 (2 found; flows with the same edits count once)" in flows.effort.breakdown)

        assertEquals(
            listOf(
                "[ ] 1. Same edit in 2 methods: `int version = 1;` → `int version = 2;`",
                "  [ ] OrderController.open(String) · Modified · GET /orders/open",
                "  [ ] OrderController.pay(long) · Modified · POST /orders/{id}/pay",
                "[ ] 2. Same edit in 2 statements: `and tenant = 1` → `and tenant = 2`",
                "  [ ] OrderMapper: select findOpen · Modified · GET /orders/open",
                "  [ ] OrderMapper: update markPaid · Modified · POST /orders/{id}/pay",
            ),
            FlowsTree.lines(FlowsTree.build(flows, groups = map.sameEdits)),
        )
    }

    // ---- phase 4f-2b: the statement icon in every tab ----

    private val statements = listOf("select findOpen", "update markPaid", "select countAll")

    /** The rows that name one of the statements, as "<statement> → <icon>", sorted: the order is not what is checked here. */
    private fun statementIcons(rows: List<DrawnRow>): List<String> = rows.mapNotNull { row ->
        statements.firstOrNull { it in row.text }?.let { "$it → ${iconName(row.icon)}" }
    }.sorted()

    private fun iconName(icon: Icon?): String = when (icon) {
        AllIcons.Nodes.DataTables -> "table"
        AllIcons.Nodes.Method -> "method"
        else -> "$icon"
    }

    /**
     * Found in `runIde` on #18919: the Overview, the Tour and the Hints tab drew a statement of a same-edit group, and
     * every query hint, with the method icon. A statement has the database-table icon in every tab, in a group or not.
     * The real panels and their own renderers, on one model, in a headless IDE.
     */
    fun testEveryTabDrawsAStatementWithTheTableIcon() {
        project.service<ReviewState>().loadState(ReviewState.Data()) // light tests share one project, and with it the saved ticks
        val map = map(
            Changed(controllerPath, controller, controller.replace("int version = 1;", "int version = 2;")),
            Changed(xmlPath, xml, xml.replace("and tenant = 1", "and tenant = 2").replace("count(*)", "count(id)")),
        )
        val queryHints = map.files.flatMap { it.members }.filter { it.type == MemberType.STATEMENT }.map {
            Hint(HintKind.REPOSITORY_QUERY, "OrderMapper.xml: ${it.signature} changed", xmlPath, it.line, member = it)
        }
        val model = BranchReviewModel(project).also { Disposer.register(testRootDisposable, it) }
        val overview = OverviewPanel(project, model).also { Disposer.register(testRootDisposable, it) }
        val flowsTab = FlowsPanel(project, model).also { Disposer.register(testRootDisposable, it) }
        val hintsTab = HintsPanel(project, model) { _, _ -> }.also { Disposer.register(testRootDisposable, it) }
        val tour = TourPanel(project, model, go = { _, _, _ -> }, ask = { _, _ -> null }).also { Disposer.register(testRootDisposable, it) }

        val repo = FileUtil.createTempDirectory("review-buddy-statement-icons", null, true).toPath()
        model.showForTests(ReviewSnapshot.Ready(repo, map, flows(map), hints = queryHints))
        PlatformTestUtil.waitWithEventsDispatching("the ticks never settled", { !model.ticks.isBusy }, 10)
        PlatformTestUtil.dispatchAllInvocationEventsInIdeEventQueue()

        val each = listOf("select countAll → table", "select findOpen → table", "update markPaid → table")
        assertEquals(
            mapOf(
                // findOpen and markPaid twice: in their group, and under their file, which doesn't fold as countAll isn't in the group
                "Overview" to listOf("select countAll → table", "select findOpen → table", "select findOpen → table", "update markPaid → table", "update markPaid → table"),
                "Flows" to each,
                "Hints" to each,
                "Tour" to each,
            ),
            mapOf(
                "Overview" to statementIcons(overview.drawnRows()),
                "Flows" to statementIcons(flowsTab.drawnRows()),
                "Hints" to statementIcons(hintsTab.drawnRows()),
                "Tour" to statementIcons(tour.drawnRows()),
            ),
        )
    }

    /** One mapper method runs the version for the database in use: a change in the one for Oracle is on its flow, also through a fragment. */
    fun testTheVersionForOneDatabaseIsOnTheFlowOfItsMapperMethod() {
        val before = """
            <mapper namespace="shop.OrderMapper">
                <sql id="page" databaseId="oracle">rownum = 1</sql>
                <update id="markPaid" databaseId="mysql">update orders set status = 'PAID' where id = #{id}</update>
                <update id="markPaid" databaseId="oracle">update orders set status = 'DONE' where id = #{id}</update>
                <select id="findOpen" databaseId="oracle">select id from orders where <include refid="page"/></select>
            </mapper>
        """.trimIndent()
        val flows = flows(map(Changed(xmlPath, before, before.replace("'DONE'", "'PAID'").replace("rownum = 1", "rownum = 2"))))
        assertEquals(
            listOf(
                "GET /orders/open → OrderDao.open → OrderMapper.findOpen → OrderMapper: select findOpen (oracle) → OrderMapper: sql page (oracle)",
                "POST /orders/{id}/pay → OrderDao.pay → OrderMapper.markPaid → OrderMapper: update markPaid (oracle)",
            ),
            flows.flows.flatMap(FlowText::paths).sorted(),
        )
        val unchanged = flows.flows.firstNotNullOf { find(it.root, "OrderMapper: select findOpen (oracle)") }
        assertEquals("its text is found by its key", "shop.OrderMapper#sql:findOpen (oracle)", unchanged.method.key)
    }
}
