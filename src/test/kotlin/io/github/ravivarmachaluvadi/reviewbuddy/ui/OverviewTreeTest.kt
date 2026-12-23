package io.github.ravivarmachaluvadi.reviewbuddy.ui

import io.github.ravivarmachaluvadi.reviewbuddy.changes.ChangeMap
import io.github.ravivarmachaluvadi.reviewbuddy.changes.FileReview
import io.github.ravivarmachaluvadi.reviewbuddy.changes.ImportanceGroups
import io.github.ravivarmachaluvadi.reviewbuddy.changes.OverviewText
import io.github.ravivarmachaluvadi.reviewbuddy.diff.BranchDiff
import io.github.ravivarmachaluvadi.reviewbuddy.diff.ChangedFile
import io.github.ravivarmachaluvadi.reviewbuddy.diff.FileChangeStatus
import io.github.ravivarmachaluvadi.reviewbuddy.changes.SameEditFixture as F
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * The Overview's tree as text (importance group → file → class → member). Phase 4d-2: a same-edit group gets a row with
 * its members under it, in the importance group that holds most of them; the files whose only changes are in the group
 * fold into it there. A grouped method that stays under its file (other changes beside it, or in another importance
 * group) says it's part of the group.
 */
class OverviewTreeTest {

    @Test
    fun aGroupRowStandsInTheImportanceGroupWithMostOfItsMembers() {
        assertEquals(
            """
            Core logic · 4 files
              AlertService.java · service · +1 −1
                AlertService
                  list(String) · Modified · same edit in 6 methods
              TenantService.java · service · +1 −1
                TenantService
                  list(String) · Modified · same edit in 6 methods
              ParameterUtils.java · util · +1 −1
                ParameterUtils
                  handleEscapes(String) · Deleted
              ClusterMapper.xml · mapper · +1 −1
            API contract · 4 files
              Same edit in 6 methods (1 with other names or values): removed `searchVal = ParameterUtils.handleEscapes(searchVal);`
                AccessTokenController.list(String) · Modified
                ClusterController.list(String) · Modified
                UsersController.queryUserList(String) · Modified
                UsersController.activateUser(String) · Modified · other names or values
                AlertService.list(String) · Modified
                TenantService.list(String) · Modified
              SearchController.java · api · +1 −1
                SearchController
                  search(String) · Modified
              UsersController.java · api · +1 −1
                UsersController
                  queryUserList(String) · Modified · same edit in 6 methods
                  activateUser(String) · Modified · same edit in 6 methods
                  registerUser(String) · Modified
            Tests · 2 files
              Same edit in 2 methods: `String searchVal = "test";` → `String searchVal = "test%_|";`
                AccessTokenControllerTest.listsTokens() · Modified
                AccessTokenControllerTest.listsTokensPaged() · Modified
              ClusterControllerTest.java · api · +1 −1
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
              README.md · +2 −0
              incompatible.md · docs › en › upgrade · +2 −0
              incompatible.md · docs › zh › upgrade · +2 −0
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

    /** The table keeps one row per file; its Methods column says how many of a file's methods are in a same-edit group. */
    @Test
    fun theMethodsColumnCountsTheSameEdits() {
        val grouped = F.map.sameEdits.flatMap { group -> group.members.map { it.member.key } }.toSet()
        fun column(path: String) = OverviewText.methods(F.files.first { it.file.path == path }, grouped)
        assertEquals("1 changed, 1 same edit", column(F.ACCESS))
        assertEquals("3 changed, 2 same edit", column(F.USERS))
        assertEquals("1 changed", column(F.SEARCH))
        assertEquals("—", column(F.MAPPER))
    }
}
