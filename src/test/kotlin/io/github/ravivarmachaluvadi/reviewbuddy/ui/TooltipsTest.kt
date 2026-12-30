package io.github.ravivarmachaluvadi.reviewbuddy.ui

import com.intellij.ide.IdeTooltipManager
import com.intellij.openapi.util.Disposer
import com.intellij.openapi.util.io.FileUtil
import com.intellij.testFramework.PlatformTestUtil
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import com.intellij.ui.HintHint
import com.intellij.util.ui.UIUtil
import com.sun.net.httpserver.HttpServer
import io.github.ravivarmachaluvadi.reviewbuddy.changes.ChangeMap
import io.github.ravivarmachaluvadi.reviewbuddy.changes.FileReview
import io.github.ravivarmachaluvadi.reviewbuddy.changes.ImportanceGroups
import io.github.ravivarmachaluvadi.reviewbuddy.diff.BranchDiff
import io.github.ravivarmachaluvadi.reviewbuddy.diff.ChangedFile
import io.github.ravivarmachaluvadi.reviewbuddy.diff.BranchCommit
import io.github.ravivarmachaluvadi.reviewbuddy.diff.FileChangeStatus
import io.github.ravivarmachaluvadi.reviewbuddy.graph.Effort
import io.github.ravivarmachaluvadi.reviewbuddy.graph.FlowMap
import io.github.ravivarmachaluvadi.reviewbuddy.graph.MethodNode
import io.github.ravivarmachaluvadi.reviewbuddy.graph.ReadingItem
import io.github.ravivarmachaluvadi.reviewbuddy.graph.ReadingSection
import io.github.ravivarmachaluvadi.reviewbuddy.hints.Hint
import io.github.ravivarmachaluvadi.reviewbuddy.hints.HintKind
import io.github.ravivarmachaluvadi.reviewbuddy.psi.ChangeKind
import io.github.ravivarmachaluvadi.reviewbuddy.psi.ChangedMember
import io.github.ravivarmachaluvadi.reviewbuddy.psi.MemberType
import io.github.ravivarmachaluvadi.reviewbuddy.testing.MethodTests
import io.github.ravivarmachaluvadi.reviewbuddy.testing.TestMap
import io.github.ravivarmachaluvadi.reviewbuddy.testing.TestPoint
import io.github.ravivarmachaluvadi.reviewbuddy.tour.TourFileAtHead
import io.github.ravivarmachaluvadi.reviewbuddy.tour.TourFiles
import io.github.ravivarmachaluvadi.reviewbuddy.tour.TourNote
import io.github.ravivarmachaluvadi.reviewbuddy.tour.TourNotes
import java.awt.image.BufferedImage
import java.net.InetAddress
import java.net.InetSocketAddress
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import javax.swing.JComponent
import javax.swing.JList
import javax.swing.JTable
import javax.swing.JTree

/**
 * IntelliJ draws every tooltip as HTML. Those of Review Buddy hold names, paths, notes and review guide points of a branch a
 * stranger may have written, and an `<img>` in one would fetch an address of the stranger's choice when the mouse rests on it.
 */
class TooltipsTest : BasePlatformTestCase() {

