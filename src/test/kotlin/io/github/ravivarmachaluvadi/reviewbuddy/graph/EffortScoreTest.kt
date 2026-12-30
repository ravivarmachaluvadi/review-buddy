package io.github.ravivarmachaluvadi.reviewbuddy.graph

import io.github.ravivarmachaluvadi.reviewbuddy.changes.ChangeMap
import io.github.ravivarmachaluvadi.reviewbuddy.changes.FileReview
import io.github.ravivarmachaluvadi.reviewbuddy.changes.ImportanceGroups
import io.github.ravivarmachaluvadi.reviewbuddy.diff.BranchDiff
import io.github.ravivarmachaluvadi.reviewbuddy.diff.ChangedFile
import io.github.ravivarmachaluvadi.reviewbuddy.diff.FileChangeStatus
import io.github.ravivarmachaluvadi.reviewbuddy.psi.ChangeKind
import io.github.ravivarmachaluvadi.reviewbuddy.psi.ChangedMember
import io.github.ravivarmachaluvadi.reviewbuddy.psi.EditLines
import io.github.ravivarmachaluvadi.reviewbuddy.psi.MemberEdit
import io.github.ravivarmachaluvadi.reviewbuddy.psi.MemberType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** The effort score is plain arithmetic on counts, shown with its working so a reviewer can disagree with it. */
class EffortScoreTest {

    @Test
    fun eachBandOfPointsGivesOneScore() {
        // main-code methods only, so points = the count
        val scores = listOf(0, 5, 6, 15, 16, 35, 36, 70, 71, 500).map { Effort.score(it, 0, 0, 0).score }
        assertEquals(listOf(1, 1, 2, 2, 3, 3, 4, 4, 5, 5), scores)
    }

    @Test
    fun testMethodsWeighAQuarterOfMainCodeMethods() {
        assertEquals(5.0, Effort.score(0, 20, 0, 0).points, 0.0)
        assertEquals(1, Effort.score(0, 20, 0, 0).score)
        assertEquals(2, Effort.score(0, 24, 0, 0).score)
    }

    @Test
    fun theBreakdownShowsTheWorking() {
        assertEquals(
            "12 main-code methods × 1 + 4 test methods × 0.25 + 2 signature changes × 1 + 3 multi-step flows × 2 + 0 risk hints × 1 = 21 points → 3 of 5 (over 15, up to 35 points)",
            Effort.score(12, 4, 2, 3).breakdown,
        )
        assertEquals(
            "1 main-code method × 1 + 0 test methods × 0.25 + 0 signature changes × 1 + 1 multi-step flow × 2 + 1 risk hint × 1 = 4 points → 1 of 5 (up to 5 points)",
            Effort.score(1, 0, 0, 1, hints = 1).breakdown,
        )
        // Seen on spring-framework #37262: "= 1 points"
        assertEquals(
            "1 main-code method × 1 + 0 test methods × 0.25 + 0 signature changes × 1 + 0 multi-step flows × 2 + 0 risk hints × 1 = 1 point → 1 of 5 (up to 5 points)",
            Effort.score(1, 0, 0, 0).breakdown,
        )
    }

    /** Each risk hint is one more thing to check (phase 4a-2). */
    @Test
    fun riskHintsAddAPointEach() {
        assertEquals(5.0, Effort.score(1, 0, 0, 0, hints = 4).points, 0.0)
        assertEquals(1, Effort.score(1, 0, 0, 0, hints = 4).score)
        assertEquals(2, Effort.score(1, 0, 0, 0, hints = 5).score)
    }

    /** When finding the hints failed, the working says so instead of claiming there were none. */
    @Test
    fun hintsThatCouldNotBeFoundAreNotCountedAsNone() {
        assertEquals(
            "1 main-code method × 1 + 0 test methods × 0.25 + 0 signature changes × 1 + 0 multi-step flows × 2 + risk hints not counted = 1 point → 1 of 5 (up to 5 points)",
            Effort.score(1, 0, 0, 0, hints = null).breakdown,
        )
    }

