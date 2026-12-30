package io.github.ravivarmachaluvadi.reviewbuddy.dependencies

/** A profile of one pom. */
data class ProfileRef(val path: String, val id: String)

/** What a hint can point at: the text whose change changed a version. */
sealed interface VersionPlace

data class PropertyPlace(val path: String, val profile: String?, val name: String) : VersionPlace

data class EntryPlace(val path: String, val section: PomSection, val profile: String?, val library: String, val type: String) : VersionPlace

/** A version with its properties filled in, and the [properties] of the project's poms it went through, outermost first. */
class Resolved(val text: String, val properties: List<PropertyPlace>) {

    /** False when a property isn't known here, e.g. one given on the command line. */
    val known: Boolean get() = "\${" !in text
}

/**
 * A dependency of a module, with what its parents and BOMs add to it.
 *
 * @param library `group:artifact`
 * @param version null when it isn't known: set by an outside BOM or parent whose file isn't on this computer
 * @param places every text in the project's poms that decides the version
 * @param outside the outside BOM or parent that sets the version, as the project's pom names it
 * @param undecided the texts that name the outside BOMs and parents that may set it, when it can't be told which one does
 */
class LibraryUse(
    val library: String,
    val declared: PomEntry,
    val version: Resolved?,
    val places: Set<VersionPlace>,
    val outside: PomEntry?,
    val undecided: Set<VersionPlace>,
    val scope: String,
) {
    /** The module's own application has it: not only its tests, and not only the compiler. */
    val inApplication: Boolean get() = (scope == "compile" || scope == "runtime") && !declared.type.startsWith("test-jar") && !declared.type.endsWith(":tests")

    /** Handed on to the modules that depend on this one. An optional one isn't, but the module that names it has it. */
    val handedOn: Boolean get() = inApplication && !declared.optional

    fun excludes(other: String): Boolean = declared.exclusions.any { exclusion ->
        exclusion.split(':').zip(other.split(':')).all { (pattern, name) -> pattern == "*" || pattern == name }
    }
}

/**
 * The modules of a Maven project on one side of the diff, read from their poms' texts: parents, properties, profiles and
 * BOMs put together the way Maven does it, as far as versions need it. [outside] finds a library's pom, or null.
 *
 * A property's value depends on the profile that is on. That is each pom's default one, or [ProfileRef] where a function
 * takes one.
 */
class MavenProject(val poms: List<PomFile>, private val outside: (group: String, artifact: String, version: String) -> PomFile?) {

    private val byName: Map<String, PomFile> = poms.asReversed().associateBy { "${it.group}:${it.artifact}" }
    private val byPath: Map<String, PomFile> = poms.associateBy { it.path }
    private val parents: Set<PomFile> = poms.mapNotNull { it.parent }.mapNotNull { byName["${it.group}:${it.artifact}"] }.toSet()
    private val entries: Map<VersionPlace, PomEntry> by lazy {
        poms.flatMap { pom -> (pom.entries + listOfNotNull(pom.parent)).map { place(it) to it } }.toMap()
    }
    private val chains = HashMap<PomFile, List<PomFile>>()
    private val managed = HashMap<Pair<PomFile, ProfileRef?>, Versions>()

    fun isOwn(library: String): Boolean = library in byName

    fun pom(path: String): PomFile? = byPath[path]

    fun entry(place: VersionPlace): PomEntry? = entries[place]

    fun property(place: PropertyPlace): PomProperty? =
        byPath[place.path]?.properties?.firstOrNull { it.profile == place.profile && it.name == place.name }

    /** Not a pom that only holds what its modules share. */
    fun isModule(pom: PomFile): Boolean = !(pom.packaging == "pom" && (pom.hasModules || pom in parents))

    fun library(entry: PomEntry): String {
        val pom = byPath.getValue(entry.path)
        return "${resolve(entry.group, pom).text}:${resolve(entry.artifact, pom).text}"
    }

    fun place(entry: PomEntry): EntryPlace = EntryPlace(entry.path, entry.section, entry.profile, library(entry), entry.type)

