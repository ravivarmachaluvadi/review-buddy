package io.github.ravivarmachaluvadi.reviewbuddy.diagram

import junit.framework.TestCase

/**
 * Phase 9c: whether a flow opens whole or step by step. The sizes expected here were measured in Flow Lens, whose boxes and
 * messages are 16 pixels high text; the estimate has to be near them, not equal.
 */
class PictureSizeTest : TestCase() {

    private fun sequence(classes: Int, calls: Int) = Diagram("t", DiagramKind.SEQUENCE, (
        listOf("sequenceDiagram", "  autonumber") + (1..classes).map { "  participant p$it as WarehouseService$it" } +
            (0 until calls).map { "  p${it % classes + 1}->>p${(it + 1) % classes + 1}: reserveTheStock" }
        ).joinToString("\n"), emptyMap())

    private fun flowchart(boxes: Int, under: Int) = Diagram("t", DiagramKind.FLOWCHART, (
        listOf("flowchart TD") + (1..boxes).map { "  n$it[\"WarehouseService$it.reserveTheStock<br>Modified\"]" } + (2..boxes).map { "  n${(it - 2) / under + 1} --> n$it" }
        ).joinToString("\n"), emptyMap())

    private fun near(expected: Int, actual: Int) = assertTrue("about $expected, was $actual", actual in expected * 3 / 4..expected * 4 / 3)

    fun testASequenceIsAsWideAsItsClassesAndAsTallAsItsCalls() {
        val small = PictureSize.of(sequence(3, 4))
        near(575, small.width)
        near(382, small.height)
        val large = PictureSize.of(sequence(5, 60))
        near(992, large.width)
        near(3294, large.height)
    }

    fun testAFlowchartIsAsWideAsItsFullestRow() {
        val small = PictureSize.of(flowchart(4, 3))
        near(882, small.width)
        near(172, small.height)
        val large = PictureSize.of(flowchart(30, 5))
        near(7497, large.width)
        near(318, large.height)
    }

    fun testWhatCanBeReadDependsOnTheWindow() {
        assertTrue(PictureSize.readable(sequence(5, 10), 700, 600))
        assertFalse("much scrolling down", PictureSize.readable(sequence(5, 80), 700, 600))
        assertFalse("much scrolling to the side", PictureSize.readable(sequence(5, 10), 300, 600))
        assertTrue(PictureSize.readable(flowchart(4, 3), 700, 600))
        assertFalse(PictureSize.readable(flowchart(30, 5), 700, 600))
        assertTrue("on a large screen", PictureSize.readable(flowchart(12, 3), 1900, 1000))
    }

    /** A flow so small is whole in any window: five steps one by one would only be slower. */
    fun testAHandfulOfCallsIsAlwaysWhole() {
        assertTrue(PictureSize.readable(sequence(5, 5), 250, 200))
        assertFalse(PictureSize.readable(sequence(5, 6), 250, 200))
        assertTrue(PictureSize.readable(Diagram("t", DiagramKind.SEQUENCE, "sequenceDiagram\n  autonumber\n  participant p1 as A", emptyMap()), 250, 200))
    }

    /** Large ones are measured by their text, in no time. */
    fun testTheLargestFlowIsMeasuredQuickly() {
        val large = flowchart(490, 2)
        PictureSize.of(large)
        val from = System.nanoTime()
        PictureSize.of(large)
        assertTrue("${(System.nanoTime() - from) / 1_000_000} ms", System.nanoTime() - from < 300_000_000)
    }
}
