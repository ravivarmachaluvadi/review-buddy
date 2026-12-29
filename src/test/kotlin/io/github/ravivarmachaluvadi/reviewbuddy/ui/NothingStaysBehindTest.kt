package io.github.ravivarmachaluvadi.reviewbuddy.ui

import com.intellij.openapi.components.service
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.Disposer
import com.intellij.openapi.wm.ToolWindow
import com.intellij.openapi.wm.ToolWindowManager
import com.intellij.testFramework.LeakHunter
import com.intellij.testFramework.PlatformTestUtil
import com.intellij.testFramework.fixtures.LightJavaCodeInsightFixtureTestCase
import com.intellij.toolWindow.ToolWindowHeadlessManagerImpl
import com.intellij.util.ui.UIUtil
import io.github.ravivarmachaluvadi.reviewbuddy.graph.DemoShop
import io.github.ravivarmachaluvadi.reviewbuddy.graph.FlowBuilder
import io.github.ravivarmachaluvadi.reviewbuddy.graph.SpringStubs
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import javax.swing.JComboBox
import javax.swing.JComponent

/**
 * Phase 7l: the tool window built and thrown away 20 times, in one project and with the project, each time in the middle of
 * its work. Then no tab, model or marker may still be held by anything: a listener, a timer, a task, a static field.
 */
class NothingStaysBehindTest : LightJavaCodeInsightFixtureTestCase() {

    override fun getProjectDescriptor() = SpringStubs.projectDescriptor

    override fun tearDown() {
        try {
            project.service<BranchReviewModel>().showForTests(ReviewSnapshot.Message("", "")) // light tests share one project
        } catch (e: Throwable) {
            addSuppressedException(e)
        } finally {
            super.tearDown()
        }
    }

    private fun snapshot(): ReviewSnapshot.Ready {
        val map = DemoShop.changeMap(myFixture, DemoShop.DEMO, DemoShop.DEMO_UNCHANGED)
        return ReviewSnapshot.Ready(Path.of("/demo"), map, FlowBuilder(project).build(map))
    }

    /** Builds all tabs as IntelliJ does, shows [ready] on them, and leaves them with a flow just picked and a method just drawn. */
    private fun useTabs(project: Project, ready: ReviewSnapshot.Ready): ToolWindow {
        val model = project.service<BranchReviewModel>()
        model.showForTests(ReviewSnapshot.Comparing)
        (ToolWindowManager.getInstance(project) as ToolWindowHeadlessManagerImpl).doRegisterToolWindow(ReviewBuddyToolWindowFactory.ID)
        val window = ToolWindowManager.getInstance(project).getToolWindow(ReviewBuddyToolWindowFactory.ID)!!
        ReviewBuddyToolWindowFactory().createToolWindowContent(project, window)
        project.service<ChangeMarkers>()
        model.showForTests(ready)
        val tabs = window.contentManager.contents.map { it.component }
        assertEquals(8, tabs.size)
        fun <T : JComponent> find(type: Class<T>): T = tabs.firstNotNullOf { UIUtil.findComponentOfType(it, type) }
        (find(DiagramPanel::class.java).pickers.first() as JComboBox<*>).selectedIndex = 1
        find(EntryPointsPanel::class.java).refresh()
        return window
    }

    /**
     * Follows every reference from IntelliJ's roots. The light project's own services stay as long as it does. A search that was cancelled
     * holds its tab until its end is dispatched, on a busy computer a moment later: so it looks again. What stays behind is still there then.
     */
    private fun assertNoneLeft(types: Set<Class<*>>) {
        val own = services.map { project.getServiceIfCreated(it) }
        val until = System.nanoTime() + TimeUnit.SECONDS.toNanos(20)
        while (true) {
            UIUtil.dispatchAllInvocationEvents()
            try {
                return LeakHunter.checkLeak(LeakHunter.allRoots(), Any::class.java) { found -> found.javaClass in types && own.none { it === found } }
            } catch (leak: AssertionError) {
                if (System.nanoTime() > until) throw leak
                Thread.sleep(200)
            }
        }
    }

    private val services = setOf(BranchReviewModel::class.java, ChangeMarkers::class.java, ProjectImports::class.java)

    private val tabs = setOf<Class<*>>(
        OverviewPanel::class.java, FlowsPanel::class.java, DiagramPanel::class.java, HintsPanel::class.java,
        WhatToTestPanel::class.java, TourPanel::class.java, FromHerePanel::class.java, EntryPointsPanel::class.java, ScopeBar::class.java,
        FlowLensBrowser::class.java, FlowLensHost::class.java,
    )

    fun testTheTabsOpenedAndClosedTwentyTimes() {
        val ready = snapshot()
        val method = myFixture.findClass("shop.order.OrderService").methods.first { it.name == "placeOrder" }
        repeat(20) {
            val window = useTabs(project, ready)
            FlowFromHereAction.draw(project, method)
            window.contentManager.removeAllContents(true)
            (ToolWindowManager.getInstance(project) as ToolWindowHeadlessManagerImpl).unregisterToolWindow(ReviewBuddyToolWindowFactory.ID)
        }
        assertNoneLeft(tabs)
    }

    fun testTheProjectOpenedAndClosedTwentyTimes() {
        val ready = snapshot()
        repeat(20) { round ->
            val folder = Files.createTempDirectory("stays-behind-$round")
            val parent = Disposer.newDisposable()
            try {
                useTabs(PlatformTestUtil.loadAndOpenProject(folder, parent), ready)
            } finally {
                Disposer.dispose(parent) // closes the project
                folder.toFile().deleteRecursively()
            }
        }
        assertNoneLeft(tabs + services)
    }
}
