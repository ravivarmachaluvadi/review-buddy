package io.github.ravivarmachaluvadi.reviewbuddy.dependencies

import com.intellij.openapi.util.io.FileUtil
import io.github.ravivarmachaluvadi.reviewbuddy.dependencies.Poms.dep
import io.github.ravivarmachaluvadi.reviewbuddy.dependencies.Poms.deps
import io.github.ravivarmachaluvadi.reviewbuddy.dependencies.Poms.pom
import io.github.ravivarmachaluvadi.reviewbuddy.dependencies.Poms.props
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Test
import java.io.File

/** Build files made to harm whoever only looks at the branch: they must not hang the review, nor read a file they name. */
class HostileFilesTest {

    private val none = LocalMavenRepository(null)

    private fun maven(text: String): List<String> =
        DependencyHints.find(mapOf("pom.xml" to text.replace("1.1", "1.0.5")), mapOf("pom.xml" to text), mapOf("pom.xml" to "pom.xml"), none).map { it.text }

    private fun gradle(text: String): List<String> =
        GradleHints.find(mapOf("build.gradle" to text.replace("1.1", "1.0")), mapOf("build.gradle" to text), mapOf("build.gradle" to "build.gradle")) { _, _, _ -> null }.map { it.text }

    /** Ten properties, each ten times the next: written out, ten thousand million texts. */
    @Test(timeout = 20_000)
    fun propertiesThatMultiply() {
        val properties = (0..12).map { "p$it" to "\${p${it + 1}}".repeat(10) }.toTypedArray()
        assertEquals(
            listOf("a.b:lib 1.0.5 → 1.1 (minor) · used by shop"),
            maven(pom("shop", props(*properties) + deps(dep("a.b:lib:1.1"), dep("a.b:odd:\${p0}")))),
        )
    }

    /** Lists of dependencies, each ten times the next. */
    @Test(timeout = 20_000)
    fun listsThatMultiply() {
        val lists = (0..12).joinToString("\n") { "ext.l$it = [${"l${it + 1}, ".repeat(10)}'a.b:x$it:3']" }
        assertEquals(listOf("a.b:ok 1.0 → 1.1 (minor) · used by the root project"), gradle("$lists\ndependencies {\n  api 'a.b:ok:1.1'\n  api l0\n}"))
    }

    /** The same with lists of projects. */
    @Test(timeout = 20_000)
    fun projectListsThatMultiply() {
        val lists = (0..12).joinToString("\n") { "ext.m$it = [${"m${it + 1}, ".repeat(10)}project(':a')]" }
        assertEquals(listOf("a.b:ok 1.0 → 1.1 (minor) · used by the root project"), gradle("$lists\ndependencies {\n  api 'a.b:ok:1.1'\n}\nconfigure(m0) {\n  dependencies { api 'a.b:in:3' }\n}"))
    }

    private val ok = listOf("a.b:ok 1.0 → 1.1 (minor) · used by the root project")

    private fun gradleWith(odd: String) = gradle("dependencies { api 'a.b:ok:1.1' }\n$odd")

    /** Each line end looks for the next line that isn't empty. */
    @Test(timeout = 20_000)
    fun aScriptOfEmptyLines() = assertEquals(ok, gradleWith("\n".repeat(900_000) + "x"))

    @Test(timeout = 20_000)
    fun oneVeryLongLine() = assertEquals(ok, gradleWith("x = " + "+/a/ ".repeat(180_000)))

    @Test(timeout = 20_000)
    fun aValueWithManyBrackets() = assertEquals(ok, gradleWith("dependencies { api \"a.b:odd:\${${"a{}".repeat(200_000)}}\" }"))

    /** A long value, twice in the next one, twice in the next. */
    @Test(timeout = 20_000)
    fun longValuesThatMultiply() {
        val values = (0..10).joinToString("\n") { "ext.w$it = \"\${w${it + 1}}\${w${it + 1}}\"" }
        assertEquals(ok, gradleWith("$values\next.w11 = '${"y".repeat(500_000)}'\ndependencies { api \"a.b:odd:\$w0\"; api \"a.b:odd2:\$w0\" }"))
    }

    @Test(timeout = 20_000)
    fun entitiesThatNameAFileOrMultiply() {
        val secret = FileUtil.createTempFile("review-buddy", ".txt").apply { writeText("7.7.7-secret") }
        try {
            val address = secret.toURI().toString()
            for (entity in listOf("<!ENTITY x SYSTEM \"$address\">", "<!ENTITY % y SYSTEM \"$address\"> %y;", "<!ENTITY x \"7.7.7-secret\">")) {
                val text = "<!DOCTYPE project [$entity]>\n" + pom("shop", deps(dep("a.b:lib:&x;"), dep("a.b:ok:1.1")))
                assertFalse(entity, PomReader.parse("pom.xml", text)?.entries.orEmpty().any { "7.7.7" in it.version.orEmpty() })
            }
            val laughs = (0..12).joinToString("") { "<!ENTITY l$it \"${"&l${it + 1};".repeat(10)}\">" }
            PomReader.parse("pom.xml", "<!DOCTYPE project [$laughs]>\n" + pom("shop", deps(dep("a.b:lib:&l0;"))))
        } finally {
            FileUtil.delete(secret)
        }
    }

    @Test(timeout = 20_000)
    fun aVeryDeepAndAVeryLongPom() {
        assertNull(PomReader.parse("pom.xml", "<project>" + "<a>".repeat(200_000)))
        PomReader.parse("pom.xml", pom("shop", "<a>".repeat(200_000) + "</a>".repeat(200_000)))
        val many = (1..20_000).map { dep("a.b:lib$it:3") }.toTypedArray()
        assertEquals(listOf("a.b:ok 1.0.5 → 1.1 (minor) · used by shop"), maven(pom("shop", deps(dep("a.b:ok:1.1"), *many))))
    }

    /** Names that would lead out of the folder of downloaded poms. */
    @Test
    fun namesThatLeaveTheFolder() {
        val folder = FileUtil.createTempDirectory("review-buddy", null, false)
        try {
            File(folder, "x/1").mkdirs()
            File(folder, "x/1/x-1.pom").writeText(pom("x"))
            val inside = File(folder, "repository").apply { mkdirs() }.toPath()
            for ((group, artifact, version) in listOf(Triple("..", "x", "1"), Triple("a", "../../x", "1"), Triple("a", "..", "x/1"), Triple("", "x", "1"), Triple("a", "x", "C:\\x"))) {
                assertNull("$group:$artifact:$version", LocalMavenRepository(inside).pom(group, artifact, version))
                assertNull("$group:$artifact:$version", LocalGradleCache(inside).pom(group, artifact, version))
            }
        } finally {
            FileUtil.delete(folder)
        }
    }
}
