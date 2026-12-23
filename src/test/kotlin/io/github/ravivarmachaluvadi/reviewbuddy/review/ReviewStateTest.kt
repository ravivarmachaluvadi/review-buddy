package io.github.ravivarmachaluvadi.reviewbuddy.review

import com.intellij.openapi.command.WriteCommandAction
import com.intellij.openapi.components.State
import com.intellij.openapi.components.StoragePathMacros
import com.intellij.openapi.components.service
import com.intellij.openapi.util.JDOMUtil
import com.intellij.psi.PsiDocumentManager
import com.intellij.psi.PsiFile
import com.intellij.testFramework.fixtures.LightJavaCodeInsightFixtureTestCase
import com.intellij.util.xmlb.XmlSerializer
import io.github.ravivarmachaluvadi.reviewbuddy.psi.ChangeKind
import io.github.ravivarmachaluvadi.reviewbuddy.psi.ChangedMember
import io.github.ravivarmachaluvadi.reviewbuddy.psi.MemberType

/**
 * Reviewed ticks: a tick counts only while the member's code is what it was when ticked, ticks are kept per branch, and
 * they survive the IDE saving and loading them.
 */
class ReviewStateTest : LightJavaCodeInsightFixtureTestCase() {

    private val branch = "feature/order-discount"
    private val count = member("shop.Stock", "count()")
    private val reserve = member("shop.Stock", "reserve(int)")

    private lateinit var stock: PsiFile

    override fun setUp() {
        super.setUp()
        stock = myFixture.addFileToProject(
            "shop/Stock.java",
            """
            package shop;
            public class Stock {
                public int count() {
                    return 1;
                }
                public void reserve(int n) {
                    int left = count() - n;
                }
            }
            """.trimIndent(),
        )
    }

    fun testEditingTheMethodClearsItsTick() {
        val state = ReviewState()
        state.tick(branch, count.key, fingerprint(count))
        assertTrue("ticked just now", state.isReviewed(branch, count.key, fingerprint(count)))

        edit("return 1;", "return 2;")

        assertFalse("the method changed after it was ticked", state.isReviewed(branch, count.key, fingerprint(count)))
        assertTrue("the panel shows why the tick went", state.isOutdated(branch, count.key, fingerprint(count)))
    }

    fun testEditingAnotherMethodKeepsTheTick() {
        val state = ReviewState()
        state.tick(branch, count.key, fingerprint(count))
        edit("int left = count() - n;", "int left = count() - n - 1;")
        assertTrue(state.isReviewed(branch, count.key, fingerprint(count)))
        assertFalse(state.isReviewed(branch, reserve.key, fingerprint(reserve)))
    }

    fun testReformattingKeepsTheTickButACommentClearsIt() {
        val state = ReviewState()
        state.tick(branch, count.key, fingerprint(count))
        edit("return 1;", "return    1 ;")
        assertTrue("whitespace only, as with the Mechanical label", state.isReviewed(branch, count.key, fingerprint(count)))
        edit("return    1 ;", "return 1; // why one")
        assertFalse("a comment is something to read", state.isReviewed(branch, count.key, fingerprint(count)))
    }

    fun testUndoingTheEditBringsTheTickBack() {
        val state = ReviewState()
        state.tick(branch, count.key, fingerprint(count))
        edit("return 1;", "return 2;")
        assertFalse(state.isReviewed(branch, count.key, fingerprint(count)))
        edit("return 2;", "return 1;")
        assertTrue(state.isReviewed(branch, count.key, fingerprint(count)))
    }

    fun testADeletedMethodCanBeTickedUntilItComesBack() {
        val gone = member("shop.Stock", "cancel(int)", ChangeKind.DELETED)
        assertEquals(ReviewFingerprint.ABSENT, fingerprint(gone))
        val state = ReviewState()
        state.tick(branch, gone.key, fingerprint(gone))
        assertTrue(state.isReviewed(branch, gone.key, fingerprint(gone)))

        edit("    public void reserve(int n) {", "    public void cancel(int n) { }\n    public void reserve(int n) {")
        assertFalse("it's back, so there is code to read again", state.isReviewed(branch, gone.key, fingerprint(gone)))
    }

