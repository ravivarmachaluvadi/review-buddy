package io.github.ravivarmachaluvadi.reviewbuddy.ai

import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.options.ConfigurationException
import com.intellij.openapi.util.Disposer
import com.intellij.openapi.util.JDOMUtil
import com.intellij.testFramework.PlatformTestUtil
import com.intellij.testFramework.TestLoggerFactory
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import com.intellij.util.xmlb.XmlSerializer
import java.nio.file.Files
import java.util.concurrent.Callable

/** Claude in the settings: what empty fields mean, and where the key in ANTHROPIC_API_KEY may go. */
class ClaudeSettingsTest : BasePlatformTestCase() {

    private val settings get() = AiSettings.getInstance()
    private val saved = "sk-ant-saved-0123456789"
    private val fromEnvironment = "sk-ant-environment-0123456789"
    private lateinit var form: AiSettingsForm
    private val environment = HashMap<String, String>()

    override fun setUp() {
        super.setUp()
        settings.environment = environment::get // never this computer's own
        form = AiSettingsForm()
    }

    override fun tearDown() {
        try {
            form.dispose()
            settings.set(Provider.CLAUDE, "", "")
            settings.set(Provider.OPENAI_COMPATIBLE, "", "")
            settings.set(Provider.NONE, "", "")
            for (url in listOf(ANTHROPIC, GATEWAY)) background { settings.setKey(ServerAddress.of(url)!!, null) }
            settings.environment = { null }
        } catch (e: Throwable) {
            addSuppressedException(e)
        } finally {
            super.tearDown()
        }
    }

    private fun <T> background(work: () -> T): T = PlatformTestUtil.waitForFuture(ApplicationManager.getApplication().executeOnPooledThread(Callable { work() }), 10_000)

    private fun waitForForm() = PlatformTestUtil.waitWithEventsDispatching("the form is still busy", { !form.busy }, 20)

    private fun open() { form.reset(); waitForForm() }

    private fun target() = background { settings.target() }

    fun testEmptyFieldsMeanAnthropicsAddress() {
        settings.set(Provider.CLAUDE, "", "claude-big")
        val target = target()!!
        assertEquals(listOf(ANTHROPIC, "claude-big", null, Provider.CLAUDE), listOf(target.server.url, target.model, target.key, target.provider))
        assertFalse(target.keyFromEnvironment)
        settings.set(Provider.CLAUDE, "", " ")
        assertNull("a model is needed", target())
    }

    fun testEmptyFieldsTakeTheVariablesClaudeCodeUses() {
        environment += mapOf("ANTHROPIC_BASE_URL" to "$GATEWAY/", "ANTHROPIC_API_KEY" to " $fromEnvironment\n")
        settings.set(Provider.CLAUDE, "", "m")
        val target = target()!!
        assertEquals(listOf(GATEWAY, fromEnvironment), listOf(target.server.url, target.key))
        assertTrue(target.keyFromEnvironment)
        // A key saved for that server is the user's choice and wins
        background { settings.setKey(ServerAddress.of(GATEWAY)!!, saved) }
        assertEquals(saved, target()!!.key)
        assertFalse(target()!!.keyFromEnvironment)
    }

    /** The variables belong together: the key never goes to an address typed in the settings that isn't theirs. */
    fun testTheVariablesKeyGoesToTheirServerOnly() {
        environment["ANTHROPIC_API_KEY"] = fromEnvironment
        fun keyFor(url: String): String? { settings.set(Provider.CLAUDE, url, "m"); return target()!!.key }
        assertEquals(fromEnvironment, keyFor(""))
        assertEquals("the same server", fromEnvironment, keyFor("$ANTHROPIC/v1"))
        for (other in listOf(GATEWAY, "http://api.anthropic.com", "https://api.anthropic.com:8443", "https://api.anthropic.com.evil.example.com")) assertNull(other, keyFor(other))
        environment["ANTHROPIC_BASE_URL"] = GATEWAY
        assertEquals(fromEnvironment, keyFor(""))
        assertNull("a gateway's key isn't Anthropic's", keyFor(ANTHROPIC))
        // Nor to a server of the other kind
        settings.set(Provider.OPENAI_COMPATIBLE, "$GATEWAY/v1", "m")
        assertNull(target()!!.key)
    }

