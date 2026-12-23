package io.github.ravivarmachaluvadi.reviewbuddy.dependencies

/** A text of the project's files that decides a version. [key] says which one in the [block] of the file at [path], without its line. */
internal data class GradlePlace(val path: String, val kind: Kind, val key: String, val block: String = "") {
    enum class Kind { VALUE, CATALOG_VERSION, CATALOG_ENTRY, WRITTEN }
}

/** What stands at a [GradlePlace], as written. */
internal class PlaceText(val text: String, val line: Int)

/** A text with its values filled in, and the [places] it went through, outermost first. */
internal class Filled(val text: String, val places: List<GradlePlace>) {
    /** False when a value isn't known here, e.g. one given on the command line. */
    val known: Boolean get() = "\${" !in text
}

/** A module of a Gradle build. [path] is Gradle's name for it, `:kafka:connect`; [unknown] stands for the ones that can't be told. */
internal class GradleModule(val build: GradleBuild, val path: String, val folder: String, val unknown: Boolean = false) {
    /** The scripts it is set up with, its own first. */
    val scripts = LinkedHashSet<String>()
    val plugins = HashSet<String>()
    val uses = ArrayList<GradleUse>()

    val id: Pair<String, String> get() = build.folder to path
    val name: String get() = path.substringAfterLast(':')
}

/** One build: the folder of its settings and every module below it. */
internal class GradleBuild(val folder: String, val settings: GradleFile?) {
    val modules = LinkedHashMap<String, GradleModule>()

    /** A catalog by the name scripts call it, with the path of its file. */
    val catalogs = HashMap<String, Pair<String, VersionCatalog>>()

    /** `buildSrc`, or a build whose plugins the others apply: nothing in it gets into an application. */
    var isLogic = false
    val unknown = GradleModule(this, "?", folder, unknown = true)

    fun above(module: GradleModule): List<GradleModule> =
        generateSequence(module.path) { path -> if (path == ":" || module.unknown) null else path.substringBeforeLast(':').ifEmpty { ":" } }.mapNotNull(modules::get).toList()

    fun hasModulesBelow(module: GradleModule): Boolean = modules.keys.any { it != module.path && it.startsWith(if (module.path == ":") ":" else module.path + ":") }
}

/**
 * A dependency of a module with its version filled in.
 *
 * @param version null when none is written: a BOM or a rule sets it
 * @param places every text that decides the version, the innermost last
 * @param project the module it is, instead of a library
 */
internal class GradleUse(
    val library: String,
    val declared: Declared,
    val version: Filled?,
    val places: List<GradlePlace>,
    val project: GradleModule?,
    val build: Boolean,
) {
    val kind: UseKind get() = declared.kind
    val handedOn: Boolean get() = Configurations.isHandedOn(declared.config) && !declared.test

    /** The BOM that sets the version, and whether it is only one of several that may. */
    var bom: GradleUse? = null
    var undecided: List<GradleUse> = emptyList()

    fun excludes(other: String): Boolean = declared.exclusions.any { exclusion ->
        exclusion.split(':').zip(other.split(':')).all { (pattern, name) -> pattern == "*" || pattern == name }
    }
}

/**
 * The modules of the Gradle builds on one side of the diff, put together from their files' texts: settings, scripts and those
 * they apply, values, `gradle.properties` and version catalogs. No build is run, so what only a run can tell stays unknown.
 *
 * @param outside finds a library's pom, or null: it says which versions a BOM sets
 */
internal class GradleProject(private val texts: Map<String, String>, private val outside: (group: String, artifact: String, version: String) -> PomFile?) {

    val files: Map<String, GradleFile> = texts.filterKeys(::isScript).mapValues { (path, text) -> GradleFileReader.read(path, text) }
    private val properties: Map<String, Map<String, PlaceText>> = texts.filterKeys { name(it) == "gradle.properties" }.mapValues { (_, text) -> properties(text) }
    private val found = HashMap<GradlePlace, PlaceText>()

    /** Values whose block is being looked at, so that a block that needs its own value ends. */
    private val asked = HashSet<GradleValue>()

    /** The versions read from the files of BOMs. */
    private val decided = HashMap<GradleUse, Resolved>()

    /** Scripts in the source folders of the build's own plugins, by the plugin's id. */
    private val ownPlugins: Map<String, String> = files.keys.mapNotNull { path -> pluginScript.find(path)?.let { it.groupValues[1].substringAfterLast('/') to path } }.toMap()

    val builds: List<GradleBuild> = builds()
    val modules: List<GradleModule> get() = builds.flatMap { it.modules.values + it.unknown }

