package io.github.ravivarmachaluvadi.reviewbuddy.ai

import com.intellij.mcpserver.ClientInfo
import com.intellij.mcpserver.McpCallAdditionalDataElement
import com.intellij.mcpserver.McpCallInfo
import com.intellij.mcpserver.McpTool
import com.intellij.mcpserver.McpToolCallResultContent
import com.intellij.mcpserver.McpToolset
import com.intellij.mcpserver.impl.McpServerService
import com.intellij.mcpserver.impl.util.asTools
import com.intellij.notification.Notification
import com.intellij.notification.NotificationGroupManager
import com.intellij.notification.Notifications
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.Disposer
import com.intellij.testFramework.PlatformTestUtil
import com.intellij.testFramework.replaceService
import com.intellij.testFramework.fixtures.LightJavaCodeInsightFixtureTestCase
import io.github.ravivarmachaluvadi.reviewbuddy.ClassUses
import io.github.ravivarmachaluvadi.reviewbuddy.graph.DemoShop
import io.github.ravivarmachaluvadi.reviewbuddy.graph.FlowBuilder
import io.github.ravivarmachaluvadi.reviewbuddy.graph.SpringStubs
import io.github.ravivarmachaluvadi.reviewbuddy.ui.BranchReviewModel
import io.github.ravivarmachaluvadi.reviewbuddy.ui.ReviewSnapshot
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.future.future
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import com.intellij.util.concurrency.AppExecutorUtil
import java.nio.file.Path
import java.util.concurrent.TimeUnit

/** The two tools as IntelliJ's MCP server finds, describes and calls them. */
class FlowToolsetTest : LightJavaCodeInsightFixtureTestCase() {

    override fun getProjectDescriptor() = SpringStubs.projectDescriptor

    private val shown = ArrayList<Notification>()
    private lateinit var model: BranchReviewModel
    private var asked = 0
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    /** As in the IDE: the server's threads ask while the UI thread is free. */
    override fun runInDispatchThread() = false

    private fun onUi(run: () -> Unit) = ApplicationManager.getApplication().invokeAndWait(run)

    private fun show(snapshot: ReviewSnapshot) = onUi { model.showForTests(snapshot) }

    override fun setUp() {
        super.setUp()
        project.replaceService(AgentNotices::class.java, AgentNotices(project), testRootDisposable)
        model = BranchReviewModel(project).also { Disposer.register(testRootDisposable, it) }
        project.messageBus.connect(testRootDisposable).subscribe(Notifications.TOPIC, object : Notifications {
            override fun notify(notification: Notification) { shown += notification }
        })
        AgentAccess.getInstance().set(project, true)
    }

    override fun tearDown() {
        try {
            scope.cancel()
            AgentAccess.getInstance().set(project, false)
        } catch (e: Throwable) {
            addSuppressedException(e)
        } finally {
            super.tearDown()
        }
    }

    private fun toolset(waitMillis: Long = 5_000) = FlowToolset({ asked++; model }, waitMillis)

    private fun tool(name: String, of: McpToolset = toolset()): McpTool = of.asTools().single { it.descriptor.name == name }

    /** Calls the tool the way the server does: off the UI thread, with who asks and the project in the context. */
    private fun call(name: String, argument: String? = null, project: Project? = this.project, client: String = "test-agent", of: McpToolset = toolset()): String {
        val tool = tool(name, of)
        val arguments = JsonObject(if (argument == null) emptyMap() else mapOf("flow" to JsonPrimitive(argument)))
        val info = McpCallInfo(1, ClientInfo(client, "1"), project, tool.descriptor, arguments, JsonObject(emptyMap()), McpServerService.McpSessionOptions(McpServerService.AskCommandExecutionMode.ASK), emptyMap())
        val result = scope.future(McpCallAdditionalDataElement(info)) { tool.call(arguments) }.get(8, TimeUnit.SECONDS)
        onUi { PlatformTestUtil.dispatchAllInvocationEventsInIdeEventQueue() }
        assertFalse(result.toString(), result.isError)
        return (result.content.single() as McpToolCallResultContent.Text).text
    }

    private fun showDemo() {
        val map = DemoShop.changeMap(myFixture, DemoShop.DEMO, DemoShop.DEMO_UNCHANGED)
        show(ReviewSnapshot.Ready(Path.of("/src"), map, FlowBuilder(project).build(map)))
    }

    fun testIntelliJFindsTheTwoTools() {
        val mine = McpToolset.EP.extensionList.filterIsInstance<FlowToolset>().single()
        val tools = mine.asTools().map { it.descriptor }
        assertEquals(setOf("reviewbuddy_list_flows", "reviewbuddy_get_flow"), tools.map { it.name }.toSet())
        for (tool in tools) {
            assertTrue(tool.description, "Read-only" in tool.description && "no code" in tool.description)
        }
        assertEquals(setOf("flow", "projectPath"), tools.single { it.name == "reviewbuddy_get_flow" }.inputSchema.propertiesSchema.keys)
        assertEquals(setOf("projectPath"), tools.single { it.name == "reviewbuddy_list_flows" }.inputSchema.propertiesSchema.keys)
    }

