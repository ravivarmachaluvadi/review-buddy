package io.github.ravivarmachaluvadi.reviewbuddy.dependencies

/** The modules a block of a script is for, when they aren't those the script itself is for. */
internal sealed interface Target {
    /** `subprojects { }`, or with the project itself `allprojects { }`. */
    data class Below(val andItself: Boolean) : Target

    /** `project(':core') { }`, `configure(list) { }`: the projects named in [nodes]. */
    data class Named(val nodes: List<Node>) : Target
}

/** `name = …` in a script, in `ext` or as a variable. */
internal class GradleValue(val name: String, val nodes: List<Node>, val line: Int, val targets: List<Target>, val depth: Int)

internal enum class UseKind { USE, BOM, CONSTRAINT, FORCED, PLUGIN }

/** What a script names as a dependency, as written. */
internal sealed interface Notation {
    /** `'group:name:version'`, also put together from several texts. */
    class Text(val nodes: List<Node>) : Notation

    /** `group: 'a', name: 'b', version: '1'`. */
    class Parts(val group: List<Node>, val name: List<Node>, val version: List<Node>?) : Notation

    /** `libs.jackson.core`: of a version catalog, or a variable. */
    class Reference(val path: List<String>) : Notation

    /** Another module. [plain]: not only its test code or one named configuration of it. */
    class Project(val path: List<Node>?, val accessor: String?, val plain: Boolean) : Notation

    /** The BOM of the Spring Boot plugin's own version. */
    data object SpringBoot : Notation
}

/**
 * A dependency, a rule for one, or a plugin in a script.
 *
 * @param version a version given beside the notation
 * @param exclusions `group:name` of what it leaves out, `*` for any
 */
internal class Declared(
    val kind: UseKind,
    val notation: Notation,
    val config: String,
    val version: List<Node>?,
    val exclusions: List<String>,
    val targets: List<Target>,
    val test: Boolean,
    val build: Boolean,
    val line: Int,
)

/** Another script, or a plugin (which can be a script of the build too), applied by a script. */
internal class Applied(val from: List<Node>?, val plugin: List<Node>?, val targets: List<Target>)

/** One Gradle script: what it says about dependencies, before any value is filled in. */
internal class GradleFile(val path: String, val nodes: List<Node>, val values: List<GradleValue>, val declared: List<Declared>, val applied: List<Applied>)

internal object GradleFileReader {

    fun read(path: String, text: String): GradleFile {
        val nodes = GradleScript.parse(text, path.endsWith(".kts"))
        return Reader().run {
            walk(nodes, Block())
            GradleFile(path, nodes, values, declared, applied)
        }
    }

    /** The words at the start of a statement, `a.b.c`, and how many nodes they are. */
    fun path(nodes: List<Node>): Pair<List<String>, Int> {
        val words = ArrayList<String>()
        var at = 0
        while (at < nodes.size) {
            words += (nodes[at] as? Word ?: break).text
            at++
            if ((nodes.getOrNull(at) as? Sign)?.text !in listOf(".", "?.") || nodes.getOrNull(at + 1) !is Word) break
            at++
        }
        return words to at
    }

    /** What is in a block, without the names a function gives its parameters: `{ a, b -> … }`. */
    fun body(block: Brackets): List<Node> {
        val arrow = block.inside.indexOfFirst { it is Sign && it.text == "->" }
        val start = block.inside.subList(0, maxOf(arrow, 0)).all { it is Word || it is End || it is Sign && it.text in ",:." || it is Brackets && it.open == '(' }
        return if (arrow >= 0 && start) block.inside.subList(arrow + 1, block.inside.size) else block.inside
    }

    /** `key: value` or `key = value`. */
    fun keyed(part: List<Node>): Pair<String, List<Node>>? {
        val key = when (val first = part.firstOrNull()) {
            is Word -> first.text
            is Quoted -> first.text
            else -> return null
        }
        return if ((part.getOrNull(1) as? Sign)?.text in listOf(":", "=")) key to part.drop(2) else null
    }

    /** What [nodes] name as dependencies: `'a:b:1', libs.x` or `platform(…)`. */
    fun notations(nodes: List<Node>): List<Named> {
        val parts = GradleScript.split(nodes, ",")
        val keys = parts.mapNotNull(::keyed).toMap()
        keys["name"]?.let { name -> return listOf(Named(Notation.Parts(keys["group"] ?: return emptyList(), name, keys["version"]), line = (keys["version"] ?: name).firstOrNull()?.line ?: 0)) }
        val texts = parts.mapNotNull { it.singleOrNull() as? Quoted }
        if (texts.size == parts.size && texts.size in 2..3 && texts.none { ':' in it.text && "\${" !in it.text }) {
            return listOf(Named(Notation.Parts(parts[0], parts[1], parts.getOrNull(2)), line = texts.last().line))
        }
        return parts.flatMap(::notation)
    }

