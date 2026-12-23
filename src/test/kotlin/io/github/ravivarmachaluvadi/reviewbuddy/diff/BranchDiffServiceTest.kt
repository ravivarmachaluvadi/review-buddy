package io.github.ravivarmachaluvadi.reviewbuddy.diff

import com.intellij.openapi.components.service
import com.intellij.openapi.util.io.FileUtil
import com.intellij.testFramework.fixtures.LightJavaCodeInsightFixtureTestCase
import io.github.ravivarmachaluvadi.reviewbuddy.changes.ChangeMapBuilder
import io.github.ravivarmachaluvadi.reviewbuddy.changes.ImportanceGroup
import io.github.ravivarmachaluvadi.reviewbuddy.changes.OverviewText
import io.github.ravivarmachaluvadi.reviewbuddy.psi.ChangedSymbolMapperTest
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * Builds real git repositories in a temp folder with the `git` command (not with the code under test), then checks what
 * Review Buddy reads from them. Runs off the UI thread because git4idea refuses to run git there.
 */
class BranchDiffServiceTest : LightJavaCodeInsightFixtureTestCase() {

    override fun runInDispatchThread() = false

    private val repos = mutableListOf<File>()

    override fun tearDown() {
        try {
            repos.forEach { FileUtil.delete(it) }
        } finally {
            super.tearDown()
        }
    }

    private val diffService get() = project.service<BranchDiffService>()

    fun testListsEveryKindOfFileChangeAndIgnoresLaterMasterCommits() {
        val repo = featureRepo()
        val result = diffService.compare(repo.toPath())
        assertTrue("expected a diff, got $result", result is BranchDiff)
        val diff = result as BranchDiff

        assertEquals("feature/x", diff.branch)
        assertEquals("master", diff.base)
        assertEquals(git(repo, "rev-parse", "base-commit").trim(), diff.mergeBase)
        assertEquals(
            listOf(
                "docs/read me.txt MODIFIED +1 -1",
                "logo.png MODIFIED binary",
                "src/main/java/shop/LegacyCoupon.java DELETED +0 -7",
                "src/main/java/shop/Mapper.java MODIFIED +1 -1",
                "src/main/java/shop/OrderService.java MODIFIED +1 -1",
                "src/main/java/shop/money/Money.java RENAMED from src/main/java/shop/Money.java +0 -0",
                "src/main/resources/application.yml MODIFIED +2 -0",
                "src/main/resources/db/migration/V2__add_discount.sql ADDED +2 -0",
            ),
            diff.files.map { it.describe() },
        )
        assertFalse("a commit made on master after the branch point must not show up", diff.files.any { it.path.endsWith("Late.java") })
    }

    /** The falsifying check for the counts: they must equal git's own summary line, not just numbers we expect. */
    fun testCountsMatchGitDiffStat() {
        val repo = featureRepo()
        val diff = diffService.compare(repo.toPath()) as BranchDiff
        val gitSummary = git(repo, "diff", "--stat", "master...feature/x").trim().lines().last().trim()
        assertEquals("8 files changed, 7 insertions(+), 10 deletions(-)", gitSummary)
        assertEquals(gitSummary, OverviewText.gitStat(diff))
    }

    fun testChangeMapEndToEnd() {
        val repo = featureRepo()
        val diff = diffService.compare(repo.toPath()) as BranchDiff
        val map = ChangeMapBuilder.build(project, repo.toPath(), diff)
        val byPath = map.files.associateBy { it.file.path }

        val service = byPath.getValue("src/main/java/shop/OrderService.java")
        assertEquals(ImportanceGroup.CORE_LOGIC, service.group)
        assertEquals(listOf("placeOrder(Order) MODIFIED"), service.members.map { "${it.signature} ${it.kind}" })

        val mapper = byPath.getValue("src/main/java/shop/Mapper.java")
        assertTrue(mapper.mechanical)
        assertEquals(ImportanceGroup.MECHANICAL, mapper.group)

        val coupon = byPath.getValue("src/main/java/shop/LegacyCoupon.java")
        assertEquals(listOf("LegacyCoupon DELETED", "percent() DELETED"), coupon.members.map { "${it.signature} ${it.kind}" }.sorted())

        val money = byPath.getValue("src/main/java/shop/money/Money.java")
        assertEquals("a pure rename changes no members", emptyList<Any>(), money.members)
        assertFalse(money.mechanical)

        assertEquals(ImportanceGroup.CONFIG_AND_MIGRATIONS, byPath.getValue("src/main/resources/application.yml").group)
        assertEquals(ImportanceGroup.CONFIG_AND_MIGRATIONS, byPath.getValue("src/main/resources/db/migration/V2__add_discount.sql").group)
        assertEquals(ImportanceGroup.DOCS_AND_OTHER, byPath.getValue("docs/read me.txt").group)
        assertEquals(ImportanceGroup.DOCS_AND_OTHER, byPath.getValue("logo.png").group)

        assertEquals("2 methods changed in 2 classes, 1 more only reformatted", OverviewText.methodCounts(map))
    }

