package io.github.ravivarmachaluvadi.reviewbuddy.dependencies

import com.intellij.openapi.util.io.FileUtil
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.io.File

/** The poms Gradle has already downloaded: `<group>/<artifact>/<version>/<checksum>/<artifact>-<version>.pom`. */
class LocalGradleCacheTest {

    private val folder: File = FileUtil.createTempDirectory("review-buddy-gradle", null, false)

    @After
    fun deleteFolder() {
        FileUtil.delete(folder)
    }

    private fun write(path: String, text: String) = File(folder, path).run { parentFile.mkdirs(); writeText(text) }

    @Test
    fun aPomIsBelowItsChecksum() {
        write("a.b/lib-bom/1.0/0123abc/lib-bom-1.0.jar", "not this one")
        write("a.b/lib-bom/1.0/89efab/lib-bom-1.0.pom", Poms.pom("lib-bom", group = "a.b"))
        val pom = LocalGradleCache(folder.toPath()).pom("a.b", "lib-bom", "1.0")
        assertEquals("lib-bom", pom?.artifact)
        assertEquals("a library's pom is no file of the project", false, pom?.inProject)
        assertNull(LocalGradleCache(folder.toPath()).pom("a.b", "lib-bom", "1.1"))
        assertNull(LocalGradleCache(null).pom("a.b", "lib-bom", "1.0"))
    }

    /** The names come from the files of a pull request. */
    @Test
    fun aNameNeverLeavesTheFolder() {
        write("secret/1.0/x/secret-1.0.pom", Poms.pom("secret"))
        val cache = LocalGradleCache(File(folder, "cache").apply { mkdirs() }.toPath())
        assertNull(cache.pom("..", "secret", "1.0"))
        assertNull(cache.pom("a", "../../secret", "1.0"))
        assertNull(cache.pom("a", "lib", ".."))
    }
}
