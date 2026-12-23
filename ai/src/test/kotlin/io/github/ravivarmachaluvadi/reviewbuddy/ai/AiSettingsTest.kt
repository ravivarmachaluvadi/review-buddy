package io.github.ravivarmachaluvadi.reviewbuddy.ai

import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.components.State
import com.intellij.openapi.diagnostic.logger
import com.intellij.openapi.options.ConfigurationException
import com.intellij.openapi.util.JDOMUtil
import com.intellij.testFramework.PlatformTestUtil
import com.intellij.testFramework.TestLoggerFactory
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import com.intellij.util.xmlb.XmlSerializer
import java.nio.file.Files
import java.util.concurrent.Callable

class AiSettingsTest : BasePlatformTestCase() {

    private val settings get() = AiSettings.getInstance()
    private val secret = "sk-secret-0123456789"
    private lateinit var form: AiSettingsForm

    override fun setUp() {
        super.setUp()
        settings.environment = { null }
        form = AiSettingsForm()
    }

    override fun tearDown() {
        try {
            form.dispose()
            settings.set(Provider.OPENAI_COMPATIBLE, "", "")
            settings.set(Provider.NONE, "", "")
            for (url in listOf(HOME, WORK)) background { settings.setKey(ServerAddress.of(url)!!, null) }
        } catch (e: Throwable) {
            addSuppressedException(e)
        } finally {
            super.tearDown()
        }
    }

    private fun <T> background(work: () -> T): T = PlatformTestUtil.waitForFuture(ApplicationManager.getApplication().executeOnPooledThread(Callable { work() }), 10_000)

    private fun save(url: String, key: String?, model: String = "m") {
        settings.set(Provider.OPENAI_COMPATIBLE, url, model)
        background { settings.setKey(ServerAddress.of(url)!!, key) }
    }

    private fun waitForForm() = PlatformTestUtil.waitWithEventsDispatching("the form is still busy", { !form.busy }, 20)

    private fun open() { form.reset(); waitForForm() }

    private val keyText get() = String(form.key.password)

    // The settings

    fun testNothingIsSetUpByDefault() {
        assertEquals(Provider.NONE, AiSettings().state.provider)
        assertNull(background { settings.target() })
    }

    fun testATargetNeedsAProviderAnAddressAndAModel() {
        fun target(provider: Provider, url: String, model: String): String? { settings.set(provider, url, model); return background { settings.target()?.toString() } }
        assertEquals("m at $HOME", target(Provider.OPENAI_COMPATIBLE, HOME, "m"))
        assertNull(target(Provider.NONE, HOME, "m"))
        assertNull(target(Provider.OPENAI_COMPATIBLE, "nonsense", "m"))
        assertNull(target(Provider.OPENAI_COMPATIBLE, HOME, " "))
    }

    fun testAKeyBelongsToItsServer() {
        save(WORK, secret)
        assertEquals(secret, background { settings.target()!!.key })
        settings.set(Provider.OPENAI_COMPATIBLE, "https://gateway.example.com/other/path", "m")
        assertEquals("the same server", secret, background { settings.target()!!.key })
        for (other in listOf(HOME, "http://gateway.example.com/v1", "https://gateway.example.com:8443/v1", "https://evil.example.com/v1")) {
            settings.set(Provider.OPENAI_COMPATIBLE, other, "m")
            assertNull(other, background { settings.target()!!.key })
        }
    }

    /** The other settings are in the file, so the search would find the key if it were there. */
    fun testTheKeyIsNotInTheSettingsFile() {
        save(WORK, secret)
        val file = JDOMUtil.write(XmlSerializer.serialize(settings.state))
        assertTrue(file, WORK in file && "OPENAI_COMPATIBLE" in file)
        assertFalse(file, secret in file)
        assertFalse(secret in background { settings.target()!! }.toString())
        val readBack = XmlSerializer.deserialize(JDOMUtil.load(file), AiSettings.Options::class.java)
        assertEquals(listOf(Provider.OPENAI_COMPATIBLE, WORK, "m"), listOf(readBack.provider, readBack.url, readBack.model))
    }