    class Named(val notation: Notation, val bom: Boolean = false, val line: Int)

    private fun notation(part: List<Node>): List<Named> {
        val first = part.firstOrNull() ?: return emptyList()
        if (first is Brackets) return if (first.open == '{') emptyList() else notations(first.inside)
        if (first is Quoted) return listOf(Named(Notation.Text(part.filterNot { it is Brackets && it.open == '{' }), line = first.line))
        val (path, size) = path(part)
        val name = path.lastOrNull() ?: return emptyList()
        val call = part.getOrNull(size) as? Brackets
        if (call == null || call.open != '(') {
            return listOf(
                when {
                    name == "BOM_COORDINATES" -> Named(Notation.SpringBoot, line = first.line)
                    path[0] == "projects" -> Named(Notation.Project(null, path.drop(1).joinToString(""), plain = true), line = first.line)
                    else -> Named(Notation.Reference(path), line = first.line)
                },
            )
        }
        return when (name) {
            "platform", "enforcedPlatform" -> notations(call.inside).map { Named(it.notation, true, it.line) }
            "project" -> {
                val keys = GradleScript.split(call.inside, ",").mapNotNull(::keyed).toMap()
                val rest = part.drop(size + 1).filterNot { it is Brackets && it.open == '{' }
                listOf(Named(Notation.Project(keys["path"] ?: call.inside.takeIf { keys.isEmpty() } ?: return emptyList(), null, "configuration" !in keys && rest.isEmpty()), line = first.line))
            }
            "testFixtures" -> notations(call.inside).mapNotNull { named -> (named.notation as? Notation.Project)?.let { Named(Notation.Project(it.path, it.accessor, plain = false), line = named.line) } }
            "variantOf", "create", "listOf", "setOf", "arrayOf", "module" -> notations(call.inside)
            "kotlin" -> {
                val (module, version) = GradleScript.split(call.inside, ",").let { it.getOrNull(0) to it.getOrNull(1) }
                val text = (module?.singleOrNull() as? Quoted)?.text ?: return emptyList()
                listOf(Named(Notation.Parts(listOf(Quoted("org.jetbrains.kotlin", false, first.line)), listOf(Quoted("kotlin-$text", false, first.line)), version), line = first.line))
            }
            // libs.findLibrary("jackson-core").get(), as convention plugins read a catalog
            "findLibrary", "findBundle" -> {
                val alias = (call.inside.singleOrNull() as? Quoted)?.text ?: return emptyList()
                listOf(Named(Notation.Reference(path.dropLast(1) + (if (name == "findBundle") listOf("bundles") else emptyList()) + VersionCatalog.accessor(alias).split('.')), line = first.line))
            }
            "get", "asProvider" -> listOf(Named(Notation.Reference(path.dropLast(1)), line = first.line))
            else -> emptyList() // files('…'), gradleApi(), a function of the script's own
        }
    }

    /** Where in a script the reader is. [words]: the names of the blocks around it. */
    private data class Block(
        val targets: List<Target> = emptyList(),
        val words: List<String> = emptyList(),
        val depth: Int = 0,
        val dependencies: Boolean = false,
        val constraints: Boolean = false,
        val build: Boolean = false,
        /** In the `dependencyManagement` block of Spring's plugin. */
        val spring: Boolean = false,
    )

    private class Reader {
        val values = ArrayList<GradleValue>()
        val declared = ArrayList<Declared>()
        val applied = ArrayList<Applied>()

        fun walk(nodes: List<Node>, block: Block) = GradleScript.statements(nodes).forEach { statement(it, block.copy(depth = block.depth + 1)) }