    init {
        builds.forEach(::readSettings)
        builds.forEach(::readScripts)
        for (module in modules) {
            // What a parent says for all below it is for modules, not for the folder that only holds them
            val plain = module.uses.filterNot { it.declared.targets.lastOrNull() is Target.Below && module.build.hasModulesBelow(module) }
            module.uses.retainAll(plain.toSet())
            springBoot(module)
        }
        modules.forEach(::setByRules)
    }

    fun text(place: GradlePlace): PlaceText? = found[place]

    // The builds and their modules

    private fun builds(): List<GradleBuild> {
        val roots = files.keys.filter { name(it).startsWith("settings.gradle") }.associateBy(::folder).toMutableMap<String, String?>()
        files.keys.mapNotNull { path -> path.split('/').let { parts -> parts.indexOf("buildSrc").takeIf { it >= 0 }?.let { parts.take(it + 1).joinToString("/") } } }.forEach { roots.putIfAbsent(it, null) }
        val left = files.keys.filter { path -> isBuildScript(path) && roots.keys.none { isIn(path, it) } }.map(::folder)
        if (left.isNotEmpty()) roots.putIfAbsent(left.minBy(String::length).takeIf { top -> left.all { it == top || isIn(it, top) } }.orEmpty(), null)
        return roots.map { (folder, settings) -> GradleBuild(folder, settings?.let(files::get)) }
    }

    /** The build a file is part of: the innermost one around it. */
    private fun build(path: String): GradleBuild? = builds.filter { isIn(path, it.folder) }.maxByOrNull { it.folder.length }

    private fun readSettings(build: GradleBuild) {
        val root = GradleModule(build, ":", build.folder)
        build.modules[":"] = root
        val named = HashMap<String, String>()
        build.settings?.let { settings ->
            root.scripts += settings.path
            // In the order they are written: a module below another is included under the name that one has by then
            val forPlugins = GradleScript.statements(settings.nodes).filter { (it.first() as? Word)?.text == "pluginManagement" }.flatMap(::allStatements)
            for (statement in allStatements(settings.nodes)) {
                val (path, size) = GradleFileReader.path(statement)
                val argument = statement.getOrNull(size) as? Brackets
                when (path.lastOrNull()) {
                    "include" -> GradleScript.split(argument?.takeIf { it.open == '(' }?.inside ?: statement.drop(size), ",")
                        .forEach { part -> if (part.firstOrNull() is Quoted) fill(part, settings, root)?.let { include(build, it.text) } }
                    "includeBuild" -> ((argument?.inside?.firstOrNull() ?: statement.getOrNull(size)) as? Quoted)?.let { quoted ->
                        val folder = join(build.folder, quoted.text)
                        if (statement in forPlugins || texts.keys.any { isIn(it, folder) && pluginScript.containsMatchIn(it) }) builds.find { it.folder == folder }?.isLogic = true
                    }
                    "project" -> change(build, statement, size, settings, root)
                }
            }
            catalogs(settings.nodes, null) { name, file -> named[join(build.folder, file)] = name }
        }
        if (name(build.folder) == "buildSrc") build.isLogic = true
        for ((path, text) in texts.filterKeys { it.endsWith(".versions.toml") }) {
            val name = named[path] ?: name(path).removeSuffix(".versions.toml").takeIf { folder(path) == join(build.folder, "gradle") } ?: continue
            build.catalogs[name] = path to VersionCatalog.parse(text)
        }
    }

    private fun include(build: GradleBuild, written: String) {
        val path = ":" + written.trim(':')
        var above = ""
        for (part in path.drop(1).split(':')) {
            val here = "$above:$part"
            val folder = join(build.modules[above.ifEmpty { ":" }]?.folder ?: build.folder, part)
            build.modules.getOrPut(here) { GradleModule(build, here, folder) }
            above = here
        }
    }

    /** `project(':core').name = 'shop-core'` and `project(':core').projectDir = file('modules/core')`. */
    private fun change(build: GradleBuild, statement: List<Node>, size: Int, settings: GradleFile, root: GradleModule) {
        val equals = statement.indexOfFirst { it is Sign && it.text == "=" }.takeIf { it > size } ?: return
        val module = fill((statement[size] as? Brackets)?.inside ?: return, settings, root)?.let { build.modules[it.text] } ?: return
        val value = statement.drop(equals + 1)
        val changed = when ((statement[equals - 1] as? Word)?.text) {
            "name" -> GradleModule(build, module.path.substringBeforeLast(':') + ":" + (fill(value, settings, root)?.text ?: return), module.folder)
            "projectDir" -> GradleModule(build, module.path, file(value, settings, root)?.let { join(build.folder, it) } ?: return)
            else -> return
        }
        val all = build.modules.values.map { if (it === module) changed else it }
        build.modules.clear()
        all.associateByTo(build.modules) { it.path }
    }

