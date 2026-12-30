package io.github.ravivarmachaluvadi.reviewbuddy.review

import com.intellij.openapi.Disposable
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.ModalityState
import com.intellij.openapi.application.ReadAction
import com.intellij.openapi.components.service
import com.intellij.openapi.diagnostic.logger
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.Disposer
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.psi.util.PsiModificationTracker
import com.intellij.util.concurrency.AppExecutorUtil
import io.github.ravivarmachaluvadi.reviewbuddy.changes.ChangeMap
import io.github.ravivarmachaluvadi.reviewbuddy.diff.CompareScope
import io.github.ravivarmachaluvadi.reviewbuddy.graph.FlowMap
import io.github.ravivarmachaluvadi.reviewbuddy.psi.ChangedMember
import io.github.ravivarmachaluvadi.reviewbuddy.tour.TourBuilder
import org.jetbrains.concurrency.CancellablePromise
import java.nio.file.Path
import java.util.concurrent.Callable
import java.util.concurrent.CopyOnWriteArrayList
import javax.swing.Timer

/** Something a Reviewed tick applies to: a changed member, or a changed file with no member to stop at. */
sealed interface Tickable {
    val key: String

    data class Member(val member: ChangedMember) : Tickable {
        override val key: String get() = member.key
    }

    /** An SQL statement of the mapper XML file at [path] (phase 4f): fingerprinted from that file's text. */
    data class Statement(val root: Path, val path: String, val member: ChangedMember) : Tickable {
        override val key: String get() = member.key
    }

    /** A config file, a mapper XML with no statement changed: a Tour step of its own. Its key is the Tour step's, `file:<path>`. */
    data class WholeFile(val root: Path, val path: String) : Tickable {
        override val key: String get() = fileKey(path)
    }

    /**
     * A member or file of one commit (phase 7b). A commit never changes, so its ticks need no fingerprint: with one of the
     * file on disk, any later edit would take the tick back.
     */
    data class AtCommit(override val key: String) : Tickable

    companion object {
        fun fileKey(path: String): String = "file:$path"
    }
}

/**
 * The Reviewed ticks as the tool window shows them, one set for the Flows tab and the Tour, so a tick set in either shows
 * in both. Kept by [io.github.ravivarmachaluvadi.reviewbuddy.ui.BranchReviewModel]; saved in [ReviewState].
 *
 * A tick counts while its code still has the fingerprint it was ticked with ([ReviewFingerprint]). The fingerprints are
 * taken in the background: when the branch's changes arrive ([track]), and again shortly after any edit, so a tick whose
 * code changed shows unticked, "changed since you ticked it". A tick just set shows at once, while its fingerprint is
 * still being taken.
 *
 * UI thread only.
 */
class ReviewTicks(private val project: Project, private val parent: Disposable) {

    private val state: ReviewState get() = project.service()

    /** What the ticks are for ([io.github.ravivarmachaluvadi.reviewbuddy.diff.BranchDiff.tickName]); null while nothing is tracked. */
    var branch: String? = null
        private set

    private var items: Map<String, Tickable> = emptyMap()

    /** Each item's fingerprint now. Empty until the first check after [track]. */
    private var current: Map<String, String> = emptyMap()

    /** Keys ticked a moment ago whose fingerprint is still being taken: they show ticked meanwhile. */
    private val pending = HashSet<String>()

    /** Counts [track] and [clear]: a fingerprint taken for an older set of items is dropped. */
    private var generation = 0

    private val running = ArrayList<CancellablePromise<*>>()
    private val listeners = CopyOnWriteArrayList<() -> Unit>()
    private val recheckTimer = Timer(RECHECK_DELAY_MS) { recheck() }.apply { isRepeats = false }

    /** An edit's re-check hasn't started yet. Not the timer's own `isRunning`: that is false once it fired, before [recheck] runs. */
    private var recheckDue = false

    init {
        // Any edit (typing, a checkout, a commit pulled in): take the fingerprints again once it settles
        project.messageBus.connect(parent).subscribe(PsiModificationTracker.TOPIC, PsiModificationTracker.Listener {
            ApplicationManager.getApplication().invokeLater({ if (items.isNotEmpty()) recheckSoon() }, ModalityState.any(), project.disposed)
        })
        Disposer.register(parent) { recheckTimer.stop() }
    }

    /** True while fingerprints are being taken or a tick waits for its own; tests wait on it. */
    val isBusy: Boolean get() = pending.isNotEmpty() || recheckDue || running.any { !it.isDone }

    /**
     * The branch's changes arrived: these [items] can be ticked now. Ticks saved for [branch] on anything else are
     * dropped ([ReviewState.prune]): those members left the branch.
     */
    fun track(branch: String, items: List<Tickable>) {
        generation++
        this.branch = branch
        this.items = items.associateBy { it.key }
        current = emptyMap()
        pending.clear()
        state.prune(branch, this.items.keys)
        recheck()
        changed()
    }

    /** Nothing to compare any more. */
    fun clear() {
        generation++
        branch = null
        items = emptyMap()
        current = emptyMap()
        pending.clear()
        changed()
    }

    fun isTicked(key: String): Boolean {
        val branch = branch ?: return false
        return key in pending || state.isReviewed(branch, key, current[key])
    }

