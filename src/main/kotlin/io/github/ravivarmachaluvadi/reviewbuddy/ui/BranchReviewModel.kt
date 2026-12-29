package io.github.ravivarmachaluvadi.reviewbuddy.ui

import com.intellij.dvcs.repo.VcsRepositoryManager
import com.intellij.dvcs.repo.VcsRepositoryMappingListener
import com.intellij.openapi.Disposable
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.service
import com.intellij.ide.util.PropertiesComponent
import com.intellij.openapi.diagnostic.logger
import com.intellij.openapi.progress.ProcessCanceledException
import com.intellij.openapi.progress.ProgressIndicator
import com.intellij.openapi.progress.Task
import com.intellij.openapi.project.Project
import com.intellij.openapi.project.guessProjectDir
import com.intellij.openapi.roots.ModuleRootEvent
import com.intellij.openapi.roots.ModuleRootListener
import com.intellij.openapi.roots.ProjectRootManager
import com.intellij.openapi.roots.ProjectFileIndex
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.util.Disposer
import com.intellij.openapi.vcs.changes.ChangeListManager
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.openapi.vfs.VirtualFileManager
import com.intellij.openapi.vfs.newvfs.BulkFileListener
import com.intellij.openapi.vfs.newvfs.events.VFileEvent
import com.intellij.openapi.vfs.newvfs.events.VFilePropertyChangeEvent
import com.intellij.util.concurrency.AppExecutorUtil
import git4idea.repo.GitRepository
import git4idea.repo.GitRepositoryChangeListener
import git4idea.repo.GitRepositoryManager
import io.github.ravivarmachaluvadi.reviewbuddy.changes.ChangeMap
import io.github.ravivarmachaluvadi.reviewbuddy.diff.BranchDiffService
import io.github.ravivarmachaluvadi.reviewbuddy.diff.CompareScope
import io.github.ravivarmachaluvadi.reviewbuddy.diff.FreshFiles
import io.github.ravivarmachaluvadi.reviewbuddy.diff.GitHead
import io.github.ravivarmachaluvadi.reviewbuddy.graph.Flow
import io.github.ravivarmachaluvadi.reviewbuddy.graph.FlowCode
import io.github.ravivarmachaluvadi.reviewbuddy.graph.FlowMap
import io.github.ravivarmachaluvadi.reviewbuddy.hints.CallerCount
import io.github.ravivarmachaluvadi.reviewbuddy.hints.Hint
import io.github.ravivarmachaluvadi.reviewbuddy.review.ReviewTicks
import io.github.ravivarmachaluvadi.reviewbuddy.settings.CompareSettings
import io.github.ravivarmachaluvadi.reviewbuddy.testing.TestMap
import io.github.ravivarmachaluvadi.reviewbuddy.tour.TourFileAtHead
import java.nio.file.Path
import org.jetbrains.annotations.TestOnly
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit

/** What the tabs show; a refresh moves through these. */
sealed interface ReviewSnapshot {

    /** Nothing to compare, or it failed: a title and what to do about it. */
    data class Message(val title: String, val detail: String) : ReviewSnapshot

    data object Comparing : ReviewSnapshot

    /**
     * The branch's changes. [flows] is null while they are still being found (that waits for indexing); [flowError] says
     * why there are none when finding them failed. [hints] is null while the risk hints are being found, or when finding
     * them failed ([hintError] then says why). [callers] counts the callers of each changed main-code method, by member key,
     * for the gutter markers: null until they are counted (after the flows), or when counting failed ([callerError]).
     * [tests] says which tests reach the changed methods, and what to try (phase 7a): null until they are found (last), or
     * when finding them failed ([testsError]).
     * [editedSince]: only while what isn't committed is shown (phase 7b): files were edited after they were compared.
     * [importing]: Gradle or Maven is importing the project, so flows may be missing (phase 6a).
     */
    data class Ready(
        val root: Path,
        val map: ChangeMap,
        val flows: FlowMap?,
        val flowError: String? = null,
        val hints: List<Hint>? = null,
        val hintError: String? = null,
        val tour: TourFileAtHead? = null,
        val callers: Map<String, CallerCount?>? = null,
        val callerError: String? = null,
        val importing: Boolean = false,
        val tests: TestMap? = null,
        val testsError: String? = null,
        val editedSince: Boolean = false,
    ) : ReviewSnapshot
}