    /** Provider and address stay on this computer: a work laptop with the same account doesn't get them. */
    fun testTheSettingsAreNotSynced() {
        val storage = AiSettings::class.java.getAnnotation(State::class.java).storages.single()
        assertEquals("reviewBuddyAi.xml", storage.value)
        assertEquals(com.intellij.openapi.components.RoamingType.DISABLED, storage.roamingType)
    }

    fun testTheKeyIsNotInTheLog() {
        val marker = "marker-${System.nanoTime()}"
        logger<AiSettingsTest>().info(marker)
        StandInServer { if (requestMethod == "GET") answer(200, """{"data":[{"id":"m"}]}""") else answer(401, """{"error":"bad key $secret"}""") }.use { server ->
            save(server.address.url, secret)
            open()
            form.test.doClick()
            waitForForm()
            val panel = PreviewPanel(Questions(FlowQuestion("code-under-review", emptyList(), emptyList())), background { settings.target() })
            panel.send()
            PlatformTestUtil.waitWithEventsDispatching("still asking", { !panel.running }, 20)
            assertTrue(panel.status, "did not accept the API key" in panel.status)
            panel.dispose()
            assertTrue("${server.requests.size}", server.requests.size >= 3)
            save(server.address.url, null)
        }
        val log = Files.readString(TestLoggerFactory.getTestLogDir().resolve("idea.log"))
        assertTrue("the log is read", marker in log)
        assertFalse(secret in log)
        assertFalse("code-under-review" in log)
    }

    // The settings page

    fun testThePageShowsAndSavesTheSettings() {
        save(HOME, secret, "gpt")
        open()
        assertEquals(listOf(Provider.OPENAI_COMPATIBLE, HOME, secret, "gpt"), listOf(form.provider.selectedItem, form.url.text, keyText, form.model.editor.item))
        assertFalse(form.isModified())

        form.url.text = "$WORK/"
        form.key.text = "other"
        form.model.selectedItem = "big"
        assertTrue(form.isModified())
        form.apply()
        waitForForm()
        assertFalse(form.isModified())
        val target = background { settings.target()!! }
        assertEquals(listOf(WORK, "big", "other"), listOf(target.server.url, target.model, target.key))
        assertEquals("the old server's key stays with it", secret, background { settings.key(ServerAddress.of(HOME)!!) })
    }

    /** Changing only the address must not hand the saved key to the new server. */
    fun testChangingTheAddressDoesNotTakeTheKeyAlong() {
        save(WORK, secret)
        open()
        form.url.text = "https://evil.example.com/v1"
        assertEquals("", keyText)
        form.url.text = "https://gateway.example.com/v2"
        assertEquals("back at its server", secret, keyText)
        form.url.text = "https://evil.example.com/v1"
        form.apply()
        waitForForm()
        assertNull(background { settings.target()!!.key })
        // A key typed by hand stays, whatever happens to the address
        form.key.text = "typed"
        form.url.text = "https://evil.example.com/v2"
        assertEquals("typed", keyText)
    }

    fun testAnEmptyKeyForgetsTheSavedOne() {
        save(WORK, secret)
        open()
        form.key.text = ""
        assertTrue(form.isModified())
        form.apply()
        waitForForm()
        assertNull(background { settings.key(ServerAddress.of(WORK)!!) })
    }

    fun testABadAddressIsNotSaved() {
        save(HOME, null)
        open()
        form.url.text = "https://server/v1?key=$secret"
        try {
            form.apply()
            fail("saved")
        } catch (e: ConfigurationException) {
            assertTrue(e.localizedMessage, "?" in e.localizedMessage)
        }
        assertEquals(HOME, settings.state.url)
        // With None chosen, nobody asks for an address
        form.provider.selectedItem = Provider.NONE
        form.url.text = ""
        form.apply()
        waitForForm()
        assertEquals(Provider.NONE, settings.state.provider)
    }

    fun testPlainHttpToAnotherMachineIsWarnedAbout() {
        open()
        form.provider.selectedItem = Provider.OPENAI_COMPATIBLE
        form.url.text = "http://gateway.example.com/v1"
        assertTrue(form.warning.text, form.warning.isVisible && "not encrypted" in form.warning.text && "key" in form.warning.text)
        for (fine in listOf(WORK, HOME, "")) {
            form.url.text = fine
            assertFalse(fine, form.warning.isVisible)
        }
    }

