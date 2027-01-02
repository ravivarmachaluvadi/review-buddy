package io.github.ravivarmachaluvadi.reviewbuddy.diagram

import junit.framework.TestCase

/**
 * The copy of Flow Lens inside the plugin (`scripts/sync-flow-lens.ps1` writes it from personal-apps). The plugin must
 * build without personal-apps on disk, so the copy is committed; these checks say which commit it came from, that it has
 * the embed mode the Diagram tab talks to, and that it loads nothing from outside itself.
 */
class FlowLensResourceTest : TestCase() {

    private val page: String by lazy {
        val stream = javaClass.getResourceAsStream("/web/flow-lens.html")
        assertNotNull("src/main/resources/web/flow-lens.html is missing: run scripts/sync-flow-lens.ps1", stream)
        stream!!.use { it.readBytes().toString(Charsets.UTF_8) }
    }

    fun testItSaysWhichPersonalAppsCommitItCameFrom() {
        val lines = page.lineSequence().take(3).toList()
        assertEquals("<!doctype html>", lines[0].lowercase())
        assertTrue(lines[1], Regex("""<!-- Flow Lens from personal-apps commit [0-9a-f]{40}, written by scripts/sync-flow-lens\.ps1 on \d{4}-\d{2}-\d{2}\. Don't edit it here\. -->""").matches(lines[1]))
    }

    fun testItHasTheEmbedModeTheDiagramTabUses() {
        assertTrue("embed mode switch", "embed=1" in page || "get('embed')" in page)
        listOf("window.FlowLens", "load:", "select:", "pinch:", "onOpen:", "onWalk:", "onStep:").forEach { assertTrue("missing $it", it in page) }
    }

    /** Phase 7i. What typing there does is checked in personal-apps (check-flow-lens.py). */
    fun testTheZoomIsAFieldToTypeIn() {
        assertTrue(Regex("""<input id="zoomLbl"[^>]* aria-label="Zoom in percent"""").containsMatchIn(page))
    }

    fun testItHasMermaidInsideAndLoadsNothingFromOutside() {
        val own = Regex("""<script id="mermaid-lib">[\s\S]*?</script>""").replace(page, "")
        assertTrue("Mermaid is written into the file", page.length - own.length > 3_000_000)
        val outside = Regex("""<(?:script|link|img|iframe)\b[^>]*\b(?:src|href)="(?!data:)[^"]*"""").findAll(own).map { it.value }.toList()
        assertEquals(emptyList<String>(), outside)
    }
}
