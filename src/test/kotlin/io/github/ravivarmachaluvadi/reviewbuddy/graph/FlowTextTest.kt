package io.github.ravivarmachaluvadi.reviewbuddy.graph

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

    private fun map(vararg labels: String) = FlowMap(
        labels.map { Flow(EntryPoint(EntryPointKind.HTTP, it), FlowStep(MethodNode("shop.A#a()", "A.a", null, null), null, emptyList())) },
        emptyList(),
        EffortScore(1, 0.0, ""),
    )
}
