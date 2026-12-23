package io.github.ravivarmachaluvadi.reviewbuddy.ui

import com.intellij.openapi.components.service
import com.intellij.openapi.util.Disposer
import com.intellij.openapi.util.io.FileUtil
import com.intellij.testFramework.PlatformTestUtil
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
import io.github.ravivarmachaluvadi.reviewbuddy.review.ReviewState
import java.nio.file.Files
import java.nio.file.Path

/**
 * The Reviewed ticks are one set for the whole tool window: the Flows tab and the Tour show the same ticks, either can
 * set one, and the Tour's "Reviewed, Next" ticks a step and goes on. Ticks of members that left the branch are dropped
 * when the branch is compared. The real panels, on one model, in a headless IDE.
 */
class ReviewTicksTest : BasePlatformTestCase() {

    private lateinit var model: BranchReviewModel
    private lateinit var flowsPanel: FlowsPanel
    private lateinit var tourPanel: TourPanel
    private lateinit var root: Path
    private val opened = ArrayList<String>()

    private val branch = "feature/order-discount"
    private val controllerPath = "src/main/java/shop/order/OrderController.java"
    private val servicePath = "src/main/java/shop/order/OrderService.java"
    private val ymlPath = "src/main/resources/application.yml"
    private val create = member("shop.order.OrderController", "create(Order)")
    private val placeOrder = member("shop.order.OrderService", "placeOrder(Order, String)")
    private val files = listOf(review(controllerPath, create), review(servicePath, placeOrder), review(ymlPath))
    private val flows = FlowMap(
        emptyList(),
        listOf(
            ReadingItem(create, controllerPath, ReadingSection.NO_FLOW, null, null),
            ReadingItem(placeOrder, servicePath, ReadingSection.NO_FLOW, null, null),
        ),
        Effort.score(2, 0, 1, 1),
    )

    private val reviews get() = project.service<ReviewState>()

    override fun setUp() {
        super.setUp()
        reviews.loadState(ReviewState.Data()) // light tests share one project, and with it the saved ticks
        root = FileUtil.createTempDirectory("review-buddy-ticks", null, true).toPath()
        Files.createDirectories(root.resolve(ymlPath).parent)
        Files.writeString(root.resolve(ymlPath), "server:\n  port: 8080\n")
        model = BranchReviewModel(project)
        Disposer.register(testRootDisposable, model)
        flowsPanel = FlowsPanel(project, model)
        Disposer.register(testRootDisposable, flowsPanel)
        tourPanel = TourPanel(project, model, go = { _, step, _ -> opened += step.key }, ask = { _, _ -> null })
        Disposer.register(testRootDisposable, tourPanel)
        tourPanel.skipReviewed = false // remembered per project
    }

    private fun ready(flows: FlowMap? = this.flows) =
        ReviewSnapshot.Ready(root, ChangeMap(BranchDiff(branch, "master", "1a2b3c4d", files.map { it.file }), files), flows)

    private fun compared(flows: FlowMap? = this.flows) {
        model.showForTests(ready(flows))
        settle()
    }

    fun testATickSetInTheTourShowsInFlowsAndTheOtherWay() {
        compared()
        assertEquals("0 of 2 reviewed", flowsPanel.progress)

        tourPanel.toggleReviewed(1)
        settle()
        assertTrue("Flows shows the Tour's tick", flowsPanel.isTicked(placeOrder.key))
        assertFalse(flowsPanel.isTicked(create.key))
        assertEquals("1 of 2 reviewed", flowsPanel.progress)
        assertTrue(tourPanel.lines().joinToString("\n"), "  [x] 2. OrderService.placeOrder(Order, String) · Modified · Not on any flow" in tourPanel.lines())
        assertEquals("Tour of 3 steps · 1 reviewed · no notes from the author", tourPanel.title)

        flowsPanel.setTicked(placeOrder.key, false)
        flowsPanel.setTicked(create.key, true)
        settle()
        assertEquals(
            listOf(
                "  [x] 1. OrderController.create(Order) · Modified · Not on any flow",
                "  [ ] 2. OrderService.placeOrder(Order, String) · Modified · Not on any flow",
            ),
            tourPanel.lines().filter { "OrderController" in it || "OrderService" in it },
        )
        assertEquals("1 of 2 reviewed", flowsPanel.progress)
    }

