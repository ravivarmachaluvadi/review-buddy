package io.github.ravivarmachaluvadi.reviewbuddy.changes

import io.github.ravivarmachaluvadi.reviewbuddy.diff.BranchCommit
import io.github.ravivarmachaluvadi.reviewbuddy.diff.BranchDiff
import io.github.ravivarmachaluvadi.reviewbuddy.diff.ChangedFile
import io.github.ravivarmachaluvadi.reviewbuddy.diff.FileChangeStatus
import io.github.ravivarmachaluvadi.reviewbuddy.psi.ChangeKind
import io.github.ravivarmachaluvadi.reviewbuddy.psi.ChangedMember
import io.github.ravivarmachaluvadi.reviewbuddy.psi.MemberType
import org.junit.Assert.assertEquals
import org.junit.Test

/** The header text. The file counts copy git's own `--stat` summary line word for word, so the two can be compared. */
class OverviewTextTest {

    @Test
    fun statLineFollowsGitsWording() {
        assertEquals("1 file changed, 1 insertion(+), 1 deletion(-)", OverviewText.gitStat(1, 1, 1))
        assertEquals("3 files changed, 10 insertions(+)", OverviewText.gitStat(3, 10, 0))
        assertEquals("2 files changed, 5 deletions(-)", OverviewText.gitStat(2, 0, 5))
        assertEquals("1 file changed, 0 insertions(+), 0 deletions(-)", OverviewText.gitStat(1, 0, 0))
    }

    @Test
    fun emptyDiffSaysNoChangesAndNeverAllReviewed() {
        val map = ChangeMap(diff(files = emptyList()), emptyList())
        assertEquals("No changes compared with master", OverviewText.counts(map))
        assertEquals("", OverviewText.methodCounts(map))
    }

    @Test
    fun titleNamesBothBranchesAndTheMergeBase() {
        assertEquals(
            "feature/order-discount compared with master (branched at 1a2b3c4)",
            OverviewText.title(diff(files = emptyList())),
        )
    }

    @Test
    fun methodCountsSeparateRealChangesFromReformatting() {
        val file = ChangedFile("src/main/java/shop/A.java", null, FileChangeStatus.MODIFIED, 9, 2, false)
        val members = listOf(
            member("shop.A", "a()", ChangeKind.MODIFIED),
            member("shop.A", "A()", ChangeKind.ADDED, MemberType.CONSTRUCTOR),
            member("shop.B", "b(int)", ChangeKind.SIGNATURE_CHANGED),
            member("shop.B", "c()", ChangeKind.MECHANICAL),
            member("shop.B", "count", ChangeKind.ADDED, MemberType.FIELD),
            member("shop.C", "C", ChangeKind.MODIFIED, MemberType.CLASS),
        )
        val map = ChangeMap(diff(listOf(file)), listOf(FileReview(file, members, false, ImportanceGroup.CORE_LOGIC)))
        assertEquals("3 methods changed in 2 classes, 1 more only reformatted", OverviewText.methodCounts(map))
        assertEquals("1 file changed, 9 insertions(+), 2 deletions(-)", OverviewText.counts(map))
    }

    @Test
    fun singularWording() {
        val file = ChangedFile("A.java", null, FileChangeStatus.MODIFIED, 1, 1, false)
        val map = ChangeMap(diff(listOf(file)), listOf(FileReview(file, listOf(member("A", "a()", ChangeKind.MODIFIED)), false, ImportanceGroup.CORE_LOGIC)))
        assertEquals("1 method changed in 1 class", OverviewText.methodCounts(map))
    }

    @Test
    fun methodSplitSeparatesMainCodeFromTests() {
        val main = ChangedFile("src/main/java/shop/A.java", null, FileChangeStatus.MODIFIED, 9, 2, false)
        val test = ChangedFile("src/test/java/shop/ATest.java", null, FileChangeStatus.MODIFIED, 4, 0, false)
        val map = ChangeMap(
            diff(listOf(main, test)),
            listOf(
                FileReview(
                    main,
                    listOf(
                        member("shop.A", "a()", ChangeKind.MODIFIED),
                        member("shop.A", "A()", ChangeKind.ADDED, MemberType.CONSTRUCTOR),
                        member("shop.A", "c()", ChangeKind.MECHANICAL),
                        member("shop.A", "count", ChangeKind.ADDED, MemberType.FIELD),
                    ),
                    false,
                    ImportanceGroup.CORE_LOGIC,
                ),
                FileReview(test, listOf(member("shop.ATest", "a()", ChangeKind.ADDED), member("shop.ATest", "b()", ChangeKind.ADDED)), false, ImportanceGroup.TESTS),
            ),
        )
        assertEquals("2 in main code, 2 in tests", OverviewText.methodSplit(map))
    }

    @Test
    fun methodSplitShowsAZeroSoNoTestsChangedStandsOut() {
        val file = ChangedFile("src/main/java/shop/A.java", null, FileChangeStatus.MODIFIED, 1, 1, false)
        val map = ChangeMap(diff(listOf(file)), listOf(FileReview(file, listOf(member("shop.A", "a()", ChangeKind.MODIFIED)), false, ImportanceGroup.CORE_LOGIC)))
        assertEquals("1 in main code, 0 in tests", OverviewText.methodSplit(map))
    }

    @Test
    fun methodSplitIsEmptyWhenNoMethodChanged() {
        assertEquals("", OverviewText.methodSplit(ChangeMap(diff(files = emptyList()), emptyList())))
    }

    @Test
    fun commitsListSubjectsNewestFirstUpToTen() {
        val twelve = (12 downTo 1).map { BranchCommit("abc%04d".format(it), "Commit $it") }
        assertEquals(
            listOf("12 commits on this branch, newest first:") + (12 downTo 3).map { "· Commit $it" } + "and 2 more",
            OverviewText.commits(diff(emptyList()).copy(commits = twelve)),
        )
    }

    @Test
    fun oneCommitAndAShallowClone() {
        val one = diff(emptyList()).copy(commits = listOf(BranchCommit("abc1234", "Escape LIKE keywords")))
        assertEquals(listOf("1 commit on this branch:", "· Escape LIKE keywords"), OverviewText.commits(one))
        assertEquals(
            listOf("1 commit on this branch:", "· Escape LIKE keywords", OverviewText.SHALLOW),
            OverviewText.commits(one.copy(shallow = true)),
        )
    }

    @Test
    fun noCommitsOfItsOwnAddsNoLines() {
        assertEquals(emptyList<String>(), OverviewText.commits(diff(emptyList())))
    }

    @Test
    fun theTooltipListsEveryCommitWithItsSha() {
        val two = diff(emptyList()).copy(commits = listOf(BranchCommit("bbb2222", "Second"), BranchCommit("aaa1111", "First")))
        assertEquals(listOf("bbb2222 Second", "aaa1111 First"), OverviewText.commitTooltip(two))
    }

    private fun diff(files: List<ChangedFile>) =
        BranchDiff(branch = "feature/order-discount", base = "master", mergeBase = "1a2b3c4d5e6f7a8b9c0d", files = files)

    private fun member(classFqn: String, signature: String, kind: ChangeKind, type: MemberType = MemberType.METHOD) =
        ChangedMember(type, classFqn, signature.substringBefore('('), signature, "$classFqn#$signature", kind, line = 1, baseLine = 1)
}