    fun testGetModelsOffersTheServersList() {
        StandInServer { answer(200, """{"data":[{"id":"small"},{"id":"big"}]}""") }.use { server ->
            open()
            form.provider.selectedItem = Provider.OPENAI_COMPATIBLE
            form.url.text = server.address.url
            form.key.text = secret
            form.model.selectedItem = "mine"
            form.getModels.doClick()
            waitForForm()
            assertEquals(listOf("big", "small"), (0 until form.model.itemCount).map(form.model::getItemAt))
            assertEquals("what was typed stays", "mine", form.model.editor.item)
            assertTrue(form.result.text, "2 models" in form.result.text)
            assertEquals("the key as typed, before Apply", listOf("Bearer $secret"), server.requests.single().headers["Authorization"])
        }
    }

    /** The test asks the model something small, never about code. */
    fun testTestAsksTheModel() {
        StandInServer { if (requestMethod == "GET") answer(200, """{"data":[{"id":"big-model"}]}""") else stream("Hello!") }.use { server ->
            open()
            form.provider.selectedItem = Provider.OPENAI_COMPATIBLE
            form.url.text = server.address.url
            form.model.selectedItem = "big-model"
            form.test.doClick()
            waitForForm()
            assertTrue(form.result.text, "It works" in form.result.text && "big-model" in form.result.text)
            assertTrue(server.requests.last().body, server.requests.last().body.length < 200)
            // A server may answer with another model than the one asked for
            form.model.selectedItem = "bigger"
            form.test.doClick()
            waitForForm()
            assertTrue(form.result.text, "not \"bigger\"" in form.result.text)
        }
    }

    fun testTestSaysWhatIsMissingOrWrong() {
        open()
        form.provider.selectedItem = Provider.OPENAI_COMPATIBLE
        form.url.text = "nonsense"
        form.test.doClick()
        waitForForm()
        assertTrue(form.result.text, "http://" in form.result.text)
        StandInServer { answer(200, """{"data":[{"id":"a"}]}""") }.use { server ->
            form.url.text = server.address.url
            form.test.doClick()
            waitForForm()
            assertTrue(form.result.text, "Pick a model" in form.result.text)
            assertEquals("nothing is asked without a model", listOf("GET"), server.requests.map { it.method })
        }
        StandInServer { answer(401, "") }.use { server ->
            form.url.text = server.address.url
            form.model.selectedItem = "a"
            form.test.doClick()
            waitForForm()
            assertTrue(form.result.text, "needs an API key" in form.result.text)
        }
    }

    fun testTestCanBeCancelled() {
        StandInServer { Thread.sleep(20_000) }.use { server ->
            open()
            form.provider.selectedItem = Provider.OPENAI_COMPATIBLE
            form.url.text = server.address.url
            form.model.selectedItem = "a"
            form.test.doClick()
            PlatformTestUtil.waitWithEventsDispatching("no request", { server.requests.isNotEmpty() }, 10)
            assertEquals("Cancel", form.test.text)
            form.test.doClick()
            waitForForm()
            assertEquals("Test", form.test.text)
            assertTrue(form.result.text, "Cancelled" in form.result.text)
        }
    }

    fun testTheProvidersAreShownByTheirLabels() {
        val shown = Provider.entries.map { form.provider.renderer.getListCellRendererComponent(javax.swing.JList(), it, 0, false, false).toString() }
        assertEquals(listOf("None", "OpenAI-compatible server", "Claude"), shown)
    }

    fun testThePageIsRegisteredUnderTools() {
        val page = com.intellij.openapi.options.Configurable.APPLICATION_CONFIGURABLE.extensionList.single { it.id == AiConfigurable.ID }
        assertEquals("tools", page.parentId)
        assertEquals("Review Buddy AI", page.displayName)
        assertTrue(page.createConfigurable() is AiConfigurable)
    }

    private companion object {
        const val HOME = "http://localhost:1234/v1"
        const val WORK = "https://gateway.example.com/v1"
    }
}