    @Test
    fun countsFromAChangeMapLeaveOutWhitespaceOnlyChangesFieldsAndClasses() {
        fun member(type: MemberType, kind: ChangeKind, name: String) =
            ChangedMember(type, "shop.A", name, "$name()", "shop.A#$name()", kind, 1, 1)
        fun review(path: String, vararg members: ChangedMember) = FileReview(
            ChangedFile(path, null, FileChangeStatus.MODIFIED, 1, 1, false),
            members.toList(),
            mechanical = false,
            ImportanceGroups.classify(path, emptySet(), mechanical = false),
        )
        val files = listOf(
            review(
                "src/main/java/shop/A.java",
                member(MemberType.METHOD, ChangeKind.MODIFIED, "a"),
                member(MemberType.METHOD, ChangeKind.SIGNATURE_CHANGED, "b"),
                member(MemberType.CONSTRUCTOR, ChangeKind.ADDED, "A"),
                member(MemberType.METHOD, ChangeKind.DELETED, "c"),
                member(MemberType.METHOD, ChangeKind.MECHANICAL, "d"),
                member(MemberType.FIELD, ChangeKind.ADDED, "e"),
                member(MemberType.CLASS, ChangeKind.MODIFIED, "A"),
            ),
            review(
                "src/test/java/shop/ATest.java",
                member(MemberType.METHOD, ChangeKind.ADDED, "t1"),
                member(MemberType.METHOD, ChangeKind.SIGNATURE_CHANGED, "t2"),
                member(MemberType.METHOD, ChangeKind.MECHANICAL, "t3"),
            ),
        )
        val map = ChangeMap(BranchDiff("feature/x", "master", "1a2b3c4d", files.map { it.file }), files)
        assertEquals(
            "4 main-code methods × 1 + 2 test methods × 0.25 + 1 signature change × 1 + 0 multi-step flows × 2 + 2 risk hints × 1 = 7.5 points → 2 of 5 (over 5, up to 15 points)",
            Effort.of(map, flows = 0, hints = 2).breakdown,
        )
    }

    /** Phase 4d: one idea applied in many places is read once: the first method counts fully, each other one a tenth. */
    @Test
    fun aSameEditGroupCountsItsFirstMethodAndATenthForEachOther() {
        val effort = Effort.score(2, 0, 0, 0, groups = listOf(SameEditCount(21, test = false)))
        assertEquals(5.0, effort.points, 0.0)
        assertEquals(
            "2 main-code methods × 1 + 0 test methods × 0.25 + 1 same-edit group of 21 methods (1 + 20 × 0.1) + 0 signature changes × 1 + 0 multi-step flows × 2 + 0 risk hints × 1 = 5 points → 1 of 5 (up to 5 points)",
            effort.breakdown,
        )
    }

    @Test
    fun aGroupOfTestMethodsWeighsAQuarter() {
        val effort = Effort.score(0, 0, 0, 0, groups = listOf(SameEditCount(21, test = false), SameEditCount(5, test = true)))
        assertEquals(3.35, effort.points, 0.0)
        assertEquals(
            "0 main-code methods × 1 + 0 test methods × 0.25 + 2 same-edit groups of 21 and 5 methods (1 + 20 × 0.1, 0.25 × (1 + 4 × 0.1)) + 0 signature changes × 1 + 0 multi-step flows × 2 + 0 risk hints × 1 = 3.35 points → 1 of 5 (up to 5 points)",
            effort.breakdown,
        )
    }

    /** Phase 7j: metersphere #35724 has 103 groups, and a list of them all filled the Flows tab. Past ten their sizes and sum stand for them. */
    @Test
    fun manyGroupsAreSummedUpInOneLine() {
        fun groups(n: Int) = List(n) { SameEditCount(if (it == 0) 8 else 2, test = it == 1) }
        val effort = Effort.score(0, 0, 0, 0, groups = groups(11))
        assertEquals(
            "0 main-code methods × 1 + 0 test methods × 0.25 + 11 same-edit groups of 2 to 8 methods (11.875 together: 1 for a group's first method, 0.1 for each other one, a quarter of that in tests)" +
                " + 0 signature changes × 1 + 0 multi-step flows × 2 + 0 risk hints × 1 = 11.875 points → 2 of 5 (over 5, up to 15 points)",
            effort.breakdown,
        )
        assertTrue("10 same-edit groups of 8, 2, 2" in Effort.score(0, 0, 0, 0, groups = groups(10)).breakdown)
    }

    /** A rule's hints on one same edit are one finding: the working says how many were found. */
    @Test
    fun hintsOnOneSameEditCountOnce() {
        assertEquals(
            "1 main-code method × 1 + 0 test methods × 0.25 + 0 signature changes × 1 + 0 multi-step flows × 2 + 12 risk hints × 1 (15 found; a rule's hints on one same edit count once) = 13 points → 2 of 5 (over 5, up to 15 points)",
            Effort.score(1, 0, 0, 0, hints = 12, hintsFound = 15).breakdown,
        )
    }