    /**
     * What the branch is for: its own commits, newest first. A commit merged in from another branch and the merge commit
     * itself are left out (first parent, no merges), and so are master's commits.
     */
    fun testCommitsAreTheBranchsOwnNewestFirst() {
        val repo = newRepo("master")
        write(repo, "A.java", "class A {}\n")
        commitAll(repo, "base")
        git(repo, "checkout", "-q", "-b", "feature/y")
        write(repo, "A.java", "class A { int a; }\n")
        commitAll(repo, "Add field a")
        write(repo, "B.java", "class B {}\n")
        commitAll(repo, "Add class B")

        git(repo, "checkout", "-q", "-b", "other", "master")
        write(repo, "C.java", "class C {}\n")
        commitAll(repo, "Other branch adds C")
        git(repo, "checkout", "-q", "feature/y")
        git(repo, "merge", "-q", "--no-ff", "-m", "Merge branch 'other' into feature/y", "other")

        write(repo, "B.java", "class B { int b; }\n")
        commitAll(repo, "Add field b")
        git(repo, "checkout", "-q", "master")
        write(repo, "Late.java", "class Late {}\n")
        commitAll(repo, "master moves on")
        git(repo, "checkout", "-q", "feature/y")

        val diff = diffService.compare(repo.toPath()) as BranchDiff
        assertEquals(listOf("Add field b", "Add class B", "Add field a"), diff.commits.map { it.subject })
        assertEquals(git(repo, "rev-parse", "--short", "HEAD").trim(), diff.commits.first().sha)
        assertFalse(diff.shallow)
    }

    /** A clone cut off at some depth may list commits from before the branch started: the header must say so. */
    fun testAShallowCloneSaysSo() {
        val origin = newRepo("master")
        write(origin, "A.java", "class A {}\n")
        commitAll(origin, "base")
        write(origin, "A.java", "class A { int a; }\n")
        commitAll(origin, "second")
        val clone = FileUtil.createTempDirectory("review-buddy-shallow", null, false)
        repos += clone
        FileUtil.delete(clone)
        git(origin.parentFile, "clone", "-q", "--depth", "1", origin.toPath().toUri().toString(), clone.path)
        git(clone, "config", "user.name", "Review Buddy Test")
        git(clone, "config", "user.email", "test@example.invalid")
        git(clone, "config", "commit.gpgsign", "false")
        git(clone, "checkout", "-q", "-b", "feature/z")
        write(clone, "B.java", "class B {}\n")
        commitAll(clone, "Add B")

        val diff = diffService.compare(clone.toPath()) as BranchDiff
        assertTrue("a --depth 1 clone is shallow", diff.shallow)
        assertEquals(listOf("Add B"), diff.commits.map { it.subject })
    }

    fun testBranchWithNoCommitsOfItsOwnSaysNoChanges() {
        val repo = newRepo("master")
        write(repo, "A.java", "class A {}\n")
        commitAll(repo, "base")
        git(repo, "checkout", "-q", "-b", "feature/empty")

        val diff = diffService.compare(repo.toPath()) as BranchDiff
        assertEquals(emptyList<ChangedFile>(), diff.files)
        val map = ChangeMapBuilder.build(project, repo.toPath(), diff)
        assertEquals("No changes compared with master", OverviewText.counts(map))
    }

    fun testOnMasterItselfSaysNoChanges() {
        val repo = newRepo("master")
        write(repo, "A.java", "class A {}\n")
        commitAll(repo, "base")

        val diff = diffService.compare(repo.toPath()) as BranchDiff
        assertEquals("master", diff.branch)
        assertEquals("No changes compared with master", OverviewText.counts(ChangeMapBuilder.build(project, repo.toPath(), diff)))
    }

