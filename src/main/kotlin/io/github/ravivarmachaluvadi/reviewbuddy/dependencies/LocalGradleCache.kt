package io.github.ravivarmachaluvadi.reviewbuddy.dependencies

import java.io.IOException
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.InvalidPathException
import java.nio.file.Path

/**
 * The poms Gradle has already downloaded on this computer: `<group>/<artifact>/<version>/<checksum>/<artifact>-<version>.pom`.
 * Like [LocalMavenRepository], it only reads: a pom that isn't here is null.
 */
class LocalGradleCache(private val folder: Path?) {

    private val read = HashMap<String, PomFile?>()

    fun pom(group: String, artifact: String, version: String): PomFile? {
        // The names come from the project's files, so they must not lead out of the folder
        if (folder == null || !listOf(group, artifact, version).all(LocalMavenRepository::isName)) return null
        return read.getOrPut("$group:$artifact:$version") {
            val versionFolder = folder.resolve("$group/$artifact/$version")
            try {
                if (!Files.isDirectory(versionFolder)) return@getOrPut null
                val file = Files.newDirectoryStream(versionFolder).use { checksums ->
                    checksums.map { it.resolve("$artifact-$version.pom") }.firstOrNull { Files.isRegularFile(it) }
                }
                file?.let { PomReader.parse("$group:$artifact:$version", String(Files.readAllBytes(it), StandardCharsets.UTF_8), inProject = false) }
            } catch (_: IOException) {
                null
            }
        }
    }

    companion object {

        /** The one Gradle uses on this computer: below `GRADLE_USER_HOME`, else `~/.gradle`. */
        fun find(): LocalGradleCache {
            val home = try {
                System.getenv("GRADLE_USER_HOME")?.takeIf(String::isNotBlank)?.let(Path::of)
            } catch (_: InvalidPathException) {
                null
            } ?: Path.of(System.getProperty("user.home"), ".gradle")
            return LocalGradleCache(home.resolve("caches/modules-2/files-2.1"))
        }
    }
}
