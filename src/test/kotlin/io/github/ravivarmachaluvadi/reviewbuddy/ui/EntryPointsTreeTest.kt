package io.github.ravivarmachaluvadi.reviewbuddy.ui

import com.intellij.testFramework.fixtures.LightJavaCodeInsightFixtureTestCase
import io.github.ravivarmachaluvadi.reviewbuddy.graph.DemoShop
import io.github.ravivarmachaluvadi.reviewbuddy.graph.EntryPoint
import io.github.ravivarmachaluvadi.reviewbuddy.graph.EntryPointKind
import io.github.ravivarmachaluvadi.reviewbuddy.graph.EntryPointList
import io.github.ravivarmachaluvadi.reviewbuddy.graph.FlowBuilder
import io.github.ravivarmachaluvadi.reviewbuddy.graph.FoundEntryPoint
import io.github.ravivarmachaluvadi.reviewbuddy.graph.MethodNode
import io.github.ravivarmachaluvadi.reviewbuddy.graph.SpringStubs
import io.github.ravivarmachaluvadi.reviewbuddy.psi.ChangeKind
import io.github.ravivarmachaluvadi.reviewbuddy.ui.EntryPointsTree.Mark
import java.nio.file.Path

/** The rows of the "Entry points" tab (phase 7h), as plain data. */
class EntryPointsTreeTest : LightJavaCodeInsightFixtureTestCase() {

    override fun getProjectDescriptor() = SpringStubs.projectDescriptor

    private fun entry(kind: EntryPointKind, label: String, method: String, module: String = "app", path: String = "/r/$module/X.java") =
        FoundEntryPoint(EntryPoint(kind, label), MethodNode("shop.web.${method.replace('.', '#')}(CustomerId)", method, path, 1), module)

    private val list = EntryPointList(
        listOf(
            entry(EntryPointKind.BEAN, "Bean clock", "Config.clock"),
            entry(EntryPointKind.MAIN, "main App", "App.main"),
            entry(EntryPointKind.HTTP, "POST /orders", "OrderController.create"),
            entry(EntryPointKind.KAFKA, "Kafka payments", "PaymentEvents.onPaid", "billing"),
            entry(EntryPointKind.HTTP, "GET /orders/{id}", "OrderController.get"),
            entry(EntryPointKind.HTTP, "GET /customers", "CustomerController.list"),
        ),
    )

    private fun text(rows: List<EntryPointsRow>) = EntryPointsTree.lines(rows).joinToString("\n")

    /** Phase 7c: a topic everyone sends to doesn't fill the tab; the filter still knows them all. */
    fun testOnlyTheFirstSendersAreNamedAndAllAreFound() {
        val on = entry(EntryPointKind.KAFKA, "Kafka audit", "Audit.on").copy(senders = (1..7).map { "S$it.go" })
        assertEquals("  Kafka audit · Audit.on · sent to by S1.go, S2.go, S3.go, S4.go, S5.go and 2 more", EntryPointsTree.lines(EntryPointsTree.build(EntryPointList(listOf(on)))).last())
        assertEquals(1, EntryPointsTree.build(EntryPointList(listOf(on)), filter = "S7.go").size)
    }

    /** Nothing comes in there: counted apart, as the beans are. */
    fun testAspectsStandApart() {
        val with = EntryPointList(list.found + entry(EntryPointKind.ASPECT, "Around @Log", "Logs.around") + entry(EntryPointKind.AI_TOOL, "AI tool add", "Tools.add") + entry(EntryPointKind.ROCKETMQ, "RocketMQ bills", "Bills.onMessage"))
        assertEquals("AI tools · 1, RocketMQ listeners · 1, Beans · 1, Aspects · 1", EntryPointsTree.lines(EntryPointsTree.build(with)).filter { !it.startsWith(" ") && it.substringBefore(" ·") in setOf("AI tools", "RocketMQ listeners", "Beans", "Aspects") }.joinToString(", "))
        assertTrue(EntryPointsTree.ASIDE.contains(EntryPointKind.ASPECT) && !EntryPointsTree.ASIDE.contains(EntryPointKind.AI_TOOL))
    }

    fun testGroupedByKindWithACountAndSortedByPath() {
        assertEquals(
            """
            HTTP endpoints · 3
              GET /customers · CustomerController.list
              POST /orders · OrderController.create
              GET /orders/{id} · OrderController.get
            Kafka listeners · 1
              Kafka payments · PaymentEvents.onPaid
            Main methods · 1
              main App · App.main
            Beans · 1
              Bean clock · Config.clock
            """.trimIndent(),
            text(EntryPointsTree.build(list)),
        )
    }

    fun testWithSeveralModulesOrRepositoriesEachRowSaysWhich() {
        fun row(modules: Int, repository: (String) -> String?) =
            EntryPointsTree.lines(EntryPointsTree.build(list.copy(modules = modules), repositoryOf = repository)).single { "payments" in it }
        assertEquals("  Kafka payments · PaymentEvents.onPaid · billing", row(2) { null })
        assertEquals("  Kafka payments · PaymentEvents.onPaid · libs/pay › billing", row(2) { if ("/billing/" in it) "libs/pay" else "x" })
        assertEquals("  Kafka payments · PaymentEvents.onPaid · libs/pay", row(1) { "libs/pay" })
    }

