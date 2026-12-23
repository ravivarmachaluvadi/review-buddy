package io.github.ravivarmachaluvadi.reviewbuddy.dependencies

import io.github.ravivarmachaluvadi.reviewbuddy.hints.rules.Code

/** What a changed version is for, the one a hint is named after first. */
internal enum class LibraryKind(val word: String) { BOM("BOM"), PARENT("Parent"), LIBRARY(""), PLUGIN("Build plugin"), BUILD("Build library") }

/** What the reviewer reads about a changed version, the same for Maven and Gradle. */
internal object VersionWords {

    const val IN_THE_BUILD = "runs in the build, not in the application"

    /** @param name what the changed text is called, when it can set several versions: a property, or a key of a version catalog */
    fun change(libraries: Map<String, LibraryKind>, old: String, new: String, where: String, name: String?, reach: List<String>): String {
        val main = libraries.values.min()
        val (first, others) = libraries.entries.partition { it.value == main }
        val versions = "$old → $new${jump(old, new)}$where"
        val names = first.map { it.key }
        val what = if (names.size == 1 || name == null) "${main.word} ${names[0]} $versions".trim()
        else "$name $versions, for ${main.word} ${Code.list(names, 3)}".replace("  ", " ")
        val also = others.takeIf { it.isNotEmpty() }?.let { more -> "also " + Code.list(more.map { "the ${it.value.word.replaceFirstChar(Char::lowercase).ifEmpty { "library" }} ${it.key}" }, 3) }
        return listOfNotNull(what, *reach.toTypedArray(), also).joinToString(" · ")
    }

    fun jump(old: String, new: String): String = VersionJump.label(old, new)?.let { " ($it)" }.orEmpty()

    /**
     * Who gets the new version.
     *
     * @param many it stands for many libraries: a BOM or a parent
     * @param using the modules that name the library, [through] how many get it through them, [inTests] those only in tests
     * @param unsure there may be more
     * @param importing the modules that only import the BOM (Gradle: it counts there for what other libraries bring in)
     */
    fun reach(many: Boolean, using: List<String>, through: Int, inTests: List<String>, unsure: Boolean, importing: List<String> = emptyList()): List<String> {
        val imports = importing.size.takeIf { it > 0 }?.let {
            "$it ${if (using.isEmpty()) "" else "more "}only ${if (it == 1) "imports" else "import"} it, for what other libraries bring in: ${names(importing)}"
        }
        if (using.isEmpty() && inTests.isEmpty()) {
            return listOfNotNull(if (many) "no module found that uses a version it sets" else "no module names it: it counts where another library brings it in", imports)
        }
        if (using.isEmpty()) return listOfNotNull("only used in tests, by ${names(inTests)}", imports)
        val (them, those) = (if (many) "them" else "it") to (if (using.size == 1) "that one" else "those")
        val least = if (unsure) "at least " else ""
        return listOfNotNull(
            if (many) "sets versions in $least${using.size} ${if (using.size == 1) "module" else "modules"}: ${names(using)}" else "used by $least${names(using)}",
            through.takeIf { it > 0 }?.let { "$it more ${if (it == 1) "module gets" else "modules get"} $them through $those" },
            inTests.size.takeIf { it > 0 }?.let { "$it only in tests" },
            imports,
        )
    }

    fun names(modules: List<String>): String = Code.list(modules.sorted(), 3)
}