    /** `create("deps") { from(files("gradle/deps.versions.toml")) }`, or Groovy's `deps { … }`. */
    private fun catalogs(nodes: List<Node>, name: String?, add: (String, String) -> Unit) {
        for (statement in GradleScript.statements(nodes)) {
            val (path, size) = GradleFileReader.path(statement)
            if (path == listOf("from") && name != null) texts(statement).firstOrNull { it.endsWith(".toml") }?.let { add(name, it) }
            val given = ((statement.getOrNull(size) as? Brackets)?.takeIf { it.open == '(' }?.inside?.firstOrNull() as? Quoted)?.text
            (statement.lastOrNull() as? Brackets)?.takeIf { it.open == '{' }?.let { catalogs(it.inside, given ?: path.lastOrNull(), add) }
        }
    }

    private fun texts(nodes: List<Node>): List<String> = nodes.flatMap { if (it is Brackets) texts(it.inside) else listOfNotNull((it as? Quoted)?.text) }

    private fun allStatements(nodes: List<Node>): List<List<Node>> = GradleScript.statements(nodes).flatMap { statement ->
        listOf(statement) + statement.filterIsInstance<Brackets>().filter { it.open == '{' }.flatMap { allStatements(it.inside) }
    }

    // What the scripts say, module by module

    private fun readScripts(build: GradleBuild) {
        val read = HashSet<String>()
        build.settings?.let { run(it, listOf(build.modules.getValue(":")), read, 0) }
        for (module in build.modules.values.sortedBy { it.path.count { c -> c == ':' } }) {
            script(module)?.let { run(it, listOf(module), read, 0) }
        }
        // Folders with a build file that the settings don't name in a way that can be read
        for (file in files.values.filter { isBuildScript(it.path) && it.path !in read && build(it.path) === build }.sortedBy { it.path }) {
            val folder = folder(file.path)
            val path = ":" + folder.removePrefix(build.folder).trim('/').replace('/', ':')
            run(file, listOf(build.modules.getOrPut(path) { GradleModule(build, path, folder) }), read, 0)
        }
    }

    private fun script(module: GradleModule): GradleFile? =
        listOf("build", module.name, name(module.folder)).firstNotNullOfOrNull { files[join(module.folder, "$it.gradle")] ?: files[join(module.folder, "$it.gradle.kts")] }

    /** Takes over what [file] says for [owners], and what the scripts it applies say. */
    private fun run(file: GradleFile, owners: List<GradleModule>, read: MutableSet<String>, depth: Int) {
        read += file.path
        if (depth > DEEPEST) return
        val new = owners.filter { it.scripts.add(file.path) || depth == 0 }
        if (new.isEmpty()) return
        for (each in file.applied) {
            val to = modules(each.targets, file, new)
            val plugin = each.plugin?.let { nodes -> plugin(nodes, file, new.first()) }
            if (plugin != null) to.forEach { it.plugins += plugin }
            val script = plugin?.let(ownPlugins::get)?.let(files::get) ?: each.from?.let { applied(it, file, new.first()) } ?: continue
            run(script, to, read, depth + 1)
        }
        for (declared in file.declared) for (module in modules(declared.targets, file, new)) module.uses += uses(declared, declared.notation, file, module, emptyList(), 0)
    }

    private fun plugin(nodes: List<Node>, file: GradleFile, module: GradleModule): String? {
        val (path, _) = GradleFileReader.path(nodes)
        return catalogEntry(module, path)?.second?.name ?: fill(nodes, file, module)?.text
    }

    /** The script `apply from:` names: below the root folder, the module's, or beside the script that applies it. */
    private fun applied(nodes: List<Node>, file: GradleFile, module: GradleModule): GradleFile? {
        val written = file(nodes, file, module) ?: return null
        return listOf(module.folder, module.build.folder, folder(file.path)).firstNotNullOfOrNull { files[join(it, written)] }
    }

    /** The path in `'x'`, `file("$rootDir/x")` or `new File(rootDir, 'x')`. */
    private fun file(nodes: List<Node>, file: GradleFile, module: GradleModule): String? {
        val quoted = quoted(nodes) ?: return null
        return fill(listOf(quoted), file, module)?.text?.replace(folderNames, "")?.trimStart('/')
    }

    private fun quoted(nodes: List<Node>): Quoted? = nodes.firstNotNullOfOrNull { if (it is Brackets) quoted(it.inside) else it as? Quoted }

