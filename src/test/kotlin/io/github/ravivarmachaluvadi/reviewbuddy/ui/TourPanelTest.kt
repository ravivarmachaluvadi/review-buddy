package io.github.ravivarmachaluvadi.reviewbuddy.ui

import com.intellij.openapi.util.Disposer
import com.intellij.openapi.util.io.FileUtil
import com.intellij.testFramework.fixtures.BasePlatformTestCase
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
import io.github.ravivarmachaluvadi.reviewbuddy.tour.TourFileAtHead
import io.github.ravivarmachaluvadi.reviewbuddy.tour.TourFiles
import io.github.ravivarmachaluvadi.reviewbuddy.tour.TourNote
import io.github.ravivarmachaluvadi.reviewbuddy.tour.TourNotes
import java.nio.file.Files
import java.nio.file.Path

/**
 * The Tour tab, the real panel in a headless IDE: Next and Previous walk the reading order and open each step's diff, the
 * author's notes show on their steps, and Edit Note writes the tour file, flagged until it is committed.
 */
class TourPanelTest : BasePlatformTestCase() {

    private lateinit var model: BranchReviewModel
    private lateinit var panel: TourPanel
    private lateinit var root: Path
    private val opened = ArrayList<String>()
    private var answer: String? = null
    private val asked = ArrayList<String>()

    private val tourPath = ".reviewbuddy/tours/feature/order-discount.json"
    private val controllerPath = "src/main/java/shop/order/OrderController.java"
    private val servicePath = "src/main/java/shop/order/OrderService.java"
    private val create = member("shop.order.OrderController", "create(Order)", ChangeKind.MODIFIED)
    private val placeOrder = member("shop.order.OrderService", "placeOrder(Order, String)", ChangeKind.SIGNATURE_CHANGED)
    private val files = listOf(review(controllerPath, create), review(servicePath, placeOrder), review("src/main/resources/application.yml"))
    private val flows = FlowMap(
        emptyList(),
        listOf(
            ReadingItem(create, controllerPath, ReadingSection.FLOW, "POST /orders", null),
            ReadingItem(placeOrder, servicePath, ReadingSection.FLOW, "POST /orders", null),
        ),
        Effort.score(2, 0, 1, 1),
    )
    private val committedNotes = TourNotes(
        "Orders can take a discount code.",
        listOf(TourNote(servicePath, placeOrder.key, "OrderService.placeOrder(Order, String)", "Discount before save.")),
    )

    override fun setUp() {
        super.setUp()
        root = FileUtil.createTempDirectory("review-buddy-tour", null, true).toPath()
        model = BranchReviewModel(project)
        Disposer.register(testRootDisposable, model)
        panel = TourPanel(project, model, go = { _, step, _ -> opened += step.key }, ask = { title, initial ->
            asked += "$title: $initial"
            answer
        })
        Disposer.register(testRootDisposable, panel)
    }

    private fun ready(flows: FlowMap? = this.flows, tour: TourFileAtHead? = null, flowError: String? = null) = ReviewSnapshot.Ready(
        root,
        ChangeMap(BranchDiff("feature/order-discount", "master", "1a2b3c4d", files.map { it.file }), files),
        flows,
        flowError = flowError,
        tour = tour,
    )

    /** The author's notes, committed on the branch and checked out with it. */
    private fun committed(): ReviewSnapshot.Ready {
        val text = TourFiles.write(committedNotes)
        writeOnDisk(text)
        return ready(tour = TourFileAtHead(tourPath, text))
    }

    fun testBeforeStartingItShowsTheBranchNoteAndEveryStep() {
        panel.show(committed())
        assertEquals(
            listOf(
                "Tour of 3 steps · 0 reviewed · 1 note from the author",
                "About this branch: Orders can take a discount code.",
                "Press Next to start, or double-click a step.",
                "  [ ] 1. OrderController.create(Order) · Modified · POST /orders",
                "  [ ] 2. OrderService.placeOrder(Order, String) · Signature changed · POST /orders · note",
                "  [ ] 3. src/main/resources/application.yml · Modified · Other files: Config & migrations",
            ),
            panel.lines(),
        )
        assertNull(panel.banner)
        assertEquals("nothing opens until the reviewer starts", emptyList<String>(), opened)
    }

