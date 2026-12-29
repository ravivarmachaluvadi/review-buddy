package io.github.ravivarmachaluvadi.reviewbuddy.diff

import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.ModalityState
import com.intellij.openapi.application.runReadAction
import com.intellij.openapi.file.exclude.OverrideFileTypeManager
import com.intellij.openapi.fileTypes.PlainTextFileType
import com.intellij.openapi.progress.ProgressManager
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.openapi.vfs.VfsUtil
import com.intellij.openapi.vfs.VfsUtilCore
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.openapi.vfs.VirtualFileManager
import com.intellij.openapi.vfs.VirtualFileWithId
import com.intellij.openapi.vfs.local.FileWatcherNotificationSink
import com.intellij.openapi.vfs.local.PluggableFileWatcher
import com.intellij.openapi.vfs.newvfs.BulkFileListener
import com.intellij.openapi.vfs.newvfs.ManagingFS
import com.intellij.openapi.vfs.newvfs.NewVirtualFile
import com.intellij.openapi.vfs.newvfs.RefreshQueueImpl
import com.intellij.openapi.vfs.newvfs.events.VFileContentChangeEvent
import com.intellij.openapi.vfs.newvfs.events.VFileCreateEvent
import com.intellij.openapi.vfs.newvfs.events.VFileDeleteEvent
import com.intellij.openapi.vfs.newvfs.events.VFileEvent
import com.intellij.openapi.vfs.newvfs.persistent.PersistentFS
import com.intellij.psi.JavaPsiFacade
import com.intellij.psi.PsiManager
import com.intellij.psi.search.GlobalSearchScope
import com.intellij.testFramework.IndexingTestUtil
import com.intellij.testFramework.PsiTestUtil
import com.intellij.testFramework.fixtures.LightJavaCodeInsightFixtureTestCase
import com.intellij.testFramework.runInEdtAndWait
import com.intellij.util.concurrency.AppExecutorUtil
import com.intellij.util.indexing.FileBasedIndex
import com.intellij.util.indexing.FileBasedIndexImpl
import io.github.ravivarmachaluvadi.reviewbuddy.GitFolder
import io.github.ravivarmachaluvadi.reviewbuddy.graph.FlowText
import io.github.ravivarmachaluvadi.reviewbuddy.graph.SpringStubs
import io.github.ravivarmachaluvadi.reviewbuddy.psi.JavaMembers
import io.github.ravivarmachaluvadi.reviewbuddy.psi.readPsiInSmartMode
import io.github.ravivarmachaluvadi.reviewbuddy.ui.ReviewSnapshot
import io.github.ravivarmachaluvadi.reviewbuddy.ui.ReviewSteps
import java.io.File
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Phase 7p's test IDE: a branch switched while it was closed. Right after a start IntelliJ holds few folders in memory, and
 * it may have files on its list that it never indexed; both kept changed files out of the first comparison.
 */
class FreshFilesTest : LightJavaCodeInsightFixtureTestCase() {

    override fun getProjectDescriptor() = SpringStubs.projectDescriptor
    override fun runInDispatchThread() = false

    private val repo by lazy { GitFolder() }
    private var source: VirtualFile? = null

    override fun tearDown() {
        try {
            runInEdtAndWait { source?.let { PsiTestUtil.removeContentEntry(module, it) } }
            repo.delete()
        } finally {
            super.tearDown()
        }
    }

    private fun known(path: String) = LocalFileSystem.getInstance().refreshAndFindFileByIoFile(File(repo.dir, path))!!

    /** The folder's list is stored but its files aren't in memory, as after a start; then one goes and one comes. */
    fun testAFolderIntelliJHasntLoadedIsReadToo() {
        repo.write("a/b/c/Old.java", "class Old { }")
        repo.write("a/b/c/Same.java", "class Same { }")
        val folder = known("a/b/c") as NewVirtualFile
        assertEquals(listOf("Old.java", "Same.java"), runReadAction { PersistentFS.getInstance().list(folder) }.sorted())
        assertEquals("not in memory yet", 0, folder.cachedChildren.size)
        File(repo.dir, "a/b/c/Old.java").delete()
        repo.write("a/b/c/New.java", "class New { }")

        val events = ArrayList<String>()
        project.messageBus.connect(testRootDisposable).subscribe(VirtualFileManager.VFS_CHANGES, object : BulkFileListener {
            override fun after(all: List<VFileEvent>) {
                for (e in all) if (e is VFileCreateEvent) events += "new ${e.childName}" else if (e is VFileDeleteEvent) events += "gone ${e.file.name}"
            }
        })
        FreshFiles.repository(project, repo.root)
        assertEquals(listOf("gone Old.java", "new New.java"), events.sorted())
    }