    /** Which modules a block is for, starting from those its script is for. */
    private fun modules(targets: List<Target>, file: GradleFile, owners: List<GradleModule>): List<GradleModule> = targets.fold(owners) { from, target ->
        from.flatMap { owner ->
            val build = owner.build
            when {
                owner.unknown -> listOf(owner)
                target is Target.Below -> build.modules.values.filter { it !== owner && it.path.startsWith(if (owner.path == ":") ":" else owner.path + ":") || it === owner && target.andItself }
                else -> projects((target as Target.Named).nodes, file, owner, 0) ?: listOf(build.unknown)
            }
        }.distinct()
    }

    /** The projects in `project(':a')`, `[project(':a'), project(':b')]`, `subprojects` or a variable with one of those; null when it can't be told. */
    private fun projects(nodes: List<Node>, file: GradleFile, owner: GradleModule, depth: Int): List<GradleModule>? {
        if (depth > DEEPEST) return null
        val parts = GradleScript.split(nodes, ",")
        if (parts.size > 1) return parts.map { projects(it, file, owner, depth + 1) ?: return null }.flatten()
        val inner = parts.singleOrNull() ?: return null
        val without = GradleScript.split(inner, "-") // allprojects - project(':bom')
        if (without.size > 1) return without.map { projects(it, file, owner, depth + 1) ?: return null }.reduce { from, some -> from - some.toSet() }
        (inner.singleOrNull() as? Brackets)?.let { list -> if (list.open != '{') return projects(list.inside, file, owner, depth + 1) }
        val (path, size) = GradleFileReader.path(inner)
        val call = inner.getOrNull(size) as? Brackets
        return when {
            path.lastOrNull() in setOf("project", "listOf", "setOf") && call?.open == '(' && size + 1 == inner.size ->
                if (path.last() != "project") projects(call.inside, file, owner, depth + 1) else fill(call.inside, file, owner)?.let { listOf(module(it.text, owner, create = true) ?: return null) }
            size < inner.size -> null
            path.lastOrNull() == "subprojects" || path.lastOrNull() == "allprojects" -> modules(listOf(Target.Below(path.last() == "allprojects")), file, listOf(if (path.size > 1) owner.build.modules.getValue(":") else owner))
            else -> value(path.joinToString("."), file, owner, emptyList())?.let { (from, value) -> projects(value.nodes, from, owner, depth + 1) }
        }
    }

    private fun module(written: String, owner: GradleModule, create: Boolean = false): GradleModule? {
        val path = if (written.startsWith(":")) written else owner.path.trimEnd(':') + ":" + written
        val modules = owner.build.modules
        return modules[path] ?: if (create && "\${" !in path) GradleModule(owner.build, path, join(owner.build.folder, path.trim(':').replace(':', '/'))).also { modules[path] = it } else null
    }

    // One dependency

    /** The names followed for the dependency being read: lists of lists can multiply. */
    private var followed = 0

    private fun uses(declared: Declared, notation: Notation, file: GradleFile, module: GradleModule, through: List<GradlePlace>, depth: Int): List<GradleUse> {
        if (depth > DEEPEST) return emptyList()
        if (depth == 0) followed = 0
        val beside = declared.version?.let { fill(it, file, module, declared.targets) }

        fun use(library: String, version: Filled?, inner: List<GradlePlace> = emptyList(), project: GradleModule? = null): GradleUse {
            // Text of the script itself that decides the version, unless the version comes from elsewhere as a whole
            val written = GradlePlace(file.path, GradlePlace.Kind.WRITTEN, "${declared.kind} ${declared.config} $library", blockOf(declared.targets))
            val text = version?.takeIf { it.places.isEmpty() && inner.isEmpty() && through.isEmpty() }?.text.orEmpty()
            found.putIfAbsent(written, PlaceText(text, declared.line))
            return GradleUse(library, declared, version, listOf(written) + through + inner + version?.places.orEmpty(), project, declared.build || module.build.isLogic)
        }

        fun coordinates(filled: Filled): List<GradleUse> {
            val parts = filled.text.substringBefore('@').split(':')
            if (parts.size < 2 || parts.take(2).any { it.isBlank() || ' ' in it || '/' in it }) return emptyList()
            return listOf(use("${parts[0]}:${parts[1]}", beside ?: parts.getOrNull(2)?.takeIf(String::isNotEmpty)?.let { Filled(it, filled.places) }))
        }

        fun entry(path: String, entry: CatalogEntry, catalog: VersionCatalog): GradleUse {
            val (version, places) = version(path, entry, catalog, declared.kind == UseKind.PLUGIN)
            return use(entry.name, beside ?: version?.let { Filled(it, emptyList()) }, if (beside == null) places else emptyList())
        }

        return when (notation) {
            is Notation.Text -> {
                val filled = fill(notation.nodes, file, module, declared.targets) ?: return emptyList()
                if (declared.kind == UseKind.PLUGIN && declared.config == "plugins") listOf(use(filled.text, beside)) else coordinates(filled)
            }
            is Notation.Parts -> {
                val group = fill(notation.group, file, module, declared.targets) ?: return emptyList()
                val name = fill(notation.name, file, module, declared.targets) ?: return emptyList()
                listOf(use("${group.text}:${name.text}", beside ?: notation.version?.let { fill(it, file, module, declared.targets) }))
            }
            is Notation.Project -> {
                val other = if (notation.accessor != null) module.build.modules.values.find { plain(it.path) == plain(notation.accessor) }
                else notation.path?.let { fill(it, file, module, declared.targets) }?.let { module(it.text, module) }
                if (other == null || !notation.plain) emptyList() else listOf(use(other.path, null, project = other))
            }
            is Notation.SpringBoot -> bootVersion(module)?.let { listOf(use(BOOT_BOM, it.version, it.places)) } ?: emptyList()
            is Notation.Reference -> {
                val (name, rest) = catalogPath(module, notation.path)
                val catalog = name?.let(module.build.catalogs::get)
                if (catalog != null && rest.firstOrNull() == "bundles") {
                    catalog.second.bundles[rest.drop(1).joinToString(".")].orEmpty().mapNotNull { alias -> catalog.second.libraries[alias]?.let { entry(catalog.first, it, catalog.second) } }
                } else {
                    catalogEntry(module, notation.path)?.let { (path, entry, from) -> return listOf(entry(path, entry, from)) }
                    val (from, value) = value(clean(notation.path), file, module, declared.targets) ?: return emptyList()
                    val place = place(from.path, value)
                    if (place in through || ++followed > MOST_STEPS) return emptyList()
                    GradleFileReader.notations(value.nodes).flatMap { uses(declared, it.notation, from, module, through + place, depth + 1) }
                }
            }
        }
    }

