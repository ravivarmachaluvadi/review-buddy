package io.github.ravivarmachaluvadi.reviewbuddy.tour

import io.github.ravivarmachaluvadi.reviewbuddy.changes.SameEditFixture as F
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Phase 4d-2 in the Tour: a same-edit group is one step, numbered as in Flows, opening at its first member with the group's
 * own edit, with its members listed under it. Notes the author left on any member show on the group's step and are kept.
 */
class TourSameEditTest {

    private val accessNote = TourNote(F.ACCESS, F.accessList.key, "AccessTokenController.list(String)", "Escaping moves to the mapper.")
    private val tenantNote = TourNote(F.TENANT, F.tenantList.key, "TenantService.list(String)", "Same as the controllers.")

    @Test
    fun aGroupIsOneStep() {
        val tour = TourBuilder.build(F.map, F.flows, TourNotes())
        assertEquals(
            listOf(
                "1. SearchController.search(String) · Modified · GET /search",
                "2. Same edit in 6 methods (1 with other names or values) · Modified · removed `searchVal = ParameterUtils.handleEscapes(searchVal);`",
                "3. UsersController.registerUser(String) · Modified · POST /users/register",
                "4. ParameterUtils.handleEscapes(String) · Deleted · Not on any flow",
                "5. Same edit in 2 methods · Modified · `String searchVal = \"test\";` → `String searchVal = \"test%_|\";`",
                "6. ClusterControllerTest.listsClusters() · Modified · Tests",
                "7. src/main/resources/mapper/ClusterMapper.xml · Modified · Other files: Core logic",
            ),
            tour.steps.mapIndexed { i, step -> TourText.row(step, i + 1) },
        )
        val group = tour.steps[1]
        assertEquals("it opens at its first member with the group's own edit", F.accessList.key, group.key)
        assertEquals(F.ACCESS, group.path)
        assertEquals(F.mainGroup.map { it.key }, group.tickKeys)
        assertEquals(listOf(F.search.key), tour.steps[0].tickKeys)
        assertEquals(
            listOf(
                "AccessTokenController.list(String) · Modified · GET /access-tokens",
                "ClusterController.list(String) · Modified · GET /clusters",
                "UsersController.queryUserList(String) · Modified · GET /users",
                "UsersController.activateUser(String) · Modified · other names or values · POST /users/activate",
                "AlertService.list(String) · Modified · GET /search",
                "TenantService.list(String) · Modified · Not on any flow: ${F.TENANT_NOTE}",
            ),
            group.items.map { TourText.memberRow(group, it) },
        )
        assertEquals(
            listOf(
                "2. Same edit in 6 methods (1 with other names or values)",
                "Modified · removed `searchVal = ParameterUtils.handleEscapes(searchVal);`",
                "No note from the author on this step.",
            ),
            TourText.card(tour, 1),
        )
    }

    @Test
    fun notesOnAnyMemberShowOnTheGroupsStepAndAreKept() {
        val tour = TourBuilder.build(F.map, F.flows, TourNotes("", listOf(tenantNote, accessNote)))
        val group = tour.steps[1]
        assertEquals(accessNote, group.note)
        assertEquals(listOf(tenantNote), group.moreNotes)
        assertEquals(emptyList<TourNote>(), tour.unmatched)
        assertEquals(2, tour.noteCount)
        assertEquals(
            "Author's note: Escaping moves to the mapper.\nAuthor's note on TenantService.list(String): Same as the controllers.",
            TourText.card(tour, 1)[2],
        )
        assertEquals("2. Same edit in 6 methods (1 with other names or values) · Modified · removed `searchVal = ParameterUtils.handleEscapes(searchVal);`", TourText.row(group, 2))

        // Edit Note on the group's step writes its first member's note and keeps the other member's
        assertEquals(
            listOf(accessNote.copy(text = "Escaping moved."), tenantNote),
            tour.withNote(group, "Escaping moved.").notes,
        )
        assertEquals(listOf(tenantNote), tour.withNote(group, "").notes)
    }

    /** Only another member has a note: it shows, and Edit Note adds the first member's note beside it. */
    @Test
    fun aNoteOnlyOnAnotherMemberShowsToo() {
        val tour = TourBuilder.build(F.map, F.flows, TourNotes("", listOf(tenantNote)))
        assertEquals("Author's note on TenantService.list(String): Same as the controllers.", TourText.card(tour, 1)[2])
        assertEquals(1, tour.noteCount)
        assertEquals(listOf(accessNote.copy(text = "New."), tenantNote), tour.withNote(tour.steps[1], "New.").notes)
    }
}
