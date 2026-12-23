package io.github.ravivarmachaluvadi.reviewbuddy.graph

import com.intellij.psi.JavaPsiFacade
import com.intellij.psi.PsiMethod
import com.intellij.psi.search.GlobalSearchScope
import com.intellij.testFramework.fixtures.LightJavaCodeInsightFixtureTestCase

/** The run order the Flows tab sorts its steps by (phase 4h-2), and what it adds to 3b-1's walk. */
class RunOrderTest : LightJavaCodeInsightFixtureTestCase() {

    override fun getProjectDescriptor() = SpringStubs.projectDescriptor

    private fun method(cls: String, name: String): PsiMethod =
        JavaPsiFacade.getInstance(project).findClass("shop.$cls", GlobalSearchScope.projectScope(project))!!.methods.single { it.name == name }

    private fun addShop() {
        myFixture.addFileToProject("shop/A.java", "package shop; public class A { }")
        myFixture.addFileToProject("shop/B.java", "package shop; public class B { }")
        myFixture.addFileToProject("shop/C.java", "package shop; public class C { }")
        myFixture.addFileToProject("shop/D.java", "package shop; public class D { public D() { } }")
        myFixture.addFileToProject(
            "shop/Maker.java",
            """
            package shop;
            import java.util.function.Supplier;
            public class Maker {
                public void make() {
                    new A();
                    Supplier<B> b = B::new;
                    new C() { };
                    new D();
                }
            }
            """.trimIndent(),
        )
    }

    /** `new A()`, `B::new` and `new C() { }` of classes with no constructor written run Java's own constructor, there. */
    fun testCreatingAClassWithNoConstructorRunsJavasOwnWhereItIsWritten() {
        addShop()
        assertEquals(listOf("shop.A#A()", "shop.B#B()", "shop.C#C()", "shop.D#D()"), RunOrder(project).of(method("Maker", "make")))
    }

    /**
     * Phase 4i-1 changes only what "Flow from here" draws: the Flows tab still lists a client chain's setup steps and the
     * right side of `a || b()`, in the order they run.
     */
    fun testSetupStepsAndShortCircuitsKeepTheirPlaceInTheRunOrder() {
        RpcShop.add(myFixture)
        myFixture.addFileToProject(
            "shop/Guard.java",
            """
            package shop;
            public class Guard {
                public void check(boolean strict, int n) {
                    if (!strict || exists()) { done(); }
                    boolean y = isOn() || n > 2 || valid();
                }
                boolean exists() { return true; }
                boolean valid() { return true; }
                boolean isOn() { return true; }
                void done() {}
            }
            """.trimIndent(),
        )
        fun names(keys: List<String>) = keys.map { it.substringBefore('(') }
        assertEquals(
            listOf("shop.Clients#withService", "shop.Clients.ProxyBuilder#withHost", "shop.MetadataServiceImpl#getServerMetadata"),
            names(RunOrder(project).of(method("Monitor", "fetch"))),
        )
        assertEquals(listOf("shop.Guard#exists", "shop.Guard#done", "shop.Guard#isOn", "shop.Guard#valid"), names(RunOrder(project).of(method("Guard", "check"))))
    }

    /** "Flow from here" draws what is written: Java's own constructors stay out of its diagram (3b-1, unchanged). */
    fun testFlowFromHereStillLeavesJavasOwnConstructorsOut() {
        addShop()
        val calls = CallSequenceBuilder(project).build(method("Maker", "make")).events.filterIsInstance<SeqCall>()
        assertEquals(listOf("new D"), calls.map { it.method.display })
    }
}