    /** The version of a catalog's library or plugin, and the texts that decide it. */
    private fun version(path: String, entry: CatalogEntry, catalog: VersionCatalog, plugin: Boolean): Pair<String?, List<GradlePlace>> {
        val own = GradlePlace(path, GradlePlace.Kind.CATALOG_ENTRY, (if (plugin) "plugin " else "") + entry.name)
        found.putIfAbsent(own, PlaceText(entry.version.orEmpty(), entry.line))
        val ref = entry.ref?.let { catalog.versions[VersionCatalog.accessor(it)] } ?: return entry.version to listOf(own)
        return ref.text to listOf(own, catalogVersion(path, ref))
    }

    private fun catalogVersion(path: String, version: CatalogVersion) =
        GradlePlace(path, GradlePlace.Kind.CATALOG_VERSION, version.key).also { found.putIfAbsent(it, PlaceText(version.text, version.line)) }

    /** The catalog's name at the start of [path], and what comes after it. */
    private fun catalogPath(module: GradleModule, path: List<String>): Pair<String?, List<String>> {
        val from = path.dropWhile { it in GradleFileReader.holders }
        return from.firstOrNull()?.takeIf { it in module.build.catalogs } to from.drop(1)
    }

    /** The library `libs.a.b` or the plugin `libs.plugins.a.b`, with the path of its catalog. What follows the name (`.get()`) is left out. */
    private fun catalogEntry(module: GradleModule, path: List<String>): Triple<String, CatalogEntry, VersionCatalog>? {
        val (name, rest) = catalogPath(module, path)
        val (file, catalog) = module.build.catalogs[name ?: return null] ?: return null
        val plugin = rest.firstOrNull() == "plugins"
        val names = if (plugin) rest.drop(1) else rest
        val entries = if (plugin) catalog.plugins else catalog.libraries
        return (names.size downTo 1).firstNotNullOfOrNull { entries[names.take(it).joinToString(".")] }?.let { Triple(file, it, catalog) }
    }

    /** Every library and plugin of the catalogs with its version, also those no module uses. */
    fun catalogEntries(): List<CatalogVersionOf> = builds.flatMap { it.catalogs.values }.distinctBy { it.first }.flatMap { (path, catalog) ->
        fun all(entries: Map<String, CatalogEntry>, plugin: Boolean) = entries.map { (accessor, entry) ->
            val (version, places) = version(path, entry, catalog, plugin)
            CatalogVersionOf(entry.name, plugin, accessor, version, places)
        }
        all(catalog.libraries, false) + all(catalog.plugins, true)
    }

    class CatalogVersionOf(val name: String, val plugin: Boolean, val accessor: String, val version: String?, val places: List<GradlePlace>)