    /** [pom], its parent, the parent's parent, and so on, the ones that can be found. */
    fun withParents(pom: PomFile): List<PomFile> = chains.getOrPut(pom) {
        val chain = LinkedHashSet<PomFile>()
        var next: PomFile? = pom
        while (next != null && chain.add(next)) {
            val parent = next.parent
            next = when {
                parent == null -> null
                next.inProject && isOwn("${parent.group}:${parent.artifact}") -> byName["${parent.group}:${parent.artifact}"]
                else -> parent.version?.let { outside(parent.group, parent.artifact, it) }
            }
        }
        chain.toList()
    }

    /** The parent from outside the project that [pom] or one of its parents names. */
    fun outsideParent(pom: PomFile): PomEntry? =
        withParents(pom).last { it.inProject }.parent?.takeIf { !isOwn("${it.group}:${it.artifact}") }

    /** The outside parent of [pom] whose file, or a parent of it, isn't on this computer. */
    fun missingParent(pom: PomFile): PomEntry? = outsideParent(pom)?.takeIf { withParents(pom).last().parent != null }

    /** [written] with the properties [pom] sees filled in, its own before its parent's. */
    fun resolve(written: String, pom: PomFile, on: ProfileRef? = null): Resolved {
        val used = LinkedHashSet<PropertyPlace>()
        var length = 0
        fun fill(text: String, depth: Int): String = if (depth > DEEPEST) text else reference.replace(text) { match ->
            if (length > LONGEST) return@replace match.value
            val name = match.groupValues[1].trim()
            val property = property(name, pom, on)
            if (property != null && property.path in byPath) used += PropertyPlace(property.path, property.profile, name)
            (property?.value ?: builtIn(name, pom))?.let { length += it.length + 1; fill(it, depth + 1) } ?: match.value
        }
        return Resolved(fill(written, 0), used.toList())
    }

    private fun property(name: String, pom: PomFile, on: ProfileRef?): PomProperty? {
        val chain = withParents(pom)
        for (each in chain) {
            val named = each.properties.filter { it.name == name }
            if (named.isEmpty()) continue
            val profiles = if (on?.path == each.path) setOf(on.id) else each.defaultProfiles
            (named.lastOrNull { it.profile in profiles } ?: named.lastOrNull { it.profile == null })?.let { return it }
        }
        // Only in a profile that isn't on by default: better its value than none
        return chain.firstNotNullOfOrNull { each -> each.properties.firstOrNull { it.name == name } }
    }

    private fun builtIn(name: String, pom: PomFile): String? = when (name) {
        "project.version", "pom.version", "version" -> pom.version
        "project.groupId", "pom.groupId", "groupId" -> pom.group
        "project.artifactId", "pom.artifactId", "artifactId" -> pom.artifact
        "project.parent.version", "parent.version" -> pom.parent?.version
        "project.parent.groupId", "parent.groupId" -> pom.parent?.group
        else -> null
    }

    /** What [pom]'s own dependencies and those of its parents come to. */
    fun uses(pom: PomFile, on: ProfileRef? = null): List<LibraryUse> {
        val versions = versions(pom, on)
        val found = LinkedHashMap<String, LibraryUse>()
        for (declared in withParents(pom).flatMap { it.entries }.filter { it.section == PomSection.DEPENDENCY }) {
            val library = libraryIn(declared, pom)
            found.getOrPut("$library:${declared.type}") { use(library, declared, versions, pom, on) }
        }
        return found.values.toList()
    }

    private fun use(library: String, declared: PomEntry, versions: Versions, pom: PomFile, on: ProfileRef?): LibraryUse {
        val rule = versions.managed[library]
        val scope = declared.scope ?: rule?.entry?.scope ?: "compile"
        val inProject = declared.path in byPath
        if (declared.version != null) {
            val version = resolve(declared.version, pom, declared.profile?.let { ProfileRef(declared.path, it) } ?: on)
            return LibraryUse(library, declared, version, version.properties.toSet() + listOfNotNull(declared.takeIf { inProject }?.let(::place)), null, emptySet(), scope)
        }
        if (rule?.entry?.version != null) {
            val version = resolve(rule.entry.version, rule.seenFrom, on)
            val place = place(rule.outside ?: rule.entry)
            return LibraryUse(library, declared, version, version.properties.toSet() + rule.through + place, rule.outside, emptySet(), scope)
        }
        if (isOwn(library) || versions.missing.isEmpty()) return LibraryUse(library, declared, null, emptySet(), null, emptySet(), scope)
        // Set by a BOM that can't be read. Certain when there is only one; else a BOM sets the versions of its own group
        val group = library.substringBefore(':')
        val from = versions.missing.distinctBy { it.namedBy }.singleOrNull()
            ?: versions.missing.maxByOrNull { sharedGroup(group, it.group) }?.takeIf { sharedGroup(group, it.group) > 0 }
        fun places(missing: Missing) = missing.through + place(missing.namedBy)
        return LibraryUse(library, declared, null, from?.let(::places).orEmpty(), from?.namedBy, if (from == null) versions.missing.flatMap(::places).toSet() else emptySet(), scope)
    }

