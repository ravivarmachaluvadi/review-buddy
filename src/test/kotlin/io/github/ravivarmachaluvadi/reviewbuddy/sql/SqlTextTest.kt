package io.github.ravivarmachaluvadi.reviewbuddy.sql

import org.junit.Assert.assertEquals
import org.junit.Test

/** Phase 8e: which texts of the code are SQL ([SqlText]). */
class SqlTextTest {

    private fun wrong(expected: Boolean, vararg texts: String) = assertEquals(emptyList<String>(), texts.filter { SqlText.isSql(it) != expected })

    @Test
    fun wholeStatements() = wrong(
        true,
        "select * from orders", "SELECT o.id\nFROM shop.orders o", "  (select 1 from a) union (select 1 from b)", "insert into orders (id) values (?)", "INSERT IGNORE INTO orders values (1)",
        "replace into orders values (1)", "update orders set n = 1", "update orders o set o.n = 1", "UPDATE ONLY `orders` AS o SET n = 1", "update a, b set a.n = b.n", "update a x join b on 1 = 1 set n = 1",
        "delete from orders", "delete o from orders o", "merge into orders o using b on (1 = 1)", "with x as (select 1 from a) select * from x", "with recursive x(n) as (select 1) select * from x",
        "truncate table orders", "TRUNCATE orders;", "create table orders (id int)", "create temporary table if not exists x (id int)", "alter table orders add n int", "drop table orders",
        "update \u0001 set n = 1", "select * from \u0002orders",
        "update orders set ", "update orders o set ", "update orders SET\n  shop.orders.n=1", "update orders set (a, b) = (1, 2)", "update orders set \u0001 where id = 1", "update orders set `n` = 1", "update orders set n += 1", "update orders set {} where id = 1",
        "update a join b on a.id = b.id set a.n = 1", "update a, b set a.n = b.n",
    )

    @Test
    fun pieces() = wrong(
        true,
        " from orders o where ", ", x from orders", "from orders", " left join items i on i.order_id = o.id ", "join items using (id)", " and exists (select 1 from items where x = 1)", "update orders ", "insert into ", "delete from ",
        "from Order o left join o.items i",
    )

    @Test
    fun sentences() = wrong(
        false,
        "", "orders", "update orders", "Update orders failed", "Update orders failed for {}", "Deleted 5 rows from orders", "read from orders to {}", "Join orders on Monday", "Insert orders into the list", "Drop orders",
        "from orders to invoices", "Delete orders", "Could not select orders from", "/orders/update", "orders.select.from", "with orders", "Create a table for orders", "Truncate the list of orders now",
        "The order was removed from orders, and the customer told", "Update Orders Set Tag", "Updates orders", "Update order set type with id = 5", "Update order set: done", "Update orders set.",
    )

    /** Its pieces aren't looked at one by one: " from orders" at the end of one is none of SQL. */
    @Test
    fun startsOfSentences() {
        val sentences = listOf("Deleted snapshot \u0001 from orders", "Failed to apply ip \u0001", "  Can't read \u0001")
        val others = listOf("", "\u0001 from orders", " o.id, o.name", "o.id as Id", "Id, Name", "Select a, \u0001", "And \u0001", "Left join \u0001", "ID NAME", "A b")
        assertEquals(sentences, (sentences + others).filter(SqlText::isSentence))
    }

    /** Long texts without an end must not take long. */
    @Test(timeout = 10_000)
    fun longTexts() = wrong(false, "join x ".repeat(50_000), "from x ".repeat(1) + "y ".repeat(100_000), "update " + "a".repeat(200_000), "( ".repeat(100_000), "with x (" + "a, ".repeat(50_000), "alter " + "x ".repeat(100_000))
}