/**
 * Why a comparison was asked for; idea.log names it on each comparison. A [forced] request always compares again; the
 * others are skipped when the repository and HEAD are what the latest comparison is already of.
 */
internal enum class CompareReason(val text: String, val forced: Boolean = false) {
    START("start"),
    REFRESH("Refresh pressed", forced = true),
    INTELLIJ_SAW_CHANGE("the repository changed, noticed by IntelliJ"),
    HEAD_CHECK_SAW_CHANGE("HEAD moved, noticed by Review Buddy's HEAD check"),
    REPOSITORIES_CHANGED("IntelliJ's list of git repositories changed"),
    PROJECT_CHANGED("the project's modules or libraries changed since the comparison started", forced = true),
    COMPARE_WITH_CHANGED("\"Compare with\" changed", forced = true),
    REPOSITORY_PICKED("another repository picked", forced = true),
}

/** Which git root to compare when the project has several (phase 4g-2), and what the Repository picker calls each. */
internal object RepositoryChoice {

    /** The picked one while it is still a root of the project, else the one at the project folder, else the first. */
    fun pick(roots: List<Path>, projectDir: Path?, picked: Path?): Path? =
        roots.firstOrNull { same(it, picked) } ?: roots.firstOrNull { same(it, projectDir) } ?: roots.firstOrNull()

    /** Its folder under the project ("billing", "libs/common"), or its own folder name when it is the project or outside it. */
    fun name(root: Path, projectDir: Path?): String {
        val folder = root.fileName?.toString() ?: root.toString()
        if (projectDir == null || same(root, projectDir)) return folder
        val absolute = root.toAbsolutePath().normalize()
        val project = projectDir.toAbsolutePath().normalize()
        if (!absolute.startsWith(project)) return folder
        return project.relativize(absolute).joinToString("/")
    }

    private fun same(a: Path, b: Path?): Boolean = b != null && a.toAbsolutePath().normalize() == b.toAbsolutePath().normalize()
}

/** What a comparison is of: the repository folder (null: the project has none) and where its HEAD was. */
internal data class HeadKey(val root: Path?, val head: GitHead.State?) {

    fun describe(): String = when {
        root == null -> "no git repository"
        head == null -> "$root (HEAD unknown)"
        head.commit == null -> "${head.branch} (no commits yet)"
        else -> "${head.branch ?: "detached HEAD"} at ${head.commit.take(7)}"
    }
}

/**
 * Compares the checked-out branch with its base once for all the tabs and the editor's gutter markers (one per project,
 * so the two never disagree): first the change map (quick, the Overview shows it
 * straight away), then the risk hints, then the flows (slower: they search the indexes, so they wait until IntelliJ has
 * finished indexing). The steps are in [ReviewSteps]. The first comparison starts when the tool window opens or the gutter
 * markers first look ([ensureStarted]), whichever comes first.
 *
 * After that it compares again (phase 4g-1):
 * - when HEAD moves (commit, checkout, reset), noticed by IntelliJ's git integration or by Review Buddy's own check of
 *   `.git` every 2 s ([GitHead]), whichever comes first. IntelliJ only hears of a change in `.git` through file-system
 *   events, and a commit or checkout made in a terminal while the IDE kept focus was sometimes missed for minutes;
 * - when IntelliJ's list of git repositories changes;
 * - when the project's modules or libraries changed after a comparison started, once those changes have been quiet for
 *   2 s: flows found while Maven was still importing missed every call across modules;
 *   While an import runs ([ProjectImports], phase 6a) each [ReviewSnapshot.Ready] says so, and goes on saying so until this
 *   comparison after it;
 * - when "Compare with" changes, or another repository is picked in a project with several (phase 4g-2);
 * - when Refresh is pressed.
 *
 * Every request goes through [request]: one that finds the repository and HEAD the latest comparison is already of is
 * skipped (unless forced), so the three requests IntelliJ and the tool window make at start give one comparison. A newer
 * comparison cancels the older one, even one whose task hasn't begun yet.
 *
 * Before the first comparison, after HEAD moved, or on Refresh, it makes IntelliJ read the changed files again
 * ([readAgain], phase 4g-4): IntelliJ may not have heard of a change made outside the IDE, and its index would still
 * describe the old files.
 */
