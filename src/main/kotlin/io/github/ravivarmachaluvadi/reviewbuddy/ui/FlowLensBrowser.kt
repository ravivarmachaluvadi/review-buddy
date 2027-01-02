package io.github.ravivarmachaluvadi.reviewbuddy.ui

import com.intellij.ide.ui.LafManagerListener
import com.intellij.openapi.Disposable
import com.intellij.openapi.application.ApplicationInfo
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.ModalityState
import com.intellij.openapi.application.PathManager
import com.intellij.openapi.diagnostic.logger
import com.intellij.openapi.util.Disposer
import com.intellij.ui.JBColor
import com.intellij.ui.jcef.JBCefBrowser
import com.intellij.ui.jcef.JBCefBrowserBase
import com.intellij.ui.jcef.JBCefJSQuery
import com.intellij.ui.jcef.JBCefOSRHandlerFactory
import io.github.ravivarmachaluvadi.reviewbuddy.diagram.DiagramBridge
import io.github.ravivarmachaluvadi.reviewbuddy.diagram.DiagramHit
import io.github.ravivarmachaluvadi.reviewbuddy.diagram.DiagramSelection
import io.github.ravivarmachaluvadi.reviewbuddy.diagram.DiagramStep
import io.github.ravivarmachaluvadi.reviewbuddy.diagram.FlowLensPage
import io.github.ravivarmachaluvadi.reviewbuddy.diagram.StepPress
import org.cef.browser.CefBrowser
import org.cef.browser.CefFrame
import org.cef.handler.CefLoadHandlerAdapter
import org.cef.handler.CefRenderHandler
import org.cef.handler.CefRequestHandlerAdapter
import org.cef.handler.CefResourceRequestHandler
import org.cef.handler.CefResourceRequestHandlerAdapter
import org.cef.misc.BoolRef
import org.cef.network.CefRequest
import java.awt.Rectangle
import java.awt.event.HierarchyEvent
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Method
import java.lang.reflect.Modifier
import java.lang.reflect.Proxy
import java.nio.ByteBuffer
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicInteger
import javax.swing.JComponent
import javax.swing.Timer

/** What a tab asks of the browser its diagram is drawn in: [FlowLensBrowser], or in a test (no JCEF there) a stand-in. */
internal interface DiagramView {
    val component: JComponent

    /**
     * Draws [source]; [keepView] keeps the zoom and position, for a redraw of the same diagram. [tips] are the whole texts of
     * its arrows' conditions, shown on hover ([io.github.ravivarmachaluvadi.reviewbuddy.diagram.Diagram.tips]).
     * [step]: the diagram is built step by step, and this is its newest.
     */
    fun load(source: String, keepView: Boolean, tips: Map<String, String>, step: DiagramStep? = null)

    /** Lights a box or message; null clears the highlight. */
    fun select(selection: DiagramSelection?)
}

/**
 * Flow Lens inside the IDE's built-in browser (JCEF), in its embed mode (`?embed=1`).
 *
 * - The page is copied out of the plugin into the IDE's system folder and opened from there as a `file://` address.
 * - When it has loaded, Flow Lens is told to report double-clicks and walk steps through a `JBCefJSQuery`; each report is
 *   read by [DiagramBridge.parse] and handed to [onHit] on the UI thread.
 * - Only local addresses (`file:`, `data:`, `blob:`, `about:`) are let through: everything Flow Lens needs is inside the
 *   file, so anything else would be a request to the network. Each load writes the count to idea.log.
 * - Every frame is copied whole ([WholeFrames]), so zooming leaves nothing of the earlier picture behind.
 * - A gentle pinch on a touchpad counts in versions of IntelliJ that drop small wheel steps ([WheelSteps]); on a Mac a pinch is no
 *   wheel step but a gesture of its own ([PinchZoom]).
 * - It follows the IDE's light or dark theme.
 * - A diagram handed in while the tab is hidden (a flow picked in the Flows tab) is drawn when the tab shows again:
 *   drawn while hidden, the old drawing stayed under the new one (Chromium holds back a hidden page's animation frames).
 *
 * Only built when JCEF is supported (`JBCefApp.isSupported()`).
 */
internal class FlowLensBrowser(parent: Disposable, private val onHit: (DiagramHit) -> Unit, private val onStep: (StepPress) -> Unit = {}) : DiagramView {