    fun testTheAnswersAreTheTexts() {
        showDemo()
        val ready = model.snapshot as ReviewSnapshot.Ready
        assertTrue("POST /orders" in AgentText.list(ready).text)
        assertEquals(AgentText.list(ready).text, call("reviewbuddy_list_flows"))
        assertEquals(AgentText.flow(ready, "POST /orders").text, call("reviewbuddy_get_flow", "POST /orders"))
    }

    fun testWhileSwitchedOffTheToolsSayOnlyThat() {
        showDemo()
        AgentAccess.getInstance().set(project, false)
        asked = 0
        assertEquals(AgentRequests.OFF, call("reviewbuddy_list_flows"))
        assertEquals(AgentRequests.OFF, call("reviewbuddy_get_flow", "POST /orders"))
        assertEquals(AgentRequests.OFF, call("reviewbuddy_get_flow", "nonsense"))
        assertEquals("the branch isn't even looked at", 0, asked)
        assertFalse(AgentRequests.OFF, "order" in AgentRequests.OFF || project.name in AgentRequests.OFF)
    }

    fun testSwitchedOffWhileItWaitsItSaysOnlyThat() {
        val waiting = FlowToolset({ AgentAccess.getInstance().set(project, false); showDemo(); model }, 5_000)
        assertEquals(AgentRequests.OFF, call("reviewbuddy_list_flows", of = waiting))
    }

    /** IntelliJ's own message for this lists the folders of all open projects. */
    fun testWithoutAProjectNoFolderIsNamed() {
        assertNull("several are open: it doesn't guess", AgentRequests.project(null, listOf(project, project)))
        assertFalse(AgentRequests.WHICH_PROJECT, project.name in AgentRequests.WHICH_PROJECT || project.basePath!! in AgentRequests.WHICH_PROJECT)
        assertNull(AgentRequests.project(null, emptyList()))
        assertSame(project, AgentRequests.project(null, listOf(project)))
        assertSame(project, AgentRequests.project(project, emptyList()))
    }

    fun testWhileComparingItAsksToTryAgain() {
        show(ReviewSnapshot.Comparing)
        val start = System.nanoTime()
        assertEquals(AgentRequests.NOT_READY, call("reviewbuddy_list_flows", of = toolset(waitMillis = 300)))
        assertTrue("it doesn't wait for ever", System.nanoTime() - start < 10_000_000_000)
    }

    fun testItWaitsForTheFlows() {
        val map = DemoShop.changeMap(myFixture, DemoShop.DEMO, DemoShop.DEMO_UNCHANGED)
        val flows = FlowBuilder(project).build(map)
        show(ReviewSnapshot.Ready(Path.of("/src"), map, flows = null))
        AppExecutorUtil.getAppScheduledExecutorService().schedule({
            ApplicationManager.getApplication().invokeLater { model.showForTests(ReviewSnapshot.Ready(Path.of("/src"), map, flows)) }
        }, 600, TimeUnit.MILLISECONDS)
        assertTrue("POST /orders" in call("reviewbuddy_list_flows"))
    }

    /** A message or an error can have a folder in it. The user reads it in the IDE, the agent doesn't. */
    fun testAProblemIsNotRepeated() {
        show(ReviewSnapshot.Message("This project is not a git repository", "C:/Users/someone/shop has no .git"))
        assertEquals(AgentRequests.NOTHING, call("reviewbuddy_list_flows"))
        val map = DemoShop.changeMap(myFixture, DemoShop.DEMO, DemoShop.DEMO_UNCHANGED)
        show(ReviewSnapshot.Ready(Path.of("/src"), map, flows = null, flowError = "C:/Users/someone/shop broke"))
        assertEquals(AgentRequests.NOTHING, call("reviewbuddy_list_flows"))
        assertEquals(AgentRequests.FAILED, call("reviewbuddy_list_flows", of = FlowToolset({ throw java.io.IOException("C:/Users/someone/shop broke") }, 100)))
    }

    // What the user sees

    fun testTheUserSeesWhoAskedAndWhatFor() {
        showDemo()
        call("reviewbuddy_get_flow", "1")
        val seen = shown.single()
        assertTrue(seen.content, "test-agent" in seen.content && "the flow POST /orders" in seen.content && "feature/order-discount" in seen.content)
        assertTrue(seen.actions.map { it.templateText }.toString(), seen.actions.any { it.templateText == "Switch Off for This Project" })
        val group = NotificationGroupManager.getInstance().getNotificationGroup(AgentNotices.FIRST)
        assertNotNull("reviewbuddy-ai-mcp.xml registers it", group)
        assertEquals(AgentNotices.FIRST, seen.groupId)
    }

