package io.github.ravivarmachaluvadi.reviewbuddy.review

import com.intellij.openapi.components.PersistentStateComponent
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.State
import com.intellij.openapi.components.Storage
import com.intellij.openapi.components.StoragePathMacros
import com.intellij.util.xmlb.annotations.Attribute
import com.intellij.util.xmlb.annotations.Tag
import com.intellij.util.xmlb.annotations.XCollection

/**
 * The reviewer's Reviewed ticks, per branch, kept in the project's workspace file (never shared through git).
 *
 * A tick stores the member's key and a fingerprint of its code when it was ticked ([ReviewFingerprint]). It counts only
 * while the member's code still has that fingerprint: editing the method, in the editor or through a new commit, makes
 * it count no more. The tick itself is kept, so undoing the edit brings it back.
 */
@Service(Service.Level.PROJECT)
@State(name = "ReviewBuddyReviewState", storages = [Storage(StoragePathMacros.WORKSPACE_FILE)])
class ReviewState : PersistentStateComponent<ReviewState.Data> {

    /** What is saved: one entry per ticked member. */
    class Data {
        @get:XCollection(style = XCollection.Style.v2)
        var ticks: MutableList<Tick> = ArrayList()

        @get:XCollection(style = XCollection.Style.v2)
        var guideTicks: MutableList<GuideTick> = ArrayList()
    }

    @Tag("guideTick")
    class GuideTick() {
        @get:Attribute("branch")
        var branch: String = ""

        @get:Attribute("item")
        var item: String = ""

        constructor(branch: String, item: String) : this() {
            this.branch = branch
            this.item = item
        }
    }

    @Tag("tick")
    class Tick() {
        @get:Attribute("branch")
        var branch: String = ""

        @get:Attribute("key")
        var key: String = ""

        @get:Attribute("fingerprint")
        var fingerprint: String = ""

        constructor(branch: String, key: String, fingerprint: String) : this() {
            this.branch = branch
            this.key = key
            this.fingerprint = fingerprint
        }
    }

    private var data = Data()

    @Synchronized
    override fun getState(): Data = data

    @Synchronized
    override fun loadState(state: Data) {
        data = state
    }

    /** Ticks [key] on [branch] with the member's current [fingerprint], replacing an older tick. */
    @Synchronized
    fun tick(branch: String, key: String, fingerprint: String) {
        data.ticks.removeIf { it.branch == branch && it.key == key }
        data.ticks += Tick(branch, key, fingerprint)
    }

    @Synchronized
    fun untick(branch: String, key: String) {
        data.ticks.removeIf { it.branch == branch && it.key == key }
    }

    /**
     * Drops [branch]'s ticks on anything not in [keep] (what the branch changes now), so the workspace file doesn't
     * collect ticks of members that left the branch. Other branches' ticks and the guide's ticks stay.
     */
    @Synchronized
    fun prune(branch: String, keep: Set<String>) {
        data.ticks.removeIf { it.branch == branch && it.key !in keep }
    }

    /** True while [key] is ticked on [branch] and its code still has the fingerprint it had when ticked. */
    fun isReviewed(branch: String, key: String, currentFingerprint: String?): Boolean =
        currentFingerprint != null && tickedFingerprint(branch, key) == currentFingerprint

    /** Ticked on [branch] but the code changed since: shown unticked, with a note. */
    fun isOutdated(branch: String, key: String, currentFingerprint: String?): Boolean {
        val ticked = tickedFingerprint(branch, key) ?: return false
        return currentFingerprint != null && ticked != currentFingerprint
    }

    /**
     * Ticks a point of the team's review guide on [branch]. [item] is the point's key (its heading and text, see
     * [io.github.ravivarmachaluvadi.reviewbuddy.hints.GuideItem]). There is no fingerprint: a point has no code to change.
     */
    @Synchronized
    fun tickGuide(branch: String, item: String) {
        if (data.guideTicks.none { it.branch == branch && it.item == item }) data.guideTicks += GuideTick(branch, item)
    }

    @Synchronized
    fun untickGuide(branch: String, item: String) {
        data.guideTicks.removeIf { it.branch == branch && it.item == item }
    }

    @Synchronized
    fun isGuideTicked(branch: String, item: String): Boolean = data.guideTicks.any { it.branch == branch && it.item == item }

    /** How many of [current] (key → its fingerprint now) are reviewed on [branch]. */
    fun reviewedCount(branch: String, current: Map<String, String>): Int = current.count { (key, fingerprint) -> isReviewed(branch, key, fingerprint) }

    @Synchronized
    private fun tickedFingerprint(branch: String, key: String): String? = data.ticks.firstOrNull { it.branch == branch && it.key == key }?.fingerprint

    companion object {
        /** "3 of 14 reviewed"; a branch with nothing to read says so instead of "0 of 0". */
        fun progressText(reviewed: Int, total: Int): String = if (total == 0) "Nothing to review" else "$reviewed of $total reviewed"
    }
}