    private val browser: JBCefBrowser = JBCefBrowser.createBuilder()
        .setEnableOpenDevToolsMenuItem(false)
        .setOSRHandlerFactory(WholeFrames)
        .build()
    private val query: JBCefJSQuery = JBCefJSQuery.create(browser as JBCefBrowserBase)

    /** Set when [parent] is disposed: a delayed action that comes after it does nothing. */
    private var disposed = false

    /** The theme the page starts in: written in its address. */
    private val startDark = isDark()

    private val host = FlowLensHost(
        pageDark = startDark,
        run = ::runScript,
        showing = { browser.component.isShowing },
        dark = ::isDark,
        repaintWhole = { runScript(DiagramBridge.repaintScript()) },
        later = { delay, action ->
            Timer(delay) { if (!disposed) action() }.apply { isRepeats = false }.start()
        },
    )

    private val requests = AtomicInteger()
    private val blocked = AtomicInteger()

    override val component: JComponent = PinchZoom(browser.component) { factor, at -> runScript(DiagramBridge.pinchScript(factor, at.x, at.y)) }

    init {
        Disposer.register(parent) { disposed = true }
        Disposer.register(parent, browser)
        Disposer.register(browser, query)
        query.addHandler { message ->
            val press = DiagramBridge.stepPress(message)
            when {
                message == DiagramBridge.DRAWN -> onUiThread { host.drawn() }
                press != null -> onUiThread { onStep(press) }
                else -> DiagramBridge.parse(message)?.let { hit -> onUiThread { onHit(hit) } }
            }
            null
        }
        val client = browser.jbCefClient
        client.addRequestHandler(LocalOnly(), browser.cefBrowser)
        client.addLoadHandler(object : CefLoadHandlerAdapter() {
            override fun onLoadEnd(cefBrowser: CefBrowser?, frame: CefFrame?, httpStatusCode: Int) {
                if (frame?.isMain == true) onUiThread { pageLoaded() }
            }
        }, browser.cefBrowser)
        ApplicationManager.getApplication().messageBus.connect(parent).subscribe(
            LafManagerListener.TOPIC,
            LafManagerListener { host.themeChanged() },
        )
        browser.component.addHierarchyListener { event ->
            if (event.changeFlags and HierarchyEvent.SHOWING_CHANGED.toLong() != 0L && browser.component.isShowing) host.shown()
        }
        if (WheelSteps.neededIn(ApplicationInfo.getInstance().build.baselineVersion)) WheelSteps.collect(browser.cefBrowser.uiComponent)
        browser.loadURL(FlowLensPage.url(page, startDark))
    }

    override fun load(source: String, keepView: Boolean, tips: Map<String, String>, step: DiagramStep?) = host.load(source, keepView, tips, step)

    override fun select(selection: DiagramSelection?) = host.select(selection)

    /** The browser reports on threads of its own, also while the project closes. */
    private fun onUiThread(action: () -> Unit) = ApplicationManager.getApplication().invokeLater({ if (!disposed) action() }, ModalityState.any())

    private fun pageLoaded() {
        host.pageLoaded(DiagramBridge.hookScript { variable -> query.inject(variable) })
        LOG.info("Review Buddy: diagram page loaded, ${requests.get()} requests, ${blocked.get()} blocked (anything not file:, data:, blob: or about:)")
    }

    private fun runScript(script: String) = browser.cefBrowser.executeJavaScript(script, browser.cefBrowser.url, 0)

    /** Lets the page load only what is inside its own file. */
    private inner class LocalOnly : CefRequestHandlerAdapter() {

        private val resources = object : CefResourceRequestHandlerAdapter() {
            override fun onBeforeResourceLoad(browser: CefBrowser?, frame: CefFrame?, request: CefRequest?): Boolean {
                requests.incrementAndGet()
                return !allowed(request?.url.orEmpty())
            }
        }

        override fun onBeforeBrowse(browser: CefBrowser?, frame: CefFrame?, request: CefRequest?, userGesture: Boolean, isRedirect: Boolean): Boolean =
            !allowed(request?.url.orEmpty())

        override fun getResourceRequestHandler(
            browser: CefBrowser?,
            frame: CefFrame?,
            request: CefRequest?,
            isNavigation: Boolean,
            isDownload: Boolean,
            requestInitiator: String?,
            disableDefaultHandling: BoolRef?,
        ): CefResourceRequestHandler = resources

        private fun allowed(url: String): Boolean {
            if (FlowLensPage.isLocal(url)) return true
            blocked.incrementAndGet()
            LOG.warn("Review Buddy: blocked a request from the diagram to $url")
            return false
        }
    }

