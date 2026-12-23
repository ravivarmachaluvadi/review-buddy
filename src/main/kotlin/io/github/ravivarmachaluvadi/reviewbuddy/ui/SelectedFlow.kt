package io.github.ravivarmachaluvadi.reviewbuddy.ui

import com.intellij.openapi.actionSystem.DataKey
import io.github.ravivarmachaluvadi.reviewbuddy.changes.ChangeMap
import io.github.ravivarmachaluvadi.reviewbuddy.graph.Flow
import java.nio.file.Path

/**
 * The flow a tab shows, with the steps its filters leave:
 * - Flows: the one the selected row is on. For a changed method "Not on any flow": the method, as in Flow from here, with
 *   the calls it makes (phase 6a). Null for any other row.
 * - Diagram: the one in its picker; null while no diagram is shown.
 * - Flow from here: the method picked, as an [io.github.ravivarmachaluvadi.reviewbuddy.graph.EntryPointKind.METHOD], with
 *   the calls drawn; null while no branch is compared or nothing drawn changed on it.
 *
 * With the action group `ReviewBuddy.FlowActions` (plugin.xml) this is all another plugin needs to add an action for a
 * flow: its action goes at the end of those three toolbars, and finds the flow under [KEY].
 *
 * @param root the repository's folder
 * @param reachedFrom for a method: where it is reached from, or why no entry point reaches it, e.g. "Reached from POST
 *   /orders". In Flow from here, the line above the diagram
 */
data class SelectedFlow(val root: Path, val map: ChangeMap, val flow: Flow, val reachedFrom: String? = null) {

    companion object {
        /** The empty group in plugin.xml that other plugins add their actions to. */
        const val ACTIONS = "ReviewBuddy.FlowActions"

        val KEY: DataKey<SelectedFlow> = DataKey.create("ReviewBuddy.SelectedFlow")
    }
}
