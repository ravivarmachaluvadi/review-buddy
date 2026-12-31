package io.github.ravivarmachaluvadi.reviewbuddy.ui

import com.intellij.openapi.util.text.StringUtil
import io.github.ravivarmachaluvadi.reviewbuddy.changes.OverviewText
import io.github.ravivarmachaluvadi.reviewbuddy.changes.OverviewText.plural
import io.github.ravivarmachaluvadi.reviewbuddy.diff.CompareScope
import io.github.ravivarmachaluvadi.reviewbuddy.graph.FlowText
import io.github.ravivarmachaluvadi.reviewbuddy.graph.ModuleText

/** One row of the Overview's summary: a short grey [label], and what it says, a line each. No label: the lines take the whole width. */
data class SummaryRow(val label: String, val lines: List<String>)

/**
 * The Overview's summary as short labelled rows (phase 7f). Before, the same facts were a block of sentences, and "166 methods
 * changed in 40 classes" stood there without anything saying what it was.
 */
object OverviewSummary {

    /** A longer commit subject ends in "…" here; the tooltip has more of it. */
    private const val LONGEST_SUBJECT = 300

    /** What is compared, how big it is, where it is reached from, and last, because it can be long, what the authors say. */
    fun rows(ready: ReviewSnapshot.Ready): List<SummaryRow> {
        val map = ready.map
        val diff = map.diff
        val rows = ArrayList<SummaryRow>()
        rows += SummaryRow(if (diff.scope == CompareScope.Branch) "Branch" else "Shown", listOf(OverviewText.title(diff)))
        rows += SummaryRow("Size", listOf(OverviewText.counts(map)))
        if (diff.files.isNotEmpty()) {
            val statements = OverviewText.counted(map).statements
            rows += SummaryRow("Methods", methods(OverviewText.counted(map), OverviewText.methodSplit(map)))
            if (statements > 0) rows += SummaryRow("SQL statements", listOf("$statements changed"))
            rows += SummaryRow("Reached from", listOf(reachedFrom(ready)))
            ModuleText.lines(map, ready.flows, ready.root).takeIf { it.isNotEmpty() }?.let { rows += SummaryRow("Modules", it) }
            ready.flows?.notRead?.takeIf { it.isNotEmpty() }?.let { rows += SummaryRow("Not read", it) }
        }
        val commits = OverviewText.commits(diff)
        if (commits.isNotEmpty()) rows += SummaryRow("Commits", listOf(commits.first().replaceFirst(Regex(" commits?"), "")) + commits.drop(1).map { StringUtil.shortenTextWithEllipsis(it, LONGEST_SUBJECT, 0, true) })
        return rows
    }

    private fun methods(counted: OverviewText.Counted, split: String): List<String> = when {
        counted.changed == 0 && counted.reformatted == 0 -> listOf(OverviewText.NO_METHODS)
        counted.changed == 0 -> listOf("None changed, ${counted.reformatted} only reformatted")
        else -> listOfNotNull(
            "${counted.changed} changed in ${counted.classes} ${plural(counted.classes, "class")}: $split",
            "${counted.reformatted} more only reformatted".takeIf { counted.reformatted > 0 },
        )
    }

    private fun reachedFrom(ready: ReviewSnapshot.Ready): String {
        val flows = ready.flows ?: return ready.flowError ?: "Finding entry points…"
        return FlowText.entryPoints(flows, importing = ready.importing, olderCommit = ready.map.diff.since.isNotEmpty()).removePrefix("Reached from ")
    }

    /** The one line that stays when the summary is closed, its most important numbers: "46 files, +119 −104 · 37 methods in 29 classes · …". */
    fun closed(ready: ReviewSnapshot.Ready): String {
        val files = ready.map.diff.files
        if (files.isEmpty()) return OverviewText.counts(ready.map)
        val counted = OverviewText.counted(ready.map)
        val entryPoints = ready.flows?.flows?.size
        return listOfNotNull(
            "${files.size} ${plural(files.size, "file")}, +${files.sumOf { it.insertions }} −${files.sumOf { it.deletions }}",
            if (counted.changed == 0) "no Java methods" else "${counted.changed} ${plural(counted.changed, "method")} in ${counted.classes} ${plural(counted.classes, "class")}",
            "${counted.statements} SQL ${plural(counted.statements, "statement")}".takeIf { counted.statements > 0 },
            when {
                entryPoints == null -> ready.flowError ?: "finding entry points…"
                entryPoints == 0 && ready.importing -> "no entry point found yet"
                entryPoints == 0 -> "no entry point"
                else -> "$entryPoints ${plural(entryPoints, "entry point")}"
            },
        ).joinToString(" · ")
    }
}