        private fun statement(nodes: List<Node>, block: Block) {
            value(nodes, block)
            val (path, size) = path(nodes)
            val name = path.lastOrNull()
            val rest = nodes.drop(size)
            val call = rest.firstOrNull() as? Brackets
            val body = rest.lastOrNull { it is Brackets && it.open == '{' } as? Brackets
            if (block.dependencies && dependency(path, nodes, rest, block)) return
            when {
                name == "dependencies" && body != null -> return walk(body(body), block.copy(dependencies = true))
                name == "constraints" && body != null && block.dependencies -> return walk(body(body), block.copy(constraints = true))
                name == "plugins" && path.size == 1 && body != null -> return GradleScript.statements(body(body)).forEach { plugin(it, block) }
                name == "project" && call?.open == '(' && body != null -> return walk(body(body), block.copy(targets = block.targets + Target.Named(listOf(nodes[size - 1], call))))
                (name == "subprojects" || name == "allprojects") && body != null -> return walk(body(body), block.copy(targets = block.targets + Target.Below(name == "allprojects")))
                name == "configure" && path.all { it == "configure" || it == "project" || it == "rootProject" } && call?.open == '(' && body != null ->
                    return walk(body(body), block.copy(targets = block.targets + Target.Named(call.inside)))
                // subprojects.findAll { … }.each { … }: some of them, which can't be told
                body != null && ("subprojects" in path || "allprojects" in path) -> return walk(body(body), block.copy(targets = block.targets + Target.Named(nodes)))
                name == "apply" -> return apply(path, rest, block)
                name == "force" -> named(rest, UseKind.FORCED, "force", block)
                name == "mavenBom" && block.spring -> return named(rest, UseKind.BOM, "mavenBom", block)
            }
            val inside = when {
                name == "buildscript" -> block.copy(build = true)
                name == "dependencyManagement" -> block.copy(spring = true)
                name in control -> block
                else -> block.copy(words = block.words + path + texts(rest))
            }
            blocks(nodes).forEach { walk(body(it), inside) }
        }

        /** The names given to a block: `configurations.named("spotbugs") { }`. */
        private fun texts(rest: List<Node>) = ((rest.firstOrNull() as? Brackets)?.takeIf { it.open == '(' }?.inside.orEmpty()).filterIsInstance<Quoted>().map { it.text }

        private fun blocks(nodes: List<Node>): List<Brackets> = nodes.filterIsInstance<Brackets>().flatMap { if (it.open == '{') listOf(it) else blocks(it.inside) }

        private fun named(rest: List<Node>, kind: UseKind, config: String, block: Block) {
            val args = (rest.firstOrNull() as? Brackets)?.takeIf { it.open == '(' }?.inside ?: rest
            for (each in notations(args)) declare(kind, each, config, null, emptyList(), block)
        }

        private fun declare(kind: UseKind, each: Named, config: String, version: List<Node>?, exclusions: List<String>, block: Block) {
            val test = Configurations.isTest(config) || block.words.any(Configurations::isTestBlock)
            val build = block.build || Configurations.isTool(config) || kind == UseKind.FORCED && block.words.any(Configurations::isTool)
            declared += Declared(kind, each.notation, config, version, exclusions, block.targets, test, build, version?.firstOrNull()?.line ?: each.line)
        }

        /** A statement in a `dependencies` block. False when it is something else, with blocks to look into. */
        private fun dependency(path: List<String>, nodes: List<Node>, rest: List<Node>, block: Block): Boolean {
            val name = path.singleOrNull()
            if (name in setOf("components", "modules", "attributesSchema", "artifactTypes")) return true
            if (name in control || name == "constraints" || path.size > 1) return false
            val first = nodes.firstOrNull()
            var config = name ?: (first as? Quoted)?.text ?: return false
            val arguments = if (name == null) nodes.drop(1) else rest
            val call = arguments.firstOrNull() as? Brackets
            var args = if (call?.open == '(') call.inside else arguments.filterNot { it is Brackets && it.open == '{' }
            if (config == "add") {
                val parts = GradleScript.split(args, ",")
                config = (parts.firstOrNull()?.singleOrNull() as? Quoted)?.text ?: return true
                args = parts.drop(1).flatten()
            }
            val options = (arguments.lastOrNull() as? Brackets)?.takeIf { it.open == '{' }?.let { GradleScript.statements(body(it)) }.orEmpty()
            if (block.spring) {
                springRule(config, args, options, block)
                return true
            }
            val version = options.firstOrNull { path(it).first.lastOrNull() == "version" }?.let(::richVersion)
            val exclusions = options.filter { path(it).first.lastOrNull() == "exclude" }.map(::exclusion) +
                if (options.any { it.size == 3 && (it[0] as? Word)?.text in setOf("transitive", "isTransitive") && (it[2] as? Word)?.text == "false" }) listOf("*:*") else emptyList()
            for (each in notations(args)) {
                val kind = when {
                    block.build && config == "classpath" -> UseKind.PLUGIN
                    each.bom -> UseKind.BOM
                    block.constraints -> UseKind.CONSTRAINT
                    else -> UseKind.USE
                }
                declare(kind, each, config, version, exclusions, block)
            }
            return true
        }

