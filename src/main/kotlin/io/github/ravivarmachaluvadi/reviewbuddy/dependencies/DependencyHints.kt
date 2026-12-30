package io.github.ravivarmachaluvadi.reviewbuddy.dependencies

import io.github.ravivarmachaluvadi.reviewbuddy.hints.Hint
import io.github.ravivarmachaluvadi.reviewbuddy.hints.HintKind

/**
 * The versions of other people's code that a branch changes in a Maven project, one hint per changed text: the old and the
 * new version, how big the jump is, and which modules get it. "org.apache.zookeeper:zookeeper 3.8.0 → 3.8.3 (patch), profile
 * zk-3.8 · used by registry-zookeeper · 7 more modules get it through that one".
 *
 * Versions are compared after the properties are filled in, so a number moved into a property is no change, and a version
 * left out so that a BOM's counts is one. No hint for the project's own version, nor for a dependency added or removed.
 */
object DependencyHints {

    /**
     * @param base every pom at the branch point, by path, and [branch] every pom on the branch
     * @param changed the poms the branch changed: where each is, to where it was
     */
    fun find(base: Map<String, String>, branch: Map<String, String>, changed: Map<String, String>, outside: LocalMavenRepository): List<Hint> {
        val movedTo = changed.entries.associate { (path, before) -> before to path }
        val now = branch.mapNotNull { (path, text) -> PomReader.parse(path, text) }
        val same = now.associateBy { it.path }
        // Under its new path, so that both sides of a moved pom are compared; an unchanged pom isn't read twice
        val before = base.mapNotNull { (path, text) ->
            val here = movedTo[path] ?: path
            same[here]?.takeIf { branch[here] == text } ?: PomReader.parse(here, text)
        }
        val old = MavenProject(before, outside::pom)
        // The new version of a BOM is often not downloaded yet. Which libraries it sets is in the old one as well
        val oldVersions = outsideVersions(before)
        val new = MavenProject(now) { group, artifact, version ->
            outside.pom(group, artifact, version) ?: oldVersions["$group:$artifact"]?.let { outside.pom(group, artifact, it) }
        }
        return Comparison(old, new, changed.keys, branch.values).hints()
    }

    /** The BOMs and parents that [poms] name, with the versions they give them. */
    private fun outsideVersions(poms: List<PomFile>): Map<String, String> {
        val project = MavenProject(poms) { _, _, _ -> null }
        return poms.flatMap { pom ->
            (pom.entries.filter { it.isImport } + listOfNotNull(pom.parent)).mapNotNull { entry -> entry.version?.let { project.library(entry) to project.resolve(it, pom).text } }
        }.toMap()
    }
}

private class Comparison(private val old: MavenProject, private val new: MavenProject, private val changed: Set<String>, private val texts: Collection<String>) {

    /** One changed text, and every library whose version it decides. [on]: the profile it is in, when that is off by default. */
    private class Change(val place: VersionPlace, val on: ProfileRef?, val old: String, val new: String) {
        val libraries = LinkedHashMap<String, LibraryKind>()

        /** Pom and library of each dependency that was seen to change with it. */
        val seenIn = HashSet<Pair<String, String>>()
    }

    private val changes = LinkedHashMap<VersionPlace, Change>()

    fun hints(): List<Hint> {
        // Versions as they are normally, then with each changed profile on that is off by default
        val offByDefault = changed.mapNotNull(new::pom).flatMap { pom ->
            (pom.properties.map { it.profile } + pom.entries.map { it.profile }).filterNotNull().distinct().filter { it !in pom.defaultProfiles }.map { ProfileRef(pom.path, it) }
        }
        for (on in listOf(null) + offByDefault) {
            // First, so that the hint of a BOM shows the BOM's versions and not those of a library it sets
            new.poms.forEach { writtenVersions(it, on) }
            new.poms.forEach { usedVersions(it, on) }
        }
        return changes.values.filter { it.libraries.isNotEmpty() }.map { hint(it.place, text(it)) } + unknownProperties()
    }

