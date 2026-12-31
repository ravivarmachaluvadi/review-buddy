package io.github.ravivarmachaluvadi.reviewbuddy.ui

import com.intellij.openapi.components.service
import com.intellij.openapi.diagnostic.thisLogger
import com.intellij.openapi.progress.ProcessCanceledException
import com.intellij.openapi.progress.ProgressIndicator
import com.intellij.openapi.project.Project
import io.github.ravivarmachaluvadi.reviewbuddy.changes.ChangeMap
import io.github.ravivarmachaluvadi.reviewbuddy.changes.ChangeMapBuilder
import io.github.ravivarmachaluvadi.reviewbuddy.changes.OverviewText
import io.github.ravivarmachaluvadi.reviewbuddy.diff.BranchDiff
import io.github.ravivarmachaluvadi.reviewbuddy.diff.BranchDiffService
import io.github.ravivarmachaluvadi.reviewbuddy.diff.CommitNotShown
import io.github.ravivarmachaluvadi.reviewbuddy.diff.FreshFiles
import io.github.ravivarmachaluvadi.reviewbuddy.diff.NoBaseBranch
import io.github.ravivarmachaluvadi.reviewbuddy.graph.CallerCounter
import io.github.ravivarmachaluvadi.reviewbuddy.graph.FlowBuilder
import io.github.ravivarmachaluvadi.reviewbuddy.graph.FlowMap
import io.github.ravivarmachaluvadi.reviewbuddy.hints.CallerCount
import io.github.ravivarmachaluvadi.reviewbuddy.hints.Hint
import io.github.ravivarmachaluvadi.reviewbuddy.hints.HintEndpoints
import io.github.ravivarmachaluvadi.reviewbuddy.hints.HintEngine
import io.github.ravivarmachaluvadi.reviewbuddy.hints.HintGroups
import io.github.ravivarmachaluvadi.reviewbuddy.hints.TransactionHints
import io.github.ravivarmachaluvadi.reviewbuddy.settings.CompareSettings
import io.github.ravivarmachaluvadi.reviewbuddy.tour.TourFileAtHead
import io.github.ravivarmachaluvadi.reviewbuddy.tour.TourFiles
import io.github.ravivarmachaluvadi.reviewbuddy.testing.TestMap
import io.github.ravivarmachaluvadi.reviewbuddy.testing.TestMapBuilder
import java.nio.file.Path

/**
 * What one refresh of the tool window works out, in order, off the UI thread:
 *
 * 1. the change map (quick: the Overview shows it at once), and the branch's tour file as committed (one git process, only
 *    when the branch has one);
 * 2. the risk hints (the rules read file texts; only the caller counts wait for indexing);
 * 3. the flows (they search the indexes), whose effort score counts the hints (a rule's hints on one same edit once),
 *    and with them the endpoints each query hint names;
 * 4. the callers of each changed main-code method, for the editor's gutter markers (they search the indexes too);
 * 5. the tests that reach each of them, and what a test should try (phase 7a; they search the indexes too).
 *
 * Before the first search, for a caller count or for the flows, IntelliJ indexes the files it left out ([indexMissing],
 * phase 7p): no search finds them, so their calls would be missing without a word.
 *
 * [publish] receives the snapshot after each step. A failure finding the hints doesn't stop the flows, a failure reading
 * the tour file only leaves the tour without notes, a failure counting the callers only leaves the markers without
 * counts, and one finding the tests only the "What to test" tab without rows.
 *
 * Steps 2–5 read IntelliJ's own copy of the files. When one finds IntelliJ's index describing an older version of a file
 * than the one on disk ("PSI and index do not match", seen after a checkout made outside the IDE), the whole repository
 * is read again ([rereadAll]) and that step runs once more; a second failure is shown as before (phase 4g-4).
 *
 * [findHints] stays the last parameter: tests pass it as a trailing lambda.
 */
