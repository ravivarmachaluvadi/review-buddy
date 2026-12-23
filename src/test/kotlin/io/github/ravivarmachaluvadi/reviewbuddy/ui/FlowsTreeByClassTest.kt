package io.github.ravivarmachaluvadi.reviewbuddy.ui

import io.github.ravivarmachaluvadi.reviewbuddy.changes.SameEditFixture
import io.github.ravivarmachaluvadi.reviewbuddy.graph.FlowMap
import io.github.ravivarmachaluvadi.reviewbuddy.graph.ReadingItem
import io.github.ravivarmachaluvadi.reviewbuddy.graph.ReadingSection
import io.github.ravivarmachaluvadi.reviewbuddy.psi.ChangeKind
import org.junit.Assert.assertEquals
import org.junit.Test

/** Phase 6a: "Not on any flow" and "Tests" list a file's changes under one row, instead of one long flat list. */
class FlowsTreeByClassTest {

    private fun item(path: String, classFqn: String, signature: String, section: ReadingSection = ReadingSection.NO_FLOW, line: Int = 10) =
        ReadingItem(SameEditFixture.member(classFqn, signature, line = line), path, section, null, if (section == ReadingSection.NO_FLOW) "why" else null)

    private fun lines(vararg items: ReadingItem) =
        FlowsTree.lines(FlowsTree.build(FlowMap(emptyList(), items.toList(), SameEditFixture.flows.effort))).joinToString("\n")

    @Test
    fun aFilesChangesAreUnderItsNameAndALoneOneStaysAsItWas() {
        assertEquals(
            """
            Not on any flow · 6 changed
              HttpRouteParser · 3 changed
                [ ] 1. HttpRouteParser.doParse() · Modified · why
                [ ] 2. Rules.add() · Modified · why
                [ ] 3. HttpRouteParser.name() · Modified · why
              [ ] 4. Lone.only() · Modified · why
              OrderMapper.xml · 2 changed
                [ ] 5. OrderMapper.findOpen() · Modified · why
                [ ] 6. OrderMapper.markPaid() · Modified · why
            Tests · 2 changed
              LoneTest · 2 changed
                [ ] 7. LoneTest.a() · Modified
                [ ] 8. LoneTest.b() · Modified
            """.trimIndent(),
            lines(
                item("src/main/java/shop/HttpRouteParser.java", "shop.HttpRouteParser", "doParse()"),
                item("src/main/java/shop/HttpRouteParser.java", "shop.HttpRouteParser.Rules", "add()"),
                item("src/main/java/shop/HttpRouteParser.java", "shop.HttpRouteParser", "name()"),
                item("src/main/java/shop/Lone.java", "shop.Lone", "only()"),
                item("src/main/resources/mapper/OrderMapper.xml", "shop.OrderMapper", "findOpen()"),
                item("src/main/resources/mapper/OrderMapper.xml", "shop.OrderMapper", "markPaid()"),
                item("src/test/java/shop/LoneTest.java", "shop.LoneTest", "a()", ReadingSection.TESTS),
                item("src/test/java/shop/LoneTest.java", "shop.LoneTest", "b()", ReadingSection.TESTS),
            ),
        )
    }

    /** Two modules can have a class of the same name: each file has its own row, with the short place the Overview shows. */
    @Test
    fun filesOfTheSameNameSayWhichIsWhich() {
        assertEquals(
            """
            Not on any flow · 4 changed
              Prices · 2 changed · api › shop
                [ ] 1. Prices.a() · Modified · why
                [ ] 2. Prices.b() · Modified · why
              Prices · 2 changed · core › shop
                [ ] 3. Prices.c() · Modified · why
                [ ] 4. Prices.d() · Modified · why
            """.trimIndent(),
            lines(
                item("api/src/main/java/shop/Prices.java", "shop.Prices", "a()"),
                item("api/src/main/java/shop/Prices.java", "shop.Prices", "b()"),
                item("core/src/main/java/shop/Prices.java", "shop.Prices", "c()"),
                item("core/src/main/java/shop/Prices.java", "shop.Prices", "d()"),
            ),
        )
    }
}
