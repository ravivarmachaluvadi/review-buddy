package io.github.ravivarmachaluvadi.reviewbuddy.ui

import io.github.ravivarmachaluvadi.reviewbuddy.diagram.DiagramBridge
import io.github.ravivarmachaluvadi.reviewbuddy.diagram.DiagramSelection

/**
 * What [FlowLensBrowser] tells the Flow Lens page, and when, kept apart from JCEF so a test can drive it (a headless IDE
 * has no JCEF). UI thread only.
 *
 * @param pageDark the theme written in the page's address, which the page starts in
 * @param run runs a script in the page
 * @param showing whether the browser is on screen
 * @param dark whether the IDE's theme is dark now
 * @param repaintWhole makes the browser paint its whole view again
 * @param later runs an action on the UI thread after a delay in milliseconds
 */
internal class FlowLensHost(
    private val pageDark: Boolean,
    private val run: (String) -> Unit,
    private val showing: () -> Boolean,
    private val dark: () -> Boolean,
    private val repaintWhole: () -> Unit,
    private val later: (Int, () -> Unit) -> Unit,
) {
    /** True once the page has loaded and can be told things. */
    var loaded = false
        private set

    /** The diagram the page should show: drawn again if the page reloads. */
    private var source: String? = null

    /** A drawing held back while the browser is hidden; null when the page shows [source] already. */
    private var pending: String? = null

    /** The theme the page is in. */
    private var pageIsDark = pageDark

    /** Set when the page changed theme and the browser hasn't painted its whole view since. */
    private var repaintOwed = false

    fun load(source: String, keepView: Boolean) {
        this.source = source
        pending = DiagramBridge.loadScript(source, keepView)
        flush()
    }

    /** Ignored while a drawing is held back: it would light a box in the drawing that is about to go. */
    fun select(selection: DiagramSelection?) {
        if (loaded && pending == null && showing()) run(DiagramBridge.selectScript(selection))
    }

    /** The browser came on screen. */
    fun shown() {
        flush()
        // A moment later: a browser just put on screen may not paint yet
        if (repaintOwed) later(REPAINT_AFTER_MS, ::repaintIfOwed)
    }

    /**
     * The page has loaded (again, if it reloaded); [hook] connects its clicks to the IDE. The page starts in the theme its
     * address names, written when the tab was built, so it is told the IDE's before it draws anything.
     */
    fun pageLoaded(hook: String) {
        loaded = true
        pageIsDark = pageDark
        run(hook)
        tellTheme()
        source?.let { pending = DiagramBridge.loadScript(it, keepView = false) }
        flush()
    }

    /** The IDE's theme changed; a page not loaded yet is told when it loads. */
    fun themeChanged() {
        if (loaded) tellTheme()
    }

    /**
     * Tells the page the IDE's theme, if it is in the other one. The page recolours at once, but in `runIde` (IntelliJ
     * 2025.2.6) the browser then painted only the diagram again in 3 of 5 switches, leaving the rest of the page in the
     * old theme until a resize; so the whole view is painted again a moment later, as a resize does.
     */
    private fun tellTheme() {
        val now = dark()
        if (now == pageIsDark) return
        pageIsDark = now
        run(DiagramBridge.themeScript(now))
        repaintOwed = true
        later(REPAINT_AFTER_MS, ::repaintIfOwed)
    }

    /** A hidden browser isn't painted: it is painted when it shows ([shown]). */
    private fun repaintIfOwed() {
        if (!repaintOwed || !showing()) return
        repaintOwed = false
        repaintWhole()
    }

    private fun flush() {
        val script = pending ?: return
        if (!loaded || !showing()) return
        pending = null
        run(script)
    }

    private companion object {
        /** Long enough for the page to have recoloured, short enough not to be noticed. */
        const val REPAINT_AFTER_MS = 400
    }
}
