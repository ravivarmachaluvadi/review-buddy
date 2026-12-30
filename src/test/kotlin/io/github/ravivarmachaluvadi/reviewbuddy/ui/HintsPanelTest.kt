package io.github.ravivarmachaluvadi.reviewbuddy.ui

import com.intellij.openapi.application.WriteAction
import com.intellij.openapi.components.service
import com.intellij.openapi.util.Disposer
import com.intellij.openapi.util.io.FileUtil
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.openapi.vfs.VfsUtil
import com.intellij.testFramework.PlatformTestUtil
import com.intellij.testFramework.TestActionEvent
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import io.github.ravivarmachaluvadi.reviewbuddy.changes.ChangeMap
import io.github.ravivarmachaluvadi.reviewbuddy.changes.FileReview
import io.github.ravivarmachaluvadi.reviewbuddy.changes.ImportanceGroups
import io.github.ravivarmachaluvadi.reviewbuddy.diff.BranchDiff
import io.github.ravivarmachaluvadi.reviewbuddy.diff.ChangedFile
import io.github.ravivarmachaluvadi.reviewbuddy.diff.FileChangeStatus
import io.github.ravivarmachaluvadi.reviewbuddy.hints.Hint
import io.github.ravivarmachaluvadi.reviewbuddy.hints.HintKind
import io.github.ravivarmachaluvadi.reviewbuddy.psi.ChangeKind
import io.github.ravivarmachaluvadi.reviewbuddy.psi.ChangedMember
import io.github.ravivarmachaluvadi.reviewbuddy.psi.MemberType
import io.github.ravivarmachaluvadi.reviewbuddy.review.ReviewState
import java.nio.file.Files
import java.nio.file.Path

/**
 * The Hints tab, the real panel in a headless IDE: it shows the hints of the model's snapshot and the guide found in the
 * repository, saves a guide tick per branch, and sends a double-clicked hint to its code.
 */
class HintsPanelTest : BasePlatformTestCase() {

    private lateinit var model: BranchReviewModel
    private lateinit var panel: HintsPanel
    private lateinit var root: Path
    private val opened = ArrayList<HintTarget>()
    private val asked = ArrayList<String>()

    private val servicePath = "src/main/java/shop/order/OrderService.java"
    private val placeOrder = ChangedMember(
        MemberType.METHOD, "shop.order.OrderService", "placeOrder", "placeOrder(Order, String)",
        "shop.order.OrderService#placeOrder(Order, String)", ChangeKind.SIGNATURE_CHANGED, 20, 18,
    )
    private val service = FileReview(
        ChangedFile(servicePath, null, FileChangeStatus.MODIFIED, 3, 1, false), listOf(placeOrder), false,
        ImportanceGroups.classify(servicePath, emptySet(), mechanical = false),
    )
    private val config = FileReview(
        ChangedFile("src/main/resources/application.yml", null, FileChangeStatus.MODIFIED, 2, 0, false), emptyList(), false,
        ImportanceGroups.classify("src/main/resources/application.yml", emptySet(), mechanical = false),
    )
    private val signatureHint = Hint(
        HintKind.PUBLIC_SIGNATURE, "OrderService.placeOrder(Order, String): parameters changed, was placeOrder(Order)", servicePath, 20, member = placeOrder,
    )
    private val configHint = Hint(HintKind.CONFIG_KEY, "application.yml: new key discount.max-percent", "src/main/resources/application.yml", 5)

    override fun setUp() {
        super.setUp()
        project.service<ReviewState>().loadState(ReviewState.Data()) // light tests share one project
        root = FileUtil.createTempDirectory("review-buddy-guide", null, true).toPath()
        Files.writeString(root.resolve("REVIEW_GUIDE.md"), "# Review guide\n\n## Every change\n- The pull request says why\n- New behaviour has a test\n")
        model = BranchReviewModel(project)
        Disposer.register(testRootDisposable, model)
        panel = HintsPanel(project, model, ask = { asked += it }) { _, target -> opened += target }
        Disposer.register(testRootDisposable, panel)
    }

    private fun ready(branch: String = "feature/order-discount", hints: List<Hint>? = listOf(signatureHint, configHint), error: String? = null) =
        ReviewSnapshot.Ready(
            root,
            ChangeMap(BranchDiff(branch, "master", "1a2b3c4d", listOf(service.file, config.file)), listOf(service, config)),
            flows = null,
            hints = hints,
            hintError = error,
        )

    fun testShowsTheHintsAndTheRepositorysGuide() {
        panel.show(ready())
        assertEquals("2 risk hints · checklist 0 of 2 ticked", panel.title)
        assertEquals(
            """
            Public signature changed · 1
              Why it matters: ${HintKind.PUBLIC_SIGNATURE.why}
              ${signatureHint.text} · OrderService.java:21
            New config key · 1
              Why it matters: ${HintKind.CONFIG_KEY.why}
              application.yml: new key discount.max-percent · application.yml:6
            Review guide · REVIEW_GUIDE.md · 2 to tick
              Every change
                [ ] The pull request says why
                [ ] New behaviour has a test
            """.trimIndent(),
            panel.lines().joinToString("\n"),
        )
    }