    /** What a server on this computer is asked for while IntelliJ draws [tooltip]. */
    private fun askedFor(tooltip: (server: String) -> String): List<String> {
        val asked = CopyOnWriteArrayList<String>()
        val server = HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0)
        server.createContext("/") { call -> asked += call.requestURI.path; call.sendResponseHeaders(404, -1); call.close() }
        server.start()
        try {
            val pane = IdeTooltipManager.initPane(tooltip("http://127.0.0.1:${server.address.port}"), HintHint(), null)
            pane.setSize(400, 200)
            val picture = BufferedImage(400, 200, BufferedImage.TYPE_INT_ARGB)
            val until = System.nanoTime() + 3_000_000_000
            while (asked.isEmpty() && System.nanoTime() < until) {
                pane.paint(picture.graphics)
                Thread.sleep(50)
            }
        } finally {
            server.stop(0)
        }
        return asked
    }

    /** Shows that the search below can find something. */
    fun testIntelliJFetchesAPictureNamedInATooltip() = assertEquals(listOf("/seen.png"), askedFor { "a note <img src=\"$it/seen.png\">" }.distinct())

    /** Every tooltip in [panel]: its parts' own, and those of each row of its trees, lists and tables. */
    private fun tooltips(panel: JComponent): List<String> {
        PlatformTestUtil.dispatchAllInvocationEventsInIdeEventQueue()
        val rows = UIUtil.findComponentsOfType(panel, JTree::class.java).flatMap { tree ->
            PlatformTestUtil.expandAll(tree)
            (0 until tree.rowCount).map { tree.cellRenderer.getTreeCellRendererComponent(tree, tree.getPathForRow(it).lastPathComponent, false, true, true, it, false) as JComponent }.map { it.toolTipText }
        } + UIUtil.findComponentsOfType(panel, JTable::class.java).flatMap { table ->
            (0 until table.rowCount).flatMap { row -> (0 until table.columnCount).map { (table.prepareRenderer(table.getCellRenderer(row, it), row, it) as JComponent).toolTipText } }
        } + UIUtil.findComponentsOfType(panel, JList::class.java).flatMap { list -> listRows(list) }
        return (rows + UIUtil.findComponentsOfType(panel, JComponent::class.java).map { it.toolTipText }).filterNotNull()
    }

    private fun <T> listRows(list: JList<T>): List<String?> =
        (0 until list.model.size).map { (list.cellRenderer.getListCellRendererComponent(list, list.model.getElementAt(it), it, false, false) as JComponent).toolTipText }

    /** Everything a stranger can write that ends up in a tooltip: paths, notes, hints, guide points, commit messages. */
    fun testNoTooltipHasATagThatCameFromTheBranch() {
        val evil = "<img src=\"http://evil.example/x.png\">"
        val root = FileUtil.createTempDirectory("review-buddy-tooltips", null, true).toPath()
        Files.writeString(root.resolve("REVIEW_GUIDE.md"), "# Guide\n\n## Every change $evil\n- Point $evil\n")
        val path = "src/main/java/$evil/A.java"
        val method = ChangedMember(MemberType.METHOD, "shop.A", "a", "a()", "shop.A#a()", ChangeKind.MODIFIED, 1, 1)
        val source = FileReview(ChangedFile(path, "old/$evil/A.java", FileChangeStatus.RENAMED, 1, 1, false), listOf(method), false, ImportanceGroups.classify(path, emptySet(), mechanical = false))
        val config = FileReview(ChangedFile("$evil/a.yml", null, FileChangeStatus.MODIFIED, 1, 1, false), emptyList(), false, ImportanceGroups.classify("a.yml", emptySet(), mechanical = false))
        val notes = TourFiles.write(TourNotes("About $evil", listOf(TourNote(path, method.key, "A.a()", "Note $evil"), TourNote("gone", "gone.B#b()", "B.b() $evil", "Lost $evil"))))
        val diff = BranchDiff("feature/$evil", "master", "1a2b3c4d", listOf(source.file, config.file), commits = listOf(BranchCommit("aaa1111", "Subject $evil")))
        val snapshot = ReviewSnapshot.Ready(
            root, ChangeMap(diff, listOf(source, config)),
            FlowMap(emptyList(), listOf(method, method.copy(key = "shop.A#b()")).map { ReadingItem(it, path, ReadingSection.NO_FLOW, null, "why $evil") }, Effort.score(1, 0, 0, 1)),
            hints = listOf(Hint(HintKind.CONFIG_KEY, "a hint $evil", path, 1, member = method)),
            tour = TourFileAtHead(".reviewbuddy/tours/feature/x.json", notes),
            tests = TestMap(mapOf(method.key to MethodTests(listOf(MethodNode("shop.ATest#t()", "ATest.$evil", null, null)), 1)), mapOf(method.key to listOf(TestPoint("branch `$evil`", 1)))),
        )
        val model = BranchReviewModel(project).also { Disposer.register(testRootDisposable, it) }
        val panels = listOf(OverviewPanel(project, model), FlowsPanel(project, model), HintsPanel(project, model) { _, _ -> }, WhatToTestPanel(project, model), TourPanel(project, model, go = { _, _, _ -> }, ask = { _, _ -> null }))
        panels.forEach { Disposer.register(testRootDisposable, it) }
        model.showForTests(snapshot)
        for (panel in panels) {
            val found = tooltips(panel)
            val name = panel.javaClass.simpleName
            assertTrue("$name: the text is there: $found", found.any { "evil.example" in it })
            assertEquals(name, emptyList<String>(), found.filter { "<img" in it })
        }
    }

    fun testAPlainTextIsShownAsWritten() {
        assertEquals("OrderService.placeOrder", plainTooltip("OrderService.placeOrder"))
        assertEquals("<html>find(List&lt;String&gt;) &amp; more</html>", plainTooltip("find(List<String>) & more"))
        assertNull(plainTooltip(null))
    }
}