    fun testUsesMainWhenThereIsNoMaster() {
        val repo = newRepo("main")
        write(repo, "A.java", "class A {}\n")
        commitAll(repo, "base")
        git(repo, "checkout", "-q", "-b", "feature/y")
        write(repo, "A.java", "class A { int x; }\n")
        commitAll(repo, "change")

        val diff = diffService.compare(repo.toPath()) as BranchDiff
        assertEquals("main", diff.base)
        assertEquals(listOf("A.java MODIFIED +1 -1"), diff.files.map { it.describe() })
    }

    fun testSaysWhichBranchesItTriedWhenThereIsNoBase() {
        val repo = newRepo("trunk")
        write(repo, "A.java", "class A {}\n")
        commitAll(repo, "base")

        val result = diffService.compare(repo.toPath())
        assertTrue("expected NoBaseBranch, got $result", result is NoBaseBranch)
        assertEquals(listOf("master", "main", "origin/master", "origin/main"), (result as NoBaseBranch).tried)
        assertEquals("No master or main branch found (tried master, main, origin/master, origin/main)", OverviewText.noBase(result))
    }

    // ---- the base branch behind its remote, and the "Compare with" setting (phase 4g-2) ----

    /**
     * The bug phase 1 left open: local master is older than origin/master, and the branch was started from the newer
     * origin/master. Comparing with master then lists origin's newer commit (Shared.java) as if the branch made it. The
     * diff says how far origin/master is ahead (2) and how many of those commits are in the branch (1), and comparing with
     * origin/master leaves Shared.java out.
     */
    fun testSaysWhenOriginIsAheadAndSomeOfItsCommitsAreInTheBranch() {
        val origin = newRepo("master")
        write(origin, "A.java", "class A {}\n")
        commitAll(origin, "base")
        val clone = clone(origin)
        write(origin, "Shared.java", "class Shared {}\n")
        commitAll(origin, "master adds Shared")
        write(origin, "Later.java", "class Later {}\n")
        commitAll(origin, "master adds Later")
        git(clone, "fetch", "-q", "origin")
        git(clone, "checkout", "-q", "--no-track", "-b", "feature/x", "origin/master~1")
        write(clone, "Feature.java", "class Feature {}\n")
        commitAll(clone, "feature")

        val withMaster = diffService.compare(clone.toPath()) as BranchDiff
        assertEquals("master", withMaster.base)
        assertEquals("the stale master pulls origin's commit into the diff", listOf("Feature.java", "Shared.java"), withMaster.files.map { it.path })
        assertEquals(RemoteAhead("origin/master", ahead = 2, inBranch = 1), withMaster.remoteAhead)
        assertEquals(
            "origin/master is 2 commits ahead of master, and 1 of those is in this branch: its changes show here as if the branch made them.",
            OverviewText.remoteAhead(withMaster.remoteAhead!!, withMaster.base),
        )

        val withOrigin = diffService.compare(clone.toPath(), "origin/master") as BranchDiff
        assertEquals("origin/master", withOrigin.base)
        assertEquals(listOf("Feature.java"), withOrigin.files.map { it.path })
        assertNull("the base is the remote branch itself", withOrigin.remoteAhead)
    }

    /**
     * The falsifying check: origin/master really is ahead (git says 2), but the branch started from local master and holds
     * none of origin's newer commits, so comparing with origin/master would list exactly the same changes. No line.
     */
    fun testSaysNothingWhenOriginIsAheadButNoneOfItsCommitsIsInTheBranch() {
        val origin = newRepo("master")
        write(origin, "A.java", "class A {}\n")
        commitAll(origin, "base")
        val clone = clone(origin)
        git(clone, "checkout", "-q", "-b", "feature/x")
        write(clone, "Feature.java", "class Feature {}\n")
        commitAll(clone, "feature")
        write(origin, "Shared.java", "class Shared {}\n")
        commitAll(origin, "master adds Shared")
        write(origin, "Later.java", "class Later {}\n")
        commitAll(origin, "master adds Later")
        git(clone, "fetch", "-q", "origin")
        assertEquals("origin/master is ahead", "2", git(clone, "rev-list", "--count", "master..origin/master").trim())

        val diff = diffService.compare(clone.toPath()) as BranchDiff
        assertEquals(listOf("Feature.java"), diff.files.map { it.path })
        assertNull(diff.remoteAhead)
    }

