package io.github.ravivarmachaluvadi.reviewbuddy.ui

import io.github.ravivarmachaluvadi.reviewbuddy.changes.ChangeMap
import io.github.ravivarmachaluvadi.reviewbuddy.changes.FileReview
import io.github.ravivarmachaluvadi.reviewbuddy.changes.ImportanceGroup
import io.github.ravivarmachaluvadi.reviewbuddy.changes.ImportanceGroups
import io.github.ravivarmachaluvadi.reviewbuddy.changes.OverviewText
import io.github.ravivarmachaluvadi.reviewbuddy.diff.BranchDiff
import io.github.ravivarmachaluvadi.reviewbuddy.diff.ChangedFile
import io.github.ravivarmachaluvadi.reviewbuddy.diff.FileChangeStatus
import io.github.ravivarmachaluvadi.reviewbuddy.psi.ChangeKind
import io.github.ravivarmachaluvadi.reviewbuddy.psi.ChangedMember
import io.github.ravivarmachaluvadi.reviewbuddy.psi.MemberType
import io.github.ravivarmachaluvadi.reviewbuddy.changes.SameEditFixture as F
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * The Overview's tree as text (importance group → file → class → member). Phase 4d-2: a same-edit group gets a row with
 * its members under it, in the importance group that holds most of them; the files whose only changes are in the group
 * stand under it there (since phase 7f with their own row, as the table that had their numbers is gone). A grouped method that stays under its file (other changes beside it, or in another importance
 * group) says it's part of the group.
 */
class OverviewTreeTest {

    @Test
    fun aGroupRowStandsInTheImportanceGroupWithMostOfItsMembers() {
        assertEquals(
            """
            Core logic · 4 files
              AlertService.java · service · Modified · +1 −1 · 1 method changed, 1 same edit
                AlertService
                  list(String) · Modified · same edit in 6 methods
              TenantService.java · service · Modified · +1 −1 · 1 method changed, 1 same edit
                TenantService
                  list(String) · Modified · same edit in 6 methods
              ParameterUtils.java · util · Modified · +1 −1 · 1 method changed
                ParameterUtils
                  handleEscapes(String) · Deleted
              ClusterMapper.xml · mapper · Modified · +1 −1
            API contract · 4 files
              Same edit in 6 methods (1 with other names or values): removed `searchVal = ParameterUtils.handleEscapes(searchVal);`
                AccessTokenController.java · api · Modified · +1 −1 · 1 method changed, 1 same edit
                  AccessTokenController.list(String) · Modified
                ClusterController.java · api · Modified · +1 −1 · 1 method changed, 1 same edit
                  ClusterController.list(String) · Modified
                UsersController.queryUserList(String) · Modified
                UsersController.activateUser(String) · Modified · other names or values
                AlertService.list(String) · Modified
                TenantService.list(String) · Modified
              SearchController.java · api · Modified · +1 −1 · 1 method changed
                SearchController
                  search(String) · Modified
              UsersController.java · api · Modified · +1 −1 · 3 methods changed, 2 same edit
                UsersController
                  queryUserList(String) · Modified · same edit in 6 methods
                  activateUser(String) · Modified · same edit in 6 methods
                  registerUser(String) · Modified
            Tests · 2 files
              Same edit in 2 methods: `String searchVal = "test";` → `String searchVal = "test%_|";`
                AccessTokenControllerTest.java · api · Modified · +1 −1 · 2 methods changed, 2 same edit
                  AccessTokenControllerTest.listsTokens() · Modified
                  AccessTokenControllerTest.listsTokensPaged() · Modified
              ClusterControllerTest.java · api · Modified · +1 −1 · 1 method changed
                ClusterControllerTest
                  listsClusters() · Modified
            """.trimIndent(),
            OverviewTree.lines(OverviewTree.build(F.map)).joinToString("\n"),
        )
    }