    /** The keys of the catalogs' versions, by the place each is at. */
    fun catalogVersions(): Map<GradlePlace, CatalogVersion> =
        builds.flatMap { it.catalogs.values }.flatMap { (path, catalog) -> catalog.versions.values.map { catalogVersion(path, it) to it } }.toMap()

    /** The values in `gradle.properties` files, without the project's own version. */
    fun properties(): Map<GradlePlace, PlaceText> {
        val own = files.values.flatMap { it.values }.filter { it.name == "version" }.joinToString(" ") { text(it.nodes) }
        return properties.flatMap { (path, all) -> all.map { (name, text) -> GradlePlace(path, GradlePlace.Kind.VALUE, name) to text } }
            .filterNot { (place, _) -> place.key == "version" || Regex("\\b${Regex.escape(place.key)}\\b").containsMatchIn(own) }
            .onEach { (place, text) -> found.putIfAbsent(place, text) }.toMap()
    }

    /** The first script, other than [besides], that has the word [name]. */
    fun wordIn(name: String, besides: Set<String> = emptySet()): String? {
        val word = Regex("""(?<![\w.-])${Regex.escape(name)}(?![\w-])""")
        return files.keys.sorted().firstOrNull { it !in besides && word.containsMatchIn(texts.getValue(it)) }
    }

    /** The first script that writes [accessor] (`versions.checkstyle`), as a name of its own. */
    fun namedIn(accessor: String): String? {
        val pattern = Regex("""\.${Regex.escape(accessor)}(?![\w-]|\.(?!get\b|asProvider\b|orNull\b)\w)""")
        return files.keys.sorted().firstOrNull { pattern.containsMatchIn(texts.getValue(it)) }
    }

    // Values

    /** [nodes] as a text: texts, values and `+`, or null when it is something else. */
    private fun fill(nodes: List<Node>, file: GradleFile, module: GradleModule, targets: List<Target> = emptyList()): Filled? {
        val places = LinkedHashSet<GradlePlace>()
        var steps = 0

        fun evaluate(given: List<Node>, from: GradleFile, depth: Int): String? {
            if (depth > DEEPEST || ++steps > MOST_STEPS) return null
            val all = given.filterNot { it is End || it is Sign && it.text == "!!" }
            val either = GradleScript.split(all, "?:")
            if (either.size > 1) return either.firstNotNullOfOrNull { evaluate(it, from, depth + 1) }
            val sum = GradleScript.split(all, "+")
            if (sum.size > 1) return sum.map { evaluate(it, from, depth + 1) ?: return null }.joinToString("")
            val only = all.singleOrNull()
            if (only is Brackets && only.open == '(') return evaluate(only.inside, from, depth + 1)

            fun reference(path: List<String>): String? {
                val name = clean(path)
                value(name, from, module, targets)?.let { (where, value) ->
                    places += place(where.path, value)
                    return evaluate(value.nodes, where, depth + 1)
                }
                property(name, module)?.let { (where, text) ->
                    places += where
                    return evaluate(listOf(Quoted(text, true, 0)), from, depth + 1)
                }
                val (catalog, rest) = catalogPath(module, path)
                val (path1, versions) = module.build.catalogs[catalog ?: return null] ?: return null
                if (rest.firstOrNull() == "versions") {
                    val version = (rest.size - 1 downTo 1).firstNotNullOfOrNull { versions.versions[rest.drop(1).take(it).joinToString(".")] } ?: return null
                    places += catalogVersion(path1, version)
                    return version.text
                }
                val (_, entry, whole) = catalogEntry(module, path) ?: return null
                val (version, used) = version(path1, entry, whole, false)
                if (path.last() == "module") return entry.name
                places += used
                return if (path.last() == "version" || path.last() == "getVersion") version else entry.name + version?.let { ":$it" }.orEmpty()
            }

            /** `$x` and `${x}` in a text; one that isn't known stays as it is. */
            fun fillText(text: String): String = values.replace(text) { match ->
                val inner = match.groupValues[1]
                if (inner.isNotEmpty()) return@replace evaluate(GradleScript.parse(inner, false), from, depth + 1) ?: match.value.filterNot(Char::isWhitespace)
                // "$netty.Final" can be a value and a suffix
                val path = match.groupValues[2].split('.')
                (path.size downTo 1).firstNotNullOfOrNull { size -> reference(path.take(size))?.let { it + path.drop(size).joinToString("") { part -> ".$part" } } } ?: "\${${match.groupValues[2]}}"
            }
            if (only is Quoted) return (if (only.filled) fillText(only.text) else only.text).replace(GradleScript.LITERAL_DOLLAR, '$')

            // a.b['c'].get(), property('x')
            val path = ArrayList<String>()
            for ((index, node) in all.withIndex()) when {
                node is Word -> path += node.text
                node is Sign && node.text in setOf(".", "?.") -> Unit
                node is Brackets && node.open == '[' -> path += (node.inside.singleOrNull() as? Quoted)?.text ?: return null
                node is Brackets && node.open == '(' -> {
                    val argument = (node.inside.firstOrNull() as? Quoted)?.text
                    when (path.lastOrNull()) {
                        "property", "findProperty", "gradleProperty" -> { path.clear(); path += argument ?: return null }
                        "findVersion" -> { path.removeLast(); path += "versions"; path += VersionCatalog.accessor(argument ?: return null).split('.') }
                        "get", "toString", "asProvider", "trim" -> path.removeLast()
                        "getVersion" -> Unit
                        "orElse", "getOrElse" -> return evaluate(all.take(index - 2), from, depth + 1) ?: evaluate(node.inside, from, depth + 1)
                        else -> return null
                    }
                }
                else -> return null
            }
            return if (path.isEmpty()) null else reference(path)
        }
        return evaluate(nodes, file, 0)?.let { Filled(it, places.toList()) }
    }