    /**
     * IntelliJ's file watcher as it was in phase 4g: it runs, but reports nothing of what is done in a terminal. A refresh looks
     * only at files marked as possibly changed then; without a watcher, as in other tests, it looks at everything it is given.
     */
    private fun aWatcherThatReportsNothing() = PluggableFileWatcher.EP_NAME.point.registerExtension(object : PluggableFileWatcher() {
        override fun initialize(managingFS: ManagingFS, notificationSink: FileWatcherNotificationSink) = Unit
        override fun dispose() = Unit
        override fun isOperational() = true
        override fun isSettingRoots() = false
        override fun setWatchRoots(recursive: List<String>, flat: List<String>, shuttingDown: Boolean) = Unit
        override fun startup() = Unit
        override fun shutdown() = Unit
    }, testRootDisposable)

    /** The files whose new text IntelliJ has taken over since. */
    private fun applied() = CopyOnWriteArrayList<String>().also { names ->
        project.messageBus.connect(testRootDisposable).subscribe(VirtualFileManager.VFS_CHANGES, object : BulkFileListener {
            override fun after(all: List<VFileEvent>) {
                for (e in all) if (e is VFileContentChangeEvent) names += e.file.name
            }
        })
    }

    fun testChangesTheWatcherDoesntReportAreFound() {
        repo.write("src/A.java", "class A { }")
        repo.write("src/B.java", "class B { }")
        known("src/A.java")
        known("src/B.java")
        aWatcherThatReportsNothing()
        val applied = applied()
        repo.write("src/A.java", "class Changed { }")
        FreshFiles.reread(project, repo.root, listOf("src/A.java"))
        assertEquals(listOf("A.java"), applied.toList())
        repo.write("src/B.java", "class Changed { }")
        FreshFiles.repository(project, repo.root)
        assertEquals(listOf("A.java", "B.java"), applied.toList())
    }

    /**
     * IntelliJ refreshes files by itself, too, for example when its window gets the focus. One that is just running takes along
     * what [FreshFiles] marks, so ours finds nothing left to do; it mustn't come back before that change is applied.
     */
    fun testARefreshOfIntelliJsOwnAtTheSameTime() {
        repo.write("src/A.java", "class A { }")
        val file = known("src/A.java")
        repo.write("src/A.java", "class Changed { }")
        aWatcherThatReportsNothing()
        val applied = applied()

        val held = CountDownLatch(1)
        val goOn = CountDownLatch(1)
        RefreshQueueImpl.setTestListener {
            held.countDown()
            goOn.await(10, TimeUnit.SECONDS)
        }
        val slow = AtomicBoolean(true)
        VirtualFileManager.getInstance().addAsyncFileListener({ if (slow.getAndSet(false)) Thread.sleep(700); null }, testRootDisposable)
        try {
            VfsUtil.markDirtyAndRefresh(true, true, false, known(""))
            assertTrue("IntelliJ's own refresh runs", held.await(10, TimeUnit.SECONDS))
            val ours = CompletableFuture.runAsync({ FreshFiles.repository(project, repo.root) }, AppExecutorUtil.getAppExecutorService())
            Thread.sleep(500) // ours has marked the files and waits for its turn
            goOn.countDown()
            ours.get(10, TimeUnit.SECONDS)
            // Not the text: IntelliJ may fetch that from the disk while its record, which the index goes by, is still the old one
            assertEquals("the change is applied", setOf("A.java"), applied.toSet())
            assertEquals("class Changed { }".length.toLong(), file.length)
        } finally {
            RefreshQueueImpl.setTestListener(null)
            goOn.countDown()
        }
    }

    /** A project of two repositories: the other one's code may call the compared one's. */
    fun testTheProjectsOtherFoldersAreReadToo() {
        repo.write("one/src/A.java", "class A { }")
        repo.write("two/src/B.java", "class B { }")
        val other = known("two/src")
        source = other
        runInEdtAndWait {
            PsiTestUtil.addSourceRoot(module, other)
            IndexingTestUtil.waitUntilIndexesAreReady(project)
        }
        repo.write("two/src/B.java", "class Changed { }")
        FreshFiles.repository(project, repo.root.resolve("one"))
        assertEquals("class Changed { }", VfsUtilCore.loadText(known("two/src/B.java")))
        assertTrue(readPsiInSmartMode(project) { JavaPsiFacade.getInstance(project).findClass("Changed", GlobalSearchScope.projectScope(project)) != null })
    }