    /** Going to Anthropic instead would send the code where the user didn't want it. */
    fun testABadAddressInTheVariableIsNotReplaced() {
        environment["ANTHROPIC_BASE_URL"] = "gateway.example.com"
        settings.set(Provider.CLAUDE, "", "m")
        assertNull(target())
        open()
        try {
            form.apply()
            fail("saved")
        } catch (e: ConfigurationException) {
            assertTrue(e.localizedMessage, "ANTHROPIC_BASE_URL" in e.localizedMessage && "http://" in e.localizedMessage)
        }
        form.test.doClick()
        waitForForm()
        assertTrue(form.result.text, "ANTHROPIC_BASE_URL" in form.result.text)
    }

    fun testEachProviderKeepsItsAddressAndModel() {
        settings.set(Provider.OPENAI_COMPATIBLE, LOCAL, "gpt")
        open()
        form.provider.selectedItem = Provider.CLAUDE
        assertEquals("", form.url.text)
        assertEquals("suggested", "claude-opus-5-6", form.model.editor.item)
        form.model.selectedItem = "claude-other"
        form.provider.selectedItem = Provider.NONE
        form.provider.selectedItem = Provider.OPENAI_COMPATIBLE
        assertEquals(listOf(LOCAL, "gpt"), listOf(form.url.text, form.model.editor.item))
        form.provider.selectedItem = Provider.CLAUDE
        assertEquals("typed before", "claude-other", form.model.editor.item)
        assertTrue(form.isModified())
        form.apply()
        waitForForm()
        assertFalse(form.isModified())
        assertEquals(listOf(ANTHROPIC, "claude-other"), target()!!.let { listOf(it.server.url, it.model) })
        assertEquals("", settings.state.claudeUrl.orEmpty())
        settings.state.provider = Provider.OPENAI_COMPATIBLE
        assertEquals(listOf(LOCAL, "gpt"), target()!!.let { listOf(it.server.url, it.model) })
    }

    /** A key pasted into the address of the provider that isn't chosen must not get into the file either. */
    fun testABadAddressOfTheOtherProviderIsNotSaved() {
        settings.set(Provider.OPENAI_COMPATIBLE, LOCAL, "gpt")
        open()
        form.url.text = "http://server/v1?key=$saved"
        form.provider.selectedItem = Provider.CLAUDE
        form.apply()
        waitForForm()
        assertEquals(LOCAL, settings.state.url)
        assertFalse(form.isModified())
        form.url.text = "http://server/v1?key=$saved"
        form.provider.selectedItem = Provider.NONE
        form.apply()
        waitForForm()
        assertFalse(saved in JDOMUtil.write(XmlSerializer.serialize(settings.state)))
    }

    fun testThePageSaysWhatEmptyFieldsMean() {
        open()
        form.provider.selectedItem = Provider.CLAUDE
        assertTrue(form.aboutUrl.text, ANTHROPIC in form.aboutUrl.text && "ANTHROPIC_BASE_URL" in form.aboutUrl.text)
        assertTrue(form.aboutKey.text, "ANTHROPIC_API_KEY" in form.aboutKey.text && "not set" in form.aboutKey.text)
        assertTrue("whose code may go there", "employer or client" in form.aboutUrl.text)

        environment += mapOf("ANTHROPIC_BASE_URL" to GATEWAY, "ANTHROPIC_API_KEY" to fromEnvironment)
        open()
        form.provider.selectedItem = Provider.CLAUDE
        assertTrue(form.aboutUrl.text, GATEWAY in form.aboutUrl.text)
        assertTrue(form.aboutKey.text, "is set" in form.aboutKey.text && GATEWAY in form.aboutKey.text)
        val shown = com.intellij.util.ui.UIUtil.findComponentsOfType(form.component, javax.swing.text.JTextComponent::class.java).joinToString { it.text }
        assertFalse("the key itself is never shown", fromEnvironment in shown || fromEnvironment in String(form.key.password))
        // Typing another address: the variable's key isn't used there, and the page says so
        form.url.text = "https://other.example.com"
        assertTrue(form.aboutKey.text, "not used for this address" in form.aboutKey.text)

        form.provider.selectedItem = Provider.OPENAI_COMPATIBLE
        assertTrue(form.aboutUrl.text, "LM Studio" in form.aboutUrl.text && "ANTHROPIC" !in form.aboutUrl.text + form.aboutKey.text)
    }

