package io.github.ravivarmachaluvadi.reviewbuddy.graph

import io.github.ravivarmachaluvadi.reviewbuddy.changes.EditGroup

/**
 * One step of the reading order: a changed member, or a same-edit group read once (phase 4d).
 *
 * @param items the members read at this step: one, or the group's members in the group's order (file, then line)
 * @param group the same-edit group, when the step is one
 */
data class ReadingStep(val items: List<ReadingItem>, val group: EditGroup? = null) {

    val keys: List<String> get() = items.map { it.member.key }

    /** Where the step opens: its member, or for a group its first member with the group's own edit. */
    val lead: ReadingItem
        get() {
            val group = group ?: return items.first()
            return items.firstOrNull { item -> group.members.any { it.member.key == item.member.key && it.identical } } ?: items.first()
        }

    /** False for a group's member whose edit has other names or literal values than the group's. */
    fun identical(item: ReadingItem): Boolean = group?.members?.firstOrNull { it.member.key == item.member.key }?.identical ?: true
}

/**
 * The reading order in steps: each member of [FlowMap.readingOrder] is a step, except that the members of a same-edit
 * group make one step, standing where the first of them is read. Flows and the Tour both number their rows from these
 * steps, so "Step 4" in the Tour is "4." in Flows.
 */
object ReadingSteps {

    fun of(flows: FlowMap, groups: List<EditGroup>): List<ReadingStep> {
        val byKey = flows.readingOrder.associateBy { it.member.key }
        // A group is read once only when two or more of its members are in the reading order
        val stepOf = HashMap<String, ReadingStep>()
        for (group in groups) {
            val items = group.members.mapNotNull { byKey[it.member.key] }
            if (items.size < 2) continue
            val step = ReadingStep(items, group)
            items.forEach { stepOf.putIfAbsent(it.member.key, step) }
        }
        val placed = HashSet<EditGroup>()
        val steps = ArrayList<ReadingStep>()
        for (item in flows.readingOrder) {
            val step = stepOf[item.member.key]
            when {
                step == null -> steps += ReadingStep(listOf(item))
                placed.add(step.group!!) -> steps += step
            }
        }
        return steps
    }

    /** Each member's step number, from 1: a group's members all carry the group's. */
    fun numbers(steps: List<ReadingStep>): Map<String, Int> {
        val numbers = LinkedHashMap<String, Int>()
        steps.forEachIndexed { index, step -> step.keys.forEach { numbers.putIfAbsent(it, index + 1) } }
        return numbers
    }
}