@Service(Service.Level.PROJECT)
class BranchReviewModel(private val project: Project) : Disposable {

    /** What the tabs show now. Set on the UI thread, read from any. */
    @Volatile
    var snapshot: ReviewSnapshot = ReviewSnapshot.Comparing
        private set

    /**
     * The changes the editor marks: the latest [ReviewSnapshot.Ready]. Kept while a new comparison runs, so the markers
     * don't blink off and on after every commit; gone when there is nothing to compare.
     */
    @Volatile
    var lastReady: ReviewSnapshot.Ready? = null
        private set

    @Volatile
    private var started = false

    /** The Reviewed ticks, shared by the Flows tab and the Tour. Tracks each new set of flows' changes. */
    val ticks = ReviewTicks(project, this)

    /** The flows [ticks] tracks: the same flows sent again with the hints or the callers aren't tracked again. */
    private var trackedFlows: FlowMap? = null

    /** The flow last picked in the Flows tab: the Diagram tab shows it. Set on the UI thread. */
    var selectedFlow: Flow? = null
        set(value) {
            if (field == value) return
            field = value
            viewListeners.forEach { it() }
        }

    /** "Show simple calls" (getters, setters, builder steps…), shared by the Flows and Diagram tabs, remembered per project. */
    var showSimpleCalls: Boolean
        get() = PropertiesComponent.getInstance(project).getBoolean(SHOW_SIMPLE_CALLS, false)
        set(value) {
            if (value == showSimpleCalls) return
            PropertiesComponent.getInstance(project).setValue(SHOW_SIMPLE_CALLS, value, false)
            viewListeners.forEach { it() }
        }

    /** "Show conditions" on the flowcharts' arrows (phase 7d), shared by the Diagram and Flow from here tabs, remembered per project. */
    var showConditions: Boolean
        get() = PropertiesComponent.getInstance(project).getBoolean(SHOW_CONDITIONS, true)
        set(value) {
            if (value == showConditions) return
            PropertiesComponent.getInstance(project).setValue(SHOW_CONDITIONS, value, true)
            viewListeners.forEach { it() }
        }

    private val listeners = CopyOnWriteArrayList<(ReviewSnapshot) -> Unit>()
    private val viewListeners = CopyOnWriteArrayList<() -> Unit>()

    /** UI thread: bumped by each comparison and each [showForTests]; a result from an older one is dropped. */
    private var generation = 0

    /** The latest comparison, running or done. Set on the UI thread; [dispose] may cancel it from anywhere. */
    @Volatile
    private var current: Run? = null

    /** What the latest comparison is of (null before the first). Written on the UI thread, read by the HEAD check. */
    @Volatile
    private var comparedKey: HeadKey? = null
    private var comparedReason: CompareReason? = null
    private var comparedAt = 0L

    /** The HEAD the check last asked about, so it doesn't ask again every 2 s while the UI thread is busy (a dialog). */
    @Volatile
    private var askedByCheck: HeadKey? = null

    /**
     * The repository and commit IntelliJ's copy of the files was last brought up to date at (phase 4g-4): the first
     * comparison's, then each one's after [readAgain]. Null before the first comparison.
     */
    @Volatile
    private var freshAt: HeadKey? = null

