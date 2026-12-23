package io.github.ravivarmachaluvadi.reviewbuddy.graph

import io.github.ravivarmachaluvadi.reviewbuddy.changes.EditGroup
import io.github.ravivarmachaluvadi.reviewbuddy.changes.EditMember
import io.github.ravivarmachaluvadi.reviewbuddy.changes.SameEditFixture as F
import io.github.ravivarmachaluvadi.reviewbuddy.psi.EditLines
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * Phase 4d-2: the reading order with each same-edit group read once, as one step where its first member would be read.
 * Flows and the Tour number their rows from these steps, so "Step 4" in the Tour is "4." in Flows.
 */
class ReadingStepsTest {

    private fun ReadingStep.text(number: Int): String {
        val members = items.joinToString(", ") { FlowText.describe(it.member) }
        return if (group == null) "$number. $members" else "$number. ${group.title}: $members"
    }

    @Test
    fun aGroupIsOneStepWhereItsFirstMemberIsRead() {
        val steps = ReadingSteps.of(F.flows, F.map.sameEdits)
        assertEquals(
            listOf(
                "1. SearchController.search(String)",
                // AlertService.list is read second (on GET /search), so the group is step 2; its members in file order
                "2. Same edit in 6 methods (1 with other names or values): AccessTokenController.list(String), " +
                    "ClusterController.list(String), UsersController.queryUserList(String), UsersController.activateUser(String), " +
                    "AlertService.list(String), TenantService.list(String)",
                "3. UsersController.registerUser(String)",
                "4. ParameterUtils.handleEscapes(String)",
                "5. Same edit in 2 methods: AccessTokenControllerTest.listsTokens(), AccessTokenControllerTest.listsTokensPaged()",
                "6. ClusterControllerTest.listsClusters()",
            ),
            steps.mapIndexed { i, step -> step.text(i + 1) },
        )
    }

    @Test
    fun everyMemberCarriesItsStepsNumber() {
        val numbers = ReadingSteps.numbers(ReadingSteps.of(F.flows, F.map.sameEdits))
        assertEquals(12, numbers.size)
        assertEquals(1, numbers[F.search.key])
        F.mainGroup.forEach { assertEquals(it.key, 2, numbers[it.key]) }
        assertEquals(3, numbers[F.registerUser.key])
        assertEquals(5, numbers[F.listsTokensPaged.key])
        assertEquals(6, numbers[F.listsClusters.key])
    }

    /** Next opens one diff for the whole group: the first member with the group's own edit, not one with other names. */
    @Test
    fun aGroupOpensAtItsFirstMemberWithTheGroupsOwnEdit() {
        val steps = ReadingSteps.of(F.flows, F.map.sameEdits)
        assertEquals(F.accessList, steps[1].lead.member)
        assertEquals(F.mainGroup.map { it.key }, steps[1].keys)
        assertEquals(F.search, steps[0].lead.member)

        val edit = EditLines(listOf(F.ESCAPE), emptyList())
        val otherFirst = EditGroup(listOf(EditMember(F.activateUser, F.USERS, false), EditMember(F.alertList, F.ALERT, true)), edit, false)
        assertEquals(F.alertList, ReadingSteps.of(F.flows, listOf(otherFirst)).first { it.group != null }.lead.member)
    }

    @Test
    fun withoutGroupsEveryMemberIsAStep() {
        val steps = ReadingSteps.of(F.flows, emptyList())
        assertEquals(F.flows.readingOrder.map { it.member.key }, steps.map { it.lead.member.key })
        steps.forEach { assertNull(it.group) }
    }

    /** A group with only one member left in the reading order has nothing to read once: a plain step. */
    @Test
    fun aGroupWithOneMemberInTheReadingOrderIsAPlainStep() {
        val edit = EditLines(listOf(F.ESCAPE), emptyList())
        val gone = F.member("shop.api.GoneController", "list(String)")
        val group = EditGroup(listOf(EditMember(F.accessList, F.ACCESS, true), EditMember(gone, "src/main/java/shop/api/GoneController.java", true)), edit, false)
        val steps = ReadingSteps.of(F.flows, listOf(group))
        assertEquals(12, steps.size)
        steps.forEach { assertNull(it.group) }
    }
}
