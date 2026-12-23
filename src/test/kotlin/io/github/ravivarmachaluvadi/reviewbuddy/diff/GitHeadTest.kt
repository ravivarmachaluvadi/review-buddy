package io.github.ravivarmachaluvadi.reviewbuddy.diff

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.util.concurrent.TimeUnit

/**
 * Where HEAD points, read from the files in `.git` without starting git. Each repository is made with the `git` command,
 * and each expected value comes from `git rev-parse`, not from the code under test.
 */
class GitHeadTest {

    private val dirs = mutableListOf<File>()

    @After
    fun deleteRepos() {
        dirs.forEach { it.deleteRecursively() }
    }

    @Test
    fun aBranchWithASlashIsReadFromItsLooseRef() {
        val repo = newRepo()
        commit(repo, "A.java")
        git(repo, "checkout", "-q", "-b", "feature/order-discount")
        commit(repo, "B.java")
        assertTrue("the ref must be a loose file", File(repo, ".git/refs/heads/feature/order-discount").isFile)

        assertEquals(GitHead.State("feature/order-discount", head(repo)), GitHead.read(repo.toPath()))
    }

    @Test
    fun aRefOnlyInPackedRefsIsFound() {
        val repo = newRepo()
        commit(repo, "A.java")
        git(repo, "checkout", "-q", "-b", "pr-18919")
        commit(repo, "B.java")
        git(repo, "pack-refs", "--all")
        assertTrue("the ref must be packed, not loose", !File(repo, ".git/refs/heads/pr-18919").exists())

        assertEquals(GitHead.State("pr-18919", head(repo)), GitHead.read(repo.toPath()))
    }

    @Test
    fun aDetachedHeadHasNoBranch() {
        val repo = newRepo()
        commit(repo, "A.java")
        val first = head(repo)
        commit(repo, "B.java")
        git(repo, "checkout", "-q", "--detach", first)

        assertEquals(GitHead.State(null, first), GitHead.read(repo.toPath()))
    }

    @Test
    fun aBranchWithNoCommitsHasNoCommit() {
        val repo = newRepo()
        assertEquals(GitHead.State("master", null), GitHead.read(repo.toPath()))
    }

    /** A worktree's `.git` is a file naming its own folder; its HEAD is there, the branches are in the main repository. */
    @Test
    fun aWorktreeReadsItsOwnHeadAndTheSharedRefs() {
        val repo = newRepo()
        commit(repo, "A.java")
        val tree = Files.createTempDirectory("review-buddy-worktree").toFile().also { dirs += it }
        val worktree = File(tree, "wt")
        git(repo, "worktree", "add", "-q", "-b", "review/x", worktree.path)
        commit(worktree, "B.java")
        assertTrue(File(worktree, ".git").isFile)

        assertEquals(GitHead.State("review/x", head(worktree)), GitHead.read(worktree.toPath()))
        assertEquals("the main repository's HEAD is its own", GitHead.State("master", git(repo, "rev-parse", "master").trim()), GitHead.read(repo.toPath()))
    }

    @Test
    fun aCommitMovesTheReadHead() {
        val repo = newRepo()
        commit(repo, "A.java")
        val before = GitHead.read(repo.toPath())
        commit(repo, "B.java")
        val after = GitHead.read(repo.toPath())

        assertEquals(GitHead.State("master", head(repo)), after)
        assertTrue("$before must differ from $after", before != after)
    }

    @Test
    fun aFolderThatIsNotARepositoryHasNoHead() {
        val dir = Files.createTempDirectory("review-buddy-plain").toFile().also { dirs += it }
        assertNull(GitHead.read(dir.toPath()))
    }

    private fun head(repo: File) = git(repo, "rev-parse", "HEAD").trim()

    private fun newRepo(): File {
        val dir = Files.createTempDirectory("review-buddy-head").toFile().also { dirs += it }
        git(dir, "init", "-q", "-b", "master")
        git(dir, "config", "user.name", "Review Buddy Test")
        git(dir, "config", "user.email", "test@example.invalid")
        git(dir, "config", "commit.gpgsign", "false")
        return dir
    }

    private fun commit(repo: File, name: String) {
        File(repo, name).writeText("class ${name.substringBefore('.')} {}\n")
        git(repo, "add", "-A")
        git(repo, "commit", "-q", "-m", "add $name")
    }

    private fun git(repo: File, vararg args: String): String {
        val process = ProcessBuilder(listOf("git") + args).directory(repo).redirectErrorStream(true).start()
        val output = process.inputStream.bufferedReader().readText()
        assertTrue("git ${args.joinToString(" ")} timed out", process.waitFor(30, TimeUnit.SECONDS))
        assertEquals("git ${args.joinToString(" ")} failed: $output", 0, process.exitValue())
        return output
    }
}
