package io.github.ravivarmachaluvadi.reviewbuddy

import com.intellij.openapi.util.io.FileUtil
import java.io.File
import java.util.concurrent.TimeUnit

/** A git repository in a temp folder, made with the `git` command and never with the code under test. */
class GitFolder(branch: String = "master") {

    val dir: File = FileUtil.createTempDirectory("review-buddy-scope", null, false)
    val root get() = dir.toPath()

    init {
        git("init", "-q", "-b", branch)
        // Written, not set with four more git processes: each costs up to 100 ms on Windows
        File(dir, ".git/config").appendText("[user]\n\tname = Review Buddy Test\n\temail = test@example.invalid\n[core]\n\tautocrlf = false\n[commit]\n\tgpgsign = false\n")
    }

    fun write(path: String, text: String) {
        val file = File(dir, path)
        file.parentFile.mkdirs()
        file.writeText(text)
    }

    /** Commits everything on disk and returns the commit's full hash. */
    fun commit(subject: String): String {
        git("add", "-A")
        git("commit", "-q", "--allow-empty", "-m", subject)
        return git("rev-parse", "HEAD")
    }

    fun git(vararg args: String): String {
        val process = ProcessBuilder(listOf("git") + args).directory(dir).redirectErrorStream(true).start()
        val output = process.inputStream.bufferedReader().readText()
        check(process.waitFor(30, TimeUnit.SECONDS)) { "git ${args.joinToString(" ")} timed out" }
        check(process.exitValue() == 0) { "git ${args.joinToString(" ")} failed: $output" }
        return output.trim()
    }

    fun delete() {
        FileUtil.delete(dir)
    }
}
