package io.github.ravivarmachaluvadi.reviewbuddy

import com.intellij.openapi.wm.ToolWindowEP
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import io.github.ravivarmachaluvadi.reviewbuddy.ui.ReviewBuddyToolWindowFactory

class PluginSetupTest : BasePlatformTestCase() {

    fun testToolWindowIsRegistered() {
        val ep = ToolWindowEP.EP_NAME.extensionList.firstOrNull { it.id == ReviewBuddyToolWindowFactory.ID }
        assertNotNull("plugin.xml must register the '${ReviewBuddyToolWindowFactory.ID}' tool window", ep)
        assertEquals(ReviewBuddyToolWindowFactory::class.java.name, ep!!.factoryClass)
    }

    fun testEmptyStateTellsTheUserWhatToDo() {
        val text = ReviewBuddyToolWindowFactory.emptyStateText()
        assertTrue(text, text.contains("master"))
    }
}