    /** UI thread: the branch a single commit was picked on. Another one checked out is shown whole, not by that commit. */
    private var commitPickedOn: String? = null

    /** Counts the files edited, new or deleted on disk while what isn't committed is shown ([fileEdited]). */
    @Volatile
    private var edits = 0

    /** [edits] when the latest comparison read the files; -1 while what is compared isn't the files on disk. */
    @Volatile
    private var editsRead = -1

    /** What [readAgain] read, for tests: "3 files: a, b, c" or "the whole repository". */
    private val rereads = CopyOnWriteArrayList<String>()

    /** The project's module-and-library change counter when the latest comparison started; null when none started. */
    @Volatile
    private var comparisonStamp: Long? = null

    /** One request at a time, in order, reads the repository and HEAD before the UI thread decides. */
    private val requests = AppExecutorUtil.createBoundedApplicationPoolExecutor("Review Buddy comparison requests", 1)
    private val timers = Any()
    private var headCheck: ScheduledFuture<*>? = null
    private var quietTimer: ScheduledFuture<*>? = null
    private val imports = project.service<ProjectImports>()

    /** UI thread: what [ReviewSnapshot.Ready.importing] says. Goes off some time after the import ([whenQuiet]). */
    private var importing = imports.running

    @Volatile
    private var disposed = false

    private val settings get() = CompareSettings.getInstance(project)

    // Replaced by configureForTests
    private var rootsSource: () -> List<Path> = { GitRepositoryManager.getInstance(project).repositories.map { it.root.toNioPath() } }
    private var projectDirSource: () -> Path? = { project.guessProjectDir()?.toNioPath() }
    private var stepsRunner: (Path, ProgressIndicator, (ReviewSnapshot) -> Unit) -> Unit =
        { root, indicator, publish -> ReviewSteps(project).run(root, indicator, publish) }
    private var rootsStamp: () -> Long = { ProjectRootManager.getInstance(project).modificationCount }
    private var quietMillis = QUIET_MILLIS

    /** Set by [showForTests]: nothing replaces the snapshot a test showed. */
    @Volatile
    private var frozen = false

    @Volatile
    private var decisions = 0

    init {
        val connection = project.messageBus.connect(this)
        connection.subscribe(GitRepository.GIT_REPO_CHANGE, GitRepositoryChangeListener { repositoryChanged() })
        connection.subscribe(VcsRepositoryManager.VCS_REPOSITORY_MAPPING_UPDATED, VcsRepositoryMappingListener { repositoriesMapped() })
        connection.subscribe(ModuleRootListener.TOPIC, object : ModuleRootListener {
            override fun rootsChanged(event: ModuleRootEvent) = this@BranchReviewModel.rootsChanged()
        })
        connection.subscribe(VirtualFileManager.VFS_CHANGES, object : BulkFileListener {
            override fun after(events: List<VFileEvent>) {
                if (editsRead >= 0 && events.any(::isEdit)) fileEdited()
            }
        })
        imports.addListener(this) { if (imports.running) laterNoteImport() else checkWhenQuiet() }
    }

    /** Calls [listener] on the UI thread with the current snapshot now and with each new one, until [parent] is disposed. */
    fun addListener(parent: Disposable, listener: (ReviewSnapshot) -> Unit) {
        addLaterListener(parent, listener)
        listener(snapshot)
    }

    /** Calls [listener] on the UI thread with each new snapshot (not the current one), until [parent] is disposed. */
    fun addLaterListener(parent: Disposable, listener: (ReviewSnapshot) -> Unit) {
        listeners += listener
        Disposer.register(parent) { listeners -= listener }
    }

    /** Calls [listener] on the UI thread when [selectedFlow], [showSimpleCalls] or [showConditions] changes, until [parent] is disposed. */
    fun addViewListener(parent: Disposable, listener: () -> Unit) {
        viewListeners += listener
        Disposer.register(parent) { viewListeners -= listener }
    }