    /** How many parts two groups share when one is the start of the other (`org.junit` and `org.junit.jupiter`), else 0. */
    private fun sharedGroup(a: String, b: String): Int {
        val one = a.split('.')
        val two = b.split('.')
        val size = minOf(one.size, two.size)
        return if (size >= 2 && one.take(size) == two.take(size)) size else 0
    }

    private fun libraryIn(entry: PomEntry, pom: PomFile): String = "${resolve(entry.group, pom).text}:${resolve(entry.artifact, pom).text}"

    /**
     * A managed version. [seenFrom] is the pom whose properties fill it in; [outside] what the project's pom names, when the
     * entry itself is in a library's pom; [through] the properties that chose that library's version.
     */
    private class ManagedVersion(val entry: PomEntry, val seenFrom: PomFile, val outside: PomEntry?, val through: Set<PropertyPlace>)

    /** An outside BOM or parent that can't be read: its [group], the entry of the project's pom that leads to it, and the properties in that entry's version. */
    private class Missing(val group: String, val namedBy: PomEntry, val through: Set<PropertyPlace>)

    private class Versions(val managed: Map<String, ManagedVersion>, val missing: List<Missing>)

    /** Every version set for [pom]: written in it or in a parent first, then from the BOMs they import, the first one wins. */
    private fun versions(pom: PomFile, on: ProfileRef?): Versions {
        managed[pom to on]?.let { return it }
        managed[pom to on] = Versions(emptyMap(), emptyList()) // for a BOM that leads back here
        val found = LinkedHashMap<String, ManagedVersion>()
        val missing = ArrayList<Missing>()
        val parent = if (pom.inProject) outsideParent(pom) else null
        val rules = withParents(pom).flatMap { each -> each.entries.filter { it.section == PomSection.MANAGED }.map { it to parent.takeIf { !each.inProject } } }
        for ((entry, outside) in rules) {
            if (!entry.isImport) found.putIfAbsent(libraryIn(entry, pom), ManagedVersion(entry, pom, outside, emptySet()))
        }
        for ((entry, outside) in rules.filter { it.first.isImport }) {
            val name = libraryIn(entry, pom)
            val version = entry.version?.let { resolve(it, pom, entry.profile?.let { id -> ProfileRef(entry.path, id) } ?: on) }
            val own = byName[name].takeIf { pom.inProject }
            val bom = own ?: version?.let { this.outside(name.substringBefore(':'), name.substringAfter(':'), it.text) }
            val namedBy = outside ?: entry
            val through = version?.properties.orEmpty().toSet()
            if (bom == null) {
                missing += Missing(name.substringBefore(':'), namedBy, through)
                continue
            }
            val inside = versions(bom, on)
            for ((library, rule) in inside.managed) {
                found.putIfAbsent(library, if (own != null) rule else ManagedVersion(rule.entry, rule.seenFrom, namedBy, rule.through + through))
            }
            inside.missing.mapTo(missing) { if (own != null) it else Missing(it.group, namedBy, it.through + through) }
        }
        val last = withParents(pom).last().parent
        if (last != null && !(pom.inProject && isOwn("${last.group}:${last.artifact}"))) missing += Missing(last.group, parent ?: last, emptySet())
        return Versions(found, missing).also { managed[pom to on] = it }
    }

    private companion object {
        val reference = Regex("""\$\{([^}]+)}""")

        /** A property inside a property inside …: a circle ends here. */
        const val DEEPEST = 10

        /** All the values filled into one text together, in characters. No version is this long; properties that multiply are. */
        const val LONGEST = 10_000
    }
}
