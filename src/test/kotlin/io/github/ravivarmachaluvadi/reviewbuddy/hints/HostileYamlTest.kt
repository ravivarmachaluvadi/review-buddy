package io.github.ravivarmachaluvadi.reviewbuddy.hints

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Configuration files made to harm whoever only looks at the project. Since phase 7c all of them are read, not only the changed ones. */
class HostileYamlTest {

    private fun ok(odd: String) = assertEquals(setOf("yes"), ConfigKeys.yamlValues("ok: yes\n$odd")["ok"])

    /** Thirteen maps, each with ten times the keys of the one before: written out, ten million million keys. */
    @Test(timeout = 20_000)
    fun aliasesThatMultiply() = ok("a0: &a0 {x: 1}\n" + (1..13).joinToString("\n") { n -> "a$n: &a$n {${(0..9).joinToString { "k$it: *a${n - 1}" }}}" })

    @Test(timeout = 20_000)
    fun manyAliasesOfABigMap() = ok("big: &big\n" + (1..20_000).joinToString("") { "  k$it: 1\n" } + (1..20_000).joinToString("\n") { "b$it: *big" })

    @Test(timeout = 20_000)
    fun aVeryDeepMap() = ok("deep: " + "{a: ".repeat(200_000))

    @Test(timeout = 20_000)
    fun aLineOfSpaces() = ok("x" + " ".repeat(400_000) + "y")

    /** The limits are far above what a real file needs. */
    @Test
    fun aRealFileIsReadWhole() {
        val base = "base: &base\n" + (1..200).joinToString("") { "  k$it: v$it\n" }
        val values = ConfigKeys.yamlValues(base + (1..50).joinToString("\n") { "app$it: *base" } + "\nend: {a: {b: {c: {d: {e: x}}}}}\nspaced  : z")
        assertEquals(setOf("v200"), values["app50.k200"])
        assertEquals(setOf("x"), values["end.a.b.c.d.e"])
        assertEquals(setOf("z"), values["spaced"])
        assertTrue(values.size > 10_000)
    }
}
