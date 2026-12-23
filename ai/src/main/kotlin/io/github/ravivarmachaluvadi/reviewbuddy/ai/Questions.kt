package io.github.ravivarmachaluvadi.reviewbuddy.ai

/**
 * The texts the preview's two switches choose from, all made before it opens.
 *
 * @param guided [plain] with the team's review guide; null when the repository has none
 * @param unchanged [plain] with the unchanged methods between two changed ones; null when the flow has none
 * @param both with both; null unless there are both
 */
class Questions(val plain: FlowQuestion, val guided: FlowQuestion? = null, val unchanged: FlowQuestion? = null, val both: FlowQuestion? = null) {

    fun of(guide: Boolean, unchanged: Boolean): FlowQuestion = when {
        guide && unchanged -> both ?: this.unchanged ?: guided
        guide -> guided
        unchanged -> this.unchanged
        else -> null
    } ?: plain
}
