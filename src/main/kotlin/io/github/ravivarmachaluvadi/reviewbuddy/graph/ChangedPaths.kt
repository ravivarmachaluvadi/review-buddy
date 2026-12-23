package io.github.ravivarmachaluvadi.reviewbuddy.graph

/**
 * "Changed paths only" (phase 4i-3): the step with only what leads to a change under it, for big flows. #18830's GET
 * /worker-groups drew about 70 boxes, most of them unchanged calls under its 12 changed methods.
 *
 * A step stays when it is changed, when a changed step is below it, or when it is a new call (its caller's change),
 * without what the new call itself calls unless that leads to a change. Calls no longer made ([FlowStep.removed]) stay:
 * they are changes too. The entry method always stays.
 */
fun FlowStep.changedPathsOnly(): FlowStep = copy(children = children.filter { it.leadsToChange() || it.newCall }.map { it.changedPathsOnly() })

internal fun FlowStep.leadsToChange(): Boolean = change != null || children.any { it.leadsToChange() }