    /** From a change map: the grouped methods leave the per-method count and come back as their group. */
    @Test
    fun aChangeMapsSameEditsAreCountedAsGroups() {
        fun review(name: String, kind: ChangeKind, exact: String?, shape: String?): FileReview {
            val path = "src/main/java/shop/$name.java"
            val member = ChangedMember(MemberType.METHOD, "shop.$name", "list", "list()", "shop.$name#list()", kind, 1, 1)
            val edits = if (exact == null) emptyMap() else mapOf(member.key to MemberEdit(EditLines(listOf(exact), emptyList()), EditLines(listOf(shape!!), emptyList())))
            return FileReview(
                ChangedFile(path, null, FileChangeStatus.MODIFIED, 1, 1, false),
                listOf(member),
                mechanical = false,
                ImportanceGroups.classify(path, emptySet(), mechanical = false),
                edits,
            )
        }
        val files = listOf(
            review("A", ChangeKind.MODIFIED, "q = escape(q);", "$1 = escape($1);"),
            review("B", ChangeKind.MODIFIED, "q = escape(q);", "$1 = escape($1);"),
            review("C", ChangeKind.MODIFIED, "name = escape(name);", "$1 = escape($1);"),
            review("D", ChangeKind.MODIFIED, "q = q.trim();", "$1 = $1.trim();"),
            review("E", ChangeKind.SIGNATURE_CHANGED, null, null),
        )
        val map = ChangeMap(BranchDiff("feature/x", "master", "1a2b3c4d", files.map { it.file }), files)
        assertEquals(
            "2 main-code methods × 1 + 0 test methods × 0.25 + 1 same-edit group of 3 methods (1 + 2 × 0.1) + 1 signature change × 1 + 0 multi-step flows × 2 + 0 risk hints × 1 = 4.2 points → 1 of 5 (up to 5 points)",
            Effort.of(map, flows = 0, hints = 0).breakdown,
        )
    }

    /**
     * Phase 4f-1: a changed SQL statement counts like a changed main-code method, shown as its own line so
     * the working says what it counted; statements with the same edit count as a group of statements.
     */
    @Test
    fun sqlStatementsCountLikeMainCodeMethodsOnALineOfTheirOwn() {
        assertEquals(
            "2 main-code methods × 1 + 0 test methods × 0.25 + 3 SQL statements × 1 + 0 signature changes × 1 + 0 multi-step flows × 2 + 0 risk hints × 1 = 5 points → 1 of 5 (up to 5 points)",
            Effort.score(2, 0, 0, 0, statements = 3).breakdown,
        )
        assertEquals(
            "0 main-code methods × 1 + 0 test methods × 0.25 + 2 same-edit groups of 20 methods and 13 statements (1 + 19 × 0.1, 1 + 12 × 0.1) + 0 signature changes × 1 + 0 multi-step flows × 2 + 0 risk hints × 1 = 5.1 points → 2 of 5 (over 5, up to 15 points)",
            Effort.score(0, 0, 0, 0, groups = listOf(SameEditCount(20, test = false), SameEditCount(13, test = false, statements = true))).breakdown,
        )
    }

    @Test
    fun aChangeMapsStatementsAreCountedAndTheirGroupsAsGroups() {
        fun statement(mapper: String, id: String, kind: ChangeKind) =
            ChangedMember(MemberType.STATEMENT, "shop.dao.$mapper", id, "select $id", "shop.dao.$mapper#sql:$id", kind, 1, 1)
        fun review(mapper: String, vararg members: Pair<ChangedMember, String?>): FileReview {
            val path = "src/main/resources/shop/dao/$mapper.xml"
            val edits = members.filter { it.second != null }.associate { (member, shape) -> member.key to MemberEdit(EditLines(listOf("$mapper $shape"), emptyList()), EditLines(listOf(shape!!), emptyList())) }
            return FileReview(ChangedFile(path, null, FileChangeStatus.MODIFIED, 1, 1, false), members.map { it.first }, false, ImportanceGroups.classify(path, emptySet(), false), edits, mapper = true)
        }
        val files = listOf(
            review("ClusterMapper", statement("ClusterMapper", "queryPaging", ChangeKind.MODIFIED) to "and $1 like ?"),
            review("QueueMapper", statement("QueueMapper", "queryPaging", ChangeKind.MODIFIED) to "and $1 like ?", statement("QueueMapper", "insertOne", ChangeKind.ADDED) to null),
            review("TenantMapper", statement("TenantMapper", "queryPaging", ChangeKind.MODIFIED) to "and $1 like ?", statement("TenantMapper", "relaid", ChangeKind.MECHANICAL) to null),
            review("UserMapper", statement("UserMapper", "purge", ChangeKind.DELETED) to null),
        )
        val map = ChangeMap(BranchDiff("feature/x", "master", "1a2b3c4d", files.map { it.file }), files)
        assertEquals(
            "0 main-code methods × 1 + 0 test methods × 0.25 + 2 SQL statements × 1 + 1 same-edit group of 3 statements (1 + 2 × 0.1) + 0 signature changes × 1 + 0 multi-step flows × 2 + 0 risk hints × 1 = 3.2 points → 1 of 5 (up to 5 points)",
            Effort.of(map, flows = 0, hints = 0).breakdown,
        )
    }
}
