package io.github.ravivarmachaluvadi.reviewbuddy.dependencies

import io.github.ravivarmachaluvadi.reviewbuddy.hints.Hint
import io.github.ravivarmachaluvadi.reviewbuddy.hints.HintKind
import java.util.TreeMap

/**
 * The versions of other people's code that a branch changes in a Gradle project, one hint per changed text, in the words
 * [DependencyHints] uses for Maven: in `build.gradle` and `build.gradle.kts`, `gradle.properties` and version catalogs.
 *
 * Like there, the version counts and not the text: a number moved into the catalog is no change. No hint for the project's own
 * version, for Java's, nor for a dependency added or removed.
 */
object GradleHints {

    fun isGradleFile(path: String): Boolean =
        GradleProject.isScript(path) || path.endsWith(".versions.toml") || GradleProject.name(path) == "gradle.properties"

    /**
     * @param base every Gradle file at the branch point, by path, and [branch] every one on the branch
     * @param changed the files the branch changed: where each is, to where it was
     * @param outside finds the pom of a library on this computer, for the versions a BOM sets
     */
    fun find(
        base: Map<String, String>,
        branch: Map<String, String>,
        changed: Map<String, String>,
        outside: (group: String, artifact: String, version: String) -> PomFile?,
    ): List<Hint> {
        val movedTo = changed.entries.associate { (path, before) -> before to path }
        val old = GradleProject(base.mapKeys { (path, _) -> movedTo[path] ?: path }, outside)
        // The new version of a BOM is often not downloaded yet. Which libraries it sets is in the old one as well
        val oldVersions = old.modules.flatMap { it.uses }.filter { it.kind == UseKind.BOM && it.version != null }.associate { it.library to it.version!!.text }
        val new = GradleProject(branch) { group, artifact, version ->
            outside(group, artifact, version) ?: oldVersions["$group:$artifact"]?.let { outside(group, artifact, it) }
        }
        return GradleComparison(old, new).hints().sortedWith(compareBy({ it.path }, { it.line }, { it.message }))
    }
}

private class GradleComparison(private val old: GradleProject, private val new: GradleProject) {

    /** One changed text, and every library whose version it decides. */
    private class Change(val old: String, val new: String) {
        val libraries = TreeMap<String, LibraryKind>()

        /** Where the version is seen to change, for one that a BOM sets now. */
        val seenIn = HashSet<GradleUse>()
    }

    private val changes = LinkedHashMap<GradlePlace, Change>()

    fun hints(): List<Hint> {
        val before = old.modules.associateBy { it.id }
        // BOMs first, so that a hint shows the BOM's versions and not those of a library beside it
        for (kinds in listOf(setOf(UseKind.BOM), UseKind.entries.toSet() - UseKind.BOM)) {
            for (module in new.modules) compare(before[module.id] ?: continue, module, kinds)
        }
        val used = changes.map { (place, change) ->
            val main = change.libraries.values.min()
            val name = place.key.takeIf { place.kind == GradlePlace.Kind.VALUE || place.kind == GradlePlace.Kind.CATALOG_VERSION }
            hint(place, VersionWords.change(change.libraries, change.old, change.new, "", name, reach(place, change, main)))
        }
        return used + unused()
    }

    private fun compare(was: GradleModule, now: GradleModule, kinds: Set<UseKind>) {
        val before = was.uses.filter { it.project == null }.groupBy { it.library }
        for (use in now.uses) {
            if (use.kind !in kinds || use.project != null || isOwn(use.library, now)) continue
            val same = before[use.library]?.filter { it.kind == use.kind || it.kind != UseKind.FORCED && use.kind != UseKind.FORCED } ?: continue
            val other = same.firstOrNull { it.kind == use.kind && it.declared.config == use.declared.config } ?: same.firstOrNull { it.kind == use.kind } ?: same.first()
            val (from, to) = (old.version(other) ?: continue) to (new.version(use) ?: continue)
            if (from.text == to.text || !from.known || !to.known) continue
            // The BOM's own version changed: that is a hint of its own, not one for each library
            if (use.version == null && use.bom != null && other.version == null && other.bom?.library == use.bom?.library) continue
            val place = use.places.lastOrNull { new.text(it)?.text != old.text(it)?.text } ?: use.places.last()
            val change = changes.getOrPut(place) { Change(from.text, to.text) }
            change.libraries.merge(use.library, kind(use)) { a, b -> minOf(a, b) }
            change.seenIn += use
        }
    }

    private fun kind(use: GradleUse) = when {
        use.kind == UseKind.PLUGIN -> LibraryKind.PLUGIN
        use.build -> LibraryKind.BUILD
        use.kind == UseKind.BOM -> LibraryKind.BOM
        else -> LibraryKind.LIBRARY
    }

    /** One of the project's own modules, named like a library. */
    private fun isOwn(library: String, module: GradleModule): Boolean {
        val (group, artifact) = library.split(':', limit = 2).let { it[0] to it.getOrNull(1) }
        return module.build.modules.values.any { it.name == artifact } && new.group(module) == group
    }

