package io.github.ravivarmachaluvadi.reviewbuddy.tour

import io.github.ravivarmachaluvadi.reviewbuddy.changes.ChangeMap
import io.github.ravivarmachaluvadi.reviewbuddy.changes.FileReview
import io.github.ravivarmachaluvadi.reviewbuddy.changes.ImportanceGroups
import io.github.ravivarmachaluvadi.reviewbuddy.diff.BranchDiff
import io.github.ravivarmachaluvadi.reviewbuddy.diff.ChangedFile
import io.github.ravivarmachaluvadi.reviewbuddy.diff.FileChangeStatus
import io.github.ravivarmachaluvadi.reviewbuddy.graph.Effort
import io.github.ravivarmachaluvadi.reviewbuddy.graph.FlowMap
import io.github.ravivarmachaluvadi.reviewbuddy.graph.ReadingItem
import io.github.ravivarmachaluvadi.reviewbuddy.graph.ReadingSection
import io.github.ravivarmachaluvadi.reviewbuddy.psi.ChangeKind
import io.github.ravivarmachaluvadi.reviewbuddy.psi.ChangedMember
import io.github.ravivarmachaluvadi.reviewbuddy.psi.MemberType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * The tour's steps: the reading order the Flows tab numbers (flows first, then changes on no flow, then tests), then the
 * changed files that have no step of their own (mapper XML, config). Each author note lands on its step; a note whose
 * step is gone is kept aside rather than lost.
 */
class TourTest {

    private val servicePath = "src/main/java/shop/order/OrderService.java"
    private val testPath = "src/test/java/shop/order/OrderServiceTest.java"
    private val create = member("shop.order.OrderController", "create(Order)", ChangeKind.MODIFIED)
    private val placeOrder = member("shop.order.OrderService", "placeOrder(Order, String)", ChangeKind.SIGNATURE_CHANGED)
    private val onEvent = member("shop.order.OrderEvents", "on(OrderPlaced)", ChangeKind.ADDED)
    private val testMethod = member("shop.order.OrderServiceTest", "appliesTheDiscount()", ChangeKind.ADDED)

    private val files = listOf(
        review("src/main/java/shop/order/OrderController.java", create),
        review(servicePath, placeOrder),
        review("src/main/java/shop/order/OrderEvents.java", onEvent),
        review(testPath, testMethod),
        review("src/main/resources/mapper/OrderMapper.xml"),
        review("src/main/resources/application.yml"),
        review("README.md"),
        review("src/main/java/shop/Imports.java", mechanical = true),
        review(".reviewbuddy/tours/feature/order-discount.json"),
    )
    private val map = ChangeMap(BranchDiff("feature/order-discount", "master", "1a2b3c4", files.map { it.file }), files)
    private val flows = FlowMap(
        flows = emptyList(),
        readingOrder = listOf(
            ReadingItem(create, "src/main/java/shop/order/OrderController.java", ReadingSection.FLOW, "POST /orders", null),
            ReadingItem(placeOrder, servicePath, ReadingSection.FLOW, "POST /orders", null),
            ReadingItem(onEvent, "src/main/java/shop/order/OrderEvents.java", ReadingSection.NO_FLOW, null, "may be called dynamically (nothing in the code calls OrderEvents.on)"),
            ReadingItem(testMethod, testPath, ReadingSection.TESTS, null, null),
        ),
        effort = Effort.score(3, 1, 1, 1),
    )

    @Test
    fun stepsFollowTheReadingOrderThenTheFilesWithoutAStep() {
        val tour = TourBuilder.build(map, flows, TourNotes())
        assertEquals(
            listOf(
                "1. OrderController.create(Order) · Modified · POST /orders",
                "2. OrderService.placeOrder(Order, String) · Signature changed · POST /orders",
                "3. OrderEvents.on(OrderPlaced) · Added · Not on any flow: may be called dynamically (nothing in the code calls OrderEvents.on)",
                "4. OrderServiceTest.appliesTheDiscount() · Added · Tests",
                "5. src/main/resources/mapper/OrderMapper.xml · Modified · Other files: Core logic",
                "6. src/main/resources/application.yml · Modified · Other files: Config & migrations",
                "7. README.md · Modified · Other files: Docs & other",
            ),
            tour.steps.mapIndexed { i, step -> TourText.row(step, i + 1) },
        )
        assertEquals(placeOrder.key, tour.steps[1].key)
        assertEquals("file:src/main/resources/application.yml", tour.steps[5].key)
        assertNull(tour.steps[5].member)
    }

    @Test
    fun eachNoteLandsOnItsStepAndANoteWithNoStepIsKeptAside() {
        val renamed = TourNote(servicePath, "shop.order.OrderService#place(Order)", "OrderService.place(Order)", "Old name, renamed since")
        val notes = TourNotes(
            "Orders can take a discount code.",
            listOf(
                TourNote(servicePath, placeOrder.key, "OrderService.placeOrder(Order, String)", "Discount before save."),
                TourNote("src/main/resources/application.yml", null, "src/main/resources/application.yml", "0 keeps today's behaviour."),
                renamed,
            ),
        )
        val tour = TourBuilder.build(map, flows, notes)
        assertEquals(listOf(null, "Discount before save.", null, null, null, "0 keeps today's behaviour.", null), tour.steps.map { it.note?.text })
        assertEquals(listOf(renamed), tour.unmatched)
        assertEquals("Orders can take a discount code.", tour.about)
        assertEquals(2, tour.noteCount)
    }

