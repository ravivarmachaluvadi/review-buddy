package io.github.ravivarmachaluvadi.reviewbuddy.dependencies

import java.io.IOException
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.InvalidPathException
import java.nio.file.Path

/**
 * The poms Maven has already downloaded on this computer. The list of versions an outside BOM sets is only there, not in the
 * project. Nothing is ever downloaded: a pom that isn't here is null.
 */
class LocalMavenRepository(private val folder: Path?) {

    private val read = HashMap<String, PomFile?>()

    fun pom(group: String, artifact: String, version: String): PomFile? {
        // The names come from the project's files, so they must not lead out of the folder
        if (folder == null || !listOf(group, artifact, version).all(::isName)) return null
        return read.getOrPut("$group:$artifact:$version") {
            val file = folder.resolve("${group.replace('.', '/')}/$artifact/$version/$artifact-$version.pom")
            try {
                if (Files.isRegularFile(file)) PomReader.parse("$group:$artifact:$version", text(file), inProject = false) else null
            } catch (_: IOException) {
                null
            }
        }
    }

    companion object {

        private val name = Regex("""[\w\-]([\w.\-]*[\w\-])?""")

        /** One part of a library's name or its version, safe as the name of a folder. */
        fun isName(text: String): Boolean = name.matches(text)

        /** The one Maven uses on this computer. */
        fun find(): LocalMavenRepository = LocalMavenRepository(folder(Path.of(System.getProperty("user.home")), System.getProperty("maven.repo.local")))

        /** [given] (Maven's own `maven.repo.local`), else the one named in `~/.m2/settings.xml`, else `~/.m2/repository`. */
        fun folder(home: Path, given: String?): Path {
            val settings = home.resolve(".m2/settings.xml")
            val named = try {
                if (Files.isRegularFile(settings)) Xml.parse(text(settings))?.text("localRepository")?.replace("\${user.home}", home.toString()) else null
            } catch (_: IOException) {
                null
            }
            return try {
                (given ?: named)?.let(Path::of)
            } catch (_: InvalidPathException) {
                null
            } ?: home.resolve(".m2/repository")
        }

        private fun text(file: Path) = String(Files.readAllBytes(file), StandardCharsets.UTF_8)
    }
}