    fun testNextAndPreviousWalkTheStepsOpeningEachDiff() {
        panel.show(committed())
        assertTrue(panel.canGoNext)
        assertFalse(panel.canGoBack)

        panel.next()
        assertEquals("Step 1 of 3 · 0 reviewed · 1 note from the author", panel.title)
        assertEquals(listOf("1. OrderController.create(Order)", "Modified · POST /orders", "No note from the author on this step."), panel.card)
        assertFalse("step 1 has nothing before it", panel.canGoBack)

        panel.next()
        assertEquals(listOf("2. OrderService.placeOrder(Order, String)", "Signature changed · POST /orders", "Author's note: Discount before save."), panel.card)
        assertTrue(panel.lines().contains("> [ ] 2. OrderService.placeOrder(Order, String) · Signature changed · POST /orders · note"))

        panel.next()
        assertEquals("Step 3 of 3 · 0 reviewed · 1 note from the author", panel.title)
        assertEquals("a whole file by its short path; the list's text keeps the full one", "3. application.yml  resources", panel.card.first())
        assertFalse("the last step", panel.canGoNext)
        panel.next() // does nothing past the end

        panel.previous()
        assertEquals("the index of step 2", 1, panel.current)
        assertTrue(panel.canGoBack)
        assertEquals(listOf(create.key, placeOrder.key, "file:src/main/resources/application.yml", placeOrder.key), opened)
    }

    /** Phase 4g-3: the list draws two same-name files' steps with the folder that tells them apart. */
    fun testSameNameFileStepsAreDrawnApart() {
        val docs = listOf(review("docs/docs/en/guide/upgrade/incompatible.md"), review("docs/docs/zh/guide/upgrade/incompatible.md"))
        panel.show(
            ReviewSnapshot.Ready(
                root,
                ChangeMap(BranchDiff("pr-18919", "master", "b995cec4", docs.map { it.file }), docs),
                FlowMap(emptyList(), emptyList(), Effort.score(0, 0, 0, 0)),
            ),
        )
        assertEquals(
            listOf(
                "1. incompatible.md  docs › en › upgrade  Modified · Other files: Docs & other",
                "2. incompatible.md  docs › zh › upgrade  Modified · Other files: Docs & other",
            ),
            panel.drawnRows().map { it.text },
        )
    }

    /**
     * Only the current step is drawn selected. In runIde on #18919, once Next selected step 1, every row of the list was
     * painted in the selection colour: each row's panel took its colour from the text inside it, and the text, when not
     * selected, has no colour of its own and reports its parent's, which was the panel, still holding the selection colour.
     */
    fun testOnlyTheSelectedStepIsDrawnSelected() {
        panel.show(committed())
        val (normal, selection) = panel.listColors
        assertFalse("the test needs two different colours", normal == selection)

        assertEquals(selection, panel.rowBackground(0, selected = true))
        assertEquals("the row drawn after the selected one", normal, panel.rowBackground(1, selected = false))
        assertEquals(normal, panel.rowBackground(2, selected = false))
    }

    fun testClickingAStepShowsItAndADoubleClickOpensIt() {
        panel.show(committed())
        panel.select(1)
        assertEquals(1, panel.current)
        assertEquals("Author's note: Discount before save.", panel.card.last())
        assertEquals("a click only shows the step", emptyList<String>(), opened)

        panel.activate(0)
        assertEquals(0, panel.current)
        assertEquals(listOf(create.key), opened)
    }

    /** The author adds a note: it is written to the branch's tour file, shows at once, and is flagged until committed. */
    fun testEditNoteWritesTheTourFileAndFlagsItUntilCommitted() {
        panel.show(ready())
        assertEquals("Tour of 3 steps · 0 reviewed · no notes from the author", panel.title)
        panel.next()
        panel.next()

        answer = null // Cancel
        panel.editNote()
        assertFalse(Files.exists(root.resolve(tourPath)))

        answer = "Logs the order id."
        panel.editNote()
        assertEquals(listOf("Note on step 2: ", "Note on step 2: "), asked)
        val expected = TourNotes("", listOf(TourNote(servicePath, placeOrder.key, "OrderService.placeOrder(Order, String)", "Logs the order id.")))
        assertEquals(TourFiles.write(expected), Files.readString(root.resolve(tourPath)))
        assertEquals("Author's note: Logs the order id.", panel.card.last())
        assertEquals(
            "Not committed yet: the reviewer sees the notes in the branch's last commit until you commit $tourPath",
            panel.banner,
        )

        answer = "Why this branch exists."
        panel.editAbout()
        assertTrue(panel.lines().contains("About this branch: Why this branch exists."))
        val text = Files.readString(root.resolve(tourPath))

        // The author commits; the refresh brings the committed text and the flag goes. The tour stays on its step
        panel.show(ready(tour = TourFileAtHead(tourPath, text)))
        assertNull(panel.banner)
        assertEquals("still on step 2", 1, panel.current)

        // Editing an existing note starts from its text
        asked.clear()
        answer = "Logs the order id and the code."
        panel.editNote()
        assertEquals(listOf("Note on step 2: Logs the order id."), asked)
    }

