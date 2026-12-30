package io.github.ravivarmachaluvadi.reviewbuddy.diff

import com.intellij.openapi.components.service
import com.intellij.testFramework.fixtures.LightJavaCodeInsightFixtureTestCase
import io.github.ravivarmachaluvadi.reviewbuddy.GitFolder
import io.github.ravivarmachaluvadi.reviewbuddy.changes.ChangeMapBuilder
import java.io.File

/**
 * What isn't committed yet, and one commit (phase 7b): the files and counts must be git's own for the same range. For
 * uncommitted work git is asked after the comparison, with everything staged, which gives new files their line counts too.
 */
class CompareScopeTest : LightJavaCodeInsightFixtureTestCase() {

    override fun runInDispatchThread() = false

    private val repo by lazy { GitFolder() }
    private val service get() = project.service<BranchDiffService>()

    override fun tearDown() {
        try {
            repo.delete()
        } finally {
            super.tearDown()
        }
    }

    private fun compare(scope: CompareScope) = service.compare(repo.root, null, scope)
    private fun diff(scope: CompareScope) = compare(scope) as BranchDiff
    private fun lines(diff: BranchDiff) = diff.files.map { "${it.status.name[0]} ${it.oldPath?.plus(" -> ").orEmpty()}${it.path} ${if (it.binary) "-\t-" else "${it.insertions}\t${it.deletions}"}" }

    /** The same lines from git itself. */
    private fun gitLines(vararg range: String): List<String> {
        val counts = repo.git("diff", "--numstat", "-M", *range).lines().filter(String::isNotBlank).map { it.split('\t') }
        val names = repo.git("diff", "--name-status", "-M", *range).lines().filter(String::isNotBlank).map { it.split('\t') }
        return names.zip(counts).map { (name, count) -> "${name[0][0]} ${name.drop(1).joinToString(" -> ")} ${count[0]}\t${count[1]}" }.sortedBy { it.substringAfterLast("-> ").removePrefix("A ").removePrefix("M ").removePrefix("D ") }
    }

    private fun java(name: String, body: String) = "package shop;\n\nclass $name {\n$body}\n"

    private fun branch() {
        repo.write("src/shop/A.java", java("A", "    int a() { return 1; }\n"))
        repo.write("src/shop/B.java", java("B", "    int b() { return 1; }\n"))
        repo.write("src/shop/Gone.java", java("Gone", "    int gone() { return 1; }\n"))
        repo.write("src/shop/GoneToo.java", java("GoneToo", "    int goneToo() { return 1; }\n    int second() { return 2; }\n"))
        repo.write("src/shop/Old.java", java("Old", "    int moved() { return 1; }\n    int more() { return 22; }\n"))
        repo.write(".gitignore", "build/\n")
        repo.commit("base")
        repo.git("checkout", "-q", "-b", "feature/x")
        repo.write("src/shop/OnBranch.java", java("OnBranch", "    int committed() { return 1; }\n"))
        repo.commit("Add OnBranch")
    }

    private fun uncommitted() {
        repo.write("src/shop/A.java", java("A", "    int a() { return 2; }\n"))
        repo.git("add", "src/shop/A.java")
        repo.write("src/shop/B.java", java("B", "    int b() { return 2; }\n    int unstaged() { return 3; }\n"))
        repo.write("src/shop/New.java", java("New", "    int brandNew() { return 1; }\n") + "// no line break at the end")
        repo.write("src/shop/new folder/Größe.java", java("Größe", "    int size() { return 1; }\n"))
        repo.write("src/shop/Staged.java", java("Staged", "    int staged() { return 1; }\n"))
        repo.git("add", "src/shop/Staged.java")
        repo.git("rm", "-q", "src/shop/Gone.java")
        File(repo.dir, "src/shop/GoneToo.java").delete()
        repo.git("mv", "src/shop/Old.java", "src/shop/Moved.java")
        repo.write("empty.txt", "")
        File(repo.dir, "logo.png").writeBytes(byteArrayOf(1, 0, 2, 0))
        repo.write("build/Ignored.java", "class Ignored {}\n")
    }

    fun testUncommittedWorkIsWhatGitSaysStagedOrNotNewAndDeletedIncluded() {
        branch()
        uncommitted()
        val diff = diff(CompareScope.Uncommitted)
        val head = repo.git("rev-parse", "HEAD")
        repo.git("add", "-A")
        repo.git("config", "core.quotepath", "false")
        assertEquals(gitLines("--cached", "HEAD").joinToString("\n"), lines(diff).joinToString("\n"))
        assertEquals("what is there to compare isn't nothing", 10, diff.files.size)
        assertEquals("feature/x", diff.branch)
        assertEquals("compared with the last commit", head, diff.mergeBase)
        assertEquals(head, diff.checkedOut)
        assertEquals("the branch's committed work isn't in it", emptyList<String>(), diff.files.map { it.path }.filter { "OnBranch" in it })
    }

