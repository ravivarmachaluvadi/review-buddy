package io.github.ravivarmachaluvadi.reviewbuddy.ui

import com.intellij.openapi.util.Disposer
import com.intellij.testFramework.PlatformTestUtil
import com.intellij.testFramework.fixtures.LightJavaCodeInsightFixtureTestCase
import com.intellij.util.ui.UIUtil
import io.github.ravivarmachaluvadi.reviewbuddy.graph.DemoShop
import io.github.ravivarmachaluvadi.reviewbuddy.graph.FlowBuilder
import io.github.ravivarmachaluvadi.reviewbuddy.graph.SpringStubs
import java.awt.event.MouseEvent
import java.nio.file.Path
import javax.swing.JTree

/** Flows says "starts a transaction"; which annotation says so shows when the mouse is on the row, as in the diagrams (seen missing in the test IDE). */
class BoundaryTooltipTest : LightJavaCodeInsightFixtureTestCase() {

    override fun getProjectDescriptor() = SpringStubs.projectDescriptor

    private fun service(line: String) = """
        package shop;
        import org.springframework.transaction.annotation.*;
        import org.springframework.scheduling.annotation.*;
        public class Service {
          Mails mails; Log log; Audit audit;
          @Transactional public void place() { $line mails.send(); log.write(); audit.write(); }
        }
    """.trimIndent()

    fun testPointingAtAStepSaysWhy() {
        val same = mapOf(
            "shop/Service.java" to service("int now = 2;"),
            "shop/Api.java" to "package shop;\nimport org.springframework.web.bind.annotation.*;\n@RestController public class Api { Service service; @PostMapping(\"/orders\") public void create() { service.place(); } }",
            "shop/Mails.java" to "package shop;\nimport org.springframework.scheduling.annotation.*;\npublic class Mails { @Async public void send() { int a = 1; a++; } }",
            "shop/Audit.java" to "package shop;\nimport org.springframework.transaction.annotation.*;\npublic class Audit { @Transactional(propagation = Propagation.REQUIRES_NEW) public void write() { int a = 1; a++; } }",
            "shop/Log.java" to "package shop;\npublic class Log { public void write() { int a = 1; a++; } }",
        )
        val map = DemoShop.changeMap(myFixture, listOf(DemoShop.Changed("shop/Service.java", service("int before = 1;"), same.getValue("shop/Service.java"))), same - "shop/Service.java")
        val model = BranchReviewModel(project).also { Disposer.register(testRootDisposable, it) }
        val panel = FlowsPanel(project, model).also { Disposer.register(testRootDisposable, it) }
        model.showForTests(ReviewSnapshot.Ready(Path.of("C:/repo"), map, FlowBuilder(project).build(map)))
        PlatformTestUtil.dispatchAllInvocationEventsInIdeEventQueue()
        val tree = UIUtil.findComponentOfType(panel, JTree::class.java)!!
        PlatformTestUtil.expandAll(tree)
        tree.size = tree.preferredSize
        val tips = (0 until tree.rowCount).associate { row ->
            val at = tree.getRowBounds(row)
            tree.getPathForRow(row).lastPathComponent.toString().substringBefore(' ') to tree.getToolTipText(MouseEvent(tree, MouseEvent.MOUSE_MOVED, 0, 0, at.x + 3, at.y + 3, 0, false))
        }
        assertEquals(plainTooltip("starts a transaction: @Transactional on the method"), tips["Service.place()"])
        assertEquals("an unchanged step too", plainTooltip("in a transaction of its own: @Transactional(propagation = Propagation.REQUIRES_NEW) on the method"), tips["Audit.write"])
        assertNull("the row says it already, and no reason is known", tips.getValue("Mails.send"))
        assertTrue("$tips", "Log.write" in tips)
        assertNull("nothing changes on the way into it", tips["Log.write"])
    }
}