    private fun openShop() {
        repo.write("src/shop/Api.java", "package shop;\nimport org.springframework.web.bind.annotation.*;\n@RestController\npublic class Api {\n    private Service service;\n    @PostMapping(\"/orders\") public void create() { service.save(); }\n}\n")
        repo.write("src/shop/Service.java", "package shop;\npublic class Service {\n    void save() { }\n}\n")
        repo.write("src/shop/notes.txt", "nothing to search")
        repo.commit("base")
        repo.git("checkout", "-q", "-b", "feature/x")
        repo.write("src/shop/Service.java", "package shop;\npublic class Service {\n    void save() { int a = 1; }\n}\n")
        repo.commit("save")
        val dir = known("src")
        source = dir
        runInEdtAndWait {
            PsiTestUtil.addSourceRoot(module, dir)
            IndexingTestUtil.waitUntilIndexesAreReady(project)
        }
    }

    private fun knowsApi() = readPsiInSmartMode(project) { JavaPsiFacade.getInstance(project).findClass("shop.Api", GlobalSearchScope.projectScope(project)) != null }

    /** What IntelliJ does with a new file its editor history names: on the list, never indexed. */
    private fun forgetApi() {
        val api = known("src/shop/Api.java") as VirtualFileWithId
        ProgressManager.getInstance().executeNonCancelableSection {
            (FileBasedIndex.getInstance() as FileBasedIndexImpl).removeDataFromIndicesForFile(api.id, api as VirtualFile, "test")
        }
        runInEdtAndWait { PsiManager.getInstance(project).dropPsiCaches() }
        assertFalse("no search finds it", knowsApi())
    }

    /** What IntelliJ does by itself when the UI thread has time: forget its kept "no such class", parse a changed file anew. */
    private fun keepTheUiThreadBusy() = ApplicationManager.getApplication().invokeLater({ Thread.sleep(700) }, ModalityState.any())

    /**
     * IntelliJ takes over the text of a changed file at once, but parses it anew only when its UI thread has time. Until then a
     * search finds the new file and reads the old methods, as Refresh did on Linux.
     */
    fun testAChangedFileIsParsedAnewBeforeTheNextRead() {
        openShop()
        fun change(method: String) = repo.write("src/shop/Service.java", "package shop;\npublic class Service {\n    void $method() { }\n}\n")
        fun methods() = readPsiInSmartMode(project) {
            JavaMembers.methods(JavaPsiFacade.getInstance(project).findClass("shop.Service", GlobalSearchScope.projectScope(project))!!).map { it.name }
        }
        assertEquals(listOf("save"), methods())
        project.messageBus.connect(testRootDisposable).subscribe(VirtualFileManager.VFS_CHANGES, object : BulkFileListener {
            override fun after(all: List<VFileEvent>) {
                if (all.any { it.path.endsWith("Service.java") }) keepTheUiThreadBusy()
            }
        })
        change("store")
        FreshFiles.repository(project, repo.root)
        assertEquals("the whole repository read again", listOf("store"), methods())
        change("keep")
        FreshFiles.reread(project, repo.root, listOf("src/shop/Service.java"))
        assertEquals("one file read again", listOf("keep"), methods())
    }

    /** The controller calls the changed method, but no search finds it: without a word the flow would be missing. */
    fun testAFileThatWasNeverIndexedIsIndexedBeforeTheFlows() {
        openShop()
        forgetApi()
        val shown = ArrayList<ReviewSnapshot>()
        ReviewSteps(project).run(repo.root, null) { shown += it }
        assertEquals(listOf("POST /orders → Service.save"), (shown.last() as ReviewSnapshot.Ready).flows!!.flows.flatMap(FlowText::paths))
    }

    /** Only what is missing is asked for: not what the index has, nor files outside the project's sources, nor one shown as plain text. */
    fun testOnlyFilesThatAreMissingAreIndexedAgain() {
        openShop()
        repo.write("other/Tool.java", "class Tool { }")
        known("other/Tool.java")
        val service = known("src/shop/Service.java")
        runInEdtAndWait { OverrideFileTypeManager.getInstance().addFile(service, PlainTextFileType.INSTANCE) }
        fun missing() = FreshFiles.indexMissing(project, repo.root).map { VfsUtilCore.getRelativePath(it, known("")) }
        assertEquals(emptyList<String>(), missing())
        forgetApi()
        keepTheUiThreadBusy()
        assertEquals(listOf("src/shop/Api.java"), missing())
        assertTrue("found from now on, and IntelliJ's kept \"no such class\" is gone", knowsApi())
        assertEquals(emptyList<String>(), missing())
    }
}