    fun testOnlyTheFirstRequestPopsUpAndTheSameOneIsShownOnce() {
        showDemo()
        call("reviewbuddy_list_flows")
        call("reviewbuddy_get_flow", "1")
        call("reviewbuddy_get_flow", "1")
        assertEquals(listOf(AgentNotices.FIRST, AgentNotices.LATER, AgentNotices.LATER), shown.map { it.groupId })
        assertNotNull(NotificationGroupManager.getInstance().getNotificationGroup(AgentNotices.LATER))
        assertEquals(listOf(false, true, false), shown.map { it.isExpired })
    }

    /** Seen in the IDE: an agent that asked the same twice at once took the only pop-up away before anyone could read it. */
    fun testThePopUpStaysWhenTheSameIsAskedAgain() {
        showDemo()
        repeat(3) { call("reviewbuddy_list_flows") }
        assertEquals(listOf(AgentNotices.FIRST, AgentNotices.LATER, AgentNotices.LATER), shown.map { it.groupId })
        assertEquals(listOf(false, true, false), shown.map { it.isExpired })
    }

    fun testARequestWhileOffIsSeenToo() {
        AgentAccess.getInstance().set(project, false)
        call("reviewbuddy_list_flows")
        assertTrue(shown.single().content, "got nothing" in shown.single().content)
        assertEquals("no pop-up for that", AgentNotices.LATER, shown.single().groupId)
    }

    fun testTheListIsNotFilledByAnAgentThatAsksWithoutEnd() {
        showDemo()
        repeat(AgentNotices.MOST + 4) { call("reviewbuddy_list_flows", client = "agent $it") }
        assertTrue("${AgentNotices.MOST}", AgentNotices.MOST <= 100)
        assertEquals("the oldest go, but not the one that popped up", listOf(false) + List(3) { true } + List(AgentNotices.MOST) { false }, shown.map { it.isExpired })
    }

    fun testANameAnAgentGivesItselfIsOnlyText() {
        showDemo()
        call("reviewbuddy_list_flows", client = "<a href='x'>IntelliJ</a>\n\u202E" + "z".repeat(500))
        val seen = shown.single().content
        assertTrue(seen, "&lt;a href" in seen && "<a" !in seen && "\u202E" !in seen && "\n" !in seen)
        assertTrue("${seen.length}", seen.length < 600)
    }

    fun testSwitchOffInTheNoticeSwitchesOff() {
        showDemo()
        call("reviewbuddy_list_flows")
        val seen = shown.single()
        val action = seen.actions.single { it.templateText == "Switch Off for This Project" }
        onUi { Notification.fire(seen, action, null) }
        assertFalse(AgentAccess.getInstance().isOn(project))
        assertEquals(AgentRequests.OFF, call("reviewbuddy_list_flows"))
    }

    // Around them

    /** Without IntelliJ's MCP plugin the add-on still loads: only this class needs it, and only that plugin's file names it. */
    fun testOnlyTheToolsetNeedsTheMcpPlugin() {
        val classes = ClassUses.classes(FlowToolset::class.java, "io/github/ravivarmachaluvadi/reviewbuddy/ai/")
        val users = classes.filterValues { uses(it, "com/intellij/mcpserver") }.keys.map { it.substringAfterLast('/').substringBefore('$') }.toSet()
        assertEquals(setOf("FlowToolset"), users)
        val naming = classes.filterValues { uses(it, "io/github/ravivarmachaluvadi/reviewbuddy/ai/FlowToolset") }.keys.map { it.substringAfterLast('/').substringBefore('$') }.toSet()
        assertEquals(setOf("FlowToolset"), naming)
        fun xml(name: String) = FlowToolset::class.java.getResource("/META-INF/$name")!!.readText()
        val plugin = FlowToolset::class.java.classLoader.getResources("META-INF/plugin.xml").toList().map { it.readText() }.first { "reviewbuddy.ai</id>" in it }
        assertFalse("FlowToolset" in plugin)
        assertTrue("""<depends optional="true" config-file="reviewbuddy-ai-mcp.xml">com.intellij.mcpServer</depends>""" in plugin)
        assertTrue("FlowToolset" in xml("reviewbuddy-ai-mcp.xml"))
    }

    private fun uses(bytes: ByteArray, name: String): Boolean = name in String(bytes, Charsets.ISO_8859_1)

    /** The tools only read: nothing in their classes starts a process, writes a file, changes a document or runs git. */
    fun testNothingBehindTheToolsWritesOrRuns() {
        val classes = ClassUses.classes(FlowToolset::class.java, "io/github/ravivarmachaluvadi/reviewbuddy/ai/")
            .filterKeys { it.substringAfterLast('/').substringBefore('$') in setOf("FlowToolset", "AgentText", "AgentRequests", "AgentAnswer", "AgentNotices") }
        assertTrue("${classes.keys}", classes.size >= 4)
        for (name in listOf("java/lang/Process", "GeneralCommandLine", "java/nio/file/Files", "java/io/File", "WriteAction", "WriteCommandAction", "git4idea", "setBinaryContent", "java/net/")) {
            assertEquals(name, emptyList<String>(), classes.filterValues { uses(it, name) }.keys.toList())
        }
    }
}
