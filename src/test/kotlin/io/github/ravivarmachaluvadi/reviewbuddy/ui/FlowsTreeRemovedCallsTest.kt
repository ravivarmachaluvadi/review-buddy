package io.github.ravivarmachaluvadi.reviewbuddy.ui

import io.github.ravivarmachaluvadi.reviewbuddy.graph.FlowStep
import io.github.ravivarmachaluvadi.reviewbuddy.graph.MethodNode
import io.github.ravivarmachaluvadi.reviewbuddy.graph.RemovedCall
import io.github.ravivarmachaluvadi.reviewbuddy.changes.SameEditFixture as F
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Phase 4e-2 in the Flows tab: under each changed member, wherever its row is (on a flow, in a same-edit group, on no
 * flow, in tests), the calls it no longer makes come first, then what it calls now, a new call marked "new call".
 * Removed getters and setters hide with the simple calls.
 */
class FlowsTreeRemovedCallsTest {

    private val escapes = RemovedCall(MethodNode(F.handleEscapes.key, "ParameterUtils.handleEscapes", null, null), deleted = true)
    private val record = RemovedCall(MethodNode("shop.Audit#record(String)", "Audit.record", "/p/shop/Audit.java", 2), deleted = false)
    private val getter = RemovedCall(MethodNode("shop.Audit#getName()", "Audit.getName", "/p/shop/Audit.java", 3, trivial = true), deleted = false)
    private val save = RemovedCall(MethodNode("shop.OrderRepository#save(S)", "OrderRepository.save", null, null, outsideProject = true), deleted = false)
    private val query = MethodNode("shop.SearchIndex#query(String)", "SearchIndex.query", "/p/shop/SearchIndex.java", 4)

    private val removed: Map<String, List<RemovedCall>> =
        F.mainGroup.associate { it.key to listOf(escapes) } +
            (F.search.key to listOf(record)) +
            (F.registerUser.key to listOf(escapes, getter)) +
            (F.listsClusters.key to listOf(record, save))

    /** F.flows with the removed calls on its changed steps, `SearchIndex.query` a new call of `search`, and `AlertService.list` newly called too. */
    private val flows = F.flows.copy(
        flows = F.flows.flows.map { flow ->
            fun mark(step: FlowStep): FlowStep = step.copy(
                children = step.children.map(::mark),
                removed = if (step.change != null) removed[step.method.key].orEmpty() else emptyList(),
            )
            val root = mark(flow.root)
            flow.copy(
                root = if (flow.entryPoint.label != "GET /search") root
                else root.copy(children = listOf(FlowStep(query, null, emptyList(), newCall = true)) + root.children.map { it.copy(newCall = true) }),
            )
        },
        removedCalls = removed,
    )

    @Test
    fun removedCallsComeFirstUnderEveryChangedMember() {
        assertEquals(
            """
            GET /search · 2 changed
              [ ] 1. SearchController.search(String) · Modified
                no longer calls Audit.record
                SearchIndex.query · new call
                [ ] 2. AlertService.list(String) · Modified · new call
                  no longer calls ParameterUtils.handleEscapes · deleted on this branch
            [ ] 2. Same edit in 6 methods (1 with other names or values): removed `searchVal = ParameterUtils.handleEscapes(searchVal);`
              [ ] AccessTokenController.list(String) · Modified · GET /access-tokens
                no longer calls ParameterUtils.handleEscapes · deleted on this branch
              [ ] ClusterController.list(String) · Modified · GET /clusters
                no longer calls ParameterUtils.handleEscapes · deleted on this branch
              [ ] UsersController.queryUserList(String) · Modified · GET /users
                no longer calls ParameterUtils.handleEscapes · deleted on this branch
              [ ] UsersController.activateUser(String) · Modified · other names or values · POST /users/activate
                no longer calls ParameterUtils.handleEscapes · deleted on this branch
              [ ] AlertService.list(String) · Modified · GET /search
                no longer calls ParameterUtils.handleEscapes · deleted on this branch
              [ ] TenantService.list(String) · Modified · Not on any flow: may be called dynamically (nothing in the code calls TenantService.list)
                no longer calls ParameterUtils.handleEscapes · deleted on this branch
            POST /users/register · 1 changed
              [ ] 3. UsersController.registerUser(String) · Modified
                no longer calls ParameterUtils.handleEscapes · deleted on this branch
            Not on any flow · 1 changed
              [ ] 4. ParameterUtils.handleEscapes(String) · Deleted
            Tests · 3 changed
              [ ] 5. Same edit in 2 methods: `String searchVal = "test";` → `String searchVal = "test%_|";`
                [ ] AccessTokenControllerTest.listsTokens() · Modified
                [ ] AccessTokenControllerTest.listsTokensPaged() · Modified
              [ ] 6. ClusterControllerTest.listsClusters() · Modified
                no longer calls Audit.record
                no longer calls OrderRepository.save · outside this project
            """.trimIndent(),
            FlowsTree.lines(FlowsTree.build(flows, groups = F.map.sameEdits)).joinToString("\n"),
        )
    }

    /** A removed getter is a simple call: it shows only with them, on a flow and off it. */
    @Test
    fun removedSimpleCallsShowOnlyWhenAsked() {
        val hidden = FlowsTree.lines(FlowsTree.build(flows, groups = F.map.sameEdits))
        assertTrue(hidden.none { "Audit.getName" in it })
        val shown = FlowsTree.lines(FlowsTree.build(flows, showSimpleCalls = true, groups = F.map.sameEdits))
        assertEquals(1, shown.count { it == "    no longer calls Audit.getName" })

        val offFlow = flows.copy(removedCalls = removed + (F.tenantList.key to listOf(escapes, getter)))
        assertTrue(FlowsTree.lines(FlowsTree.build(offFlow, groups = F.map.sameEdits)).none { "Audit.getName" in it })
        assertTrue(FlowsTree.lines(FlowsTree.build(offFlow, showSimpleCalls = true, groups = F.map.sameEdits)).any { it == "    no longer calls Audit.getName" })
    }

    /** A removed-call row has no tick box and isn't a step; it opens the method called (a deleted one through its key). */
    @Test
    fun aRemovedCallRowOpensItsTargetAndHasNoTick() {
        val rows = FlowsTree.build(flows, groups = F.map.sameEdits)
        val row = rows.first().children.single().children.first()
        assertEquals(record, row.removed)
        assertEquals(record.target, row.method)
        assertEquals(emptyList<String>(), row.tickKeys)
        assertEquals(null, row.order)
    }
}