    fun testEachStateOfTheComparisonIsShown() {
        panel.show(ReviewSnapshot.Comparing)
        assertEquals("Comparing with the base branch…", panel.title)
        panel.show(ReviewSnapshot.Message("This project is not a git repository", "Check out a feature branch"))
        assertEquals("This project is not a git repository", panel.title)
        assertEquals(emptyList<String>(), panel.lines())
        panel.show(ready(hints = null))
        assertEquals("Finding the risk hints… · checklist 0 of 2 ticked", panel.title)
        panel.show(ready(hints = null, error = "IllegalStateException: boom"))
        assertEquals("Couldn't find the risk hints · IllegalStateException: boom", panel.lines().first())
    }

    fun testATickedGuideItemIsSavedForThisBranchOnly() {
        val key = "Every change › New behaviour has a test"
        panel.show(ready())
        panel.setTicked(key, true)
        assertTrue(project.service<ReviewState>().isGuideTicked("feature/order-discount", key))
        assertEquals("2 risk hints · checklist 1 of 2 ticked", panel.title)
        assertTrue(panel.lines().contains("    [x] New behaviour has a test"))

        panel.show(ready(branch = "feature/other"))
        assertEquals("2 risk hints · checklist 0 of 2 ticked", panel.title)
        assertTrue(panel.lines().contains("    [ ] New behaviour has a test"))

        panel.show(ready()) // back on the first branch, e.g. after a refresh: still ticked
        assertEquals("2 risk hints · checklist 1 of 2 ticked", panel.title)

        panel.setTicked(key, false)
        assertFalse(project.service<ReviewState>().isGuideTicked("feature/order-discount", key))
        assertEquals("2 risk hints · checklist 0 of 2 ticked", panel.title)
    }

    fun testDoubleClickingAHintOpensItsCode() {
        panel.show(ready())
        val hintRows = rows(panel.rows).filter { it.hint != null }
        hintRows.forEach(panel::activate)
        assertEquals(listOf(HintTarget.Member(service, placeOrder), HintTarget.Line(root.resolve("src/main/resources/application.yml"), 5)), opened)

        opened.clear()
        rows(panel.rows).filter { it.hint == null }.forEach(panel::activate) // groups, "why" lines, guide rows
        assertEquals(emptyList<HintTarget>(), opened)
    }

    /** Edit the guide and save it: the checklist follows without a refresh; ticks on unchanged items stay. */
    /** An underscore in a menu's text is taken for the key to press, and left out: `t_order` would read "torder". */
    fun testARightClickOnAMigrationAsksWhoUsesItsTables() {
        val path = "src/main/resources/db/migration/V2__more.sql"
        val migration = Hint(HintKind.MIGRATION, "V2__more.sql added", path, null, tables = listOf("t_order", "carts"))
        panel.show(ready(hints = listOf(migration, configHint)))
        fun menu(hint: Hint?) = panel.menu(rows(panel.rows).first { it.hint == hint })
        assertEquals(listOf("Open in Editor", "Show Diff Against Base", "Who Uses t_order", "Who Uses carts"), menu(migration).map { it.templatePresentation.text })
        assertEquals("no table: only what the toolbar has", listOf("Open in Editor", "Show Diff Against Base"), menu(configHint).map { it.templatePresentation.text })
        assertEquals("a heading has no menu", emptyList<Any>(), menu(null))
        menu(migration).last().actionPerformed(TestActionEvent.createTestEvent())
        assertEquals(listOf("carts"), asked)
    }

    fun testSavingTheGuideShowsItsNewItems() {
        panel.show(ready())
        panel.setTicked("Every change › The pull request says why", true)
        val file = LocalFileSystem.getInstance().refreshAndFindFileByNioFile(root.resolve("REVIEW_GUIDE.md"))!!
        WriteAction.runAndWait<Throwable> {
            VfsUtil.saveText(file, "## Every change\n- The pull request says why\n- Logs carry the order id\n")
        }
        PlatformTestUtil.dispatchAllEventsInIdeEventQueue()
        assertEquals(
            listOf("Review guide · REVIEW_GUIDE.md · 2 to tick", "  Every change", "    [x] The pull request says why", "    [ ] Logs carry the order id"),
            panel.lines().dropWhile { !it.startsWith("Review guide") },
        )
        assertEquals("2 risk hints · checklist 1 of 2 ticked", panel.title)
    }

    private fun rows(rows: List<HintsRow>): List<HintsRow> = rows.flatMap { listOf(it) + rows(it.children) }
}
