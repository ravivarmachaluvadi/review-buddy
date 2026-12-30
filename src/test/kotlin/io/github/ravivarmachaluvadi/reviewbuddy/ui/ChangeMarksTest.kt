package io.github.ravivarmachaluvadi.reviewbuddy.ui

import io.github.ravivarmachaluvadi.reviewbuddy.changes.ChangeMap
import io.github.ravivarmachaluvadi.reviewbuddy.changes.FileReview
import io.github.ravivarmachaluvadi.reviewbuddy.changes.ImportanceGroups
import io.github.ravivarmachaluvadi.reviewbuddy.changes.SameEditFixture
import io.github.ravivarmachaluvadi.reviewbuddy.diff.BranchDiff
import io.github.ravivarmachaluvadi.reviewbuddy.diff.ChangedFile
import io.github.ravivarmachaluvadi.reviewbuddy.diff.FileChangeStatus
import io.github.ravivarmachaluvadi.reviewbuddy.graph.Effort
import io.github.ravivarmachaluvadi.reviewbuddy.graph.EntryPoint
import io.github.ravivarmachaluvadi.reviewbuddy.graph.EntryPointKind
import io.github.ravivarmachaluvadi.reviewbuddy.graph.Flow
import io.github.ravivarmachaluvadi.reviewbuddy.graph.FlowMap
import io.github.ravivarmachaluvadi.reviewbuddy.graph.FlowStep
import io.github.ravivarmachaluvadi.reviewbuddy.graph.MethodNode
import io.github.ravivarmachaluvadi.reviewbuddy.graph.ReadingItem
import io.github.ravivarmachaluvadi.reviewbuddy.graph.ReadingSection
import io.github.ravivarmachaluvadi.reviewbuddy.hints.CallerCount
import io.github.ravivarmachaluvadi.reviewbuddy.psi.ChangeKind
import io.github.ravivarmachaluvadi.reviewbuddy.psi.ChangedMember
import io.github.ravivarmachaluvadi.reviewbuddy.psi.MemberType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.nio.file.Path

/**
 * What the gutter marker beside each changed method says: how it changed, how many places call it, and which entry points
 * reach it, e.g. "Modified · 2 callers (1 in tests) · in POST /orders". Its tooltip adds every entry point and the
 * method's place in the reading order. Worked out from the tool window's snapshot alone, so it is tested without an editor.
 */
class ChangeMarksTest {

    private val servicePath = "src/main/java/shop/order/OrderService.java"
    private val eventsPath = "src/main/java/shop/order/OrderEvents.java"
    private val testPath = "src/test/java/shop/order/OrderServiceTest.java"

    private val placeOrder = member("shop.order.OrderService", "placeOrder(Order,String)", ChangeKind.MODIFIED)
    private val total = member("shop.order.OrderService", "total(Order,int)", ChangeKind.SIGNATURE_CHANGED)
    private val constructor = member("shop.order.OrderService", "OrderService(Prices)", ChangeKind.ADDED, MemberType.CONSTRUCTOR)
    private val field = member("shop.order.OrderService", "discount", ChangeKind.MODIFIED, MemberType.FIELD)
    private val cls = member("shop.order.OrderService", "OrderService", ChangeKind.MODIFIED, MemberType.CLASS)
    private val cancel = member("shop.order.OrderService", "cancel(Order)", ChangeKind.DELETED)
    private val log = member("shop.order.OrderService", "log(String)", ChangeKind.MECHANICAL)
    private val onPlaced = member("shop.order.OrderEvents", "on(OrderPlaced)", ChangeKind.ADDED)
    private val testMethod = member("shop.order.OrderServiceTest", "appliesTheDiscount()", ChangeKind.ADDED)

    private val files = listOf(
        review(servicePath, placeOrder, total, constructor, field, cls, cancel, log),
        review(eventsPath, onPlaced),
        review(testPath, testMethod),
        review("src/main/resources/application.yml"),
    )
    private val map = ChangeMap(BranchDiff("feature/order-discount", "master", "1a2b3c4d", files.map { it.file }), files)

