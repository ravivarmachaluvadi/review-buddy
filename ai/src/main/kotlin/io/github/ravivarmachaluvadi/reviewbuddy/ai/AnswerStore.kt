package io.github.ravivarmachaluvadi.reviewbuddy.ai

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.intellij.openapi.application.PathManager
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.util.UUID

/**
 * A finished answer, with what is needed to know later what it was about. Not the question, the server's address, the key or a
 * header.
 *
 * @param time in milliseconds since 1970
 * @param cutOff the model reached its length limit, so the end is missing
 */
data class SavedAnswer(val time: Long, val project: String, val branch: String, val flow: String, val model: String, val cutOff: Boolean, val text: String)

/**
 * The last answers, a file each, on this computer only: in the IDE's own folder, not in a repository, and not among the
 * settings IntelliJ copies to other computers. Reads and writes files, so [keep] and [all] aren't for the UI thread.
 *
 * @param most how many are kept; the oldest go first
 */
class AnswerStore(val folder: Path, private val most: Int = MOST) {

    class Entry(val file: Path, val answer: SavedAnswer)

    fun keep(answer: SavedAnswer) {
        Files.createDirectories(folder)
        // Should the IDE's folder be inside a repository (some keep their whole home folder in git), git won't see them
        val ignore = folder.resolve(".gitignore")
        if (!Files.exists(ignore)) Files.writeString(ignore, "*\n")
        val json = JsonObject().apply {
            addProperty("time", answer.time)
            addProperty("project", answer.project)
            addProperty("branch", answer.branch)
            addProperty("flow", answer.flow)
            addProperty("model", answer.model)
            addProperty("cutOff", answer.cutOff)
            addProperty("text", answer.text)
        }
        // Written beside and moved, so that a crash leaves no half answer
        val name = "${answer.time}-${UUID.randomUUID()}"
        val written = Files.writeString(folder.resolve("$name.tmp"), json.toString())
        Files.move(written, folder.resolve("$name.json"), StandardCopyOption.ATOMIC_MOVE)
        all().drop(most).forEach(::delete)
    }

    /** The newest first. A file that is no answer is skipped. */
    fun all(): List<Entry> {
        if (!Files.isDirectory(folder)) return emptyList()
        val files = Files.list(folder).use { found -> found.filter { it.toString().endsWith(".json") }.toList() }
        return files.mapNotNull { file -> read(file)?.let { Entry(file, it) } }.sortedByDescending { it.answer.time }
    }

    private fun read(file: Path): SavedAnswer? = try {
        val json = JsonParser.parseString(Files.readString(file)).asJsonObject
        fun text(name: String) = json[name].asString
        SavedAnswer(json["time"].asLong, text("project"), text("branch"), text("flow"), text("model"), json["cutOff"].asBoolean, text("text"))
    } catch (_: Exception) {
        null // damaged, or someone else's
    }

    fun delete(entry: Entry) {
        Files.deleteIfExists(entry.file)
    }

    fun deleteAll() = all().forEach(::delete)

    companion object {
        const val MOST = 50

        fun getInstance(): AnswerStore = AnswerStore(PathManager.getSystemDir().resolve("review-buddy-ai").resolve("answers"))
    }
}
