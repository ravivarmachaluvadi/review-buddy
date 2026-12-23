package io.github.ravivarmachaluvadi.reviewbuddy.hints

import io.github.ravivarmachaluvadi.reviewbuddy.graph.EffortScore
import io.github.ravivarmachaluvadi.reviewbuddy.graph.EntryPoint
import io.github.ravivarmachaluvadi.reviewbuddy.graph.EntryPointKind
import io.github.ravivarmachaluvadi.reviewbuddy.graph.Flow
import io.github.ravivarmachaluvadi.reviewbuddy.graph.FlowMap
import io.github.ravivarmachaluvadi.reviewbuddy.graph.FlowStep
import io.github.ravivarmachaluvadi.reviewbuddy.graph.MethodNode
import io.github.ravivarmachaluvadi.reviewbuddy.psi.ChangeKind
import io.github.ravivarmachaluvadi.reviewbuddy.psi.ChangedMember
import io.github.ravivarmachaluvadi.reviewbuddy.psi.MemberType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Test

/**
 * Phase 4f-2a: once the flows are found, a query hint names the endpoints that reach its statement or method, "used by
 * GET /a, GET /b", up to 3 and then "and N more". A hint no flow reaches says nothing more, and other kinds of hint are
 * left as they are.
 */
class HintEndpointsTest {

    private fun statement(id: String) = ChangedMember(MemberType.STATEMENT, "shop.M", id, "select $id", "shop.M#sql:$id", ChangeKind.MODIFIED, 3, 3)

    private val s = statement("s")
    private val t = statement("t")
    private val u = statement("u")
    private val api = ChangedMember(MemberType.METHOD, "shop.Api", "a", "a()", "shop.Api#a()", ChangeKind.SIGNATURE_CHANGED, 5, 5)

    private fun node(key: String, display: String) = MethodNode(key, display, null, null)

    private fun flow(label: String, vararg below: ChangedMember): Flow {
        val root = node("shop.Api#${label.substringAfter('/')}()", "Api.${label.substringAfter('/')}")
        val steps = below.map { FlowStep(node(it.key, it.signature), it.kind, emptyList()) }
        return Flow(EntryPoint(EntryPointKind.HTTP, label), FlowStep(root, null, steps))
    }

    private val flows = FlowMap(
        flows = listOf(
            flow("GET /a", s, api),
            flow("GET /b", s),
            flow("GET /c1", t),
            flow("GET /c2", t),
            flow("GET /c3", t),
            flow("GET /c4", t),
        ),
        readingOrder = emptyList(),
        effort = EffortScore(1, 0.0, ""),
    )

    private fun query(member: ChangedMember) = Hint(HintKind.REPOSITORY_QUERY, "M.xml: ${member.signature} changed", "M.xml", 3, 3, member)

    @Test
    fun aQueryHintNamesTheEndpointsThatReachIt() {
        val named = HintEndpoints.add(listOf(query(s), query(t), query(u)), flows)
        assertEquals(
            listOf(
                "M.xml: select s changed · used by GET /a, GET /b",
                "M.xml: select t changed · used by GET /c1, GET /c2, GET /c3 and 1 more",
                "M.xml: select u changed",
            ),
            named.map { it.text },
        )
        assertEquals(listOf("GET /a", "GET /b"), named[0].endpoints)
    }

    @Test
    fun otherHintsAndAListWithNothingToNameStayAsTheyAre() {
        val signature = Hint(HintKind.PUBLIC_SIGNATURE, "Api.a(): parameters changed", "Api.java", 5, 5, api)
        val hints = listOf(signature, query(u))
        assertSame("nothing gained an endpoint: the same list, so the Hints tab isn't redrawn", hints, HintEndpoints.add(hints, flows))
        assertEquals(emptyList<String>(), HintEndpoints.add(listOf(signature, query(s)), flows)[0].endpoints)
    }
}
