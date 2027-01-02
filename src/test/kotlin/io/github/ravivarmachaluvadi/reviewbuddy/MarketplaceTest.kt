package io.github.ravivarmachaluvadi.reviewbuddy

import io.github.ravivarmachaluvadi.reviewbuddy.ui.DiagramPanel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.w3c.dom.Element
import javax.xml.parsers.DocumentBuilderFactory

/**
 * What JetBrains' approval guidelines ask of the plugin itself (name, texts, logo), and the licences that must travel with
 * it. They are read from the packed resources, so a file that isn't in the jar fails here and not in JetBrains' review.
 */
class MarketplaceTest {

    /**
     * Where this plugin's own files are, found by the id in its plugin.xml. Asking the class loader for a path alone isn't
     * enough: IntelliJ has a LICENSE and a pluginIcon.svg too, and with ours missing these tests passed on those.
     */
    private val roots: List<String> by lazy {
        DiagramPanel::class.java.classLoader.getResources("META-INF/plugin.xml").toList()
            .filter { "<id>io.github.ravivarmachaluvadi.reviewbuddy</id>" in it.readText() }.map { it.toString().removeSuffix("META-INF/plugin.xml") }
    }

    private fun packed(path: String): String {
        val url = DiagramPanel::class.java.classLoader.getResources(path).toList().find { url -> roots.any { url.toString() == it + path } }
        assertNotNull("$path isn't in the plugin", url)
        return url!!.readText().replace("\r\n", "\n")
    }

    private fun xml(text: String): Element =
        DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(text.byteInputStream()).documentElement

    private val descriptor: Element by lazy { xml(packed("META-INF/plugin.xml")) }

    private fun text(tag: String): String {
        val nodes = descriptor.getElementsByTagName(tag)
        assertEquals("<$tag> in plugin.xml", 1, nodes.length)
        return nodes.item(0).textContent.trim()
    }

    private fun words(html: String) = html.replace(Regex("<[^>]+>"), " ").replace(Regex("\\s+"), " ").trim()

    @Test
    fun theNameFollowsTheRules() {
        val name = text("name")
        assertTrue(name, name.length <= 30 && Regex("[A-Za-z0-9 .()-]+").matches(name))
        assertTrue(name, listOf("plugin", "intellij", "jetbrains", "idea").none { it in name.lowercase() })
    }

    @Test
    fun theDescriptionStartsWithWhatThePluginDoes() {
        val description = words(text("description"))
        assertTrue("the plugin's card shows only the start: $description", description.startsWith("See what a Java branch really changes"))
        assertTrue("${description.length} characters", description.length in 300..2_500)
        // Said there because people decide by it: no AI, nothing sent, and which code it follows
        listOf("sends nothing", "no AI", "Java", "Git").forEach { assertTrue("missing: $it", it in description) }
    }

    /** The page must not forget a tab: 1.0.0's text still named six when there were eight. */
    @Test
    fun theDescriptionNamesEveryTab() {
        val tabs = listOf("Overview", "Flows", "Diagram", "Hints", "What to test", "Tour", "Flow from here", "Entry points", "Table")
        assertEquals(tabs.map { "$it:" }, Regex("<li><b>(.+?)</b>").findAll(text("description")).map { it.groupValues[1] }.toList())
    }

    @Test
    fun theTextsAreWellFormedAndHoldNoPlaceholder() {
        listOf("description", "change-notes").forEach { tag ->
            xml("<all>${text(tag)}</all>") // a tag left open would break the plugin's page
            val bad = Regex("(?i)todo|lorem|placeholder|template|example\\.com|yourcompany|add change notes|most html tags").find(text(tag))
            assertEquals(tag, null, bad?.value)
        }
        assertTrue(words(text("change-notes")).length > 40)
    }

    @Test
    fun theLogoIsAnSvgOf40Pixels() {
        val logos = listOf("META-INF/pluginIcon.svg", "META-INF/pluginIcon_dark.svg").map(::packed)
        logos.forEach { logo ->
            val svg = xml(logo)
            assertEquals(listOf("svg", "40", "40", "0 0 40 40"), listOf(svg.tagName, svg.getAttribute("width"), svg.getAttribute("height"), svg.getAttribute("viewBox")))
            assertTrue("${logo.length} characters", logo.length < 3_000)
            assertTrue("the logo loads something or has text", listOf("<image", "<text", "<script", "href").none { it in logo })
        }
        assertNotEquals("the dark logo is the light one", logos[0], logos[1])
    }

    @Test
    fun theLicenceIsInThePlugin() {
        val licence = packed("META-INF/LICENSE")
        assertTrue(licence.trimStart().startsWith("Apache License\n                           Version 2.0, January 2004"))
        assertTrue("END OF TERMS AND CONDITIONS" in licence)
    }

    /** The one file in the plugin that isn't ours is Mermaid, inside flow-lens.html, and it holds dozens of packages. */
    @Test
    fun theNoticesNameWhatFlowLensBundles() {
        val notices = packed("META-INF/THIRD_PARTY_NOTICES.txt")
        val mermaid = Regex("""/\* Mermaid (\d+\.\d+\.\d+), """).find(packed("web/flow-lens.html"))!!.groupValues[1]
        assertTrue("the notices are for another Mermaid than $mermaid", "mermaid $mermaid" in notices)
        listOf(
            "Copyright (c) 2014 - 2022 Knut Sveidqvist", "Copyright (c) 2026 kepano", "elkjs 0.12.0", "https://github.com/kieler/elkjs",
            "Eclipse Public License", "dompurify 3.4.17", "d3 7.9.0", "chevrotain 13.2.0", "cytoscape 3.34.0", "katex 0.18.11", "lodash-es 4.18.1",
        ).forEach { assertTrue("missing in the notices: $it", it in notices) }
    }
}