    private fun clean(path: List<String>): String = path.dropWhile { it in GradleFileReader.holders }.joinToString(".")

    private fun place(path: String, value: GradleValue) =
        GradlePlace(path, GradlePlace.Kind.VALUE, value.name, blockOf(value.targets)).also { found.putIfAbsent(it, PlaceText(text(value.nodes), value.line)) }

    /** The value [name] has in [module] when [file] asks: from that script, the module's others, then its parents'. */
    private fun value(name: String, file: GradleFile, module: GradleModule, targets: List<Target>): Pair<GradleFile, GradleValue>? {
        val above = if (module.unknown) listOfNotNull(module.build.modules[":"]) else module.build.above(module)
        val scripts = (listOf(file.path) + module.scripts + above.flatMap { it.scripts }).distinct()
        for (script in scripts) {
            val from = files.getValue(script)
            val here = from.values.filter { it.name == name && (it.targets == targets.take(it.targets.size) || isFor(module, it, from)) }
            here.minByOrNull { it.depth }?.let { return from to it }
        }
        return null
    }

    /** The group [module] is published under, when it can be read. */
    fun group(module: GradleModule): String? {
        val script = module.scripts.firstOrNull()?.let(files::get) ?: files.values.firstOrNull() ?: return null
        return value("group", script, module, emptyList())?.let { (from, value) -> fill(value.nodes, from, module)?.text } ?: property("group", module)?.second
    }

    /** Not set in the block of another module. */
    private fun isFor(module: GradleModule, value: GradleValue, file: GradleFile): Boolean {
        if (!asked.add(value)) return false
        val named = value.targets.filterIsInstance<Target.Named>()
        return named.all { projects(it.nodes, file, module.build.modules.getValue(":"), 0)?.contains(module) == true }.also { asked.remove(value) }
    }

    private fun property(name: String, module: GradleModule): Pair<GradlePlace, String>? {
        val folders = (listOf(module.folder) + module.build.above(module).map { it.folder } + module.build.folder).distinct()
        for (folder in folders) {
            val path = join(folder, "gradle.properties")
            val text = properties[path]?.get(name) ?: continue
            return GradlePlace(path, GradlePlace.Kind.VALUE, name).also { found.putIfAbsent(it, text) } to text.text
        }
        return null
    }

    // Versions that BOMs and rules set

    private fun bootVersion(module: GradleModule): GradleUse? {
        val all = module.build.above(module).flatMap { it.uses } + builds.filter { it.isLogic }.flatMap { it.modules.values }.flatMap { it.uses }
        return all.firstOrNull { it.version != null && (it.library == BOOT || it.library == "$BOOT:spring-boot-gradle-plugin") }
    }

    /** With Spring's plugin for dependency versions, Spring Boot's plugin brings the BOM of its own version. */
    private fun springBoot(module: GradleModule) {
        if (BOOT !in module.plugins || "io.spring.dependency-management" !in module.plugins) return
        val plugin = bootVersion(module) ?: return
        val declared = Declared(UseKind.BOM, Notation.SpringBoot, "implementation", null, emptyList(), emptyList(), test = false, build = false, line = plugin.declared.line)
        module.uses += GradleUse(BOOT_BOM, declared, plugin.version, plugin.places, null, module.build.isLogic)
    }

    /** The rules and BOMs of [module], also those of the project's own platforms it uses. */
    private fun rules(module: GradleModule, seen: MutableSet<GradleModule> = HashSet()): List<GradleUse> = if (!seen.add(module)) emptyList() else
        module.uses.filter { it.kind == UseKind.CONSTRAINT || it.kind == UseKind.BOM }.flatMap { if (it.project != null) rules(it.project, seen) else listOf(it) }