internal class ReviewSteps(
    private val project: Project,
    private val readTour: (Path, ChangeMap) -> TourFileAtHead? = { root, map -> TourFiles.atHead(project, root, map) },
    private val countCallers: (ChangeMap) -> Map<String, CallerCount?> = { CallerCounter(project).countAll(it) },
    private val findTests: (Path, ChangeMap) -> TestMap = { root, map -> TestMapBuilder(project).build(root, map) },
    private val rereadAll: (Path) -> Unit = { FreshFiles.repository(project, it) },
    private val findFlows: (ChangeMap, Int?, Int?, Path) -> FlowMap = { map, counted, found, root -> FlowBuilder(project).build(map, counted, found, root) },
    private val indexMissing: (Path) -> Unit = { FreshFiles.indexMissing(project, it) },
    private val findHints: (Path, ChangeMap) -> List<Hint> = { root, map -> HintEngine(project) { indexMissing(root) }.build(root, map) },
) {

    fun run(root: Path, indicator: ProgressIndicator?, publish: (ReviewSnapshot) -> Unit) {
        val started = System.nanoTime()
        val compareWith = CompareSettings.getInstance(project).compareWith(root)
        val map = when (val diff = project.service<BranchDiffService>().compare(root, compareWith, CompareSettings.getInstance(project).scope(root))) {
            is BranchDiff -> ChangeMapBuilder.build(project, root, diff)
            is CommitNotShown -> {
                publish(ReviewSnapshot.Message(OverviewText.notShown(diff), OverviewText.notShownAdvice(diff)))
                return
            }
            is NoBaseBranch -> {
                publish(ReviewSnapshot.Message(OverviewText.noBase(diff), OverviewText.noBaseAdvice(diff)))
                return
            }
        }
        val (tour) = attempt("reading the tour file") { readTour(root, map) }
        publish(ReviewSnapshot.Ready(root, map, flows = null, tour = tour))
        val compared = System.nanoTime()

        indicator?.text = "Review Buddy: finding the risk hints"
        val (hints, hintProblem) = attempt("finding the risk hints") { onceMoreIfStale(root, "finding the risk hints") { findHints(root, map) } }
        val hintError = hintProblem?.let(::text)
        publish(ReviewSnapshot.Ready(root, map, flows = null, hints = hints, hintError = hintError, tour = tour))
        val hinted = System.nanoTime()

        indicator?.text = "Review Buddy: finding the flows (waits for indexing)"
        attempt("indexing the files IntelliJ left out") { indexMissing(root) }
        // A rule's hints on one same edit count as one, as the Hints tab lists them
        val counted = hints?.let { HintGroups.collapse(it, map.sameEdits).size }
        val (found, flowProblem) = attempt("finding the flows") {
            val flows = onceMoreIfStale(root, "finding the flows") { findFlows(map, counted, hints?.size, root) }
            // The query hints name the endpoints that reach them, which only the flows know; so are the transactions (phase 8d)
            ReviewSnapshot.Ready(root, map, flows, hints = hints?.let { TransactionHints.add(HintEndpoints.add(it, flows), flows, map, root) }, hintError = hintError, tour = tour)
        }
        val ready = found ?: ReviewSnapshot.Ready(
            root, map, flows = null, flowError = "Couldn't find the flows: ${flowProblem?.let { it.message ?: it.javaClass.simpleName }}", hints = hints, hintError = hintError, tour = tour,
        )
        publish(ready)
        val flowed = System.nanoTime()

        indicator?.text = "Review Buddy: counting the callers of the changed methods"
        val (callers, callerProblem) = attempt("counting the callers") { onceMoreIfStale(root, "counting the callers") { countCallers(map) } }
        val withCallers = ready.copy(callers = callers, callerError = callerProblem?.let(::text))
        publish(withCallers)
        val callersCounted = System.nanoTime()

        indicator?.text = "Review Buddy: finding the tests that reach the changed methods"
        val (tests, testProblem) = attempt("finding the tests") { onceMoreIfStale(root, "finding the tests") { findTests(root, map) } }
        val tested = withCallers.copy(tests = tests, testsError = testProblem?.let(::text))
        publish(tested)
        // How long a refresh takes on a real project: read from idea.log (Help → Show Log)
        thisLogger().info(
            "Review Buddy: ${map.diff.tickName} compared in ${ms(compared - started)} ms, " +
                "${hints?.size ?: "no"} hints in ${ms(hinted - compared)} ms, " +
                "flows in ${ms(flowed - hinted)} ms, " +
                "callers of ${withCallers.callers?.size ?: "no"} methods in ${ms(callersCounted - flowed)} ms, " +
                "tests of ${tested.tests?.methods?.size ?: "no"} methods in ${ms(System.nanoTime() - callersCounted)} ms (all four include waiting for indexing), " +
                "${map.files.size} files, ${ready.flows?.flows?.size ?: 0} flows",
        )
    }

    /** What [step] gives, or the problem that kept it from giving anything: that goes to idea.log too. */
    private fun <T> attempt(what: String, step: () -> T): Pair<T?, Exception?> =
        try {
            step() to null
        } catch (e: ProcessCanceledException) {
            throw e
        } catch (e: Exception) {
            thisLogger().warn("Review Buddy: $what failed", e)
            null to e
        }

    private fun text(problem: Exception) = "${problem.javaClass.simpleName}: ${problem.message.orEmpty()}".removeSuffix(": ")

    /** Runs [step]; when it finds IntelliJ's index stale, reads the repository again and runs it once more. */
    private fun <T> onceMoreIfStale(root: Path, what: String, step: () -> T): T =
        try {
            step()
        } catch (e: ProcessCanceledException) {
            throw e
        } catch (e: Exception) {
            if (!FreshFiles.isStaleIndex(e)) throw e
            thisLogger().warn("Review Buddy: IntelliJ's index was stale while $what; reading the repository again and trying once more")
            val started = System.nanoTime()
            rereadAll(root)
            thisLogger().info("Review Buddy: read the whole repository again in ${ms(System.nanoTime() - started)} ms")
            step()
        }

    private fun ms(nanos: Long) = nanos / 1_000_000
}