    /** POST /orders → OrderController.create → placeOrder → total; GET /orders/{id}/total → OrderController.total → total. */
    private val flows = FlowMap(
        flows = listOf(
            Flow(
                EntryPoint(EntryPointKind.HTTP, "POST /orders"),
                step("OrderController.create", null, step(placeOrder, step(total))),
            ),
            Flow(
                EntryPoint(EntryPointKind.HTTP, "GET /orders/{id}/total"),
                step("OrderController.total", null, step(total)),
            ),
        ),
        readingOrder = listOf(
            ReadingItem(placeOrder, servicePath, ReadingSection.FLOW, "POST /orders", null),
            ReadingItem(total, servicePath, ReadingSection.FLOW, "POST /orders", null),
            ReadingItem(constructor, servicePath, ReadingSection.NO_FLOW, null, "may be called dynamically (no entry point found)"),
            ReadingItem(onPlaced, eventsPath, ReadingSection.NO_FLOW, null, "may be called dynamically (nothing in the code calls OrderEvents.on)"),
            ReadingItem(testMethod, testPath, ReadingSection.TESTS, null, null),
        ),
        effort = Effort.score(4, 1, 1, 1),
    )
    private val callers = mapOf(
        placeOrder.key to CallerCount(main = 1, tests = 1),
        total.key to CallerCount(main = 2, tests = 0),
        constructor.key to CallerCount(main = 0, tests = 0),
        onPlaced.key to null,
    )
    private val root = Path.of("/work/shop")

    private fun ready(flows: FlowMap? = this.flows, callers: Map<String, CallerCount?>? = this.callers, flowError: String? = null, callerError: String? = null) =
        ReviewSnapshot.Ready(root, map, flows, flowError = flowError, hints = emptyList(), callers = callers, callerError = callerError)

    private fun ChangeMarks.text(path: String, member: ChangedMember): String? = find(path, member.key)?.text

    @Test
    fun aMethodOnOneFlowSaysHowItChangedItsCallersAndItsEntryPoint() {
        val mark = ChangeMarks.of(ready()).find(servicePath, placeOrder.key)!!
        assertEquals("Modified · 2 callers (1 in tests) · in POST /orders", mark.text)
        assertEquals(listOf("Reached from: POST /orders", "Reading order: 1 of 5"), mark.details)
        assertEquals("the click opens this member's diff", placeOrder, mark.member)
        assertEquals(servicePath, mark.review.file.path)
    }

    @Test
    fun aMethodOnSeveralFlowsNamesTheFirstAndCountsTheRest() {
        val mark = ChangeMarks.of(ready()).find(servicePath, total.key)!!
        assertEquals("Signature changed · 2 callers · in POST /orders and 1 more", mark.text)
        assertEquals(listOf("Reached from: POST /orders, GET /orders/{id}/total", "Reading order: 2 of 5"), mark.details)
    }

    @Test
    fun aMethodOnNoFlowSaysWhyAsTheFlowsTabDoes() {
        val marks = ChangeMarks.of(ready())
        assertEquals(
            "Added · no callers in this project · on no flow: may be called dynamically (no entry point found)",
            marks.text(servicePath, constructor),
        )
        assertEquals(
            "Added · callers not counted (not found in the open project) · on no flow: may be called dynamically (nothing in the code calls OrderEvents.on)",
            marks.text(eventsPath, onPlaced),
        )
        assertEquals(listOf("Reading order: 3 of 5"), marks.find(servicePath, constructor.key)!!.details)
    }

    /** Phase 7p: where there may be callers that can't be found, the reason stands behind "on no flow" only, not twice. */
    @Test
    fun aMethodThatMayHaveCallersIsNotSaidToHaveNone() {
        val marks = ChangeMarks.of(ready().copy(callers = mapOf(constructor.key to CallerCount(0, 0, "from Web.a: IntelliJ can't tell which Order is meant"))))
        assertEquals("Added · no callers found · on no flow: may be called dynamically (no entry point found)", marks.text(servicePath, constructor))
    }

    /** Phase 6a: why a method is on no flow can't be known before the project is imported; the flows found are right. */
    @Test
    fun duringAnImportAMethodOnNoFlowIsNotExplained() {
        val marks = ChangeMarks.of(ready().copy(importing = true))
        assertEquals("Added · no callers in this project · on no flow yet: the project is still being imported", marks.text(servicePath, constructor))
        assertEquals("Modified · 2 callers (1 in tests) · in POST /orders", marks.text(servicePath, placeOrder))
    }