    companion object {
        private val LOG = logger<FlowLensBrowser>()

        private fun isDark() = !JBColor.isBright()

        /**
         * The page, copied once per version into `<system folder>/review-buddy/`: the file name carries a hash of its
         * contents, so a newer plugin never opens an older copy, and a half-written copy is never opened.
         */
        private val page: Path by lazy {
            val bytes = FlowLensBrowser::class.java.getResourceAsStream(FlowLensPage.RESOURCE)!!.use { it.readBytes() }
            val hash = MessageDigest.getInstance("SHA-256").digest(bytes).take(6).joinToString("") { "%02x".format(it) }
            val dir = PathManager.getSystemDir().resolve("review-buddy")
            val file = dir.resolve("flow-lens-$hash.html")
            if (!Files.exists(file) || Files.size(file) != bytes.size.toLong()) {
                Files.createDirectories(dir)
                val part = Files.createTempFile(dir, "flow-lens-", ".part")
                Files.write(part, bytes)
                Files.move(part, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
            }
            file
        }
    }

    /**
     * Has IntelliJ copy every frame of a browser whole, so that nothing of an older picture stays on screen.
     *
     * Chromium runs in a process of its own. For each frame it puts the whole picture in shared memory and says which
     * rectangles of it changed. IntelliJ's handler (`JBCefNativeOsrHandler`, seen in 2025.2.6, 2026.2.5 and 2026.3.2) only
     * remembers the last frame and copies its rectangles when Swing paints the next time. Zooming makes frames faster than
     * Swing paints, so the rectangles of a frame in between are never copied, and what it cleared stays: after zooming out,
     * pieces of the larger diagram. A frame that comes with no rectangles is copied whole, so each is handed on with none.
     *
     * When IntelliJ falls back to Chromium inside its own process, no frame is lost, but now and then a rectangle is a few
     * pixels too small. There each frame is handed on with one rectangle: all of it.
     *
     * The handler is wrapped by a [Proxy] rather than a class of ours: what its interfaces hold differs between versions.
     */
    internal object WholeFrames : JBCefOSRHandlerFactory {

        private val INT = Int::class.javaPrimitiveType
        private val BOOLEAN = Boolean::class.javaPrimitiveType

        /** `CefNativeRenderHandler.onPaintWithSharedMem(browser, popup, dirtyRectsCount, memoryName, memoryHandle, width, height)` */
        private val SHARED_MEMORY_PAINT = listOf(CefBrowser::class.java, BOOLEAN, INT, String::class.java, Long::class.javaPrimitiveType, INT, INT)

        /** `CefRenderHandler.onPaint(browser, popup, dirtyRects, buffer, width, height)` */
        private val PAINT = listOf(CefBrowser::class.java, BOOLEAN, Array<Rectangle>::class.java, ByteBuffer::class.java, INT, INT)

        override fun createCefRenderHandler(component: JComponent): CefRenderHandler = whole(super.createCefRenderHandler(component))

        /** [handler], but copying each frame whole. */
        fun whole(handler: CefRenderHandler): CefRenderHandler =
            Proxy.newProxyInstance(handler.javaClass.classLoader, interfacesOf(handler.javaClass).toTypedArray()) { proxy, method, args ->
                if (method.name == "equals" && args?.size == 1) return@newProxyInstance proxy === args[0]
                when {
                    method.isCalled("onPaintWithSharedMem", SHARED_MEMORY_PAINT) -> args[2] = 0
                    method.isCalled("onPaint", PAINT) -> args[2] = arrayOf(Rectangle(0, 0, args[4] as Int, args[5] as Int))
                }
                try {
                    method.invoke(handler, *(args ?: emptyArray()))
                } catch (e: InvocationTargetException) {
                    throw e.targetException
                }
            } as CefRenderHandler

        private fun Method.isCalled(name: String, parameters: List<Class<*>?>) = this.name == name && parameterTypes.toList() == parameters

        private fun interfacesOf(type: Class<*>): Set<Class<*>> =
            generateSequence(type) { it.superclass }.flatMap { it.interfaces.asSequence() }.filter { Modifier.isPublic(it.modifiers) }.toSet()
    }
}