    /** The versions written in [pom], and those its outside parent writes with a property the project sets itself. */
    private fun writtenVersions(pom: PomFile, on: ProfileRef?) {
        for (entry in pom.entries + listOfNotNull(pom.parent)) {
            if (entry.version == null) continue
            val place = new.place(entry)
            val oldEntry = old.entry(place) ?: continue
            val oldPom = old.pom(pom.path) ?: return
            val profile = entry.profile?.let { ProfileRef(pom.path, it) } ?: on
            val before = oldEntry.version?.let { old.resolve(it, oldPom, profile) } ?: continue
            val after = new.resolve(entry.version, pom, profile)
            record(place.library, kind(entry), before, after, on) { changedPlace(after.properties) ?: place }
        }
        val oldPom = old.pom(pom.path) ?: return
        for (parent in new.withParents(pom).filterNot { it.inProject }) {
            for (entry in parent.entries) {
                if (entry.section != PomSection.MANAGED || entry.version == null || "\${" !in entry.version) continue
                val after = new.resolve(entry.version, pom, on)
                val place = changedPlace(after.properties) ?: continue
                val library = "${new.resolve(entry.group, pom).text}:${new.resolve(entry.artifact, pom).text}"
                record(library, kind(entry), old.resolve(entry.version, oldPom, on), after, on) { place }
            }
        }
    }

    /** The versions [pom]'s dependencies come to: a change can also be a version left out, or a property set in a module. */
    private fun usedVersions(pom: PomFile, on: ProfileRef?) {
        val oldPom = old.pom(pom.path) ?: return
        val before = old.uses(oldPom, on).associateBy { it.library to it.declared.type }
        for (use in new.uses(pom, on)) {
            val was = before[use.library to use.declared.type] ?: continue
            if (use.version == null || was.version == null) continue
            record(use.library, null, was.version, use.version, on) {
                val written = use.places.filterIsInstance<EntryPlace>()
                changedPlace(use.places.filterIsInstance<PropertyPlace>())
                    // The BOM's or parent's own version changed: that is a hint of its own, not one for each library
                    ?: if (use.outside != null && was.outside?.let(old::place) == new.place(use.outside)) null
                    else written.firstOrNull { use.outside == null && isChanged(it) }
                        ?: new.place(use.declared).takeIf(::isChanged)
                        // Or a text the branch dropped, so that a parent's counts now
                        ?: was.places.lastOrNull(::isGone)
            }?.seenIn?.add(pom.path to use.library)
        }
    }

    /** [kind] is null for a library that is used: it is named, unless the change is a BOM's or parent's, which stands for all it sets. */
    private fun record(library: String, kind: LibraryKind?, before: Resolved, after: Resolved, on: ProfileRef?, where: () -> VersionPlace?): Change? {
        if (before.text == after.text || !before.known || !after.known || old.isOwn(library) || new.isOwn(library)) return null
        val place = where() ?: return null
        // With a profile on, everything else has been compared already
        if (on != null && profile(place) != on) return null
        val change = changes.getOrPut(place) { Change(place, on, before.text, after.text) }
        val standsForAll = change.libraries.values.any { it == LibraryKind.BOM || it == LibraryKind.PARENT }
        if (kind != null || !standsForAll) change.libraries.putIfAbsent(library, kind ?: LibraryKind.LIBRARY)
        return change
    }

    /** Of the properties a version goes through, the innermost whose value the branch changed. */
    private fun changedPlace(properties: List<PropertyPlace>): PropertyPlace? =
        properties.lastOrNull { new.property(it)?.value != old.property(it)?.value }

    private fun isChanged(place: EntryPlace): Boolean = new.entry(place)?.version != old.entry(place)?.version

    private fun isGone(place: VersionPlace): Boolean = when (place) {
        is PropertyPlace -> new.property(place) == null
        is EntryPlace -> new.entry(place) == null
    }