    fun testHttpInTheVariableIsWarnedAbout() {
        environment["ANTHROPIC_BASE_URL"] = "http://gateway.example.com"
        open()
        form.provider.selectedItem = Provider.CLAUDE
        assertTrue(form.warning.isVisible)
        form.url.text = ANTHROPIC
        assertFalse(form.warning.isVisible)
    }

    fun testGetModelsAndTestTalkToClaudeWithTheVariables() {
        StandInServer { if (requestMethod == "GET") answer(200, """{"data":[{"type":"model","id":"claude-big"}]}""") else claudeStream("Hello!") }.use { server ->
            environment += mapOf("ANTHROPIC_BASE_URL" to server.claude.url, "ANTHROPIC_API_KEY" to fromEnvironment)
            open()
            form.provider.selectedItem = Provider.CLAUDE
            form.model.selectedItem = "claude-big"
            form.test.doClick()
            waitForForm()
            assertTrue(form.result.text, "It works" in form.result.text && "claude-big" in form.result.text)
            assertEquals(listOf("GET /v1/models?limit=1000", "POST /v1/messages"), server.requests.map { "${it.method} ${it.uri}" })
            for (request in server.requests) assertEquals(listOf("Bearer $fromEnvironment"), request.headers["Authorization"])
            // A key typed but not yet applied wins
            form.key.text = saved
            form.getModels.doClick()
            waitForForm()
            assertEquals(listOf("Bearer $saved"), server.requests.last().headers["Authorization"])
        }
    }

    /** The other settings are in the file and the marker is in the log, so the search would find the key. */
    fun testTheKeyIsNeitherInTheFileNorInTheLog() {
        StandInServer { answer(401, claudeError("authentication_error", "invalid x-api-key: $fromEnvironment")) }.use { server ->
            environment += mapOf("ANTHROPIC_BASE_URL" to server.claude.url, "ANTHROPIC_API_KEY" to fromEnvironment)
            open()
            form.provider.selectedItem = Provider.CLAUDE
            form.apply()
            waitForForm()
            form.test.doClick()
            waitForForm()
            assertTrue(form.result.text, "did not accept the API key" in form.result.text && fromEnvironment !in form.result.text)
            val panel = PreviewPanel(Questions(FlowQuestion("code-under-review", emptyList(), emptyList())), target()).also { Disposer.register(testRootDisposable) { it.dispose() } }
            assertFalse(panel.note, fromEnvironment in panel.note)
            panel.send()
            PlatformTestUtil.waitWithEventsDispatching("still asking", { !panel.running }, 20)
            assertTrue(panel.status, "did not accept the API key" in panel.status && fromEnvironment !in panel.status)
        }
        val file = JDOMUtil.write(XmlSerializer.serialize(settings.state))
        assertTrue(file, "CLAUDE" in file && "claude-opus-5-6" in file)
        assertFalse(file, fromEnvironment in file)
        assertFalse("the variable's address isn't copied: a change there must count", "127.0.0.1" in file)
        val marker = "marker-${System.nanoTime()}"
        com.intellij.openapi.diagnostic.logger<ClaudeSettingsTest>().info(marker)
        // IntelliJ writes its log in the background, line after line: with the marker everything before it is there
        var log = ""
        PlatformTestUtil.waitWithEventsDispatching("the marker isn't in the log", { log = Files.readString(TestLoggerFactory.getTestLogDir().resolve("idea.log")); marker in log }, 20)
        assertFalse(fromEnvironment in log)
        assertFalse("code-under-review" in log)
    }

    /** A file written by the version before Claude. */
    fun testSettingsFromBeforeClaudeStillLoad() {
        val old = """<Options><option name="model" value="gpt" /><option name="provider" value="OPENAI_COMPATIBLE" /><option name="url" value="$LOCAL" /></Options>"""
        val read = XmlSerializer.deserialize(JDOMUtil.load(old), AiSettings.Options::class.java)
        assertEquals(listOf(Provider.OPENAI_COMPATIBLE, LOCAL, "gpt", null, null), listOf(read.provider, read.url, read.model, read.claudeUrl, read.claudeModel))
    }

    private companion object {
        const val ANTHROPIC = "https://api.anthropic.com"
        const val GATEWAY = "https://gateway.example.com/claude"
        const val LOCAL = "http://localhost:1234/v1"
    }
}
