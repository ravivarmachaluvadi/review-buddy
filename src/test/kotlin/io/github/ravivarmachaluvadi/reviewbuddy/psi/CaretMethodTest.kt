package io.github.ravivarmachaluvadi.reviewbuddy.psi

import com.intellij.testFramework.fixtures.LightJavaCodeInsightFixtureTestCase
import io.github.ravivarmachaluvadi.reviewbuddy.diagram.MermaidGenerator
import io.github.ravivarmachaluvadi.reviewbuddy.graph.DemoShop
import io.github.ravivarmachaluvadi.reviewbuddy.graph.SpringStubs

/**
 * The method under the caret, by the same key the flows use, so the Diagram tab can light its box. Code in a lambda or an
 * anonymous class belongs to the method around it, as in the caller walk.
 */
class CaretMethodTest : LightJavaCodeInsightFixtureTestCase() {

    override fun getProjectDescriptor() = SpringStubs.projectDescriptor

    private fun keyAt(path: String, marker: String, shift: Int = 0): String? {
        val file = myFixture.findFileInTempDir(path)!!.let { psiManager.findFile(it)!! }
        val offset = file.text.indexOf(marker)
        assertTrue("$marker not in $path", offset >= 0)
        return CaretMethod.keyAt(file, offset + shift)
    }

    fun testTheCaretInAMethodGivesTheKeyItsBoxHasOnTheDiagram() {
        val flow = DemoShop.flowMap(myFixture, DemoShop.DEMO, DemoShop.DEMO_UNCHANGED).flows.first()
        val boxes = MermaidGenerator.flowchart(flow).targets
        assertEquals(boxes.getValue("n2").key, keyAt("shop/order/OrderService.java", "applyDiscount(order, discountCode);"))
        assertEquals(boxes.getValue("n4").key, keyAt("shop/order/OrderService.java", "discountPolicy.apply(order.getTotal(), code)"))
        assertEquals(boxes.getValue("n1").key, keyAt("shop/order/OrderController.java", "create(Order order", shift = 2))
    }

    fun testALambdaOrAnAnonymousClassBelongsToTheMethodAroundIt() {
        myFixture.addFileToProject(
            "shop/Jobs.java",
            """
            package shop;
            import java.util.List;
            class Jobs {
                void each(List<String> names) {
                    names.forEach(name -> System.out.println(name.trim()));
                }
                Runnable later(int times) {
                    return new Runnable() {
                        public void run() { System.out.println(times + 1); }
                    };
                }
            }
            """.trimIndent(),
        )
        assertEquals("shop.Jobs#each(List)", keyAt("shop/Jobs.java", "name.trim()"))
        assertEquals("shop.Jobs#later(int)", keyAt("shop/Jobs.java", "times + 1"))
    }

    fun testOutsideAnyMethodThereIsNoKey() {
        myFixture.addFileToProject(
            "shop/Prices.java",
            """
            package shop;
            class Prices {
                private int vat = 20;
                int gross(int net) { return net + vat; }
            }
            """.trimIndent(),
        )
        assertNull(keyAt("shop/Prices.java", "vat = 20"))
        assertNull(keyAt("shop/Prices.java", "package shop"))
        assertEquals("shop.Prices#gross(int)", keyAt("shop/Prices.java", "net + vat"))
    }
}