    private fun profile(place: VersionPlace): ProfileRef? = when (place) {
        is PropertyPlace -> place.profile?.let { ProfileRef(place.path, it) }
        is EntryPlace -> place.profile?.let { ProfileRef(place.path, it) }
    }

    private fun kind(entry: PomEntry) = when {
        entry.isImport -> LibraryKind.BOM
        entry.section == PomSection.PARENT -> LibraryKind.PARENT
        entry.section == PomSection.PLUGIN || entry.section == PomSection.MANAGED_PLUGIN -> LibraryKind.PLUGIN
        else -> LibraryKind.LIBRARY
    }

    private fun hint(place: VersionPlace, text: String): Hint {
        val (path, line, oldLine) = when (place) {
            is PropertyPlace -> Triple(place.path, new.property(place)?.line, old.property(place)?.line)
            is EntryPlace -> Triple(place.path, new.entry(place)?.line, old.entry(place)?.line)
        }
        return Hint(HintKind.DEPENDENCY_VERSION, text, path, line, oldLine)
    }

    // What the reviewer reads

    private fun text(change: Change): String {
        val main = change.libraries.values.min()
        val profile = profile(change.place)?.let { ", profile ${it.id}" }.orEmpty()
        return VersionWords.change(change.libraries, change.old, change.new, profile, (change.place as? PropertyPlace)?.name, reach(change, main))
    }

    /** Who gets the new version: the modules that name the library, those that get it through them, and those only in tests. */
    private fun reach(change: Change, main: LibraryKind): List<String> {
        if (main == LibraryKind.PLUGIN) return listOf("runs in the build, not in the application")
        val many = main != LibraryKind.LIBRARY // a BOM or parent, which stands for many libraries
        val uses = new.poms.associateWith { new.uses(it, change.on) }
        fun gets(pom: PomFile, use: LibraryUse) = change.place in use.places || pom.path to use.library in change.seenIn
        val modules = new.poms.filter(new::isModule)
        val using = modules.filter { pom -> uses.getValue(pom).any { gets(pom, it) && it.scope != "test" } }

        // On from module to module, as long as the library is handed on
        val reached = new.poms.filterTo(LinkedHashSet()) { pom -> uses.getValue(pom).any { gets(pom, it) && it.handedOn } }
        fun isThrough(use: LibraryUse) = reached.any { use.library == "${it.group}:${it.artifact}" } && (many || !change.libraries.keys.all(use::excludes))
        do {
            val grew = reached.addAll(new.poms.filter { pom -> uses.getValue(pom).any { it.handedOn && isThrough(it) } })
        } while (grew)
        val through = modules.filter { pom -> pom !in using && (pom in reached || uses.getValue(pom).any { it.inApplication && isThrough(it) }) }
        val inTests = modules.filter { pom -> pom !in using && pom !in through && uses.getValue(pom).any { gets(pom, it) } }

        val unsure = many && uses.values.any { all -> all.any { change.place in it.undecided } }
        return VersionWords.reach(many, using.map { it.artifact }, through.size, inTests.map { it.artifact }, unsure)
    }

    /**
     * A property for the outside parent, such as Spring Boot's `jackson.version`, when that parent's file isn't on this
     * computer: what it is for can't be told, but it is a version and it changed.
     */
    private fun unknownProperties(): List<Hint> = changed.mapNotNull(new::pom).flatMap { pom ->
        val parent = new.missingParent(pom) ?: return@flatMap emptyList()
        pom.properties.mapNotNull { property ->
            val place = PropertyPlace(pom.path, property.profile, property.name)
            val before = old.property(place)?.value ?: return@mapNotNull null
            if (before == property.value || place in changes || !property.name.endsWith(".version") || property.name == "java.version") return@mapNotNull null
            if (VersionJump.label(before, property.value) == null || texts.any { "\${${property.name}}" in it }) return@mapNotNull null
            hint(
                place, "${property.name} $before → ${property.value}${VersionWords.jump(before, property.value)} · no pom of this project uses it by name: " +
                    "it may be for the parent ${new.library(parent)}",
            )
        }
    }
}