    override fun dispose() {
        disposed = true
        synchronized(timers) {
            headCheck?.cancel(false)
            quietTimer?.cancel(false)
        }
        current?.cancel()
    }

    /** Starts the first comparison, unless one already ran or is running. Safe to call from any thread, and cheap. */
    fun ensureStarted() {
        if (started) return
        request(CompareReason.START)
    }

    /** Compares again in the background (the Refresh button). Safe to call from any thread. */
    fun refresh() = request(CompareReason.REFRESH)

    /**
     * "Compare with" for the repository at [root]: a branch name such as `origin/master`, or null for Automatic. Saved for
     * that repository, then compared again (HEAD didn't move, so this request is never skipped): the whole branch.
     */
    fun compareWith(root: Path, name: String?) {
        settings.setScope(root, CompareScope.Branch)
        settings.setCompareWith(root, name)
        request(CompareReason.COMPARE_WITH_CHANGED)
    }

    /** Shows only what isn't committed, or one commit, of the repository at [root], or the whole branch again (phase 7b). */
    fun show(root: Path, scope: CompareScope) {
        settings.setScope(root, scope)
        commitPickedOn = comparedKey?.head?.branch
        request(CompareReason.COMPARE_WITH_CHANGED)
    }

    /** The Repository picker: compares the git root at [root] from now on, also after a restart. */
    fun chooseRepository(root: Path) {
        settings.repository = root
        request(CompareReason.REPOSITORY_PICKED)
    }

    /**
     * The git root the latest comparison is of; null before the first, or when the project has none. Known also when that
     * comparison ended in a message ("No branch develop found"), so "Compare with" can still be changed.
     */
    val comparedRoot: Path? get() = comparedKey?.root

    /** The project's git roots, as IntelliJ knows them; the Repository picker shows when there are 2 or more. */
    fun repositories(): List<Path> = rootsSource()

    /** What the Repository picker calls [root]. */
    fun repositoryName(root: Path): String = RepositoryChoice.name(root, projectDirSource())

    /** IntelliJ re-read a git repository: a commit, checkout, fetch… Only a moved HEAD gives a new comparison. */
    internal fun repositoryChanged() = request(CompareReason.INTELLIJ_SAW_CHANGE)

    /** IntelliJ's list of git repositories changed (they are found some time after the project opens). */
    internal fun repositoriesMapped() = request(CompareReason.REPOSITORIES_CHANGED)

    /**
     * The project's modules or libraries changed (a Maven or Gradle import, an edited dependency). Once they have been
     * quiet for [quietMillis], compares again if they changed after the latest comparison started.
     */
    internal fun rootsChanged() {
        if (started) checkWhenQuiet()
    }

    private fun checkWhenQuiet() {
        synchronized(timers) {
            if (disposed) return
            quietTimer?.cancel(false)
            quietTimer = AppExecutorUtil.getAppScheduledExecutorService().schedule({ whenQuiet() }, quietMillis, TimeUnit.MILLISECONDS)
        }
    }

    private fun whenQuiet() {
        val stamp = comparisonStamp
        val changed = stamp != null && rootsStamp() != stamp
        // First, so that the new comparison is without the import note; until it begins the old one keeps it
        laterNoteImport(compareNext = changed)
        if (changed) request(CompareReason.PROJECT_CHANGED)
    }

    /** Puts the import note on what is shown, or takes it off, unless a new comparison comes [compareNext]. */
    private fun laterNoteImport(compareNext: Boolean = false) = ApplicationManager.getApplication().invokeLater({
        importing = imports.running
        val shown = snapshot
        if (!frozen && !compareNext && shown is ReviewSnapshot.Ready && shown.importing != importing) publish(generation, shown.copy(importing = importing))
    }, project.disposed)