    /** Who gets the new version: the modules that name the library, those that get it through them, and those with a version of their own. */
    private fun reach(place: GradlePlace, change: Change, main: LibraryKind): List<String> {
        if (main >= LibraryKind.PLUGIN) {
            // What a script does with the property elsewhere may well be for the application
            val read = change.seenIn.flatMap { it.places }.map { it.path }.toSet()
            val other = if (place.kind == GradlePlace.Kind.VALUE) new.wordIn(place.key, read) else null
            return listOfNotNull(VersionWords.IN_THE_BUILD, other?.let { "but ${place.key} is also named in $it" })
        }
        val many = main == LibraryKind.BOM
        fun isHere(use: GradleUse) = !use.build && (place in use.places || use in change.seenIn)
        fun gets(use: GradleUse) = use.kind == UseKind.USE && use.project == null && (isHere(use) || use.version == null && use.bom?.let(::isHere) == true)
        val named = change.libraries.filterValues { it == LibraryKind.LIBRARY }.keys
        // A version a module forces comes before every other one
        fun forcesItsOwn(module: GradleModule) = named.isNotEmpty() &&
            named.all { library -> module.uses.any { it.kind == UseKind.FORCED && it.library == library && !it.build && !isHere(it) } }

        val modules = new.modules.filterNot { it.unknown }
        val naming = modules.filter { module -> module.uses.any { gets(it) && !it.declared.test } }

        // On from module to module, as long as the library is handed on
        val reached = modules.filterTo(LinkedHashSet()) { module -> module.uses.any { gets(it) && it.handedOn } }
        do {
            val grew = reached.addAll(modules.filter { module ->
                module.uses.any { it.handedOn && it.kind == UseKind.USE && it.project in reached && (many || !named.all(it::excludes)) }
            })
        } while (grew)
        val (ownVersion, getting) = (naming + reached).distinct().partition(::forcesItsOwn)
        val using = getting.filter { it in naming }
        val through = getting.size - using.size
        val inTests = modules.filter { module -> module !in naming && module !in reached && module.uses.any(::gets) }
        // Not a platform of the project's own, which only passes the BOM on
        val platforms = modules.flatMap { it.uses }.filter { it.kind == UseKind.BOM }.mapNotNull { it.project }.toSet()
        val importing = modules.filter { module ->
            module !in platforms && module !in naming && module !in reached && module !in inTests &&
                module.uses.any { it.kind == UseKind.BOM && it.declared.notation !is Notation.SpringBoot && !it.declared.test && isHere(it) }
        }
        val forcing = modules.filter { module -> module.uses.any { it.kind == UseKind.FORCED && isHere(it) } }

        val uncertain = new.modules.filter { it.unknown }.any { module -> module.uses.any { gets(it) || it.kind == UseKind.BOM && isHere(it) } } ||
            many && modules.any { module -> module.uses.any { use -> use.undecided.any(::isHere) } }
        val nobody = using.isEmpty() && inTests.isEmpty() && importing.isEmpty()
        val first = when {
            nobody && forcing.isNotEmpty() -> emptyList()
            nobody && uncertain -> listOf("used by modules that can't be told from the build files")
            else -> VersionWords.reach(many, names(using), through, names(inTests), uncertain, names(importing))
        }
        return first + listOfNotNull(
            forcing.takeIf { it.isNotEmpty() }?.let { "forced in ${VersionWords.names(names(it))}" },
            ownVersion.size.takeIf { it > 0 }?.let { if (it == 1) "1 module forces a version of its own" else "$it modules force a version of their own" },
        )
    }

    private fun names(modules: List<GradleModule>): List<String> = modules.map { module ->
        val others = module.build.modules.values.filter { it.name == module.name && !(it.uses.isEmpty() && module.build.hasModulesBelow(it)) }
        when {
            module.path == ":" -> "the root project"
            others.size > 1 -> module.path.removePrefix(":")
            else -> module.name
        }
    }

    /** What changed in a catalog or in `gradle.properties`, but is in no module's dependencies. */
    private fun unused(): List<Hint> {
        val before = old.catalogEntries().associateBy { Triple(it.plugin, it.name, it.accessor) }
        val entries = new.catalogEntries()
        val hints = ArrayList<Hint>()
        for (entry in entries) {
            val from = before[Triple(entry.plugin, entry.name, entry.accessor)]?.version ?: continue
            val place = entry.places.last()
            if (entry.version == null || from == entry.version || place in changes) continue
            val libraries = mapOf(entry.name to if (entry.plugin) LibraryKind.PLUGIN else LibraryKind.LIBRARY)
            val where = if (entry.plugin) VersionWords.IN_THE_BUILD
            else new.namedIn(entry.accessor)?.let { "in no module's dependencies, but named in $it" } ?: "no module found that uses it"
            hints += hint(place, VersionWords.change(libraries, from, entry.version, "", null, listOf(where)))
        }
        old.catalogVersions() // so that the old texts are known
        val tied = entries.flatMap { it.places }.toSet() + changes.keys
        for ((place, version) in new.catalogVersions()) {
            val from = old.text(place)?.text ?: continue
            if (place in tied || from == version.text || javaVersion.containsMatchIn(version.key)) continue
            val script = new.namedIn("versions." + VersionCatalog.accessor(version.key)) ?: continue
            hints += hint(place, "version key ${version.key} $from → ${version.text}${VersionWords.jump(from, version.text)} · named in $script")
        }
        // A property a block of the build's own reads: a version for sure only when its name says so
        old.properties()
        for ((place, now) in new.properties()) {
            val from = old.text(place)?.text ?: continue
            if (place in changes || from == now.text || !place.key.contains("version", ignoreCase = true) || javaVersion.containsMatchIn(place.key)) continue
            val script = new.wordIn(place.key) ?: continue
            if (VersionJump.label(from, now.text) != null) hints += hint(place, "${place.key} $from → ${now.text}${VersionWords.jump(from, now.text)} · named in $script")
        }
        return hints.distinct()
    }

    private fun hint(place: GradlePlace, text: String) = Hint(HintKind.DEPENDENCY_VERSION, text, place.path, new.text(place)?.line, old.text(place)?.line)

    private companion object {
        /** Not somebody else's code: which Java the project is built with. */
        val javaVersion = Regex("^(java|jdk|jvm)", RegexOption.IGNORE_CASE)
    }
}
