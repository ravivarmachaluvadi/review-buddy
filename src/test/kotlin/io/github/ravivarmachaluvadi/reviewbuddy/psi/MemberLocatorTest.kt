package io.github.ravivarmachaluvadi.reviewbuddy.psi

import com.intellij.psi.PsiClass
import com.intellij.psi.PsiField
import com.intellij.psi.PsiJavaFile
import com.intellij.psi.PsiMethod
import com.intellij.testFramework.fixtures.LightJavaCodeInsightFixtureTestCase

/** Double-click finds the member in the real file by class and signature, not by a line number that may have moved. */
class MemberLocatorTest : LightJavaCodeInsightFixtureTestCase() {

    private val base = ChangedSymbolMapperTest.BASE
    private val branch = base.replace(
        "    BigDecimal calculateTotal(",
        "    public Order placeOrder(Order order, String couponCode) {\n        return placeOrder(order);\n    }\n\n    BigDecimal calculateTotal(",
    ).replace("return repository.save(order);", "return repository.saveAndFlush(order);")

    private fun changed(signature: String): ChangedMember =
        ChangedSymbolMapper(project).map("OrderService.java", base, branch).members.single { it.signature == signature }

    fun testFindsTheRightOverload() {
        val file = myFixture.configureByText("OrderService.java", branch) as PsiJavaFile
        val found = MemberLocator.find(file, changed("placeOrder(Order, String)"))
        assertTrue("expected a method, got $found", found is PsiMethod)
        assertEquals(2, (found as PsiMethod).parameterList.parametersCount)
    }

    fun testStillFindsItWhenTheLocalFileHasMovedLines() {
        val localEdits = branch.replace("public class OrderService {", "// local, uncommitted notes\n// more notes\npublic class OrderService {")
        val file = myFixture.configureByText("OrderService.java", localEdits) as PsiJavaFile
        val found = MemberLocator.find(file, changed("placeOrder(Order)")) as PsiMethod
        assertEquals(1, found.parameterList.parametersCount)
        assertEquals("placeOrder", found.name)
    }

    fun testFindsClassesAndFields() {
        val file = myFixture.configureByText("OrderService.java", base) as PsiJavaFile
        val added = ChangedSymbolMapper(project).map("OrderService.java", null, base).members
        val cls = MemberLocator.find(file, added.single { it.type == MemberType.CLASS })
        val field = MemberLocator.find(file, added.single { it.type == MemberType.FIELD })
        assertEquals("OrderService", (cls as PsiClass).name)
        assertEquals("repository", (field as PsiField).name)
    }

    fun testReturnsNullWhenTheMemberIsGone() {
        val file = myFixture.configureByText("OrderService.java", base) as PsiJavaFile
        assertNull(MemberLocator.find(file, changed("placeOrder(Order, String)")))
    }
}