    /** A file of the repository compared, but not git's own, IntelliJ's settings, or what a build writes. */
    private fun isEdit(event: VFileEvent): Boolean {
        val root = comparedKey?.root ?: return false
        if (event is VFilePropertyChangeEvent && event.propertyName != VirtualFile.PROP_NAME) return false
        val path = FlowCode.inRepository(root, event.path) ?: return false
        if (path.startsWith(".git/") || path.startsWith(".idea/")) return false
        val file = event.file?.takeIf { it.isValid } ?: return true
        return !file.isDirectory && !ProjectFileIndex.getInstance(project).isExcluded(file) && !ChangeListManager.getInstance(project).isIgnoredFile(file)
    }

    /** Says on the tabs that the comparison is behind the files, instead of comparing again at every save. */
    private fun fileEdited() {
        edits++
        ApplicationManager.getApplication().invokeLater({
            val shown = snapshot
            if (!frozen && shown is ReviewSnapshot.Ready && !shown.editedSince && editedSince()) publish(generation, shown.copy(editedSince = true))
        }, project.disposed)
    }

    private fun editedSince(): Boolean = editsRead >= 0 && edits != editsRead

    /**
     * Reads the repository and HEAD off the UI thread, then decides on the UI thread. Requests from IntelliJ's events and
     * the HEAD check count only once something asked for the first comparison.
     */
    private fun request(reason: CompareReason) {
        if (disposed) return
        if (!started && reason != CompareReason.START && reason != CompareReason.REFRESH) return
        started = true
        requests.execute {
            if (disposed || project.isDisposed) return@execute
            val key = currentKey()
            ApplicationManager.getApplication().invokeLater({ decide(reason, key) }, project.disposed)
        }
    }

    private fun currentKey(): HeadKey {
        val root = RepositoryChoice.pick(rootsSource(), projectDirSource(), settings.repository) ?: return HeadKey(null, null)
        // Review Buddy's own read first: IntelliJ's view can be the stale one
        return HeadKey(root, GitHead.read(root) ?: intellijHead(root))
    }

    private fun intellijHead(root: Path): GitHead.State? {
        val repo = GitRepositoryManager.getInstance(project).repositories.firstOrNull { it.root.toNioPath() == root } ?: return null
        return GitHead.State(repo.currentBranchName, repo.currentRevision)
    }

    /** UI thread. */
    private fun decide(reason: CompareReason, key: HeadKey) {
        decisions++
        if (frozen || disposed) return
        if (!reason.forced && key == comparedKey) {
            logSecondNotice(reason, key)
            return
        }
        current?.cancel()
        current = null
        val myGeneration = ++generation
        comparedKey = key
        comparedReason = reason
        comparedAt = System.currentTimeMillis()
        val root = key.root
        if (root == null) {
            comparisonStamp = null
            publish(myGeneration, ReviewSnapshot.Message("This project is not a git repository", ReviewBuddyToolWindowFactory.emptyStateText()))
            return
        }
        LOG.info("Review Buddy: comparing ${key.describe()} (${reason.text})")
        startHeadCheck()
        if (settings.scope(root) is CompareScope.Commit && key.head?.branch != commitPickedOn) settings.setScope(root, CompareScope.Branch)
        val uncommitted = settings.scope(root) == CompareScope.Uncommitted
        editsRead = -1
        // What is typed but not saved isn't committed either, and git and the comparison read the files on disk
        if (uncommitted) FileDocumentManager.getInstance().saveAllDocuments()
        publish(myGeneration, ReviewSnapshot.Comparing)

        val run = Run()
        current = run
        object : Task.Backgroundable(project, "Review Buddy: comparing the branch with its base", true) {
            override fun run(indicator: ProgressIndicator) {
                run.indicator = indicator
                // A newer request came before this task began
                if (run.cancelled) return
                indicator.text = "Review Buddy: reading the changed files again"
                readAgain(reason, key, uncommitted)
                if (run.cancelled) return
                if (uncommitted) editsRead = edits
                comparisonStamp = rootsStamp()
                stepsRunner(root, indicator) { next ->
                    // A newer comparison replaced this one: stop at this step instead of finishing work nobody sees
                    if (run.cancelled) throw ProcessCanceledException()
                    later(myGeneration, next)
                }
            }

            override fun onThrowable(error: Throwable) {
                LOG.warn("Review Buddy: comparing the branch failed", error)
                publish(myGeneration, ReviewSnapshot.Message("Review Buddy couldn't read the branch", error.message.orEmpty()))
            }
        }.queue()
    }