    /** Both sides are read: the last commit from git, the other from disk. A committed file with other line ends hasn't changed. */
    fun testTheMethodsOfUncommittedWork() {
        branch()
        uncommitted()
        val map = ChangeMapBuilder.build(project, repo.root, diff(CompareScope.Uncommitted))
        assertEquals(
            listOf(
                "A.a() MODIFIED", "B.b() MODIFIED", "B.unstaged() ADDED", "Gone.gone() DELETED", "GoneToo.goneToo() DELETED", "GoneToo.second() DELETED",
                "Größe.size() ADDED", "New.brandNew() ADDED", "Staged.staged() ADDED",
            ),
            map.files.flatMap { it.members }.filter { it.isMethod }.map { "${it.classFqn.substringAfterLast('.')}.${it.signature} ${it.kind}" }.sorted(),
        )
    }

    /** With Windows line ends on disk and git's own in the commit, a method with a comment over two lines looked changed. */
    fun testWindowsLineEndsOnDiskChangeNothing() {
        repo.git("config", "core.autocrlf", "true")
        val before = java("A", "    int a() {\n        /* one\n           two */\n        return 1;\n    }\n    int b() { return 1; }\n")
        repo.write("A.java", before)
        repo.commit("base")
        repo.write("A.java", before.replace("int b() { return 1; }", "int b() { return 2; }").replace("\n", "\r\n"))
        val map = ChangeMapBuilder.build(project, repo.root, diff(CompareScope.Uncommitted))
        assertEquals(listOf("b() MODIFIED"), map.files.flatMap { it.members }.map { "${it.signature} ${it.kind}" })
        assertEquals(listOf("M A.java 1\t1"), lines(diff(CompareScope.Uncommitted)))
        // The hints compare lines, so both sides must have the same line ends when they are read together
        val (then, now) = service.fileTexts(repo.root, listOf("HEAD" to "A.java", BranchDiff.WORKING_TREE to "A.java"))
        assertEquals(before, then)
        assertEquals(before.replace("int b() { return 1; }", "int b() { return 2; }"), now)
    }

    /** `git rm --cached`: git lists the file as deleted and as new. It is one file, still on disk, and shown once. */
    fun testAFileOnlyTakenOutOfTheIndexIsListedOnce() {
        branch()
        repo.git("rm", "-q", "--cached", "src/shop/A.java")
        repo.write("src/shop/A.java", java("A", "    int a() { return 2; }\n"))
        assertEquals(listOf("M src/shop/A.java"), lines(diff(CompareScope.Uncommitted)).map { it.substringBeforeLast(' ') })
    }

    fun testNothingUncommittedIsNoFileAtAll() {
        branch()
        assertEquals(emptyList<ChangedFile>(), diff(CompareScope.Uncommitted).files)
        assertEquals("the falsifying check: the branch itself does have changes", 1, diff(CompareScope.Branch).files.size)
    }

    /** Uncommitted work needs no base branch to compare with. */
    fun testUncommittedWorkInARepositoryWithoutMaster() {
        repo.git("checkout", "-q", "-b", "trunk")
        repo.write("A.java", "class A {}\n")
        repo.commit("base")
        repo.write("A.java", "class A { int a; }\n")
        assertTrue(compare(CompareScope.Branch) is NoBaseBranch)
        assertEquals(listOf("M A.java 1\t1"), lines(diff(CompareScope.Uncommitted)))
        assertNull(diff(CompareScope.Uncommitted).branchPoint)
    }

    /** Four commits: the middle ones change a file the last one changes again, so their lines aren't those on disk. */
    private fun commits(): List<String> {
        repo.write("src/shop/A.java", java("A", "    int a() { return 1; }\n"))
        repo.write("src/shop/Old.java", java("Old", "    int moved() { return 1; }\n    int more() { return 22; }\n"))
        val base = repo.commit("The very first")
        repo.git("checkout", "-q", "-b", "feature/x")
        repo.write("src/shop/A.java", java("A", "    int a() { return 1; }\n    int second() { return 2; }\n"))
        val second = repo.commit("Add second")
        repo.write("src/shop/A.java", java("A", "    int a() { return 3; }\n    int second() { return 2; }\n"))
        repo.git("mv", "src/shop/Old.java", "src/shop/Renamed.java")
        val third = repo.commit("Change a, rename Old")
        repo.write("src/shop/A.java", java("A", "    int first() { return 0; }\n\n    int a() { return 3; }\n    int second() { return 2; }\n"))
        val last = repo.commit("Add first above")
        return listOf(base, second, third, last)
    }