    /** Phase 4d-2: the place is the step, as Flows and the Tour number it, so a same-edit group's members share theirs. */
    @Test
    fun aSameEditGroupsMembersShareTheirGroupsStep() {
        val marks = ChangeMarks.of(ReviewSnapshot.Ready(root, SameEditFixture.map, SameEditFixture.flows, hints = emptyList(), callers = emptyMap()))
        assertEquals("Reading order: 2 of 6 (same edit in 6 methods)", marks.find(SameEditFixture.TENANT, SameEditFixture.tenantList.key)!!.details.last())
        assertEquals("Reading order: 2 of 6 (same edit in 6 methods)", marks.find(SameEditFixture.ACCESS, SameEditFixture.accessList.key)!!.details.last())
        assertEquals("Reading order: 3 of 6", marks.find(SameEditFixture.USERS, SameEditFixture.registerUser.key)!!.details.last())
    }

    @Test
    fun aTestMethodIsMarkedAsTestCode() {
        val mark = ChangeMarks.of(ready()).find(testPath, testMethod.key)!!
        assertEquals("Added · test code", mark.text)
        assertEquals(listOf("Reading order: 5 of 5"), mark.details)
    }

    /** Deleted code isn't in the file to mark; whitespace-only changes are safe to skip; fields and classes aren't methods. */
    @Test
    fun onlyChangedMethodsAndConstructorsInTheFileGetAMark() {
        val marks = ChangeMarks.of(ready())
        assertEquals(
            mapOf(
                servicePath to setOf(placeOrder.key, total.key, constructor.key),
                eventsPath to setOf(onPlaced.key),
                testPath to setOf(testMethod.key),
            ),
            marks.byFile.mapValues { it.value.keys },
        )
        assertEquals(root, marks.root)
    }

    /** The change map comes first; the marks show at once and say what is still being worked out. */
    @Test
    fun whileTheFlowsAndCallersAreStillComingTheMarkSaysSo() {
        val marks = ChangeMarks.of(ready(flows = null, callers = null))
        assertEquals("Modified · counting callers… · finding flows…", marks.text(servicePath, placeOrder))
        assertEquals(emptyList<String>(), marks.find(servicePath, placeOrder.key)!!.details)
        assertEquals("Added · test code", marks.text(testPath, testMethod))

        val flowsOnly = ChangeMarks.of(ready(callers = null))
        assertEquals("Modified · counting callers… · in POST /orders", flowsOnly.text(servicePath, placeOrder))
    }

    @Test
    fun whenFindingTheFlowsOrCountingFailedTheMarkSaysSo() {
        val marks = ChangeMarks.of(ready(flows = null, callers = null, flowError = "Couldn't find the flows: boom", callerError = "IllegalStateException: boom"))
        assertEquals("Modified · callers not counted · flows not found", marks.text(servicePath, placeOrder))
    }

    /** Only a path inside the repository has a mark; a folder whose name merely starts the same is another folder. */
    @Test
    fun filePathsAreMadeRelativeToTheRepository() {
        val marks = ChangeMarks.of(ready())
        assertEquals(servicePath, marks.relativePath("/work/shop/$servicePath"))
        assertNull(marks.relativePath("/work/shopping/$servicePath"))
        assertNull(marks.relativePath("/elsewhere/$servicePath"))
        assertEquals("A.java", ChangeMarks(Path.of("/"), emptyMap()).relativePath("/A.java"))
    }

    private fun member(classFqn: String, signature: String, kind: ChangeKind, type: MemberType = MemberType.METHOD) = ChangedMember(
        type, classFqn, signature.substringBefore('('), signature, if (type == MemberType.CLASS) classFqn else "$classFqn#$signature", kind,
        if (kind == ChangeKind.DELETED) null else 10, if (kind == ChangeKind.ADDED) null else 9,
    )

    private fun review(path: String, vararg members: ChangedMember) = FileReview(
        ChangedFile(path, null, FileChangeStatus.MODIFIED, 1, 1, false), members.toList(), false,
        ImportanceGroups.classify(path, emptySet(), mechanical = false),
    )

    private fun node(display: String, key: String = "shop.order.${display.replace('.', '#')}()") = MethodNode(key, display, "/work/shop/x.java", 1)

    private fun step(display: String, change: ChangeKind?, vararg children: FlowStep) = FlowStep(node(display), change, children.toList())

    private fun step(member: ChangedMember, vararg children: FlowStep) =
        FlowStep(node("${member.classFqn.substringAfterLast('.')}.${member.name}", member.key), member.kind, children.toList())
}