    /**
     * Before a comparison, in its task (phase 4g-4): makes IntelliJ read again the files that changed on disk since its
     * copy was last brought up to date, so the hints, flows and callers don't read the old versions. In 4h-1's `runIde` a
     * checkout from a terminal rewrote 383 files, IntelliJ's file watcher reported none of them, and the comparison the HEAD
     * check started read IntelliJ's old copies ("PSI and index do not match", 0 flows) until Ctrl+Alt+Y.
     * - HEAD moved since then: the files git says differ between the two commits (a checkout rewrites exactly those);
     * - Refresh: the whole repository, as Ctrl+Alt+Y does;
     * - what isn't committed is compared (phase 7b): the whole repository too, git can't say which files a program wrote;
     * - the first comparison of a repository: the whole repository too. IntelliJ checks the files itself when it opens a
     *   project, but not in folders it hasn't loaded yet ([FreshFiles.repository]): in 7p's test IDE it twice missed a branch
     *   switched while it was closed, and every changed method was "not found in the project" until Refresh.
     * [freshAt] moves only once IntelliJ has read them, so a comparison cut short before that leaves them for the next.
     */
    private fun readAgain(reason: CompareReason, key: HeadKey, uncommitted: Boolean) {
        val root = key.root ?: return
        val from = freshAt
        val fromCommit = from?.head?.commit
        val toCommit = key.head?.commit
        val started = System.nanoTime()
        val what = try {
            when {
                reason == CompareReason.REFRESH || uncommitted || from == null || from.root != root -> readAll(root)
                fromCommit == null || toCommit == null || fromCommit == toCommit -> null
                else -> {
                    val paths = project.service<BranchDiffService>().filesChangedBetween(root, fromCommit, toCommit)
                    if (paths == null) {
                        readAll(root)
                    } else {
                        FreshFiles.reread(project, root, paths)
                        "${paths.size} files: ${paths.joinToString(", ")}"
                    }
                }
            }
        } catch (e: ProcessCanceledException) {
            throw e
        } catch (e: Exception) {
            // Compare anyway: the steps try once more if they find the index stale; the next comparison reads from [from]
            LOG.warn("Review Buddy: reading the changed files again failed", e)
            return
        }
        if (what != null) {
            if (ApplicationManager.getApplication().isUnitTestMode) rereads += what
            val millis = (System.nanoTime() - started) / 1_000_000
            val read = if (what.startsWith("the whole")) what else "${what.substringBefore(':')} changed between ${fromCommit?.take(7)} and ${toCommit?.take(7)}"
            LOG.info("Review Buddy: read $read again in $millis ms (${reason.text})")
        }
        freshAt = key
    }

    private fun readAll(root: Path): String {
        FreshFiles.repository(project, root)
        return "the whole repository"
    }

    /**
     * A moved HEAD noticed a second time, by the other of IntelliJ and the HEAD check: logged with how much later, which
     * shows how often and by how much IntelliJ lags behind a change made outside the IDE.
     */
    private fun logSecondNotice(reason: CompareReason, key: HeadKey) {
        val moves = setOf(CompareReason.INTELLIJ_SAW_CHANGE, CompareReason.HEAD_CHECK_SAW_CHANGE)
        if (reason in moves && comparedReason in moves && reason != comparedReason) {
            LOG.info("Review Buddy: ${reason.text} too, ${System.currentTimeMillis() - comparedAt} ms later (${key.describe()})")
        }
    }