    fun testTheFilterLooksAtPathTopicClassMethodAndModule() {
        fun kept(filter: String) = EntryPointsTree.build(list.copy(modules = 2), filter = filter).flatMap { it.children }.map { it.label }
        assertEquals(listOf("POST /orders", "GET /orders/{id}"), kept("/orders"))
        assertEquals(listOf("Kafka payments"), kept("PAYMENTS"))
        assertEquals(listOf("GET /customers"), kept("customercontroller"))
        assertEquals(listOf("POST /orders"), kept("create"))
        assertEquals(listOf("Kafka payments"), kept("billing"))
        assertEquals("the package", 6, kept("shop.web").size)
        assertEquals("every word", listOf("GET /orders/{id}"), kept("  order   GET "))
        assertEquals("not a parameter's type", emptyList<String>(), kept("CustomerId"))
        assertEquals(6, kept("   ").size)
    }

    fun testTheTitleCountsWhatComesInApartFromTheRest() {
        fun title(filter: String = "", list: EntryPointList = this.list) = EntryPointsTree.title(list, EntryPointsTree.build(list, filter = filter), filter)
        assertEquals("5 places where work comes in: 3 HTTP endpoints, 1 Kafka listener, 1 main method · also 1 bean", title())
        assertEquals("2 of 6 match \"/orders\"", title(" /orders "))
        assertEquals("No place found where work comes in", title(list = EntryPointList(emptyList())))
        assertEquals("1 place where work comes in: 1 main method", title(list = EntryPointList(list.found.filter { it.entryPoint.kind == EntryPointKind.MAIN })))
        assertEquals("No place found where work comes in · also 1 bean", title(list = EntryPointList(list.found.take(1))))
    }

    fun testMarkedRows() {
        val marks = mapOf(
            "shop.web.OrderController#create(CustomerId)" to Mark(ChangeKind.SIGNATURE_CHANGED, 2),
            "shop.web.OrderController#get(CustomerId)" to Mark(null, 1),
            "shop.web.App#main(CustomerId)" to Mark(ChangeKind.ADDED, 0),
        )
        val rows = EntryPointsTree.build(list, marks)
        assertEquals("HTTP endpoints · 3, 2 marked", EntryPointsTree.lines(rows).first())
        val children = rows.flatMap { it.children }.associate { it.label to it.mark }
        assertEquals("signature changed, reaches 2 other changed methods", children["POST /orders"])
        assertEquals("reaches 1 changed method", children["GET /orders/{id}"])
        assertEquals("added", children["main App"])
        assertEquals("", children["GET /customers"])
        assertTrue(text(rows), "  POST /orders · signature changed, reaches 2 other changed methods · OrderController.create" in text(rows).lines())
        assertEquals(
            "5 places where work comes in: 3 HTTP endpoints, 1 Kafka listener, 1 main method · also 1 bean · 3 marked: changed by the branch, or reaching a change",
            EntryPointsTree.title(list, rows),
        )
    }

    /** Each module can have its own shop.web.App: only the one whose file the branch changes is marked. */
    fun testOfTwoClassesWithOneNameTheChangedOneIsMarked() {
        val two = EntryPointList(listOf("app", "billing").map { entry(EntryPointKind.MAIN, "main App", "App.main", it) }, 2)
        fun marked(vararg files: String) = EntryPointsTree.build(two, mapOf("shop.web.App#main(CustomerId)" to Mark(ChangeKind.ADDED, 0, files.toSet())))
            .flatMap { it.children }.filter { it.mark.isNotEmpty() }.map { it.entry!!.module }
        assertEquals(listOf("billing"), marked("billing/X.java"))
        assertEquals("a flow knows the whole path", listOf("app"), marked("/r/app/X.java"))
        assertEquals("both changed", listOf("app", "billing"), marked("billing/X.java", "app/X.java"))
        assertEquals("a folder that only ends like it", emptyList<String>(), marked("pp/X.java"))
    }

    /** What the branch changes comes from the comparison and its flows, as the other tabs show them. */
    fun testTheMarksOfTheDemoBranch() {
        val map = DemoShop.changeMap(myFixture, DemoShop.DEMO, DemoShop.DEMO_UNCHANGED)
        val controller = "shop.order.OrderController#"
        val file = setOf(map.files.single { it.file.path.endsWith("/OrderController.java") }.file.path)
        val before = EntryPointsTree.marks(ReviewSnapshot.Ready(Path.of("."), map, null))
        assertEquals("while the flows are being found", Mark(ChangeKind.SIGNATURE_CHANGED, 0, file), before["${controller}create(Order,String)"])
        val marks = EntryPointsTree.marks(ReviewSnapshot.Ready(Path.of("."), map, FlowBuilder(project).build(map)))
        assertEquals(Mark(ChangeKind.SIGNATURE_CHANGED, 4, file), marks["${controller}create(Order,String)"])
        assertEquals(Mark(ChangeKind.ADDED, 0, file), marks["${controller}total(Long)"])
        assertNull(marks["${controller}get(Long)"])
        assertNull("only reformatted", marks["shop.order.OrderMapper#toDto(Order)"])
        val below = map.copy(files = map.files.filter { "Controller" !in it.file.path })
        val reaching = EntryPointsTree.marks(ReviewSnapshot.Ready(Path.of("."), below, FlowBuilder(project).build(below))).getValue("${controller}create(Order,String)")
        assertEquals("not changed itself", Mark(null, 4), reaching.copy(files = emptySet()))
        assertTrue("${reaching.files}", reaching.files.single().endsWith("/shop/order/OrderController.java"))
        assertEquals(emptyMap<String, Mark>(), EntryPointsTree.marks(ReviewSnapshot.Message("no git", "")))
        assertEquals(emptyMap<String, Mark>(), EntryPointsTree.marks(null))
    }
}
