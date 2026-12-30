package io.github.ravivarmachaluvadi.reviewbuddy.ui

import com.intellij.openapi.application.PathManager
import com.intellij.ui.jcef.JBCefApp
import io.github.ravivarmachaluvadi.reviewbuddy.diagram.Diagram
import io.github.ravivarmachaluvadi.reviewbuddy.diagram.FlowLensPage
import java.nio.file.Files
import java.nio.file.Path

/** What the Diagram and "Flow from here" tabs share: whether JCEF is there, and the page "Open in Browser" writes. */
internal object DiagramPages {

    const val FALLBACK_NOTE = "Diagrams are drawn in JCEF, the IDE's built-in browser, which this IDE doesn't have. " +
        "Copy the Mermaid text, or open it in your browser."

    /** The two kinds of picture, as both tabs offer them. */
    val KINDS = arrayOf("Flowchart", "Sequence diagram")

    /** JCEF can be switched off, or (from 2026.2, where it is a plugin) missing altogether: then the text is shown. */
    fun jcefAvailable(): Boolean = try {
        JBCefApp.isSupported()
    } catch (missing: LinkageError) {
        false
    }

    /**
     * Writes Flow Lens with [diagram] in (the full page, not the embed mode) to
     * `<system folder>/review-buddy/diagrams/<prefix><title>-<kind>.html`, for the system browser to open.
     */
    fun writeBrowserPage(diagram: Diagram, prefix: String = ""): Path {
        val page = DiagramPages::class.java.getResourceAsStream(FlowLensPage.RESOURCE)!!.use { it.readBytes().toString(Charsets.UTF_8) }
        val name = diagram.title.replace(Regex("[^A-Za-z0-9]+"), "-").trim('-').take(60).ifEmpty { "diagram" }
        val dir = PathManager.getSystemDir().resolve("review-buddy").resolve("diagrams")
        Files.createDirectories(dir)
        val file = dir.resolve("$prefix$name-${diagram.kind.name.lowercase()}.html")
        Files.writeString(file, FlowLensPage.withSource(page, diagram.source, diagram.tips))
        return file
    }
}
