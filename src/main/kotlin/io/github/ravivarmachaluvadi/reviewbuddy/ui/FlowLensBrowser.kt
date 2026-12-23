package io.github.ravivarmachaluvadi.reviewbuddy.ui

import com.intellij.ide.ui.LafManagerListener
import com.intellij.openapi.Disposable
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.ModalityState
import com.intellij.openapi.application.PathManager
import com.intellij.openapi.diagnostic.logger
import com.intellij.openapi.util.Disposer
import com.intellij.ui.JBColor
import com.intellij.ui.jcef.JBCefBrowser
import com.intellij.ui.jcef.JBCefBrowserBase
import com.intellij.ui.jcef.JBCefJSQuery
import io.github.ravivarmachaluvadi.reviewbuddy.diagram.DiagramBridge
import io.github.ravivarmachaluvadi.reviewbuddy.diagram.DiagramHit
import io.github.ravivarmachaluvadi.reviewbuddy.diagram.DiagramSelection
import io.github.ravivarmachaluvadi.reviewbuddy.diagram.FlowLensPage
import org.cef.browser.CefBrowser
import org.cef.browser.CefFrame
import org.cef.handler.CefLoadHandlerAdapter
import org.cef.handler.CefRequestHandlerAdapter
import org.cef.handler.CefResourceRequestHandler
import org.cef.handler.CefResourceRequestHandlerAdapter
import org.cef.misc.BoolRef
import org.cef.network.CefRequest
import java.awt.event.HierarchyEvent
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

    /** Draws [source]; [keepView] keeps the zoom and position, for a redraw of the same diagram. */
    fun load(source: String, keepView: Boolean)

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
 * - It follows the IDE's light or dark theme.
 * - A diagram handed in while the tab is hidden (a flow picked in the Flows tab) is drawn when the tab shows again:
 *   drawn while hidden, the old drawing stayed under the new one (Chromium holds back a hidden page's animation frames).
 *
 * Only built when JCEF is supported (`JBCefApp.isSupported()`).
 */
internal class FlowLensBrowser(parent: Disposable, private val onHit: (DiagramHit) -> Unit) : DiagramView {

    private val browser: JBCefBrowser = JBCefBrowser.createBuilder().setEnableOpenDevToolsMenuItem(false).build()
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

    override val component: JComponent get() = browser.component

    init {
        Disposer.register(parent) { disposed = true }
        Disposer.register(parent, browser)
        Disposer.register(browser, query)
        query.addHandler { message ->
            DiagramBridge.parse(message)?.let { hit -> ApplicationManager.getApplication().invokeLater({ onHit(hit) }, ModalityState.any()) }
            null
        }
        val client = browser.jbCefClient
        client.addRequestHandler(LocalOnly(), browser.cefBrowser)
        client.addLoadHandler(object : CefLoadHandlerAdapter() {
            override fun onLoadEnd(cefBrowser: CefBrowser?, frame: CefFrame?, httpStatusCode: Int) {
                if (frame?.isMain == true) ApplicationManager.getApplication().invokeLater({ pageLoaded() }, ModalityState.any())
            }
        }, browser.cefBrowser)
        ApplicationManager.getApplication().messageBus.connect(parent).subscribe(
            LafManagerListener.TOPIC,
            LafManagerListener { host.themeChanged() },
        )
        browser.component.addHierarchyListener { event ->
            if (event.changeFlags and HierarchyEvent.SHOWING_CHANGED.toLong() != 0L && browser.component.isShowing) host.shown()
        }
        browser.loadURL(FlowLensPage.url(page, startDark))
    }

    override fun load(source: String, keepView: Boolean) = host.load(source, keepView)

    override fun select(selection: DiagramSelection?) = host.select(selection)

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
}