    private fun setByRules(module: GradleModule) {
        val open = module.uses.filter { it.kind == UseKind.USE && it.version == null && it.project == null }
        if (open.isEmpty()) return
        val rules = rules(module)
        val constraints = rules.filter { it.kind == UseKind.CONSTRAINT && it.version != null }.associateBy { it.library }
        val boms = rules.filter { it.kind == UseKind.BOM }.associateBy { it.library }
        // The same question as in a Maven module that imports these BOMs, so the same code answers it
        fun entry(section: PomSection, library: String, version: String?, scope: String?) =
            PomEntry(module.path, section, null, library.substringBefore(':'), library.substringAfter(':'), version, 0, if (scope == null) "jar" else "pom", scope)
        val pom = PomFile(
            module.path, true, "", module.path, null, "jar", false, null, emptyList(),
            boms.values.map { entry(PomSection.MANAGED, it.library, it.version?.takeIf(Filled::known)?.text, "import") } + open.map { entry(PomSection.DEPENDENCY, it.library, null, null) }.distinct(),
            emptySet(),
        )
        val set = MavenProject(listOf(pom), outside).uses(pom).associateBy { it.library }
        for (use in open) {
            constraints[use.library]?.let { use.bom = it; continue }
            val by = set[use.library] ?: continue
            use.bom = by.outside?.let { boms["${it.group}:${it.artifact}"] }
            by.version?.let { decided[use] = it }
            use.undecided = by.undecided.filterIsInstance<EntryPlace>().mapNotNull { boms[it.library] }
        }
    }

    /** The version [use] comes to: its own, or the one a rule or a BOM sets, when that can be read. */
    fun version(use: GradleUse): Filled? = use.version ?: use.bom?.takeIf { it.kind == UseKind.CONSTRAINT }?.version ?: decided[use]?.takeIf { it.known }?.let { Filled(it.text, emptyList()) }

    companion object {
        const val BOOT = "org.springframework.boot"
        const val BOOT_BOM = "$BOOT:spring-boot-dependencies"
        private const val DEEPEST = 12

        /** Values that lead to each other over and over: no version needs this many. */
        private const val MOST_STEPS = 500
        private val pluginScript = Regex("""(?:^|/)src/main/(?:kotlin|groovy|java)/(.+)\.gradle(?:\.kts)?$""")
        private val folderNames = Regex("""\$\{?(?:rootDir|projectDir|rootProject\.projectDir|rootProject\.rootDir|project\.rootDir|project\.projectDir|settingsDir)}?""")
        private val values = Regex("""\$\{((?:[^{}]++|\{[^{}]*+})++)}|\$([A-Za-z_]\w*(?:\.[A-Za-z_]\w*)*)""")

        fun isScript(path: String): Boolean = path.endsWith(".gradle") || path.endsWith(".gradle.kts")

        fun name(path: String): String = path.substringAfterLast('/')

        fun folder(path: String): String = path.substringBeforeLast('/', "")

        private fun isIn(path: String, folder: String): Boolean = folder.isEmpty() || path.startsWith("$folder/")

        private fun plain(name: String): String = name.filter(Char::isLetterOrDigit).lowercase()

        /** `build.gradle`, or a file named after its folder. */
        private fun isBuildScript(path: String): Boolean = name(path).removeSuffix(".kts").removeSuffix(".gradle").let { it == "build" || it == name(folder(path)) } && !pluginScript.containsMatchIn(path)

        private fun join(folder: String, path: String): String {
            val parts = ArrayDeque<String>()
            for (part in "$folder/$path".split('/')) if (part == "..") parts.removeLastOrNull() else if (part.isNotEmpty() && part != ".") parts += part
            return parts.joinToString("/")
        }

        private fun properties(text: String): Map<String, PlaceText> = text.lines().withIndex().mapNotNull { (line, written) ->
            val at = written.indexOfFirst { it == '=' || it == ':' }
            if (at < 1 || written.trimStart().startsWith("#") || written.trimStart().startsWith("!")) null else written.substring(0, at).trim() to PlaceText(written.substring(at + 1).trim(), line)
        }.toMap()

        private fun blockOf(targets: List<Target>): String = targets.joinToString(" ") { text(it) }

        private fun text(target: Target): String = if (target is Target.Named) text(target.nodes) else target.toString()

        /** [nodes] as one line, to see whether it changed. */
        fun text(nodes: List<Node>): String = nodes.joinToString(" ") { node ->
            when (node) {
                is Word -> node.text
                is Quoted -> node.text
                is Sign -> node.text
                is End -> ""
                is Brackets -> node.open + text(node.inside)
            }
        }
    }
}
