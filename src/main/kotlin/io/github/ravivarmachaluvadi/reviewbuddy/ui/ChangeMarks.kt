package io.github.ravivarmachaluvadi.reviewbuddy.ui

import com.intellij.openapi.util.SystemInfo
import com.intellij.openapi.util.io.FileUtil
import io.github.ravivarmachaluvadi.reviewbuddy.changes.FileReview
import io.github.ravivarmachaluvadi.reviewbuddy.changes.ImportanceGroups
import io.github.ravivarmachaluvadi.reviewbuddy.diff.CompareScope
import io.github.ravivarmachaluvadi.reviewbuddy.graph.changedKeys
import io.github.ravivarmachaluvadi.reviewbuddy.graph.FlowText
import io.github.ravivarmachaluvadi.reviewbuddy.hints.CallerCount
import io.github.ravivarmachaluvadi.reviewbuddy.graph.ReadingSteps
import io.github.ravivarmachaluvadi.reviewbuddy.psi.ChangeKind
import io.github.ravivarmachaluvadi.reviewbuddy.psi.ChangedMember
import java.nio.file.Path

/**
 * The gutter marker beside one changed method.
 *
 * @param text what it says on hover, e.g. "Modified · 2 callers (1 in tests) · in POST /orders"
 * @param details the tooltip's other lines: every entry point that reaches it, its place in the reading order
 * @param review the file it's in and [member] the method, so a click can open its diff
 */
data class ChangeMark(val text: String, val details: List<String>, val review: FileReview, val member: ChangedMember)

/**
 * Every gutter marker of one comparison, by file (relative to [root], as in the change map) and member key. Plain data
 * worked out from the tool window's snapshot, so a new snapshot that changes no marker (most don't) can be told apart by
 * equality, and open editors aren't redrawn for nothing.
 */
data class ChangeMarks(val root: Path, val byFile: Map<String, Map<String, ChangeMark>>) {

    fun find(path: String, key: String): ChangeMark? = byFile[path]?.get(key)

    /** [filePath] (as IntelliJ writes it, with `/`) relative to the repository, or null when it's outside it. */
    fun relativePath(filePath: String): String? {
        val prefix = FileUtil.toSystemIndependentName(root.toString()).trimEnd('/') + "/"
        if (!filePath.startsWith(prefix, ignoreCase = !SystemInfo.isFileSystemCaseSensitive)) return null
        return filePath.substring(prefix.length).ifEmpty { null }
    }

    companion object {

        /** The tooltip names this many entry points, then counts the rest. */
        private const val LISTED = 10

        /**
         * A marker for each method and constructor the branch added or changed. Deleted code isn't in the file to mark,
         * whitespace-only changes are safe to skip, and fields and classes aren't traced. Test methods are marked too
         * (the reviewer reads them), as test code.
         */
        fun of(ready: ReviewSnapshot.Ready): ChangeMarks {
            val reachedFrom = reachedFrom(ready)
            val readingOrder = ready.flows?.readingOrder.orEmpty()
            // The step, as Flows and the Tour number it: a same-edit group's members share their group's
            val steps = ready.flows?.let { ReadingSteps.of(it, ready.map.sameEdits) }.orEmpty()
            val stepOf = steps.withIndex().flatMap { (index, step) -> step.keys.map { it to (index to step) } }.toMap()
            val byFile = LinkedHashMap<String, Map<String, ChangeMark>>()
            for (review in ready.map.files) {
                val isTest = ImportanceGroups.isTestPath(review.file.path)
                val marks = LinkedHashMap<String, ChangeMark>()
                for (member in review.members) {
                    if (!member.isMethod || member.kind == ChangeKind.DELETED || member.kind == ChangeKind.MECHANICAL) continue
                    val entryPoints = reachedFrom[member.key].orEmpty()
                    val place = readingOrder.indexOfFirst { it.member.key == member.key && it.path == review.file.path }
                    val change = member.kind.label + when (val scope = ready.map.diff.scope) {
                        CompareScope.Branch -> ""
                        CompareScope.Uncommitted -> ", not committed yet"
                        is CompareScope.Commit -> " in commit ${scope.sha.take(7)}"
                    }
                    val text = if (isTest) {
                        "$change · test code"
                    } else {
                        "$change · ${callers(ready, member)} · ${where(ready, entryPoints, readingOrder.getOrNull(place)?.note)}"
                    }
                    val details = listOfNotNull(
                        "This file is different today than in that commit".takeIf { review.file.path in ready.map.diff.since },
                        entryPoints.takeIf { it.isNotEmpty() }?.let { "Reached from: ${listed(it)}" },
                        stepOf[member.key]?.let { (index, step) ->
                            "Reading order: ${index + 1} of ${steps.size}" + step.group?.let { " (${OverviewTree.sameEditMark(it)})" }.orEmpty()
                        },
                    )
                    marks[member.key] = ChangeMark(text, details, review, member)
                }
                if (marks.isNotEmpty()) byFile[review.file.path] = marks
            }
            return ChangeMarks(ready.root, byFile)
        }

        /** The same words as the Hints tab, or why there is no count yet. Where others may be follows in [where]. */
        private fun callers(ready: ReviewSnapshot.Ready, member: ChangedMember): String {
            val counts = ready.callers
            return when {
                ready.callerError != null -> "callers not counted"
                counts == null -> "counting callers…"
                member.key !in counts -> "callers not counted"
                else -> CallerCount.words(counts[member.key], reason = false)
            }
        }

        /** Which entry points reach it, or why none does (the reason the Flows tab gives). */
        private fun where(ready: ReviewSnapshot.Ready, entryPoints: List<String>, note: String?): String = when {
            ready.flowError != null -> "flows not found"
            ready.flows == null -> "finding flows…"
            entryPoints.size == 1 -> "in ${entryPoints[0]}"
            entryPoints.size > 1 -> "in ${entryPoints[0]} and ${entryPoints.size - 1} more"
            ready.importing -> FlowText.ON_NO_FLOW_YET
            note != null -> "on no flow: $note"
            else -> "on no flow"
        }

        /** Member key → the labels of the flows it is changed on, in the Flows tab's order. */
        private fun reachedFrom(ready: ReviewSnapshot.Ready): Map<String, List<String>> {
            val labels = LinkedHashMap<String, LinkedHashSet<String>>()
            for (flow in ready.flows?.flows.orEmpty()) {
                flow.root.changedKeys().forEach { labels.getOrPut(it) { LinkedHashSet() } += flow.entryPoint.label }
            }
            return labels.mapValues { it.value.toList() }
        }

        private fun listed(labels: List<String>): String =
            labels.take(LISTED).joinToString(", ") + if (labels.size > LISTED) " and ${labels.size - LISTED} more" else ""
    }
}
