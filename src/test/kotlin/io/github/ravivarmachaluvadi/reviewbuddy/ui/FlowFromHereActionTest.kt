package io.github.ravivarmachaluvadi.reviewbuddy.ui

import com.intellij.openapi.actionSystem.ActionManager
import com.intellij.openapi.actionSystem.ActionStub
import com.intellij.openapi.actionSystem.AnAction
import com.intellij.openapi.actionSystem.DefaultActionGroup
import com.intellij.openapi.actionSystem.IdeActions
import com.intellij.testFramework.fixtures.LightJavaCodeInsightFixtureTestCase

/**
 * "Flow from here" in the editor's right-click menu: which method it draws from, and that the menu has it. Opening the
 * tool window on its tab needs a real IDE (the test IDE has no tool window content), so that part is checked in runIde.
 */
class FlowFromHereActionTest : LightJavaCodeInsightFixtureTestCase() {

    private fun methodAt(text: String, marker: String, shift: Int = 0): String? {
        val file = myFixture.configureByText("Shop.java", text.trimIndent())
        val offset = file.text.indexOf(marker)
        assertTrue("$marker not in the file", offset >= 0)
        return FlowFromHereAction.methodAt(file, offset + shift)?.let { "${it.containingClass?.name}.${it.name}" }
    }

    private val shop = """
        package shop;
        import java.util.List;
        public class Shop {
            private int count = 0;
            public void place(List<String> items) {
                items.forEach(item -> log(item));
                count++;
            }
            private void log(String text) {
                Runnable later = new Runnable() { public void run() { System.out.println(text); } };
            }
        }
    """

    fun testTheCaretAnywhereInAMethodDrawsFromThatMethod() {
        assertEquals("Shop.place", methodAt(shop, "place(List", shift = 2)) // on its name
        assertEquals("Shop.place", methodAt(shop, "count++")) // in its body
        assertEquals("Shop.place", methodAt(shop, "log(item)")) // in a lambda: the method around it
        assertEquals("Shop.log", methodAt(shop, "System.out")) // in an anonymous class: the method around it
    }

    fun testOutsideAMethodThereIsNothingToDrawFrom() {
        assertNull(methodAt(shop, "count = 0")) // a field
        assertNull(methodAt(shop, "public class Shop")) // the class line
        assertNull(methodAt(shop, "import java")) // the imports
    }

    fun testNotAJavaFile() {
        val file = myFixture.configureByText("notes.txt", "void place() { count++; }")
        assertNull(FlowFromHereAction.methodAt(file, file.text.indexOf("count")))
    }

    fun testTheActionIsRegistered() {
        val action = ActionManager.getInstance().getAction(FlowFromHereAction.ID)
        assertNotNull("plugin.xml must register ${FlowFromHereAction.ID}", action)
        assertTrue(action is FlowFromHereAction)
        assertEquals("Flow from here", action.templateText)
    }

    /**
     * Phase 6a: it was last in the editor's right-click menu, which is so long that its end was below the visible part.
     * Beside Find Usages it is in sight.
     */
    fun testTheEditorRightClickMenuHasItBesideFindUsages() {
        val manager = ActionManager.getInstance()
        // The menu may hold a stub until the action is first used, so compare ids, not objects
        fun ids(group: AnAction) = (group as DefaultActionGroup).childActionsOrStubs.map { (it as? ActionStub)?.id ?: manager.getId(it) }
        val menu = ids(manager.getAction(IdeActions.GROUP_EDITOR_POPUP))
        assertTrue("$menu", "EditorPopupMenu1" in menu)
        assertFalse("in the menu once: $menu", FlowFromHereAction.ID in menu)
        assertTrue("EditorPopupMenu1.FindRefactor" in ids(manager.getAction("EditorPopupMenu1")))
        val upper = ids(manager.getAction("EditorPopupMenu1.FindRefactor"))
        assertTrue("$upper", "FindUsages" in upper)
        assertEquals("$upper", upper.indexOf("FindUsages") + 1, upper.indexOf(FlowFromHereAction.ID))
        assertEquals("$upper", upper.indexOf("FindUsages") + 2, upper.indexOf("ReviewBuddy.WhoUsesTable"))
    }
}
