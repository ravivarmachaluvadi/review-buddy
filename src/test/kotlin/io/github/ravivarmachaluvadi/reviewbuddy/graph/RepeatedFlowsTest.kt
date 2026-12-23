package io.github.ravivarmachaluvadi.reviewbuddy.graph

import io.github.ravivarmachaluvadi.reviewbuddy.changes.EditGroup
import io.github.ravivarmachaluvadi.reviewbuddy.changes.EditMember
import io.github.ravivarmachaluvadi.reviewbuddy.psi.ChangeKind
import io.github.ravivarmachaluvadi.reviewbuddy.psi.ChangedMember
import io.github.ravivarmachaluvadi.reviewbuddy.psi.EditLines
import io.github.ravivarmachaluvadi.reviewbuddy.psi.MemberType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Phase 4f rule 4: multi-step flows whose changes are all members of the same set of same-edit groups are one path to
 * follow, read once, so they count as one in the effort score. A flow with a change in no group counts on its own.
 */
class RepeatedFlowsTest {

    private fun member(key: String, type: MemberType = MemberType.METHOD) =
        ChangedMember(type, key.substringBefore('#'), key.substringAfter('#'), key.substringAfter('#'), key, ChangeKind.MODIFIED, 1, 1)

    private val m = (1..4).map { member("shop.C#m$it()") }
    private val s = (1..4).map { member("shop.M#sql:s$it", MemberType.STATEMENT) }

    private fun group(members: List<ChangedMember>, statements: Boolean) =
        EditGroup(members.map { EditMember(it, "x", true) }, EditLines(listOf("a"), listOf("b")), test = false, statements = statements)

    private val methods = group(listOf(m[0], m[1], m[2]), statements = false)
    private val queries = group(listOf(s[0], s[1], s[3]), statements = true)

    private fun step(member: ChangedMember, vararg below: FlowStep) = FlowStep(MethodNode(member.key, member.name, null, null), member.kind, below.toList())

    private fun unchanged(name: String, vararg below: FlowStep) = FlowStep(MethodNode("shop.X#$name()", name, null, null), null, below.toList())

    private fun flow(label: String, root: FlowStep) = Flow(EntryPoint(EntryPointKind.HTTP, label), root)

    private val flows = listOf(
        flow("GET /1", step(m[0], unchanged("dao1", step(s[0])))), // methods + queries
        flow("GET /2", step(m[1], unchanged("dao2", step(s[1])))), // methods + queries: the same as /1
        flow("GET /3", step(m[2], unchanged("dao3", step(s[2])))), // s3 is in no group: on its own
        flow("GET /4", unchanged("api4", unchanged("dao4", step(s[3])))), // queries only: another set
        flow("GET /5", step(m[3])), // its only change is its own entry method: not multi-step
    )

    @Test
    fun flowsMadeOfTheSameGroupsCountOnce() {
        assertEquals("every multi-step flow, without groups", 4, FlowBuilder.multiStepFlows(flows))
        assertEquals("/1 and /2 once, /3, /4", 3, FlowBuilder.multiStepFlows(flows, listOf(methods, queries)))
    }

    @Test
    fun theWorkingSaysHowManyWereFound() {
        val effort = Effort.score(0, 0, 0, flows = 3, flowsFound = 4)
        assertTrue(effort.breakdown, "3 multi-step flows × 2 (4 found; flows with the same edits count once)" in effort.breakdown)
        assertEquals(6.0, effort.points, 0.0)
        val same = Effort.score(0, 0, 0, flows = 3, flowsFound = 3)
        assertTrue(same.breakdown, "3 multi-step flows × 2 + " in same.breakdown)
    }
}
