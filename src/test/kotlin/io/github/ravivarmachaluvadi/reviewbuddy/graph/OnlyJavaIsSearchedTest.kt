package io.github.ravivarmachaluvadi.reviewbuddy.graph

import com.intellij.openapi.fileTypes.impl.FileTypeOverrider
import com.intellij.openapi.vfs.VirtualFileFilter
import com.intellij.psi.JavaPsiFacade
import com.intellij.psi.impl.PsiManagerEx
import com.intellij.psi.search.GlobalSearchScope
import com.intellij.testFramework.ExtensionTestUtil
import com.intellij.testFramework.fixtures.LightJavaCodeInsightFixtureTestCase

/**
 * Projects such as hapi-fhir keep hundreds of megabytes of test data beside the code, and words such as `read` and `status` stand all over it. The
 * searches for callers must not go through it: "How work gets here" took up to 105 seconds there for one method.
 */
class OnlyJavaIsSearchedTest : LightJavaCodeInsightFixtureTestCase() {

    override fun getProjectDescriptor() = SpringStubs.projectDescriptor

    private fun add(name: String, code: String) = myFixture.addFileToProject("shop/$name.java", "package shop;\nimport org.springframework.web.bind.annotation.*;\n$code")

    override fun setUp() {
        super.setUp()
        add("Store", "public abstract class Store { public abstract void read(); }")
        // More versions than the search asks for one by one
        for (at in 1..25) add("Store$at", "public class Store$at extends Store { public void read() { } }")
        add("Range", "public class Range<T> { public Range() { } public void close() { } }")
        add("Api", """
            @RestController public class Api {
                @GetMapping("/a") public void a(Store store) { store.read(); new Range<String>().close(); }
            }
        """)
        val words = "Store read Range close Api a getRepository getMethod publishEvent send"
        myFixture.addFileToProject("shop/data.xml", "<read status=\"$words\"><close>$words</close><Range/><Store/></read>")
        myFixture.addFileToProject("shop/data.txt", words)
        // Its keys count as code for IntelliJ, unlike the words of the other two
        myFixture.addFileToProject("shop/data.properties", words.split(" ").joinToString("\n") { "$it=1" })
        PsiManagerEx.getInstanceEx(project).setAssertOnFileLoadingFilter(VirtualFileFilter { it.extension != "java" }, testRootDisposable)
    }

    private fun ways(cls: String, name: String) =
        WayFinder(project).find(JavaPsiFacade.getInstance(project).findClass("shop.$cls", GlobalSearchScope.projectScope(project))!!.methods.single { it.name == name }).rows()

    fun testAMethodWithOneVersion() = assertEquals(listOf("GET /a > Api.a > close"), ways("Range", "close"))

    fun testAMethodWithManyVersions() = assertEquals(listOf("GET /a > Api.a > read"), ways("Store7", "read"))

    fun testAConstructor() = assertEquals(listOf("GET /a > Api.a > new Range"), ways("Range", "Range"))

    /** A search asks about every file that has the word, millions of times on a large branch, and IntelliJ matches a file's type by patterns. */
    fun testTheNameOfTheFileDecides() {
        val asked = ArrayList<String>()
        ExtensionTestUtil.maskExtensions(FileTypeOverrider.EP_NAME, listOf(FileTypeOverrider { asked += it.name; null }), testRootDisposable)
        val code = myFixture.findFileInTempDir("shop/Api.java")
        val data = myFixture.findFileInTempDir("shop/data.xml")
        val loud = myFixture.addFileToProject("shop/Loud.JAVA", "package shop; public class Loud { }").virtualFile
        val scope = Searches.java(GlobalSearchScope.projectScope(project))
        asked.clear()
        assertTrue(code in scope)
        assertTrue("Windows doesn't care how the ending is written", loud in scope)
        assertFalse(data in scope)
        assertEquals("files whose type was asked for", emptyList<String>(), asked)
        assertFalse("only what the scope has", code in Searches.java(GlobalSearchScope.EMPTY_SCOPE))
        assertEquals("the same scope, so that IntelliJ searches it once", scope, Searches.java(GlobalSearchScope.projectScope(project)))
    }
}
