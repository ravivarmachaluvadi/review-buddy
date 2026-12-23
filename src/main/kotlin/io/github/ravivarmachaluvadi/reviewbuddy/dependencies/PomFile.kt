package io.github.ravivarmachaluvadi.reviewbuddy.dependencies

import java.io.StringReader
import javax.xml.stream.XMLInputFactory
import javax.xml.stream.XMLStreamConstants
import javax.xml.stream.XMLStreamException

/** Where in a pom a version is written. */
enum class PomSection { PARENT, DEPENDENCY, MANAGED, PLUGIN, MANAGED_PLUGIN }

/** A property of a pom, main or of one of its profiles. Its value may hold other properties: `${netty4.version}`. */
data class PomProperty(val path: String, val profile: String?, val name: String, val value: String, val line: Int)

/**
 * The parent, a dependency, a managed dependency or a plugin, with its texts as written (`${zookeeper.version}`).
 *
 * @param path the pom it is in
 * @param profile the profile it is in, or null
 * @param line 0-based line of its version, or of its name when it has none
 * @param exclusions `group:artifact` of what it leaves out, `*` for any
 */
data class PomEntry(
    val path: String,
    val section: PomSection,
    val profile: String?,
    val group: String,
    val artifact: String,
    val version: String?,
    val line: Int,
    val type: String = "jar",
    val scope: String? = null,
    val optional: Boolean = false,
    val exclusions: List<String> = emptyList(),
) {
    /** A list of versions taken over from another pom: a BOM. */
    val isImport: Boolean get() = section == PomSection.MANAGED && scope == "import"
}

/** One `pom.xml` as written: nothing is taken from its parent and no property is filled in ([MavenProject] does that). */
class PomFile(
    val path: String,
    /** False for a downloaded library's pom, which no hint is about. */
    val inProject: Boolean,
    val group: String?,
    val artifact: String,
    val version: String?,
    val packaging: String,
    val hasModules: Boolean,
    val parent: PomEntry?,
    val properties: List<PomProperty>,
    val entries: List<PomEntry>,
    /** The profiles that are on unless another one is chosen. */
    val defaultProfiles: Set<String>,
)

/** Reads a pom from its text alone. */
object PomReader {

    /** Null when [text] isn't a pom, or not well-formed (a file in the middle of an edit). */
    fun parse(path: String, text: String, inProject: Boolean = true): PomFile? {
        val project = Xml.parse(text)?.takeIf { it.name == "project" } ?: return null
        val artifact = project.text("artifactId") ?: return null
        val properties = ArrayList<PomProperty>()
        val entries = ArrayList<PomEntry>()
        val defaults = HashSet<String>()

        fun read(from: Xml, profile: String?) {
            from.child("properties")?.children?.mapTo(properties) { PomProperty(path, profile, it.name, it.text, it.line) }
            from.list("dependencies", "dependency").mapNotNullTo(entries) { entry(path, PomSection.DEPENDENCY, profile, it) }
            from.child("dependencyManagement")?.list("dependencies", "dependency")?.mapNotNullTo(entries) { entry(path, PomSection.MANAGED, profile, it) }
            val build = from.child("build") ?: return
            build.list("plugins", "plugin").mapNotNullTo(entries) { entry(path, PomSection.PLUGIN, profile, it) }
            build.child("pluginManagement")?.list("plugins", "plugin")?.mapNotNullTo(entries) { entry(path, PomSection.MANAGED_PLUGIN, profile, it) }
        }
        read(project, null)
        project.list("profiles", "profile").forEachIndexed { index, profile ->
            val id = profile.text("id") ?: "#${index + 1}"
            if (profile.child("activation")?.text("activeByDefault") == "true") defaults += id
            read(profile, id)
        }
        val parent = project.child("parent")?.let { entry(path, PomSection.PARENT, null, it) }
        return PomFile(
            path, inProject, project.text("groupId") ?: parent?.group, artifact, project.text("version") ?: parent?.version,
            project.text("packaging") ?: "jar", project.list("modules", "module").isNotEmpty(), parent,
            lastOfEach(properties) { it.profile to it.name },
            lastOfEach(entries) { listOf(it.section, it.profile, it.group, it.artifact, it.type) },
            defaults,
        )
    }

    /** Listed twice in one pom, the last one counts in Maven (apache/dolphinscheduler's BOM does it with two versions). */
    private fun <T> lastOfEach(items: List<T>, key: (T) -> Any): List<T> = items.asReversed().distinctBy(key).asReversed()

    private fun entry(path: String, section: PomSection, profile: String?, from: Xml): PomEntry? {
        val name = from.child("artifactId") ?: return null
        val version = from.child("version")?.takeIf { it.text.isNotEmpty() }
        return PomEntry(
            path, section, profile,
            // Maven's own plugins may leave their group out
            group = from.text("groupId") ?: if (section == PomSection.PLUGIN || section == PomSection.MANAGED_PLUGIN) "org.apache.maven.plugins" else return null,
            artifact = name.text,
            version = version?.text,
            line = (version ?: name).line,
            type = listOfNotNull(from.text("type") ?: "jar", from.text("classifier")).joinToString(":"),
            scope = from.text("scope"),
            optional = from.text("optional") == "true",
            exclusions = from.list("exclusions", "exclusion").map { "${it.text("groupId") ?: "*"}:${it.text("artifactId") ?: "*"}" },
        )
    }
}

/** An XML element: its name without a prefix, its own trimmed text, and the 0-based line its opening tag ends on. */
internal class Xml(val name: String, val line: Int) {

    val children = ArrayList<Xml>()
    private val content = StringBuilder()
    val text: String get() = content.trim().toString()

    fun child(name: String): Xml? = children.firstOrNull { it.name == name }

    /** The text of the child [name]; null when there is none or it is empty. */
    fun text(name: String): String? = child(name)?.text?.takeIf(String::isNotEmpty)

    fun list(name: String, item: String): List<Xml> = child(name)?.children.orEmpty().filter { it.name == item }

    companion object {

        // The JDK's own parser, not one another plugin may bring. It reads nothing a file points at
        private val factory: XMLInputFactory = XMLInputFactory.newDefaultFactory().apply {
            setProperty(XMLInputFactory.SUPPORT_DTD, false)
            setProperty(XMLInputFactory.IS_SUPPORTING_EXTERNAL_ENTITIES, false)
        }

        /** The top element, or null when [text] isn't well-formed. */
        fun parse(text: String): Xml? {
            val open = ArrayDeque<Xml>()
            var top: Xml? = null
            try {
                val reader = factory.createXMLStreamReader(StringReader(text.removePrefix("\uFEFF")))
                while (reader.hasNext()) {
                    when (reader.next()) {
                        XMLStreamConstants.START_ELEMENT -> {
                            val element = Xml(reader.localName, reader.location.lineNumber - 1)
                            open.lastOrNull()?.children?.add(element) ?: run { top = element }
                            open.addLast(element)
                        }
                        XMLStreamConstants.END_ELEMENT -> open.removeLast()
                        XMLStreamConstants.CHARACTERS, XMLStreamConstants.CDATA -> open.lastOrNull()?.content?.append(reader.text)
                    }
                }
            } catch (_: XMLStreamException) {
                return null
            }
            return top
        }
    }
}