    private fun startHeadCheck() {
        synchronized(timers) {
            if (headCheck != null || disposed) return
            headCheck = AppExecutorUtil.getAppScheduledExecutorService()
                .scheduleWithFixedDelay({ checkHead() }, HEAD_CHECK_MILLIS, HEAD_CHECK_MILLIS, TimeUnit.MILLISECONDS)
        }
    }

    /** Every 2 s: a few small file reads, no git process. */
    private fun checkHead() {
        try {
            val compared = comparedKey ?: return
            val root = compared.root ?: return
            // Unknown (a reftable repository): only IntelliJ's events can tell
            val now = HeadKey(root, GitHead.read(root) ?: return)
            if (now == compared || now == askedByCheck) return
            askedByCheck = now
            request(CompareReason.HEAD_CHECK_SAW_CHANGE)
        } catch (e: Exception) {
            // An exception would stop the schedule for good
            LOG.debug("Review Buddy: the HEAD check failed", e)
        }
    }

    private fun later(forGeneration: Int, next: ReviewSnapshot) {
        ApplicationManager.getApplication().invokeLater({
            publish(forGeneration, if (next is ReviewSnapshot.Ready) next.copy(importing = importing, editedSince = editedSince()) else next)
        }, project.disposed)
    }

    /** On the UI thread. A result from an older refresh is dropped. */
    private fun publish(forGeneration: Int, next: ReviewSnapshot) {
        if (forGeneration != generation) return
        snapshot = next
        when (next) {
            is ReviewSnapshot.Ready -> {
                lastReady = next
                val flows = next.flows
                if (flows != null && flows !== trackedFlows) {
                    trackedFlows = flows
                    ticks.track(next.map.diff.tickName, ReviewTicks.items(next.root, next.map, flows))
                }
            }
            is ReviewSnapshot.Message -> {
                lastReady = null
                trackedFlows = null
                ticks.clear()
            }
            ReviewSnapshot.Comparing -> Unit
        }
        listeners.forEach { it(next) }
    }

    /** One comparison. Cancelling works before its task has begun, too: the task then returns at once. */
    private class Run {
        @Volatile
        var indicator: ProgressIndicator? = null

        @Volatile
        var cancelled = false

        fun cancel() {
            cancelled = true
            indicator?.cancel()
        }
    }

    /** Shows [next] as if a refresh had produced it, and stops any refresh from replacing it. On the UI thread. */
    @TestOnly
    fun showForTests(next: ReviewSnapshot) {
        started = true
        frozen = true
        current?.cancel()
        publish(++generation, next)
    }

    @TestOnly
    internal fun configureForTests(
        roots: () -> List<Path>,
        projectDir: Path?,
        steps: (Path, ProgressIndicator, (ReviewSnapshot) -> Unit) -> Unit,
        rootsStamp: () -> Long,
        quietMillis: Long,
    ) {
        rootsSource = roots
        projectDirSource = { projectDir }
        stepsRunner = steps
        this.rootsStamp = rootsStamp
        this.quietMillis = quietMillis
    }

    /** What each comparison made IntelliJ read again, oldest first ([readAgain]). */
    @get:TestOnly
    internal val rereadsForTests: List<String> get() = rereads.toList()

    /** How many requests have reached the UI thread and been decided (compared, or skipped). */
    @get:TestOnly
    internal val decisionsForTests: Int get() = decisions

    private companion object {
        val LOG = logger<BranchReviewModel>()

        /** Kept from phase 3a-1, when only the Flows tab had the toggle, so the saved choice carries over. */
        const val SHOW_SIMPLE_CALLS = "reviewbuddy.flows.showSimpleCalls"

        const val SHOW_CONDITIONS = "reviewbuddy.diagram.showConditions"

        /** How often Review Buddy reads HEAD from `.git` itself. */
        const val HEAD_CHECK_MILLIS = 2_000L

        /** How long the project's modules and libraries must stay unchanged before comparing again. */
        const val QUIET_MILLIS = 2_000L
    }
}
