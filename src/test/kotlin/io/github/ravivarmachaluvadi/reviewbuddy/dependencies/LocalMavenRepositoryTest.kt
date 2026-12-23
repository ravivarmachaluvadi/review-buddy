package io.github.ravivarmachaluvadi.reviewbuddy.dependencies

import com.intellij.openapi.util.io.FileUtil
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test
import java.io.File

/** Where Maven keeps what it downloaded. A pom's texts name the file to read, so they may only name one inside it. */
class LocalMavenRepositoryTest {

    private val home: File = FileUtil.createTempDirectory("review-buddy-home", null, false)

    @After
    fun deleteHome() {
        FileUtil.delete(home)
    }

    private fun write(path: String, text: String) = File(home, path).apply { parentFile.mkdirs(); writeText(text) }

    @Test
    fun readsADownloadedPom() {
        write("m2/com/acme/platform/1.0/platform-1.0.pom", Poms.pom("platform", group = "com.acme"))
        val repository = LocalMavenRepository(home.toPath().resolve("m2"))
        assertNotNull(repository.pom("com.acme", "platform", "1.0"))
        assertNull("another version isn't the same file", repository.pom("com.acme", "platform", "1.1"))
        assertNull(LocalMavenRepository(null).pom("com.acme", "platform", "1.0"))
    }

    @Test
    fun neverLeavesTheFolder() {
        write("m2/secret-1.pom", Poms.pom("secret")) // where a/../../secret/1/../../secret-1.pom leads from m2/x
        val repository = LocalMavenRepository(home.toPath().resolve("m2/x").also { it.toFile().mkdirs() })
        assertNull(repository.pom("a", "../../secret", "1"))
        assertNull(repository.pom("a", "..", "1"))
        assertNull(repository.pom("a", "b", "\${version}"))
        assertNull(repository.pom("", "b", "1"))
    }

    @Test
    fun theFolderMavenUses() {
        val m2 = home.toPath().resolve(".m2")
        assertEquals(m2.resolve("repository"), LocalMavenRepository.folder(home.toPath(), null))
        write(".m2/settings.xml", "<settings><!-- <localRepository>/no</localRepository> --><localRepository>\${user.home}/jars</localRepository></settings>")
        assertEquals(home.toPath().resolve("jars"), LocalMavenRepository.folder(home.toPath(), null))
        assertEquals("the one given to the IDE wins", home.toPath().resolve("given"), LocalMavenRepository.folder(home.toPath(), home.resolve("given").path))
        write(".m2/settings.xml", "<settings><localRepository>")
        assertEquals(m2.resolve("repository"), LocalMavenRepository.folder(home.toPath(), null))
    }
}