    fun testSaysNothingWhenMasterIsUpToDateOrThereIsNoRemote() {
        val origin = newRepo("master")
        write(origin, "A.java", "class A {}\n")
        commitAll(origin, "base")
        val clone = clone(origin)
        git(clone, "checkout", "-q", "-b", "feature/x")
        write(clone, "Feature.java", "class Feature {}\n")
        commitAll(clone, "feature")
        assertNull("up to date", (diffService.compare(clone.toPath()) as BranchDiff).remoteAhead)
        assertNull("no remote at all", (diffService.compare(featureRepo().toPath()) as BranchDiff).remoteAhead)
    }

    /** A fork's master usually tracks `upstream/master`, not `origin/master`: the branch it tracks is the one checked. */
    fun testChecksTheBranchMasterTracksEvenWhenItIsNotOnOrigin() {
        val origin = newRepo("master")
        write(origin, "A.java", "class A {}\n")
        commitAll(origin, "base")
        val clone = clone(origin, remoteName = "upstream")
        write(origin, "Shared.java", "class Shared {}\n")
        commitAll(origin, "master adds Shared")
        git(clone, "fetch", "-q", "upstream")
        git(clone, "checkout", "-q", "--no-track", "-b", "feature/x", "upstream/master")
        write(clone, "Feature.java", "class Feature {}\n")
        commitAll(clone, "feature")

        val diff = diffService.compare(clone.toPath()) as BranchDiff
        assertEquals(RemoteAhead("upstream/master", ahead = 1, inBranch = 1), diff.remoteAhead)
    }

    /** "Compare with: develop": the branch is compared with develop, so develop's own commit isn't listed. */
    fun testComparesWithTheBranchTheSettingNames() {
        val repo = newRepo("master")
        write(repo, "A.java", "class A {}\n")
        commitAll(repo, "base")
        git(repo, "checkout", "-q", "-b", "develop")
        write(repo, "Develop.java", "class Develop {}\n")
        commitAll(repo, "develop moves on")
        git(repo, "checkout", "-q", "-b", "feature/x")
        write(repo, "Feature.java", "class Feature {}\n")
        commitAll(repo, "feature")

        assertEquals(listOf("Develop.java", "Feature.java"), (diffService.compare(repo.toPath()) as BranchDiff).files.map { it.path })
        val diff = diffService.compare(repo.toPath(), "develop") as BranchDiff
        assertEquals("develop", diff.base)
        assertEquals(listOf("Feature.java"), diff.files.map { it.path })
    }

    fun testSaysSoWhenTheSettingNamesABranchThatDoesNotExist() {
        val repo = featureRepo()
        val result = diffService.compare(repo.toPath(), "develop")
        assertTrue("expected NoBaseBranch, got $result", result is NoBaseBranch)
        assertEquals(listOf("develop"), (result as NoBaseBranch).tried)
        assertTrue(result.fromSetting)
        assertEquals("No branch develop found (the \"Compare with\" setting)", OverviewText.noBase(result))
    }

    fun testReadsAFileAsItWasAtARevision() {
        val repo = featureRepo()
        val diff = diffService.compare(repo.toPath()) as BranchDiff
        assertEquals(LEGACY_COUPON, diffService.fileText(repo.toPath(), diff.mergeBase, "src/main/java/shop/LegacyCoupon.java"))
        assertNull(diffService.fileText(repo.toPath(), "HEAD", "src/main/java/shop/LegacyCoupon.java"))
    }

