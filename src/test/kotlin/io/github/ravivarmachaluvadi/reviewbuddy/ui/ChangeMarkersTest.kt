package io.github.ravivarmachaluvadi.reviewbuddy.ui

import com.intellij.openapi.components.service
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
import io.github.ravivarmachaluvadi.reviewbuddy.hints.CallerCount
import io.github.ravivarmachaluvadi.reviewbuddy.psi.ChangeKind
import io.github.ravivarmachaluvadi.reviewbuddy.psi.ChangedMember
import io.github.ravivarmachaluvadi.reviewbuddy.psi.MemberType
import java.nio.file.Path

/**
 * The editor's markers follow the project's one comparison: they appear when the change map is ready, stay while a new
 * comparison runs (no blinking after each commit), and go when there is nothing to compare. Open editors are redrawn
 * only when a marker actually changed: a refresh publishes up to five snapshots, most of which change nothing here.
 */
class ChangeMarkersTest : BasePlatformTestCase() {

    private lateinit var model: BranchReviewModel
    private lateinit var markers: ChangeMarkers
    private var redraws = 0
    private lateinit var realRedraw: () -> Unit

    private val path = "src/main/java/shop/OrderService.java"
    private val place = ChangedMember(MemberType.METHOD, "shop.OrderService", "place", "place(String)", "shop.OrderService#place(String)", ChangeKind.MODIFIED, 3, 3)
    private val review = FileReview(ChangedFile(path, null, FileChangeStatus.MODIFIED, 1, 1, false), listOf(place), false, ImportanceGroups.classify(path, emptySet(), false))
    private val ready = ReviewSnapshot.Ready(
        Path.of("/work/shop"),
        ChangeMap(BranchDiff("feature/x", "master", "1a2b3c4d", listOf(review.file)), listOf(review)),
        flows = null,
    )
    private val flows = FlowMap(emptyList(), listOf(ReadingItem(place, path, ReadingSection.NO_FLOW, null, "may be called dynamically (no entry point found)")), Effort.score(1, 0, 0, 0))

    override fun setUp() {
        super.setUp()
        model = project.service<BranchReviewModel>()
        markers = project.service<ChangeMarkers>()
        model.showForTests(ReviewSnapshot.Message("reset", "")) // light tests share one project
        realRedraw = markers.redraw
        markers.redraw = { redraws++ }
        redraws = 0
    }

    override fun tearDown() {
        try {
            model.showForTests(ReviewSnapshot.Message("reset", ""))
            markers.redraw = realRedraw
        } finally {
            super.tearDown()
        }
    }

    private fun text(): String? = markers.current?.second?.find(path, place.key)?.text

    fun testMarkersFollowTheComparisonAndRedrawOnlyWhenTheyChange() {
        assertNull("nothing compared yet", markers.current)

        model.showForTests(ready)
        assertEquals("Modified · counting callers… · finding flows…", text())
        assertSame("the click opens the diff of the comparison the marker came from", ready, markers.current?.first)
        assertEquals(1, redraws)

        model.showForTests(ready.copy(hints = emptyList()))
        assertEquals("the hints change nothing in the gutter", 1, redraws)

        model.showForTests(ready.copy(flows = flows, callers = mapOf(place.key to CallerCount(2, 0))))
        assertEquals("Modified · 2 callers · on no flow: may be called dynamically (no entry point found)", text())
        assertEquals(2, redraws)

        model.showForTests(ReviewSnapshot.Comparing)
        assertEquals("kept while comparing again", "Modified · 2 callers · on no flow: may be called dynamically (no entry point found)", text())
        assertEquals(2, redraws)

        model.showForTests(ReviewSnapshot.Message("This project is not a git repository", ""))
        assertNull(markers.current)
        assertEquals(3, redraws)
    }
}