        /** `dependency 'a:b:1'` and `dependencySet(group: 'a', version: '1') { entry 'b' }`. */
        private fun springRule(name: String, args: List<Node>, options: List<List<Node>>, block: Block) {
            if (name == "dependency") return notations(args).forEach { declare(UseKind.CONSTRAINT, it, name, null, emptyList(), block) }
            if (name != "dependencySet") return
            val keys = GradleScript.split((args.singleOrNull() as? Brackets)?.inside ?: args, ",").mapNotNull(::keyed).toMap()
            for (entry in options.filter { path(it).first == listOf("entry") }) {
                val artifact = entry.drop(1).flatMap { if (it is Brackets) it.inside else listOf(it) }
                declare(UseKind.CONSTRAINT, Named(Notation.Parts(keys["group"] ?: return, artifact, keys["version"]), line = keys["version"]?.firstOrNull()?.line ?: 0), name, null, emptyList(), block)
            }
        }

        /** `version { strictly '1.0' }`: the one Gradle prefers. */
        private fun richVersion(option: List<Node>): List<Node>? {
            val body = option.lastOrNull() as? Brackets ?: return null
            val given = GradleScript.statements(body.inside).associate { path(it).first.lastOrNull() to it.drop(1).flatMap { node -> if (node is Brackets) node.inside else listOf(node) } }
            return listOf("prefer", "require", "strictly").firstNotNullOfOrNull { given[it] }
        }

        private fun exclusion(option: List<Node>): String {
            val keys = GradleScript.split(option.drop(1).flatMap { if (it is Brackets) it.inside else listOf(it) }, ",").mapNotNull(::keyed).toMap()
            fun text(key: String) = (keys[key]?.singleOrNull() as? Quoted)?.text ?: "*"
            return "${text("group")}:${text("module")}"
        }

        /** `id 'x' version '1'`, `id("x") version "1" apply false`, `alias(libs.plugins.x)`, `kotlin("jvm")` or `` `x` ``. */
        private fun plugin(nodes: List<Node>, block: Block) {
            val first = nodes.firstOrNull() as? Word ?: return
            val argument = nodes.getOrNull(1)?.let { if (it is Brackets && it.open == '(') it.inside else listOf(it) }.orEmpty()
            // `x` version "1" has no call after its name
            val id = when (first.text) {
                "id" -> argument
                "kotlin" -> listOf(Quoted("org.jetbrains.kotlin." + ((argument.firstOrNull() as? Quoted)?.text ?: return), false, first.line))
                "alias" -> argument
                else -> listOf(Quoted(first.text, false, first.line))
            }
            fun after(word: String) = nodes.indexOfFirst { it is Word && it.text == word }.takeIf { it > 0 }?.let { nodes.getOrNull(it + 1) }
            val version = after("version")?.let { if (it is Brackets) it.inside else listOf(it) }
            if ((after("apply").let { (it as? Brackets)?.inside?.firstOrNull() ?: it } as? Word)?.text != "false") applied += Applied(null, id, block.targets)
            val notation = if (first.text == "alias") Notation.Reference(path(id).first) else Notation.Text(id)
            if (first.text == "alias" || version != null) declared += Declared(UseKind.PLUGIN, notation, "plugins", version, emptyList(), block.targets, test = false, build = true, line = (version?.firstOrNull() ?: first).line)
        }

        private fun apply(path: List<String>, rest: List<Node>, block: Block) {
            val call = rest.firstOrNull() as? Brackets
            if (call?.open == '{') {
                for (each in GradleScript.statements(call.inside)) {
                    val argument = each.drop(1).flatMap { if (it is Brackets) it.inside else listOf(it) }
                    when ((each.firstOrNull() as? Word)?.text) {
                        "from" -> applied += Applied(argument, null, block.targets)
                        "plugin" -> applied += Applied(null, argument, block.targets)
                    }
                }
                return
            }
            val args = call?.inside ?: rest
            val keys = GradleScript.split(args, ",").mapNotNull(::keyed).toMap()
            keys["from"]?.let { applied += Applied(it, null, block.targets) }
            keys["plugin"]?.let { applied += Applied(null, it, block.targets) }
            if (keys.isEmpty() && path.dropLast(1).lastOrNull() in setOf("plugins", "pluginManager")) applied += Applied(null, args, block.targets)
        }

