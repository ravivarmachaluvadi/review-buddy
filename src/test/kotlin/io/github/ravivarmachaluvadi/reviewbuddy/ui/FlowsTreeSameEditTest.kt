package io.github.ravivarmachaluvadi.reviewbuddy.ui

import io.github.ravivarmachaluvadi.reviewbuddy.changes.SameEditFixture as F
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Phase 4d-2 in the Flows tab: a flow whose only changes are members of one same-edit group folds into the group's row,
 * which lists every member with the flow it's on. A flow with other changes stays, its group member numbered as the group.
 * Members on no flow or in tests go under the group's row too.
 */
class FlowsTreeSameEditTest {

    private val rows = FlowsTree.build(F.flows, groups = F.map.sameEdits)

    @Test
    fun flowsThatOnlyChangeAGroupFoldIntoItsRow() {
        assertEquals(
            """
            GET /search · 2 changed
              [ ] 1. SearchController.search(String) · Modified
                [ ] 2. AlertService.list(String) · Modified
            [ ] 2. Same edit in 6 methods (1 with other names or values): removed `searchVal = ParameterUtils.handleEscapes(searchVal);`
              [ ] AccessTokenController.list(String) · Modified · GET /access-tokens
              [ ] ClusterController.list(String) · Modified · GET /clusters
              [ ] UsersController.queryUserList(String) · Modified · GET /users
              [ ] UsersController.activateUser(String) · Modified · other names or values · POST /users/activate
              [ ] AlertService.list(String) · Modified · GET /search
              [ ] TenantService.list(String) · Modified · Not on any flow: may be called dynamically (nothing in the code calls TenantService.list)
            POST /users/register · 1 changed
              [ ] 3. UsersController.registerUser(String) · Modified
            Not on any flow · 1 changed
              [ ] 4. ParameterUtils.handleEscapes(String) · Deleted
            Tests · 3 changed
              [ ] 5. Same edit in 2 methods: `String searchVal = "test";` → `String searchVal = "test%_|";`
                [ ] AccessTokenControllerTest.listsTokens() · Modified
                [ ] AccessTokenControllerTest.listsTokensPaged() · Modified
              [ ] 6. ClusterControllerTest.listsClusters() · Modified
            """.trimIndent(),
            FlowsTree.lines(rows).joinToString("\n"),
        )
    }

    /** The group's box shows ticked only when every member is: one left unread keeps the group unread. */
    @Test
    fun aGroupsBoxIsTickedWhenEveryMemberIs() {
        val all = F.mainGroup.map { it.key }.toSet()
        assertTrue(FlowsTree.lines(rows) { it in all }.any { it.startsWith("[x] 2. Same edit in 6 methods") })
        val butOne = all - F.activateUser.key
        val lines = FlowsTree.lines(rows) { it in butOne }
        assertTrue(lines.joinToString("\n"), lines.any { it.startsWith("[ ] 2. Same edit in 6 methods") })
        assertTrue(lines.any { it == "  [x] AccessTokenController.list(String) · Modified · GET /access-tokens" })
    }

    /** The group's row opens its first member with the group's own edit (Show Diff, Enter). */
    @Test
    fun aGroupRowOpensItsFirstMemberWithTheGroupsEdit() {
        val group = rows[1]
        assertEquals(F.mainGroup.map { it.key }, group.children.map { it.item!!.member.key })
        assertEquals(F.accessList, group.lead!!.member)
        assertEquals(2, group.order)
    }

    /** Without groups nothing changes: every member has a number of its own. */
    @Test
    fun withoutGroupsEveryMemberIsNumbered() {
        val plain = FlowsTree.lines(FlowsTree.build(F.flows))
        assertTrue(plain.joinToString("\n"), "  [ ] 3. AccessTokenController.list(String) · Modified" in plain)
        assertTrue("  [ ] 12. ClusterControllerTest.listsClusters() · Modified" in plain)
    }
}
