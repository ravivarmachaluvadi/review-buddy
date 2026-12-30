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

    /** Phase 7d: the texts shown on hover belong to the drawing, also when the page loads after it, and when it loads again. */
    @Test
    fun aPageThatLoadsLaterGetsTheHoverTextsToo() {
        val host = host()
        val tips = mapOf("L_a_b_0" to "if n > 1")
        host.load("flowchart TD\n  a --> b", keepView = true, tips)
        host.pageLoaded("hook")
        val drawn = listOf("hook", DiagramBridge.loadScript("flowchart TD\n  a --> b", keepView = false, tips))
        assertTrue(drawn.last(), "if n" in drawn.last())
        assertEquals(drawn, scripts)
        scripts.clear()
        host.pageLoaded("hook")
        assertEquals(drawn, scripts)
    }

    // ---- one drawing at a time (phase 7l)

    private fun drawing(name: String, keepView: Boolean = false) = DiagramBridge.loadScript("flowchart TD\n  $name", keepView)

    /** Phase 7j saw it: the page drew each of 145 large flows, a minute and a half behind the picker. */
    @Test
    fun drawingsAskedForWhileThePageDrawsAreDroppedButTheLast() {
        val host = loaded()
        listOf("a", "b", "c", "d").forEach { host.load("flowchart TD\n  $it", keepView = false) }
        assertEquals("the page still draws the first", listOf(drawing("a")), scripts)
        host.drawn()
        assertEquals("nobody waits for b and c any more", listOf(drawing("a"), drawing("d")), scripts)
        host.drawn()
        assertEquals("nothing is left to draw", 2, scripts.size)
        host.load("flowchart TD\n  e", keepView = false)
        assertEquals("a page at rest draws at once", drawing("e"), scripts.last())
    }

    @Test
    fun aBoxIsNotLitInADrawingThatIsAboutToGo() {
        val host = loaded()
        host.load("flowchart TD\n  a", keepView = false)
        host.load("flowchart TD\n  b", keepView = false)
        host.select(DiagramSelection.Box("n1"))
        assertEquals(listOf(drawing("a")), scripts)
    }

    /** A page that never says it has finished must not leave the tab with an old picture for ever. */
    @Test
    fun aPageThatSaysNothingGetsTheNextDrawingAfterAWhile() {
        val host = loaded()
        host.load("flowchart TD\n  a", keepView = false)
        val firstsLimit = due.toList()
        due.clear()
        assertTrue("long enough for a large drawing", firstsLimit.isNotEmpty() && firstsLimit.all { it.first >= 10_000 })
        host.load("flowchart TD\n  b", keepView = false)
        firstsLimit.forEach { it.second() }
        assertEquals(listOf(drawing("a"), drawing("b")), scripts)
        host.load("flowchart TD\n  c", keepView = false)
        firstsLimit.forEach { it.second() }
        assertEquals("the first one's limit says nothing about the second", 2, scripts.size)
        host.drawn()
        assertEquals(drawing("c"), scripts.last())
    }

    @Test
    fun aPageThatReloadsWhileItDrawsStartsAgain() {
        val host = loaded()
        host.load("flowchart TD\n  a", keepView = false)
        scripts.clear()
        host.pageLoaded("hook")
        assertEquals(listOf("hook", drawing("a")), scripts)
    }

    /** The last one keeps the zoom of the drawing before it, which was never on screen: it starts fitted to the tab. */
    @Test
    fun aDrawingThatReplacesADroppedOneOfAnotherDiagramDoesNotKeepTheView() {
        val host = loaded()
        showing = false
        host.load("flowchart TD\n  another", keepView = false)
        host.load("flowchart TD\n  another\n  again", keepView = true)
        showing = true
        host.shown()
        assertEquals(listOf(drawing("another\n  again", keepView = false)), scripts)
    }

    @Test
    fun theSameDiagramDrawnAgainWhileHiddenKeepsTheView() {
        val host = loaded()
        showing = false
        host.load("flowchart TD\n  a", keepView = true)
        host.load("flowchart TD\n  a\n  b", keepView = true)
        showing = true
        host.shown()
        assertEquals(listOf(drawing("a\n  b", keepView = true)), scripts)
    }
}
