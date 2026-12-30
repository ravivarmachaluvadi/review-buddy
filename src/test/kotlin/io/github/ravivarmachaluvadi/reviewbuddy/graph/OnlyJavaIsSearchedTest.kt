package io.github.ravivarmachaluvadi.reviewbuddy.graph

import com.intellij.openapi.vfs.VirtualFileFilter
import com.intellij.psi.JavaPsiFacade
import com.intellij.psi.impl.PsiManagerEx
import com.intellij.psi.search.GlobalSearchScope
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
        myFixture.addFileToProject("shop/data.properties", words.split(" ").joinToString("\n") { "$it=$it" })
        PsiManagerEx.getInstanceEx(project).setAssertOnFileLoadingFilter(VirtualFileFilter { it.extension != "java" }, testRootDisposable)
    }

    private fun ways(cls: String, name: String) =
        WayFinder(project).find(JavaPsiFacade.getInstance(project).findClass("shop.$cls", GlobalSearchScope.projectScope(project))!!.methods.single { it.name == name }).rows()

    fun testAMethodWithOneVersion() = assertEquals(listOf("GET /a > Api.a > close"), ways("Range", "close"))

    fun testAMethodWithManyVersions() = assertEquals(listOf("GET /a > Api.a > read"), ways("Store7", "read"))

    fun testAConstructor() = assertEquals(listOf("GET /a > Api.a > new Range"), ways("Range", "Range"))
}