    fun testABrokenTourFileSaysWhyTheStepsStillShowAndNothingIsOverwritten() {
        writeOnDisk("{ \"notes\": [ oops")
        panel.show(ready(tour = TourFileAtHead(tourPath, null)))
        assertTrue(panel.banner, panel.banner!!.startsWith("Couldn't read $tourPath: "))
        assertEquals("Tour of 3 steps · 0 reviewed · no notes from the author", panel.title)

        panel.next()
        answer = "lost?"
        panel.editNote()
        panel.editAbout()
        assertEquals("not asked: saving would replace the file", emptyList<String>(), asked)
        assertEquals("{ \"notes\": [ oops", Files.readString(root.resolve(tourPath)))
    }

    /** A name wider than the tool window was cut off at its edge, without a "…" (seen on a Mac, phase 8). */
    fun testInANarrowWindowTheStepsWholeNameShows() {
        val long = member("shop.ProjectApplicationService", "getPlatformServiceIntegrationWithSyncOrDemand(String, boolean)", ChangeKind.ADDED)
        panel.show(ready(FlowMap(emptyList(), listOf(ReadingItem(long, servicePath, ReadingSection.FLOW, "POST /sync", null)), Effort.score(1, 0, 0, 0))))
        panel.next()
        val title = "1. ProjectApplicationService.getPlatformServiceIntegrationWithSyncOrDemand(String, boolean)"
        WholeText.withEachKindOfMetrics { WholeText.assertShown(panel, title, *(150..900 step 25).toList().toIntArray(), 300, 150) }
        assertEquals("a wide window needs one line", listOf(title), WholeText.assertShown(panel, title, 2000))
        // As wide as the method's name alone, in whatever font this computer has
        val name = "getPlatformServiceIntegrationWithSyncOrDemand"
        val text = WholeText.find(panel, title)
        val width = text.widthOf(name) + 2000 - text.width
        assertEquals("a new line starts after the class and before the brackets", listOf("1. ProjectApplicationService.", name, "(String, boolean)"), WholeText.assertShown(panel, title, width))
    }

    fun testInANarrowWindowTheWholePathOfTheTourFileShows() {
        panel.show(ready())
        panel.next()
        answer = "Logs the order id."
        panel.editNote()
        WholeText.withEachKindOfMetrics { WholeText.assertShown(panel, panel.banner!!, 150, 300, 900, 300) }
    }

    fun testEachStateOfTheComparisonIsShown() {
        panel.show(ReviewSnapshot.Comparing)
        assertEquals("Comparing with the base branch…", panel.title)
        panel.show(ready(flows = null))
        assertEquals("Finding the reading order…", panel.title)
        panel.show(ready(flows = null, flowError = "Couldn't find the flows: boom"))
        assertEquals("Couldn't find the flows: boom", panel.title)
        panel.show(ReviewSnapshot.Message("This project is not a git repository", "Check out a feature branch"))
        assertEquals("This project is not a git repository", panel.title)
        assertEquals(listOf("This project is not a git repository"), panel.lines())
        assertFalse(panel.canGoNext)
        panel.next()
        assertEquals(emptyList<String>(), opened)
    }

    private fun writeOnDisk(text: String) {
        val file = root.resolve(tourPath)
        Files.createDirectories(file.parent)
        Files.writeString(file, text)
    }

    private fun member(classFqn: String, signature: String, kind: ChangeKind) = ChangedMember(
        MemberType.METHOD, classFqn, signature.substringBefore('('), signature, "$classFqn#$signature", kind, 10, 9,
    )

    private fun review(path: String, vararg members: ChangedMember) = FileReview(
        ChangedFile(path, null, FileChangeStatus.MODIFIED, 1, 1, false), members.toList(), false,
        ImportanceGroups.classify(path, emptySet(), mechanical = false),
    )
}
