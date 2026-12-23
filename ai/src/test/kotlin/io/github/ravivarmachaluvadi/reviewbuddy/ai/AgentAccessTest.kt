package io.github.ravivarmachaluvadi.reviewbuddy.ai

import com.intellij.openapi.components.RoamingType
import com.intellij.openapi.components.State
import com.intellij.openapi.options.ShowSettingsUtil
import com.intellij.openapi.options.ex.ConfigurableWrapper
import com.intellij.openapi.options.Configurable
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import com.intellij.ui.components.JBCheckBox
import com.intellij.util.ui.UIUtil
import com.intellij.util.xmlb.XmlSerializer
import com.intellij.openapi.util.JDOMUtil

/** The switch for agents: off until the user turns it on for a project, and never turned on by a repository. */
class AgentAccessTest : BasePlatformTestCase() {

    override fun tearDown() {
        try {
            AgentAccess.getInstance().set(project, false)
        } finally {
            super.tearDown()
        }
    }

    fun testOffUntilSwitchedOnForThisProject() {
        val access = AgentAccess()
        assertFalse(access.isOn(project))
        val before = access.state.modificationCount
        access.set(project, true)
        assertTrue("so that IntelliJ saves it", access.state.modificationCount > before)
        assertTrue(access.isOn(project))
        assertEquals(1, access.state.projects.size)
        access.set(project, false)
        assertFalse(access.isOn(project))
        assertEquals(0, access.state.projects.size)
    }

    fun testAnotherProjectStaysOff() {
        val access = AgentAccess()
        access.state.projects.add("C:/somewhere/else")
        assertFalse(access.isOn(project))
    }

    /** A repository can bring its own .idea folder. The choice is in IntelliJ's own settings, on this computer only. */
    fun testTheChoiceIsNotKeptInTheProject() {
        val state = AgentAccess::class.java.getAnnotation(State::class.java)
        assertEquals("reviewBuddyAi.xml", state.storages.single().value)
        assertEquals(RoamingType.DISABLED, state.storages.single().roamingType)
        assertFalse("ReviewBuddyAI" == state.name)
        assertSame(AgentAccess.getInstance(), com.intellij.openapi.application.ApplicationManager.getApplication().getService(AgentAccess::class.java))
    }

    fun testTheChoiceIsStillThereAfterARestart() {
        val saved = AgentAccess().apply { set(project, true) }
        val written = JDOMUtil.write(XmlSerializer.serialize(saved.state))
        val again = AgentAccess().apply { loadState(XmlSerializer.deserialize(JDOMUtil.load(written), AgentAccess.Options::class.java)) }
        assertTrue(written, again.isOn(project))
    }

    private fun page(): Configurable = AgentConfigurable(project)

    fun testThePageSaysWhatAnAgentGetsAndThatItMayBeSentOn() {
        val page = page()
        try {
            val component = page.createComponent()!!
            page.reset()
            val box = UIUtil.findComponentsOfType(component, JBCheckBox::class.java).single()
            assertFalse("off at first", box.isSelected)
            for (part in listOf("method names", "relative paths", "line numbers", "No code", "may send this to its AI provider", "must not leave this computer")) assertTrue(part, part in AgentConfigurable.WHAT)
            assertTrue(AgentConfigurable.SERVER, "tools of its own" in AgentConfigurable.SERVER && "This switch does not limit them" in AgentConfigurable.SERVER)
            box.isSelected = true
            assertTrue(page.isModified)
            assertFalse("not before Apply", AgentAccess.getInstance().isOn(project))
            page.apply()
            assertTrue(AgentAccess.getInstance().isOn(project))
            assertFalse(page.isModified)
            box.isSelected = false
            page.apply()
            assertFalse(AgentAccess.getInstance().isOn(project))
        } finally {
            page.disposeUIResources()
        }
    }

    fun testThePageIsUnderTheAddOnsOwn() {
        val found = Configurable.PROJECT_CONFIGURABLE.getExtensions(project).single { it.id == AgentConfigurable.ID }
        assertEquals(AiConfigurable.ID, found.parentId)
        assertEquals("AI Agents", found.displayName)
        assertNotNull(ConfigurableWrapper.wrapConfigurable(found))
        assertNotNull(ShowSettingsUtil.getInstance())
    }
}
