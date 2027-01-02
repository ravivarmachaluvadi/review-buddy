package io.github.ravivarmachaluvadi.reviewbuddy.ui

import io.github.ravivarmachaluvadi.reviewbuddy.diagram.DiagramBridge
import io.github.ravivarmachaluvadi.reviewbuddy.diagram.DiagramSelection
import io.github.ravivarmachaluvadi.reviewbuddy.diagram.DiagramStep

/**
 * What [FlowLensBrowser] tells the Flow Lens page, and when, kept apart from JCEF so a test can drive it (a headless IDE
 * has no JCEF). UI thread only.
 *
 * The page draws one diagram at a time: those asked for meanwhile replace each other, and the last is drawn next. Handed on
 * at once, the page drew each of 145 large flows passed with the arrow key (phase 7j).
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
    private var tips: Map<String, String> = emptyMap()
    private var step: DiagramStep? = null

    /** A drawing the page hasn't been given: the browser is hidden, or the page still draws the one before. Only the last is kept. */
    private var pending: Pending? = null

    /** The page draws, and will say when it has finished ([drawn]). */
    private var drawing = false

    /** Counts the drawings given to the page, so that the time limit of one says nothing about the next. */
    private var given = 0

    /** The theme the page is in. */
    private var pageIsDark = pageDark

    /** Set when the page changed theme and the browser hasn't painted its whole view since. */
    private var repaintOwed = false

    fun load(source: String, keepView: Boolean, tips: Map<String, String> = emptyMap(), step: DiagramStep? = null) {
        this.source = source
        this.tips = tips
        this.step = step
        // The view to keep would be that of the drawing this one replaces, which was never on screen
        pending = Pending(source, keepView && pending?.keepView != false, tips, step)
        flush()
    }

    /** Ignored while a drawing is held back: it would light a box in the drawing that is about to go. */
    fun select(selection: DiagramSelection?) {
        if (loaded && pending == null && showing()) run(DiagramBridge.selectScript(selection))
    }

    /** The page has finished a drawing, or could not draw it. */
    fun drawn() {
        drawing = false
        flush()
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
        drawing = false
        source?.let { pending = Pending(it, keepView = false, tips, step) }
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
        val next = pending ?: return
        if (!loaded || drawing || !showing()) return
        pending = null
        drawing = true
        val mine = ++given
        run(DiagramBridge.loadScript(next.source, next.keepView, next.tips, next.step))
        later(DRAWN_WITHIN_MS) { if (mine == given && drawing) drawn() }
    }

    private class Pending(val source: String, val keepView: Boolean, val tips: Map<String, String>, val step: DiagramStep?)

    private companion object {
        /** A page that has said nothing for so long gets the next drawing all the same: the tab must not keep an old one. */
        const val DRAWN_WITHIN_MS = 30_000

        /** Long enough for the page to have recoloured, short enough not to be noticed. */
        const val REPAINT_AFTER_MS = 400
    }
}