    /**
     * The real-world check found one git process per file read made a refresh take 6–12 s on 26–43 changed files.
     * Reading many files must give exactly what one-by-one reads give, from a single git process. 60 files of ~5 KB
     * is far more output than a pipe buffer holds, so a reader that doesn't drain git's output would hang here.
     */
    fun testReadsManyFilesWithOneGitProcess() {
        val repo = newRepo("master")
        val body = (1..100).joinToString("\n") { "    int field$it = $it; // padding to make the file bigger" }
        (1..60).forEach { write(repo, "src/p/C$it.java", "package p;\n\nclass C$it {\n$body\n}\n") }
        write(repo, "docs/with space.txt", "spaces in the path\n")
        File(repo, "bom.txt").writeBytes(byteArrayOf(0xEF.toByte(), 0xBB.toByte(), 0xBF.toByte()) + "ä ü\n".toByteArray())
        commitAll(repo, "base")

        val requests = (1..60).map { "HEAD" to "src/p/C$it.java" } +
            listOf("HEAD" to "docs/with space.txt", "HEAD" to "bom.txt", "HEAD" to "no/such/File.java", "HEAD" to "src/p")
        val oneByOne = requests.map { (revision, path) -> diffService.fileText(repo.toPath(), revision, path) }

        val before = diffService.gitProcessCount
        val batched = diffService.fileTexts(repo.toPath(), requests)
        assertEquals("git processes started for the batched read", 1, diffService.gitProcessCount - before)

        assertEquals(oneByOne, batched)
        assertEquals("ä ü\n", batched[61])
        assertNull("a missing file reads as null", batched[62])
        assertNull("a folder is not a file", batched[63])
    }

    /** On Linux a file's name can hold a line break. Git takes a request per line, so each file after it would get another's text. */
    fun testANameWithALineBreakDoesNotMixUpTheFiles() {
        val repo = newRepo("master")
        write(repo, "a.txt", "a\n")
        write(repo, "b.txt", "b\n")
        commitAll(repo, "base")
        val requests = listOf("HEAD" to "a.txt", "HEAD" to "odd\nHEAD:a.txt", "HEAD" to "b.txt")
        assertEquals(listOf("a\n", null, "b\n"), diffService.fileTexts(repo.toPath(), requests))
    }

    /** Reading the changed files must not start more git processes as the number of changed files grows. */
    fun testChangeMapReadsEveryFileWithOneGitProcess() {
        val repo = featureRepo()
        val diff = diffService.compare(repo.toPath()) as BranchDiff
        val before = diffService.gitProcessCount
        ChangeMapBuilder.build(project, repo.toPath(), diff)
        assertEquals("git processes started while reading 4 changed Java files", 1, diffService.gitProcessCount - before)
    }

    /**
     * Phase 4g-4: the files a checkout from one commit to the other rewrites on disk, so IntelliJ can read them again. A
     * rename is a file gone and a file added (both places changed on disk); a commit git doesn't know gives null.
     */
    fun testListsTheFilesThatDifferBetweenTwoCommits() {
        val repo = featureRepo()
        assertEquals(
            listOf(
                "docs/read me.txt",
                "logo.png",
                "src/main/java/shop/LegacyCoupon.java",
                "src/main/java/shop/Mapper.java",
                "src/main/java/shop/Money.java",
                "src/main/java/shop/OrderService.java",
                "src/main/java/shop/money/Money.java",
                "src/main/resources/application.yml",
                "src/main/resources/db/migration/V2__add_discount.sql",
            ),
            diffService.filesChangedBetween(repo.toPath(), "base-commit", "feature/x"),
        )
        assertEquals(listOf("src/main/java/shop/Late.java"), diffService.filesChangedBetween(repo.toPath(), "base-commit", "master"))
        assertEquals(emptyList<String>(), diffService.filesChangedBetween(repo.toPath(), "feature/x", "feature/x"))
        assertNull(diffService.filesChangedBetween(repo.toPath(), "0123456789abcdef0123456789abcdef01234567", "feature/x"))
    }

    fun testBatchedReadOfNothingStartsNoGitProcess() {
        val repo = featureRepo()
        val before = diffService.gitProcessCount
        assertEquals(emptyList<String?>(), diffService.fileTexts(repo.toPath(), emptyList()))
        assertEquals(0, diffService.gitProcessCount - before)
    }

    // ---- building test repositories with the real git command ----