    fun testEachCommitIsWhatGitSaysAgainstItsParent() {
        val all = commits()
        repo.write("src/shop/A.java", "not committed, and not in any commit\n")
        for (sha in all.drop(1)) {
            val diff = diff(CompareScope.Commit(sha))
            assertEquals(sha, gitLines("$sha^", sha), lines(diff))
            assertEquals(repo.git("rev-parse", "$sha^"), diff.mergeBase)
            assertEquals(sha, diff.head)
            assertEquals("notes and the like are read from the commit checked out", all.last(), diff.checkedOut)
            assertEquals(repo.git("log", "-1", "--format=%s", sha), diff.commit?.subject)
        }
        assertTrue("a renamed file is in it", diff(CompareScope.Commit(all[2])).files.any { it.oldPath == "src/shop/Old.java" })
    }

    /** The lines are those of the commit: `a()` moved down two lines afterwards. */
    fun testTheMethodsAndLinesOfACommitThatIsNotTheNewest() {
        val (_, _, third, _) = commits()
        val map = ChangeMapBuilder.build(project, repo.root, diff(CompareScope.Commit(third)))
        assertEquals(listOf("a() MODIFIED line 3"), map.files.flatMap { it.members }.map { "${it.signature} ${it.kind} line ${it.line}" })
    }

    /**
     * Phase 7k: a file moved and changed in one commit. In another folder only the method whose lines changed is a change.
     * In another package every method has a new full name: each is listed as added, its old name as deleted, and the file's
     * row says where it was. That is more than changed, but nothing is hidden (telling moves apart is a later phase).
     */
    fun testAFileMovedAndChanged() {
        commits()
        fun stock(five: Int) = java("Stock", (1..9).joinToString("") { "    int method$it() { return ${if (it == 5) five else it}; }\n" })
        fun change(from: String, to: String, text: String): Pair<String?, List<String>> {
            repo.git("rm", "-q", from)
            repo.write(to, text)
            val diff = diff(CompareScope.Commit(repo.commit("Move to $to")))
            return diff.files.single().oldPath to ChangeMapBuilder.build(project, repo.root, diff).files.single().members.filter { it.isMethod }.map { "${it.key} ${it.kind}" }
        }
        repo.write("src/shop/Stock.java", stock(5))
        repo.commit("Add Stock")
        assertEquals("src/shop/Stock.java" to listOf("shop.Stock#method5() MODIFIED"), change("src/shop/Stock.java", "store/src/shop/Stock.java", stock(55)))
        val (old, members) = change("store/src/shop/Stock.java", "store/src/shop/store/Stock.java", stock(5).replace("package shop;", "package shop.store;"))
        assertEquals("store/src/shop/Stock.java", old)
        assertEquals((1..9).flatMap { listOf("shop.Stock#method$it() DELETED", "shop.store.Stock#method$it() ADDED") }.sorted(), members.sorted())
    }

    /** The first commit has no parent: everything in it is new. */
    fun testTheFirstCommit() {
        val (first) = commits()
        val diff = diff(CompareScope.Commit(first))
        assertEquals(gitLines(EMPTY_TREE, first), lines(diff))
        assertEquals(2, diff.files.size)
        assertEquals(0, diff.commit?.parents)
        val map = ChangeMapBuilder.build(project, repo.root, diff)
        assertEquals(listOf("a() ADDED", "moved() ADDED", "more() ADDED"), map.files.flatMap { it.members }.filter { it.isMethod }.map { "${it.signature} ${it.kind}" })
    }

    /** A merge commit against its first parent: what the merge brought into the branch. */
    fun testAMergeCommit() {
        commits()
        repo.git("checkout", "-q", "-b", "other", "master")
        repo.write("src/shop/Other.java", java("Other", "    int other() { return 1; }\n"))
        repo.commit("Other work")
        repo.git("checkout", "-q", "feature/x")
        repo.git("merge", "-q", "--no-ff", "-m", "Merge other", "other")
        val merge = repo.git("rev-parse", "HEAD")
        val diff = diff(CompareScope.Commit(merge))
        assertEquals(gitLines("$merge^1", merge), lines(diff))
        assertEquals(listOf("src/shop/Other.java"), diff.files.map { it.path })
        assertEquals(2, diff.commit?.parents)
        assertEquals("offered, marked as a merge; the other branch's own commits aren't", listOf("Merge other", "Add first above", "Change a, rename Old", "Add second"), diff.offered.map { it.subject })
        assertEquals(listOf(2, 1, 1, 1), diff.offered.map { it.parents })
        assertEquals("the header still leaves merges out", listOf("Add first above", "Change a, rename Old", "Add second"), diff(CompareScope.Branch).commits.map { it.subject })
    }

