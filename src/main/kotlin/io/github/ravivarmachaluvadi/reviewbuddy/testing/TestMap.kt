package io.github.ravivarmachaluvadi.reviewbuddy.testing

import io.github.ravivarmachaluvadi.reviewbuddy.graph.MethodNode

/**
 * What the search for tests found for one changed method (phase 7a).
 *
 * @param tests the nearest tests that reach it, sorted by name; empty when none was found
 * @param steps how many calls away they are: 1 when a test calls it itself
 * @param cut the search stopped at its limit with callers left, so a test further away would have been missed
 */
data class MethodTests(val tests: List<MethodNode> = emptyList(), val steps: Int = 0, val cut: Boolean = false) {
    val found: Boolean get() = tests.isNotEmpty()
}

/** One thing a test of a changed method should try, e.g. "limit `quantity > 100`: try 100 and 101". [line]: 0-based, on the branch. */
data class TestPoint(val text: String, val line: Int)

/**
 * What to test on this branch, by member key.
 *
 * @param methods each changed main-code method with code to run, and each changed query; null when it isn't in the open
 *   project. Not in here: deleted and whitespace-only changes, and methods with neither a body nor a query
 * @param points what a test should try, worked out from the change; only members that have some
 * @param testCode whether the project has any Java test code at all
 */
data class TestMap(val methods: Map<String, MethodTests?>, val points: Map<String, List<TestPoint>>, val testCode: Boolean = true)