    /** Ticked, but the code changed since: shown unticked, with "changed since you ticked it". */
    fun isOutdated(key: String): Boolean {
        val branch = branch ?: return false
        return key !in pending && state.isOutdated(branch, key, current[key])
    }

    fun reviewedCount(keys: Collection<String>): Int = keys.count(::isTicked)

    /** All of [keys] ticked, e.g. every member of a same-edit group; false for none. */
    fun allTicked(keys: Collection<String>): Boolean = keys.isNotEmpty() && keys.all(::isTicked)

    /** Any of [keys] ticked but changed since. */
    fun anyOutdated(keys: Collection<String>): Boolean = keys.any(::isOutdated)

    /** Ticks [key] with its code's fingerprint as it is right now, so an edit since the last check isn't ticked as read. */
    fun tick(key: String) = tick(listOf(key))

    /**
     * Ticks [keys] together (a same-edit group's members), each with its code's fingerprint as it is right now, taken in
     * one background read.
     */
    fun tick(keys: Collection<String>) {
        val branch = branch ?: return
        val todo = keys.mapNotNull { items[it] }
        if (todo.isEmpty()) return
        pending += todo.map { it.key }
        changed()
        val forGeneration = generation
        submit(
            ReadAction.nonBlocking(Callable { todo.associate { it.key to fingerprint(it) } })
                .inSmartMode(project)
                .expireWith(parent)
                .finishOnUiThread(ModalityState.any()) { fingerprints ->
                    if (forGeneration != generation) return@finishOnUiThread
                    var ticked = false
                    for ((key, fingerprint) in fingerprints) {
                        if (!pending.remove(key)) continue // unticked meanwhile
                        current = current + (key to fingerprint)
                        state.tick(branch, key, fingerprint)
                        ticked = true
                    }
                    if (ticked) changed()
                },
        )
    }

    fun untick(key: String) = untick(listOf(key))

    fun untick(keys: Collection<String>) {
        val branch = branch ?: return
        pending -= keys.toSet()
        keys.forEach { state.untick(branch, it) }
        changed()
    }

    /** Calls [listener] on the UI thread whenever a tick or a fingerprint changes, until [parent] is disposed. */
    fun addListener(parent: Disposable, listener: () -> Unit) {
        listeners += listener
        Disposer.register(parent) { listeners -= listener }
    }

    private fun recheckSoon() {
        recheckDue = true
        recheckTimer.restart()
    }

    /** Takes every item's fingerprint again, in the background, and shows the ticks that still hold. */
    private fun recheck() {
        recheckDue = false
        val all = items.values.toList()
        if (all.isEmpty()) return
        val forGeneration = generation
        val first = current.isEmpty()
        val started = System.nanoTime()
        submit(
            ReadAction.nonBlocking(Callable { all.associate { it.key to fingerprint(it) } })
                .inSmartMode(project)
                .expireWith(parent)
                .coalesceBy(this, RECHECK)
                .finishOnUiThread(ModalityState.any()) { fingerprints ->
                    if (forGeneration != generation) return@finishOnUiThread
                    current = fingerprints
                    val millis = (System.nanoTime() - started) / 1_000_000
                    if (first || millis > SLOW_MS) LOG.info("Review Buddy: checked ${all.size} changes against their ticks in $millis ms (${if (first) "the branch arrived" else "after an edit"})")
                    changed()
                },
        )
    }

    private fun submit(action: com.intellij.openapi.application.NonBlockingReadAction<*>) {
        running.removeIf { it.isDone }
        running += action.submit(AppExecutorUtil.getAppExecutorService())
    }

    /** Call inside a read action. */
    private fun fingerprint(item: Tickable): String = when (item) {
        is Tickable.Member -> ReviewFingerprint.of(project, item.member)
        is Tickable.Statement -> ReviewFingerprint.ofStatement(LocalFileSystem.getInstance().findFileByNioFile(item.root.resolve(item.path)), item.member)
        is Tickable.AtCommit -> ReviewFingerprint.AT_COMMIT
        is Tickable.WholeFile -> ReviewFingerprint.ofFile(LocalFileSystem.getInstance().findFileByNioFile(item.root.resolve(item.path)))
    }

    private fun changed() = listeners.forEach { it() }

    companion object {
        private const val RECHECK_DELAY_MS = 500
        private const val RECHECK = "recheck ticks"

        /** A check after an edit goes to idea.log only when it is slower than this; the first one always does. */
        private const val SLOW_MS = 500L

        private val LOG = logger<ReviewTicks>()

        /**
         * What can be ticked on a compared branch: each changed member of the reading order (an SQL statement read from
         * its mapper file), then each changed file the Tour shows as a step of its own.
         */
        fun items(root: Path, map: ChangeMap, flows: FlowMap): List<Tickable> = ofFilesOnDisk(root, map, flows).let { items ->
            if (map.diff.scope is CompareScope.Commit) items.map { Tickable.AtCommit(it.key) } else items
        }

        private fun ofFilesOnDisk(root: Path, map: ChangeMap, flows: FlowMap): List<Tickable> =
            flows.readingOrder.map { if (it.member.isStatement) Tickable.Statement(root, it.path, it.member) else Tickable.Member(it.member) } +
                TourBuilder.otherFiles(map, flows).map { Tickable.WholeFile(root, it.file.path) }
    }
}