    /**
     * Keys are written `placeOrder(Order,String)`; a person writing the file by hand types `placeOrder(Order, String)`, as
     * the tab shows it. Found in the demo repo's hand-written file: spaces in a key don't matter.
     */
    @Test
    fun aHandWrittenKeyWithSpacesFindsItsStep() {
        val written = member("shop.order.OrderService", "placeOrder(Order,String)", ChangeKind.SIGNATURE_CHANGED)
        val flows = FlowMap(emptyList(), listOf(ReadingItem(written, servicePath, ReadingSection.FLOW, "POST /orders", null)), Effort.score(1, 0, 1, 1))
        val note = TourNote(servicePath, "shop.order.OrderService#placeOrder(Order, String)", "OrderService.placeOrder(Order, String)", "By hand")
        val tour = TourBuilder.build(map, flows, TourNotes("", listOf(note)))
        assertEquals("By hand", tour.steps.first().note?.text)
        assertEquals(emptyList<TourNote>(), tour.unmatched)
    }

    /** What Edit Note saves: the notes in step order, the edited one replaced (or removed when emptied), nothing else lost. */
    @Test
    fun editingANoteKeepsTheOthersInStepOrder() {
        val gone = TourNote("src/main/java/shop/Gone.java", "shop.Gone#x()", "Gone.x()", "kept")
        val config = TourNote("src/main/resources/application.yml", null, "src/main/resources/application.yml", "0 keeps today's behaviour.")
        val tour = TourBuilder.build(map, flows, TourNotes("Why", listOf(config, gone)))

        val added = tour.withNote(tour.steps[1], "  Discount before save.  ")
        assertEquals(
            TourNotes("Why", listOf(TourNote(servicePath, placeOrder.key, "OrderService.placeOrder(Order, String)", "Discount before save."), config, gone)),
            added,
        )
        assertEquals(TourNotes("Why", listOf(gone)), tour.withNote(tour.steps[5], "  "))
        assertEquals(TourNotes("New why", listOf(config, gone)), tour.withAbout(" New why "))
    }

    @Test
    fun theHeaderCountsStepsAndNotes() {
        val tour = TourBuilder.build(map, flows, TourNotes("", listOf(TourNote(servicePath, placeOrder.key, "x", "n"))))
        assertEquals("Tour of 7 steps · 1 note from the author", TourText.header(tour, null))
        assertEquals("Step 2 of 7 · 1 note from the author", TourText.header(tour, 1))
        assertEquals("Step 1 of 7 · no notes from the author", TourText.header(TourBuilder.build(map, flows, TourNotes()), 0))
        val lost = TourBuilder.build(map, flows, TourNotes("", listOf(TourNote(servicePath, "shop.X#y()", "X.y()", "n"))))
        assertEquals("Tour of 7 steps · no notes from the author · 1 note matches no step", TourText.header(lost, null))

        val empty = ChangeMap(BranchDiff("feature/empty", "master", "1a2b3c4", emptyList()), emptyList())
        val nothing = TourBuilder.build(empty, FlowMap(emptyList(), emptyList(), Effort.score(0, 0, 0, 0)), TourNotes())
        assertEquals("Nothing to tour: no changes compared with master", TourText.header(nothing, null))
    }

    /** Phase 4g-3: two whole-file steps with the same name and place (#18919's upgrade notes) are told apart. */
    @Test
    fun sameNameFileStepsAreToldApart() {
        val docs = listOf(review("docs/docs/en/guide/upgrade/incompatible.md"), review("docs/docs/zh/guide/upgrade/incompatible.md"))
        val tour = TourBuilder.build(
            ChangeMap(BranchDiff("pr-18919", "master", "b995cec", docs.map { it.file }), docs),
            FlowMap(emptyList(), emptyList(), Effort.score(0, 0, 0, 0)),
            TourNotes(),
        )
        assertEquals(
            listOf("incompatible.md  docs › en › upgrade", "incompatible.md  docs › zh › upgrade"),
            tour.steps.map(TourText::shortTitle),
        )
        assertEquals("2. incompatible.md  docs › zh › upgrade", TourText.card(tour, 1).first())
    }

    private fun member(classFqn: String, signature: String, kind: ChangeKind) = ChangedMember(
        MemberType.METHOD, classFqn, signature.substringBefore('('), signature, "$classFqn#$signature", kind, 10, 9,
    )

    private fun review(path: String, vararg members: ChangedMember, mechanical: Boolean = false) = FileReview(
        ChangedFile(path, null, FileChangeStatus.MODIFIED, 1, 1, false), members.toList(), mechanical,
        ImportanceGroups.classify(path, emptySet(), mechanical),
    )
}
