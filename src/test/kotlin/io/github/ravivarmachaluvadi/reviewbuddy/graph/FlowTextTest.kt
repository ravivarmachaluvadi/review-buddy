package io.github.ravivarmachaluvadi.reviewbuddy.graph

import io.github.ravivarmachaluvadi.reviewbuddy.psi.ChangeKind
import io.github.ravivarmachaluvadi.reviewbuddy.psi.ChangedMember
import io.github.ravivarmachaluvadi.reviewbuddy.psi.MemberType
import org.junit.Assert.assertEquals
import org.junit.Test

/** The Overview header's entry-point line. */
class FlowTextTest {

    @Test
    fun namesTheEntryPointsInReadingOrder() {
        assertEquals(
            "Reached from 2 entry points: POST /orders, GET /orders/{id}/total",
            FlowText.entryPoints(map("POST /orders", "GET /orders/{id}/total")),
        )
    }

    @Test
    fun singular() {
        assertEquals("Reached from 1 entry point: Kafka orders", FlowText.entryPoints(map("Kafka orders")))
    }

    @Test
    fun countsTheRestPastThree() {
        assertEquals(
            "Reached from 5 entry points: GET /a, GET /b, GET /c and 2 more",
            FlowText.entryPoints(map("GET /a", "GET /b", "GET /c", "GET /d", "GET /e")),
        )
    }

    @Test
    fun noneSaysSoPlainly() {
        assertEquals("No entry point reaches these changes", FlowText.entryPoints(map()))
    }

    /** Phase 6a: while Gradle or Maven is still importing, no flow found doesn't mean there is none. */
    @Test
    fun duringAnImportNothingIsClaimedToBeComplete() {
        assertEquals("No entry point found yet: the project is still being imported", FlowText.entryPoints(map(), importing = true))
        assertEquals(
            "Reached from 1 entry point so far: Kafka orders (the project is still being imported)",
            FlowText.entryPoints(map("Kafka orders"), importing = true),
        )
        assertEquals(
            "Reached from 5 entry points so far: GET /a, GET /b, GET /c and 2 more (the project is still being imported)",
            FlowText.entryPoints(map("GET /a", "GET /b", "GET /c", "GET /d", "GET /e"), importing = true),
        )
    }

    /** Phase 7k: seen in the real IDE, with a project whose source folders IntelliJ didn't know: nothing had been looked for. */
    @Test
    fun aMethodIntelliJDoesNotHaveIsNoProofThatNothingReachesIt() {
        fun item(name: String, note: String) = ReadingItem(ChangedMember(MemberType.METHOD, "shop.A", name, "$name()", "shop.A#$name()", ChangeKind.MODIFIED, 1, 1), "A.java", ReadingSection.NO_FLOW, null, note)
        val lost = map().copy(readingOrder = listOf(item("a", "not found in the project"), item("b", "not found in the project"), item("c", "may be called dynamically")))
        assertEquals("No entry point found, but 2 changed methods aren't in the project as IntelliJ knows it: are their source folders set?", FlowText.entryPoints(lost))
        assertEquals("No entry point found yet: the project is still being imported", FlowText.entryPoints(lost, importing = true))
        assertEquals("No entry point reaches these changes", FlowText.entryPoints(map().copy(readingOrder = lost.readingOrder.takeLast(1))))
        // Nor is the end of the search one: the callers above it weren't looked up
        val far = map().copy(readingOrder = listOf(item("d", NoEntryPoint.why(listOf(CallerWalk(MethodNode("shop.A#d()", "A.d", null, null), emptyList(), emptyList(), cutAtDepth = true)), 8))))
        assertEquals("No entry point found within 8 calls of these changes", FlowText.entryPoints(far))
    }

    private fun map(vararg labels: String) = FlowMap(
        labels.map { Flow(EntryPoint(EntryPointKind.HTTP, it), FlowStep(MethodNode("shop.A#a()", "A.a", null, null), null, emptyList())) },
        emptyList(),
        EffortScore(1, 0.0, ""),
    )
}
