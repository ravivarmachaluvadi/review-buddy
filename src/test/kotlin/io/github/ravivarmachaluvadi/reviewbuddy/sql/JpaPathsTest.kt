package io.github.ravivarmachaluvadi.reviewbuddy.sql

import org.junit.Assert.assertEquals
import org.junit.Test

/** Phase 8e: the fields a query in JPA's own language goes through to other entities ([JpaPaths]). */
class JpaPathsTest {

    /** "Loan.client*": the last field itself is read. */
    private fun check(expected: String, query: String) =
        assertEquals(query, expected, JpaPaths.of(query).joinToString { it.entity + it.fields.joinToString("") { field -> ".$field" } + if (it.isRead) "*" else "" })

    @Test
    fun joins() {
        check("Loan.client*, Loan.client.office*, Loan.client.office.id", "select 1 from Loan loan left join loan.client c left join c.office co where co.id = 1")
        check("Order.items*, Order.client*, Order.state", "from Order as o join fetch o.items join fetch o.client where o.state = 1")
        check("Order.items*, Order.items.n", "select 1 from Order o, in (o.items) i where i.n > 1")
        check("Order.items*, Order.client*, Order.client.name", "from Order o\n INNER JOIN o.items\n JOIN o.client AS c\n where c.name = 'a'")
    }

    @Test
    fun whatIsSelected() = check("Order.client*, Order.client.name*, Order.client, Order.id", "select o.client, o.client.name from Order o where o.client = :who order by o.id")

    @Test
    fun severalEntities() {
        check("Order.id*, Item.order, Item.order.client.name", "select o.id from Order o,Item i where i.order = o and i.order.client.name = 'x'")
        check("shop.Order.id*", "select o.id from shop.Order o")
    }

    @Test
    fun aQueryInside() =
        check("Item.order.client*, Item.order, Order.client", "delete from Order o where exists (select 1 from Item i join i.order.client c where i.order = o and o.client = c)")

    /** Hibernate lets a name be one of the language's own words. */
    @Test
    fun aNameThatIsAWord() {
        check("Order.client.name, Order.id", "from Order order where order.client.name = 'x' order by order.id")
        check("Item.n, Item.k", "from Item i order by i.n, i.k desc")
    }

    @Test
    fun whatIsNoPath() {
        check("", "select 1 from Order where a.b = 1")
        check("Order.n", "from Order o where o.n = 'o.client.name' and o.count() > 1 and x = :o.y")
        check("", "select a.b from a.c a.d")
        check("", "from a.x b, b.y a where a.n = 1 and b.n = 2")
    }
}
