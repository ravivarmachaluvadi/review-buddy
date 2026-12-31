package io.github.ravivarmachaluvadi.reviewbuddy.ui

import io.github.ravivarmachaluvadi.reviewbuddy.changes.ChangeMap
import io.github.ravivarmachaluvadi.reviewbuddy.changes.FileReview
import io.github.ravivarmachaluvadi.reviewbuddy.changes.ImportanceGroups
import io.github.ravivarmachaluvadi.reviewbuddy.diff.BranchDiff
import io.github.ravivarmachaluvadi.reviewbuddy.diff.ChangedFile
import io.github.ravivarmachaluvadi.reviewbuddy.diff.FileChangeStatus
import io.github.ravivarmachaluvadi.reviewbuddy.psi.ChangeKind
import io.github.ravivarmachaluvadi.reviewbuddy.psi.ChangedMember
import io.github.ravivarmachaluvadi.reviewbuddy.psi.MemberType
import io.github.ravivarmachaluvadi.reviewbuddy.sql.TableUse
import io.github.ravivarmachaluvadi.reviewbuddy.sql.TableUseKind
import io.github.ravivarmachaluvadi.reviewbuddy.sql.TableUseList
import org.junit.Assert.assertEquals
import org.junit.Test
import java.nio.file.Path

/** The "Table" tab's rows (phase 8e), as text. */
class TableTreeTest {

    private fun use(kind: TableUseKind, how: String, label: String, table: String = "orders", pkg: String = "shop") =
        TableUse(kind, how, label, table, "/$pkg/A.java", 3, 40, key = "$pkg.${label.replace(".", "#").replace(": select ", "#sql:")}")

    private val few = TableUseList("orders", listOf(
        use(TableUseKind.WRITES, "@Query", "OrderRepository.reset"),
        use(TableUseKind.READS, "@Query", "OrderRepository.open"),
        use(TableUseKind.READS, "mapper XML", "OrderMapper: select find", "sales.orders"),
        use(TableUseKind.ENTITY, "@Table", "Order"),
        use(TableUseKind.REPOSITORY, "JpaRepository", "OrderRepository"),
    ), 4, 4)

    @Test
    fun writesFirstThenReadsThenTheEntity() {
        assertEquals("orders: 1 place that writes it, 2 places that read it, 1 entity, 1 repository found in the code", TableTree.title(few))
        assertEquals(
            listOf(
                "Writes · 1",
                "  OrderRepository.reset · @Query",
                "Reads · 2",
                "  OrderRepository.open · @Query",
                "  OrderMapper: select find · mapper XML · sales.orders",
                "Through the entity · 2",
                "  Order · @Table",
                "  OrderRepository · JpaRepository",
            ),
            TableTree.lines(TableTree.build(few)),
        )
    }

    @Test
    fun whatTheBranchChangesIsMarked() {
        val marks = mapOf("shop.OrderRepository#open" to ChangeKind.SIGNATURE_CHANGED, "shop.Order" to ChangeKind.MODIFIED, "shop.Other" to ChangeKind.ADDED)
        assertEquals(
            listOf(
                "Writes · 1",
                "  OrderRepository.reset · @Query",
                "Reads · 2, 1 changed in this branch",
                "  OrderRepository.open · signature changed in this branch · @Query",
                "  OrderMapper: select find · mapper XML · sales.orders",
                "Through the entity · 2, 1 changed in this branch",
                "  Order · modified in this branch · @Table",
                "  OrderRepository · JpaRepository",
            ),
            TableTree.lines(TableTree.build(few, marks)),
        )
    }

    /** Methods by their own change, and their class with them; a class that is changed itself keeps that. What only moved isn't changed. */
    @Test
    fun theMarksOfABranch() {
        val marks = TableTree.marks(branch(
            member("shop.Dao", "all()", ChangeKind.MODIFIED),
            member("shop.Dao", "gone()", ChangeKind.DELETED),
            member("shop.Dao", "moved()", ChangeKind.MECHANICAL),
            member("shop.Emptied", "gone()", ChangeKind.DELETED),
            member("shop.Order", "total()", ChangeKind.MODIFIED),
            member("shop.Order", "", ChangeKind.ADDED).copy(type = MemberType.CLASS, key = "shop.Order"),
            member("shop.Other", "moved()", ChangeKind.MECHANICAL),
        ))
        assertEquals(
            mapOf("shop.Dao" to ChangeKind.MODIFIED, "shop.Dao#all()" to ChangeKind.MODIFIED, "shop.Emptied" to ChangeKind.MODIFIED, "shop.Order" to ChangeKind.ADDED, "shop.Order#total()" to ChangeKind.MODIFIED),
            marks,
        )
        assertEquals(emptyMap<String, ChangeKind>(), TableTree.marks(ReviewSnapshot.Message("no", "")))
    }

    companion object {
        fun member(cls: String, method: String, kind: ChangeKind) = ChangedMember(MemberType.METHOD, cls, method.substringBefore('('), method, "$cls#$method", kind, 3, 3)

        /** A branch that changes [members], all in one file. */
        fun branch(vararg members: ChangedMember): ReviewSnapshot.Ready {
            val review = FileReview(ChangedFile("shop/A.java", null, FileChangeStatus.MODIFIED, 2, 1, false), members.toList(), false, ImportanceGroups.classify("shop/A.java", emptySet(), false))
            return ReviewSnapshot.Ready(Path.of("x"), ChangeMap(BranchDiff("feature/x", "master", "1a2b3c4d", listOf(review.file)), listOf(review)), flows = null)
        }
    }

    /** 26 places or more are read class by class; two classes of one name stay two. */
    @Test
    fun manyPlacesAreGroupedByClass() {
        fun reads(n: Int) = TableUseList("orders", (1..n).map { use(TableUseKind.READS, "SQL in a string", if (it % 2 == 0) "ItemDao.m$it" else "orderMapper: select s$it") }, 9, 9)
        assertEquals(25, TableTree.build(reads(25)).single().children.size)
        val grouped = TableTree.build(reads(26)).single()
        assertEquals("26", grouped.detail)
        assertEquals(listOf("ItemDao · 13", "orderMapper · 13"), grouped.children.map(TableTree::text))
        assertEquals("ItemDao.m2 · SQL in a string", TableTree.text(grouped.children.first().children.first()))
        val twice = TableUseList("orders", reads(26).uses + use(TableUseKind.READS, "SQL in a string", "ItemDao.other", pkg = "old"), 9, 9)
        assertEquals(listOf("ItemDao · 13", "ItemDao · 1", "orderMapper · 13"), TableTree.build(twice).single().children.map(TableTree::text))
    }

    /** One method that reads it twice is two rows, each opening another line, and the first line counts what the groups count. */
    @Test
    fun theFirstLineCountsTheRows() {
        val twice = TableUseList("orders", listOf(use(TableUseKind.READS, "SQL in a string", "Dao.all"), use(TableUseKind.READS, "SQL in a string", "Dao.all").copy(line = 9)), 1, 1)
        assertEquals("orders: 2 places that read it found in the code", TableTree.title(twice))
        assertEquals("Reads · 2", TableTree.lines(TableTree.build(twice)).first())
    }

    @Test
    fun nothingFound() {
        assertEquals("order: no use found in the code", TableTree.title(TableUseList("order", emptyList(), 0, 0)))
        assertEquals(emptyList<TableRow>(), TableTree.build(TableUseList("order", emptyList(), 0, 0)))
    }
}