    /** What is different on disk since the commit, committed or not: IntelliJ's answers about those files aren't about the commit. */
    fun testWhatIsDifferentSinceTheCommit() {
        val all = commits()
        assertEquals("nothing since the newest commit", emptyMap<String, String?>(), diff(CompareScope.Commit(all[3])).since)
        assertEquals(mapOf("src/shop/A.java" to "src/shop/A.java"), diff(CompareScope.Commit(all[2])).since)
        assertEquals("renamed since", "src/shop/Old.java", diff(CompareScope.Commit(all[1])).since["src/shop/Renamed.java"])
        repo.write("src/shop/New.java", java("New", ""))
        val since = diff(CompareScope.Commit(all[3])).since
        assertTrue("a new file counts too, and the commit didn't have it", "src/shop/New.java" in since && since["src/shop/New.java"] == null)
        assertEquals("the whole branch is compared as before", emptyMap<String, String?>(), diff(CompareScope.Branch).since)
    }

    /** On master itself no commit is the branch's own: then the latest ones are offered. */
    fun testOnMasterTheLatestCommitsAreOffered() {
        commits()
        repo.git("checkout", "-q", "master")
        repo.write("B.java", "class B {}\n")
        repo.commit("On master")
        assertEquals(listOf("On master", "The very first"), diff(CompareScope.Branch).offered.map { it.subject })
        assertEquals(emptyList<BranchCommit>(), diff(CompareScope.Branch).commits)
        assertEquals("and while one of them is shown", listOf("On master", "The very first"), diff(CompareScope.Commit(repo.git("rev-parse", "HEAD"))).offered.map { it.subject })
    }

    fun testACommitThatIsNotOnTheBranchIsNotShown() {
        val all = commits()
        repo.git("reset", "-q", "--hard", all[1])
        assertEquals(CommitNotShown("feature/x", all[3], cutOff = false), compare(CompareScope.Commit(all[3])))
        assertEquals(CommitNotShown("feature/x", "0123456789012345678901234567890123456789", cutOff = false), compare(CompareScope.Commit("0123456789012345678901234567890123456789")))
    }

    /** In a shallow clone the oldest commit has a parent git doesn't have: shown as "everything is new" it would be wrong. */
    fun testACommitWhoseParentAShallowCloneDoesNotHave() {
        val all = commits()
        val clone = GitFolder("unused")
        try {
            clone.git("fetch", "-q", "--depth", "2", repo.root.toUri().toString(), "feature/x")
            clone.git("checkout", "-q", "-b", "feature/x", "FETCH_HEAD")
            assertEquals(CommitNotShown("feature/x", all[2], cutOff = true), service.compare(clone.root, null, CompareScope.Commit(all[2])))
            assertEquals(listOf("M src/shop/A.java 2\t0"), lines(service.compare(clone.root, null, CompareScope.Commit(all[3])) as BranchDiff))
        } finally {
            clone.delete()
        }
    }

    /** Each scope saves its ticks under a name of its own, which can't be a branch's. */
    fun testTicksHaveANameForEachScope() {
        val all = commits()
        val names = listOf(CompareScope.Branch, CompareScope.Uncommitted, CompareScope.Commit(all[1]), CompareScope.Commit(all[2])).map { diff(it).tickName }
        assertEquals("feature/x", names[0])
        assertEquals(4, names.toSet().size)
        assertTrue("$names", names.drop(1).all { ' ' in it && it.startsWith("feature/x ") })
    }

    /** Build files are looked for among the files on disk, new ones included, deleted and ignored ones not. */
    fun testTheFilesOnDisk() {
        branch()
        uncommitted()
        val found = service.filesAt(repo.root, BranchDiff.WORKING_TREE) { it.endsWith(".java") }.map { it.substringAfterLast('/') }
        assertEquals(listOf("A.java", "B.java", "Größe.java", "Moved.java", "New.java", "OnBranch.java", "Staged.java"), found.sorted())
    }

    private companion object {
        const val EMPTY_TREE = "4b825dc642cb6eb9a060e54bf8d69288fbee4904"
    }
}