        /** `x = …` in every form scripts use, and each entry of a map under the map's name. */
        private fun value(nodes: List<Node>, block: Block) {
            val (path, size) = path(nodes)
            val call = nodes.getOrNull(size) as? Brackets
            // set('x', '1') in ext, extra.set("x", "1")
            if (path.lastOrNull() == "set" && call != null && (path.size > 1 && path[path.size - 2] in extras || path.size == 1 && block.words.lastOrNull() in extras)) {
                val parts = GradleScript.split(call.inside, ",")
                val name = (parts.getOrNull(0)?.singleOrNull() as? Quoted)?.text ?: return
                return add(name, parts.getOrNull(1) ?: return, block)
            }
            val by = nodes.indexOfFirst { it is Word && it.text == "by" }
            if (path.firstOrNull() == "val" && by == 2) { // val x by extra("1"), val x by extra { "1" }
                val name = (nodes[1] as? Word)?.text ?: return
                val given = nodes.drop(by + 1).takeIf { (it.firstOrNull() as? Word)?.text in extras }?.filterIsInstance<Brackets>()?.firstOrNull() ?: return
                return add(name, given.inside.filterNot { it is End }, block)
            }
            val equals = nodes.indexOfFirst { it is Sign && it.text in setOf("=", "+=") }
            if (equals < 1 || nodes.take(equals).any { it is Brackets && it.open != '[' || it is Sign && it.text !in setOf(".", ":", "<", ">", ",") }) return
            val left = nodes.take(equals).let { all -> all.indexOfFirst { it is Sign && it.text == ":" }.let { colon -> if (colon > 0) all.take(colon) else all } }
            add(name(left) ?: return, nodes.drop(equals + 1), block)
        }

        /** The last `a.b['c']` of what stands before the equals sign, without the words that only say where it is kept. */
        private fun name(left: List<Node>): String? {
            val parts = ArrayDeque<String>()
            var at = left.lastIndex
            while (at >= 0) {
                val node = left[at]
                if (node is Brackets) {
                    parts.addFirst((node.inside.singleOrNull() as? Quoted)?.text ?: return null)
                    at--
                    continue
                }
                parts.addFirst((node as? Word ?: return null).text)
                if ((left.getOrNull(at - 1) as? Sign)?.text != ".") break
                at -= 2
            }
            return parts.dropWhile { it in holders }.joinToString(".").takeIf(String::isNotEmpty)
        }

        private fun add(name: String, given: List<Node>, block: Block, deep: Int = 0) {
            val nodes = given.filterNot { it is End }
            values += GradleValue(name, nodes, nodes.firstOrNull()?.line ?: return, block.targets, block.depth)
            val map = nodes.singleOrNull() as? Brackets ?: (nodes.getOrNull(1) as? Brackets)?.takeIf { (nodes[0] as? Word)?.text in setOf("mapOf", "mutableMapOf") } ?: return
            if (map.open == '{' || deep > 5) return
            for (part in GradleScript.split(map.inside, ",")) {
                val (key, value) = keyed(part) ?: ((part.firstOrNull() as? Quoted)?.text ?: continue).takeIf { (part.getOrNull(1) as? Word)?.text == "to" }?.let { it to part.drop(2) } ?: continue
                add("$name.$key", value, block, deep + 1)
            }
        }
    }

    private val control = setOf("if", "else", "for", "while", "when", "try", "catch", "finally")
    private val extras = setOf("ext", "extra")
    val holders = setOf("ext", "extra", "project", "rootProject", "this", "properties")
}

/** What the name of a configuration says about who gets its libraries. */
internal object Configurations {

    private val word = Regex("[A-Z]?[a-z0-9]+")
    private val testWords = setOf("test", "tests", "testing", "integration", "functional", "jmh", "benchmark", "e2e")
    private val tools = setOf(
        "checkstyle", "pmd", "codenarc", "spotbugs", "ktlint", "detekt", "errorprone", "zinc", "jooqGenerator", "jacocoAgent", "jacocoAnt",
        "asciidoctorExtensions", "openapiGenerator", "protobufToolsLocator", "scalaCompilerPlugins",
    )

    private fun words(name: String) = word.findAll(name).map { it.value.lowercase() }

    fun isTest(config: String): Boolean = words(config).any { it in testWords || it == "it" }

    fun isTestBlock(name: String): Boolean = words(name).any(testWords::contains)

    /** Libraries of a tool that runs in the build. */
    fun isTool(config: String): Boolean = config in tools || config.endsWith("Plugins")

    /** Handed on to the modules that depend on this one. */
    fun isHandedOn(config: String): Boolean = config == "compile" || config == "runtime" || listOf("api", "implementation", "runtimeOnly").any { config.equals(it, ignoreCase = false) || config.endsWith(it.replaceFirstChar(Char::uppercase)) }
}