    fun testATickOnOneBranchDoesNotShowOnAnother() {
        val state = ReviewState()
        state.tick(branch, count.key, fingerprint(count))
        assertTrue(state.isReviewed(branch, count.key, fingerprint(count)))
        assertFalse(state.isReviewed("feature/other", count.key, fingerprint(count)))
        assertFalse(state.isOutdated("feature/other", count.key, fingerprint(count)))
    }

    fun testUntickRemovesItOnThatBranchOnly() {
        val state = ReviewState()
        state.tick(branch, count.key, fingerprint(count))
        state.tick("feature/other", count.key, fingerprint(count))
        state.untick(branch, count.key)
        assertFalse(state.isReviewed(branch, count.key, fingerprint(count)))
        assertFalse(state.isOutdated(branch, count.key, fingerprint(count)))
        assertTrue(state.isReviewed("feature/other", count.key, fingerprint(count)))
    }

    fun testTickingAgainReplacesTheOldFingerprint() {
        val state = ReviewState()
        state.tick(branch, count.key, fingerprint(count))
        edit("return 1;", "return 2;")
        state.tick(branch, count.key, fingerprint(count))
        assertTrue(state.isReviewed(branch, count.key, fingerprint(count)))
        assertEquals(1, state.state.ticks.size)
    }

    fun testTicksSurviveASaveAndReload() {
        val state = ReviewState()
        state.tick(branch, count.key, fingerprint(count))
        state.tick("feature/other", reserve.key, fingerprint(reserve))

        // What the IDE does: turn the state into XML in the workspace file, and back into a new instance on restart
        val xml = JDOMUtil.write(XmlSerializer.serialize(state.state))
        val reloaded = ReviewState()
        reloaded.loadState(XmlSerializer.deserialize(JDOMUtil.load(xml), ReviewState.Data::class.java))

        assertTrue(xml, reloaded.isReviewed(branch, count.key, fingerprint(count)))
        assertTrue(xml, reloaded.isReviewed("feature/other", reserve.key, fingerprint(reserve)))
        assertFalse(xml, reloaded.isReviewed(branch, reserve.key, fingerprint(reserve)))
    }

    // ---- the review guide's checklist: a tick per item and branch, with no fingerprint (an item has no code) ----

    private val guideItem = "Every change › The pull request says why"

    fun testAGuideTickIsKeptPerBranch() {
        val state = ReviewState()
        state.tickGuide(branch, guideItem)
        state.tickGuide(branch, guideItem) // twice is still one tick
        assertTrue(state.isGuideTicked(branch, guideItem))
        assertFalse(state.isGuideTicked("feature/other", guideItem))
        assertFalse(state.isGuideTicked(branch, "Every change › New behaviour has a test"))
        assertEquals(1, state.state.guideTicks.size)
    }

    fun testUntickingAGuideItemLeavesOtherBranchesAndCodeTicksAlone() {
        val state = ReviewState()
        state.tickGuide(branch, guideItem)
        state.tickGuide("feature/other", guideItem)
        state.tick(branch, count.key, fingerprint(count))
        state.untickGuide(branch, guideItem)
        assertFalse(state.isGuideTicked(branch, guideItem))
        assertTrue(state.isGuideTicked("feature/other", guideItem))
        assertTrue(state.isReviewed(branch, count.key, fingerprint(count)))
    }

    fun testGuideTicksSurviveASaveAndReloadNextToCodeTicks() {
        val state = ReviewState()
        state.tick(branch, count.key, fingerprint(count))
        state.tickGuide(branch, guideItem)

        val xml = JDOMUtil.write(XmlSerializer.serialize(state.state))
        val reloaded = ReviewState()
        reloaded.loadState(XmlSerializer.deserialize(JDOMUtil.load(xml), ReviewState.Data::class.java))

        assertTrue(xml, reloaded.isGuideTicked(branch, guideItem))
        assertTrue(xml, reloaded.isReviewed(branch, count.key, fingerprint(count)))
        assertFalse(xml, reloaded.isGuideTicked(branch, count.key))
    }

