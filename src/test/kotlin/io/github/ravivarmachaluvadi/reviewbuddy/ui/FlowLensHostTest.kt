package io.github.ravivarmachaluvadi.reviewbuddy.ui

import io.github.ravivarmachaluvadi.reviewbuddy.diagram.DiagramBridge
import io.github.ravivarmachaluvadi.reviewbuddy.diagram.DiagramSelection
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * What the Diagram and Flow from here tabs tell the Flow Lens page, and when ([FlowLensHost]), with the browser replaced
 * by a record of what it was asked (a headless IDE has no JCEF).
 *
 * Phase 4j-2 found two theme bugs in `runIde` (IntelliJ 2025.2.6, the demo repo):
 * - after a theme switch the page around the diagram sometimes kept the old theme (3 of 5 switches) until the tool window
 *   was resized: the page had the new colours, but the browser hadn't painted them;
 * - a tab first opened after a switch to Light drew Flow Lens dark: the page loads the theme in its address, which was
 *   written when the tab was built, and the switch was skipped because the page hadn't loaded yet.
 */
class FlowLensHostTest {

    private val scripts = ArrayList<String>()
    private var repaints = 0
    private val due = ArrayList<Pair<Int, () -> Unit>>()
    private var showing = true
    private var dark = true

    private fun host(pageDark: Boolean = true) = FlowLensHost(
        pageDark = pageDark,
        run = { scripts += it },
        showing = { showing },
        dark = { dark },
        repaintWhole = { repaints++ },
        later = { delay, action -> due += delay to action },
    )

    /** Runs the delayed actions due so far, as the UI thread would once their time comes. */
    private fun runDue() {
        val now = due.toList()
        due.clear()
        now.forEach { (_, action) -> action() }
    }

    private fun loaded(pageDark: Boolean = true) = host(pageDark).also {
        it.pageLoaded("hook")
        scripts.clear()
    }

    @Test
    fun aPageThatLoadsAfterAThemeSwitchIsToldTheThemeBeforeItDraws() {
        val host = host(pageDark = true)
        host.load("flowchart TD\n  a --> b", keepView = false)
        dark = false
        host.themeChanged() // before the page has loaded: nothing can be told yet
        host.pageLoaded("hook")
        assertEquals(
            listOf("hook", DiagramBridge.themeScript(false), DiagramBridge.loadScript("flowchart TD\n  a --> b", keepView = false)),
            scripts,
        )
    }

    @Test
    fun aPageThatLoadsInTheThemeItWasBuiltWithIsNotToldAgain() {
        val host = host(pageDark = true)
        host.pageLoaded("hook")
        assertEquals(listOf("hook"), scripts)
        assertEquals(0, repaints)
    }

    @Test
    fun aThemeSwitchRepaintsTheWholePageOnceTheSwitchHasHadTimeToDraw() {
        val host = loaded()
        dark = false
        host.themeChanged()
        assertEquals(listOf(DiagramBridge.themeScript(false)), scripts)
        assertEquals("not at once: the page is still drawing the new theme", 0, repaints)
        assertTrue("a repaint is due a moment later", due.isNotEmpty() && due.all { it.first in 200..2000 })
        runDue()
        assertEquals(1, repaints)
    }

    @Test
    fun aThemeSwitchWhileTheTabIsHiddenRepaintsWhenItShows() {
        val host = loaded()
        showing = false
        dark = false
        host.themeChanged()
        runDue()
        assertEquals("a hidden browser isn't painted", 0, repaints)
        showing = true
        host.shown()
        runDue() // a moment after it shows: a browser just put on screen may not paint yet
        assertEquals(1, repaints)
        host.shown()
        runDue()
        assertEquals("only once", 1, repaints)
    }

    @Test
    fun aPageThatReloadsStartsInItsAddresssThemeAndIsToldTheIdesAgain() {
        val host = loaded(pageDark = true)
        dark = false
        host.themeChanged()
        scripts.clear()
        host.pageLoaded("hook") // the page loaded again, from its address: dark
        assertEquals(listOf("hook", DiagramBridge.themeScript(false)), scripts)
    }

    @Test
    fun aSwitchBetweenTwoDarkThemesTellsThePageNothing() {
        val host = loaded()
        host.themeChanged() // Darcula → Dark: the IDE is still dark
        assertEquals(emptyList<String>(), scripts)
        runDue()
        assertEquals(0, repaints)
    }

    @Test
    fun switchingBackAndForthTellsThePageEachTime() {
        val host = loaded()
        dark = false
        host.themeChanged()
        dark = true
        host.themeChanged()
        assertEquals(listOf(DiagramBridge.themeScript(false), DiagramBridge.themeScript(true)), scripts)
        runDue()
        assertTrue("repainted after the last switch", repaints >= 1)
    }

    // ---- what the host did before 4j-2, kept

    @Test
    fun aDrawingHandedInWhileHiddenIsDrawnWhenTheTabShows() {
        val host = loaded()
        showing = false
        host.load("flowchart TD\n  a --> b", keepView = true)
        host.select(DiagramSelection.Box("n1"))
        assertEquals("held back, and no box lit in the drawing that is about to go", emptyList<String>(), scripts)
        showing = true
        host.shown()
        assertEquals(listOf(DiagramBridge.loadScript("flowchart TD\n  a --> b", keepView = true)), scripts)
        host.select(DiagramSelection.Box("n1"))
        assertEquals(DiagramBridge.selectScript(DiagramSelection.Box("n1")), scripts.last())
    }

    @Test
    fun aDrawingAskedForBeforeThePageLoadedIsDrawnWhenItLoads() {
        val host = host()
        host.load("flowchart TD\n  a --> b", keepView = true)
        assertEquals(emptyList<String>(), scripts)
        host.pageLoaded("hook")
        assertEquals(listOf("hook", DiagramBridge.loadScript("flowchart TD\n  a --> b", keepView = false)), scripts)
    }
}