    /**
     * Phase 4g-3: #18919's English and Chinese upgrade notes looked identical (`incompatible.md · docs › upgrade`); the
     * tree and its Copy as Text now add the folder that tells them apart.
     */
    @Test
    fun sameNameFilesAreToldApart() {
        fun doc(path: String) = FileReview(
            ChangedFile(path, null, FileChangeStatus.MODIFIED, 2, 0, false), emptyList(), false,
            ImportanceGroups.classify(path, emptySet(), mechanical = false),
        )
        val files = listOf(doc("docs/docs/en/guide/upgrade/incompatible.md"), doc("docs/docs/zh/guide/upgrade/incompatible.md"), doc("README.md"))
        val map = ChangeMap(BranchDiff("pr-18919", "master", "b995cec", files.map { it.file }), files)
        assertEquals(
            """
            Docs & other · 3 files
              README.md · Modified · +2 −0
              incompatible.md · docs › en › upgrade · Modified · +2 −0
              incompatible.md · docs › zh › upgrade · Modified · +2 −0
            """.trimIndent(),
            OverviewTree.lines(OverviewTree.build(map)).joinToString("\n"),
        )
    }

    /** With no same edit, every file is listed as before. */
    @Test
    fun withoutGroupsEveryFileIsListed() {
        val files = F.files.map { it.copy(edits = emptyMap()) }
        val lines = OverviewTree.lines(OverviewTree.build(ChangeMap(F.map.diff, files)))
        assertEquals(files.size, lines.count { it.startsWith("  ") && !it.startsWith("    ") })
        assertEquals(0, lines.count { "same edit" in it.lowercase() })
    }

    /** Phase 7f: every changed file has exactly one row, in the group it belongs to, as it had in the table. */
    @Test
    fun everyFileHasOneRowWithItsNumbers() {
        val files = ArrayList<Pair<ImportanceGroup, String>>()
        fun visit(row: OverviewRow, group: ImportanceGroup) {
            (row.node as? OverviewNode.File)?.let { files += group to it.review.file.path }
            row.children.forEach { visit(it, group) }
        }
        OverviewTree.build(F.map).forEach { visit(it, (it.node as OverviewNode.Group).group) }
        assertEquals(F.files.map { it.group to it.file.path }.sortedBy { it.second }, files.sortedBy { it.second })
    }

    /** What only the table had: the change, the lines, and how many methods, how many of them reformatted or in a same edit. */
    @Test
    fun aFileRowSaysWhatTheTableSaid() {
        fun member(name: String, kind: ChangeKind) = ChangedMember(MemberType.METHOD, "shop.A", name, "$name()", "shop.A#$name()", kind, 1, 1)
        fun text(status: FileChangeStatus, vararg members: ChangedMember, binary: Boolean = false, mechanical: Boolean = false, path: String = "src/main/java/shop/A.java") =
            OverviewTree.text(OverviewNode.File(FileReview(ChangedFile(path, "src/main/java/old/A.java".takeIf { status == FileChangeStatus.RENAMED }, status, 5, 2, binary), members.toList(), mechanical, ImportanceGroup.CORE_LOGIC)))
        val a = member("a", ChangeKind.MODIFIED)
        assertEquals("A.java · shop · Added · +5 −2 · 2 methods changed", text(FileChangeStatus.ADDED, a, member("b", ChangeKind.ADDED)))
        assertEquals("A.java · shop · Deleted · +5 −2 · 1 method changed", text(FileChangeStatus.DELETED, a))
        assertEquals("A.java · shop · Renamed · +5 −2 · 1 method changed, 1 reformatted · was src/main/java/old/A.java", text(FileChangeStatus.RENAMED, a, member("b", ChangeKind.MECHANICAL)))
        assertEquals("A.java · shop · Mechanical · +5 −2 · 1 method reformatted", text(FileChangeStatus.MODIFIED, member("b", ChangeKind.MECHANICAL), mechanical = true))
        assertEquals("A.java · shop · Modified · +5 −2 · no method changed", text(FileChangeStatus.MODIFIED))
        assertEquals("logo.png · docs · Added · binary", text(FileChangeStatus.ADDED, binary = true, path = "docs/logo.png"))
    }

    /** The counts as the pull request reports print them (without the word "methods"). */
    @Test
    fun theReportsCountTheSameEdits() {
        val grouped = F.map.sameEdits.flatMap { group -> group.members.map { it.member.key } }.toSet()
        fun column(path: String) = OverviewText.methods(F.files.first { it.file.path == path }, grouped)
        assertEquals("1 changed, 1 same edit", column(F.ACCESS))
        assertEquals("3 changed, 2 same edit", column(F.USERS))
        assertEquals("1 changed", column(F.SEARCH))
        assertEquals("—", column(F.MAPPER))
    }
}