    fun testTicksAreKeptInTheWorkspaceFileNotInGit() {
        val storages = ReviewState::class.java.getAnnotation(State::class.java).storages
        assertEquals(listOf(StoragePathMacros.WORKSPACE_FILE), storages.map { it.value })
        assertNotNull("one instance per project", project.service<ReviewState>())
    }

    fun testProgressCountsOnlyTicksThatStillMatch() {
        val state = ReviewState()
        state.tick(branch, count.key, fingerprint(count))
        state.tick(branch, reserve.key, fingerprint(reserve))
        edit("return 1;", "return 2;")
        val current = mapOf(count.key to fingerprint(count), reserve.key to fingerprint(reserve), "shop.Stock#other()" to "x")
        assertEquals(1, state.reviewedCount(branch, current))
        assertEquals(0, state.reviewedCount("feature/other", current))
    }

    /** When the branch is compared, ticks of members no longer on it go; other branches' ticks and guide ticks stay. */
    fun testPruneDropsTicksForMembersThatLeftTheBranchOnly() {
        val state = ReviewState()
        state.tick(branch, count.key, fingerprint(count))
        state.tick(branch, reserve.key, fingerprint(reserve))
        state.tick(branch, "file:src/main/resources/mapper/A.xml", "x")
        state.tick("feature/other", reserve.key, fingerprint(reserve))
        state.tickGuide(branch, guideItem)

        state.prune(branch, setOf(count.key, "file:src/main/resources/mapper/A.xml"))

        assertEquals(
            listOf("$branch file:src/main/resources/mapper/A.xml", "$branch ${count.key}", "feature/other ${reserve.key}"),
            state.state.ticks.map { "${it.branch} ${it.key}" }.sorted(),
        )
        assertTrue(state.isGuideTicked(branch, guideItem))
    }

    /** A file with no member to tick (a mapper XML, a config file) is ticked by its text; reformatting keeps the tick. */
    fun testAWholeFileFingerprintFollowsItsTextButNotItsSpacing() {
        val xml = myFixture.addFileToProject("mapper/A.xml", "<mapper>\n  <select id=\"a\">select 1</select>\n</mapper>\n").virtualFile
        val before = ReviewFingerprint.ofFile(xml)
        assertFalse(before == ReviewFingerprint.ABSENT)

        val document = com.intellij.openapi.fileEditor.FileDocumentManager.getInstance().getDocument(xml)!!
        WriteCommandAction.runWriteCommandAction(project) { document.setText("<mapper>\n    <select id=\"a\">select 1</select>\n</mapper>\n") }
        assertEquals("only spacing changed (unsaved, so read from the editor)", before, ReviewFingerprint.ofFile(xml))
        WriteCommandAction.runWriteCommandAction(project) { document.setText("<mapper>\n  <select id=\"a\">select 2</select>\n</mapper>\n") }
        assertFalse("the SQL changed", before == ReviewFingerprint.ofFile(xml))
        assertEquals("deleted on the branch", ReviewFingerprint.ABSENT, ReviewFingerprint.ofFile(null))
    }

    fun testProgressText() {
        assertEquals("1 of 3 reviewed", ReviewState.progressText(1, 3))
        assertEquals("3 of 3 reviewed", ReviewState.progressText(3, 3))
        assertEquals("Nothing to review", ReviewState.progressText(0, 0))
    }

    private fun fingerprint(member: ChangedMember) = ReviewFingerprint.of(project, member)

    /** Edits the file the way typing does: the document changes, unsaved, and IntelliJ re-parses it. */
    private fun edit(old: String, new: String) {
        val document = PsiDocumentManager.getInstance(project).getDocument(stock)!!
        val at = document.text.indexOf(old)
        assertTrue("'$old' not in the file:\n${document.text}", at >= 0)
        WriteCommandAction.runWriteCommandAction(project) { document.replaceString(at, at + old.length, new) }
        PsiDocumentManager.getInstance(project).commitAllDocuments()
    }

    private fun member(classFqn: String, signature: String, kind: ChangeKind = ChangeKind.MODIFIED) =
        ChangedMember(MemberType.METHOD, classFqn, signature.substringBefore('('), signature, "$classFqn#$signature", kind, line = 1, baseLine = 1)
}