    /** A file with no member to stop at (here a config file) is a step of its own, and can be ticked too. */
    fun testAWholeFileStepCanBeTicked() {
        compared()
        tourPanel.toggleReviewed(2)
        settle()
        assertTrue(tourPanel.lines().any { it.startsWith("  [x] 3. $ymlPath") })
        val tick = reviews.state.ticks.single()
        assertEquals("file:$ymlPath", tick.key)
        assertFalse("fingerprinted from the file on disk", tick.fingerprint == "absent")

        tourPanel.toggleReviewed(2)
        settle()
        assertEquals(emptyList<Any>(), reviews.state.ticks)
    }

    fun testReviewedNextTicksTheStepAndOpensTheNext() {
        compared()
        tourPanel.next()
        tourPanel.reviewedNext()
        settle()
        assertEquals("on step 2", 1, tourPanel.current)
        assertTrue(flowsPanel.isTicked(create.key))
        assertEquals(listOf(create.key, placeOrder.key), opened)

        tourPanel.reviewedNext()
        tourPanel.reviewedNext() // the last step: ticks it, nothing after it to open
        settle()
        assertEquals(2, tourPanel.current)
        assertEquals("Step 3 of 3 · 3 reviewed · no notes from the author", tourPanel.title)
        assertEquals(listOf(create.key, placeOrder.key, "file:$ymlPath"), opened)
    }

    fun testSkipReviewedJumpsOverTickedSteps() {
        compared()
        tourPanel.toggleReviewed(1)
        settle()
        tourPanel.skipReviewed = true
        tourPanel.next()
        assertEquals(0, tourPanel.current)
        tourPanel.next()
        assertEquals("step 2 is ticked, so Next goes to step 3", 2, tourPanel.current)
        assertFalse(tourPanel.canGoNext)

        tourPanel.previous()
        assertEquals("Previous doesn't skip", 1, tourPanel.current)
        tourPanel.skipReviewed = false
        assertTrue(tourPanel.canGoNext)
    }

    /** The branch was compared again: a tick on a member that's no longer changed goes; other branches keep theirs. */
    fun testTicksOfMembersThatLeftTheBranchAreDroppedWhenTheFlowsArrive() {
        reviews.tick(branch, "shop.order.OrderService#cancel(Order)", "absent")
        reviews.tick(branch, placeOrder.key, "absent")
        reviews.tick("feature/other", "shop.order.OrderService#cancel(Order)", "absent")

        compared(flows = null)
        assertEquals("not before the flows say what is on the branch", 3, reviews.state.ticks.size)

        compared()
        assertEquals(
            listOf("$branch ${placeOrder.key}", "feature/other shop.order.OrderService#cancel(Order)"),
            reviews.state.ticks.map { "${it.branch} ${it.key}" }.sorted(),
        )
        assertTrue(flowsPanel.isTicked(placeOrder.key))
    }

    /** Waits for the fingerprints being taken in the background and the UI updates that follow. */
    private fun settle() {
        PlatformTestUtil.waitWithEventsDispatching("the ticks never settled", { !model.ticks.isBusy }, 10)
        PlatformTestUtil.dispatchAllInvocationEventsInIdeEventQueue()
    }

    private fun member(classFqn: String, signature: String) = ChangedMember(
        MemberType.METHOD, classFqn, signature.substringBefore('('), signature, "$classFqn#$signature", ChangeKind.MODIFIED, 10, 9,
    )

    private fun review(path: String, vararg members: ChangedMember) = FileReview(
        ChangedFile(path, null, FileChangeStatus.MODIFIED, 1, 1, false), members.toList(), false,
        ImportanceGroups.classify(path, emptySet(), mechanical = false),
    )
}