    /** master: 7 files, tagged base-commit. feature/x: one of each kind of change. master then moves on by one commit. */
    private fun featureRepo(): File {
        val repo = newRepo("master")
        write(repo, "src/main/java/shop/OrderService.java", ChangedSymbolMapperTest.BASE)
        write(repo, "src/main/java/shop/LegacyCoupon.java", LEGACY_COUPON)
        write(repo, "src/main/java/shop/Money.java", "package shop;\n\nrecord Money(int cents) {}\n")
        write(repo, "src/main/java/shop/Mapper.java", "package shop;\n\nclass Mapper {\n    int map(int x) {\n        return x + 1;\n    }\n}\n")
        write(repo, "src/main/resources/application.yml", "server:\n  port: 8080\n")
        write(repo, "docs/read me.txt", "hello\n")
        File(repo, "logo.png").writeBytes(byteArrayOf(0x89.toByte(), 'P'.code.toByte(), 'N'.code.toByte(), 'G'.code.toByte(), 0, 1, 2, 3, 0))
        commitAll(repo, "base")
        git(repo, "tag", "base-commit")

        git(repo, "checkout", "-q", "-b", "feature/x")
        write(repo, "src/main/java/shop/OrderService.java", ChangedSymbolMapperTest.BASE.replace("repository.save(order)", "repository.saveAndFlush(order)"))
        git(repo, "rm", "-q", "src/main/java/shop/LegacyCoupon.java")
        File(repo, "src/main/java/shop/money").mkdirs()
        git(repo, "mv", "src/main/java/shop/Money.java", "src/main/java/shop/money/Money.java")
        write(repo, "src/main/java/shop/Mapper.java", "package shop;\n\nclass Mapper {\n    int map(int x) {\n        return x+1;\n    }\n}\n")
        write(repo, "src/main/resources/db/migration/V2__add_discount.sql", "ALTER TABLE orders ADD discount INT;\nUPDATE orders SET discount = 0;\n")
        write(repo, "src/main/resources/application.yml", "server:\n  port: 8080\ndiscount:\n  max-percent: 20\n")
        write(repo, "docs/read me.txt", "hello world\n")
        File(repo, "logo.png").writeBytes(byteArrayOf(0x89.toByte(), 'P'.code.toByte(), 'N'.code.toByte(), 'G'.code.toByte(), 0, 9, 9, 9, 0))
        commitAll(repo, "feature")

        git(repo, "checkout", "-q", "master")
        write(repo, "src/main/java/shop/Late.java", "package shop;\n\nclass Late {}\n")
        commitAll(repo, "master moves on")
        git(repo, "checkout", "-q", "feature/x")
        return repo
    }

    private fun newRepo(initialBranch: String): File {
        val dir = FileUtil.createTempDirectory("review-buddy-git", null, false)
        repos += dir
        git(dir, "init", "-q", "-b", initialBranch)
        git(dir, "config", "user.name", "Review Buddy Test")
        git(dir, "config", "user.email", "test@example.invalid")
        git(dir, "config", "core.autocrlf", "false")
        git(dir, "config", "commit.gpgsign", "false")
        return dir
    }

    /** A clone of [origin], its remote named [remoteName]: local master tracks `<remoteName>/master`. */
    private fun clone(origin: File, remoteName: String = "origin"): File {
        val clone = FileUtil.createTempDirectory("review-buddy-clone", null, false)
        repos += clone
        FileUtil.delete(clone)
        git(origin.parentFile, "clone", "-q", "-o", remoteName, origin.toPath().toUri().toString(), clone.path)
        git(clone, "config", "user.name", "Review Buddy Test")
        git(clone, "config", "user.email", "test@example.invalid")
        git(clone, "config", "core.autocrlf", "false")
        git(clone, "config", "commit.gpgsign", "false")
        return clone
    }

    private fun write(repo: File, path: String, text: String) {
        val file = File(repo, path)
        file.parentFile.mkdirs()
        file.writeText(text)
    }

    private fun commitAll(repo: File, message: String) {
        git(repo, "add", "-A")
        git(repo, "commit", "-q", "-m", message)
    }

    private fun git(repo: File, vararg args: String): String {
        val process = ProcessBuilder(listOf("git") + args).directory(repo).redirectErrorStream(true).start()
        val output = process.inputStream.bufferedReader().readText()
        assertTrue("git ${args.joinToString(" ")} timed out", process.waitFor(30, TimeUnit.SECONDS))
        assertEquals("git ${args.joinToString(" ")} failed: $output", 0, process.exitValue())
        return output
    }

    private fun ChangedFile.describe(): String = buildString {
        append("$path $status")
        if (oldPath != null) append(" from $oldPath")
        append(if (binary) " binary" else " +$insertions -$deletions")
    }

    companion object {
        private const val LEGACY_COUPON = "package shop;\n\nclass LegacyCoupon {\n    int percent() {\n        return 5;\n    }\n}\n"
    }
}
