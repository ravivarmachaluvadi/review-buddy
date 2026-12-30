package io.github.ravivarmachaluvadi.reviewbuddy.tour

import com.google.gson.GsonBuilder
import com.google.gson.JsonArray
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonParseException
import com.google.gson.JsonParser
import com.intellij.openapi.components.service
import com.intellij.openapi.project.Project
import io.github.ravivarmachaluvadi.reviewbuddy.changes.ChangeMap
import io.github.ravivarmachaluvadi.reviewbuddy.diff.BranchDiffService
import io.github.ravivarmachaluvadi.reviewbuddy.diff.ChangedFile
import io.github.ravivarmachaluvadi.reviewbuddy.diff.CompareScope
import io.github.ravivarmachaluvadi.reviewbuddy.diff.FileChangeStatus
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path

/**
 * One note the branch's author left for the reviewer.
 *
 * @param file the file it is about, relative to the repository
 * @param member the changed member's key (`shop.OrderService#placeOrder(Order)`); null for a note on a whole file
 * @param label names what it is about for a person reading the file, and for a note whose member is gone
 */
data class TourNote(val file: String, val member: String?, val label: String, val text: String)

/** What a tour file holds: [about], the author's note on the whole branch, and the notes on its steps. */
data class TourNotes(val about: String = "", val notes: List<TourNote> = emptyList()) {
    val isEmpty: Boolean get() = about.isBlank() && notes.isEmpty()
}

/** A tour file read: its notes, or why it couldn't be read ([error], and then no notes). */
data class ReadNotes(val notes: TourNotes, val error: String? = null)

/**
 * The branch's tour file as a refresh found it.
 *
 * @param path relative to the repository, e.g. `.reviewbuddy/tours/feature/order-discount.json`
 * @param committed its text in the branch's last commit; null when that commit doesn't have it (not committed yet)
 */
data class TourFileAtHead(val path: String, val committed: String?)

/**
 * What the Tour tab shows from the tour file. The notes are the file on disk, so the author sees an edit at once (with no
 * file on disk, the committed ones). [uncommitted] is true when they differ from the branch's last commit, which is what
 * the reviewer gets. They are compared as notes, not as text, so Windows line endings don't count as a change.
 *
 * @param path where the notes are read from and where Edit Note writes them
 * @param error why the file couldn't be read; [notes] is then empty and nothing may be written over the file
 */
data class TourNotesState(val path: String, val notes: TourNotes, val error: String?, val uncommitted: Boolean) {
    companion object {
        fun of(path: String, onDisk: String?, committed: String?): TourNotesState {
            val shown = TourFiles.read(onDisk ?: committed)
            val uncommitted = comparable(onDisk) != comparable(committed)
            return TourNotesState(path, shown.notes, shown.error, uncommitted)
        }

        /**
         * Reads the tour file of the repository at [root]: [atHead] as the refresh found it, else the branch's own file
         * (where Edit Note writes the first note). Reads one small file from disk: fine on the UI thread.
         */
        fun load(root: Path, branch: String, atHead: TourFileAtHead?): TourNotesState {
            val path = atHead?.path ?: TourFiles.pathFor(branch)
            val file = root.resolve(path)
            // Not Files.readString: a stray byte that isn't UTF-8 shouldn't hide every note
            val onDisk = if (Files.isRegularFile(file)) String(Files.readAllBytes(file), StandardCharsets.UTF_8) else null
            return of(path, onDisk, atHead?.committed)
        }

        /** The notes, or for a file that can't be read its text with LF line endings; nothing at all reads as no notes. */
        private fun comparable(text: String?): Any {
            val read = TourFiles.read(text)
            return if (read.error == null) read.notes else text.orEmpty().replace("\r\n", "\n")
        }
    }
}

/**
 * The tour files: `.reviewbuddy/tours/<branch>.json`, committed with the branch so the reviewer gets the author's notes.
 *
 * ```json
 * {
 *   "about": "Why the branch exists",
 *   "notes": [
 *     { "file": "src/main/java/shop/OrderService.java", "member": "shop.OrderService#placeOrder(Order)",
 *       "label": "OrderService.placeOrder(Order)", "note": "…" },
 *     { "file": "src/main/resources/application.yml", "label": "src/main/resources/application.yml", "note": "…" }
 *   ]
 * }
 * ```
 *
 * Read forgivingly (a hand-written file may leave out the label or add fields of its own); written the same way every
 * time (2 spaces, LF, a final newline), so its diff in a pull request stays readable.
 */
object TourFiles {

    const val FOLDER = ".reviewbuddy/tours"

    /** Characters Windows can't keep in a file name (git branch names may have them). */
    private val notInFileNames = Regex("""[<>:"|?*\\]""")

    private val gson = GsonBuilder().setPrettyPrinting().disableHtmlEscaping().create()

    /** `feature/order-discount` → `.reviewbuddy/tours/feature/order-discount.json`: a slash in the name is a folder. */
    fun pathFor(branch: String): String =
        "$FOLDER/" + branch.split('/').filter(String::isNotEmpty).joinToString("/") { it.replace(notInFileNames, "_") } + ".json"

    fun isTourFile(path: String): Boolean = path.startsWith("$FOLDER/") && path.endsWith(".json")

    /**
     * The tour file the branch uses: its own (on disk, or among the [changed] files), else the only tour file the branch
     * added or changed. The reviewer's copy of a branch often has another name (`pr-7`, or a detached checkout). With two
     * or more candidates and none named after the branch, none is picked rather than a guess.
     */
    fun pick(branch: String, changed: List<ChangedFile>, onDisk: (String) -> Boolean): String? {
        val live = changed.filter { it.status != FileChangeStatus.DELETED }.map { it.path }
        val own = pathFor(branch)
        if (onDisk(own) || own in live) return own
        return live.filter(::isTourFile).distinct().singleOrNull()
    }

    /**
     * Finds the branch's tour file and reads its committed text (one git process; none when there is no tour file). Not
     * on the UI thread. While only a part of the branch is shown (phase 7b), that part may not have changed the file: it is
     * looked for among all the branch changed, and read from the commit checked out.
     */
    fun atHead(project: Project, root: Path, map: ChangeMap): TourFileAtHead? {
        val diff = map.diff
        val onDisk = { path: String -> Files.isRegularFile(root.resolve(path)) }
        val service = project.service<BranchDiffService>()
        val changed = when {
            diff.scope == CompareScope.Branch || onDisk(pathFor(diff.branch)) || diff.branchPoint == null -> diff.files
            else -> service.filesChangedBetween(root, diff.branchPoint, diff.checkedOut).orEmpty().filter(onDisk).map { ChangedFile(it, null, FileChangeStatus.MODIFIED, 0, 0, binary = false) }
        }
        val path = pick(diff.branch, changed, onDisk) ?: return null
        return TourFileAtHead(path, service.fileText(root, diff.checkedOut, path))
    }

    /** Throws [IllegalArgumentException] with a readable reason when [text] isn't a tour file. */
    fun parse(text: String): TourNotes {
        val json = try {
            JsonParser.parseString(text)
        } catch (e: JsonParseException) {
            throw IllegalArgumentException(e.cause?.message ?: e.message ?: "not JSON", e)
        }
        if (json == null || !json.isJsonObject) throw IllegalArgumentException("expected a JSON object with \"notes\"")
        val top = json.asJsonObject
        val notes = (top.get("notes") as? JsonArray).orEmpty().mapNotNull { element ->
            val note = element as? JsonObject ?: return@mapNotNull null
            val file = note.string("file") ?: return@mapNotNull null
            val text = note.string("note")?.trim()?.takeIf(String::isNotEmpty) ?: return@mapNotNull null
            val member = note.string("member")?.takeIf(String::isNotBlank)
            TourNote(file, member, note.string("label")?.takeIf(String::isNotBlank) ?: label(file, member), text)
        }
        return TourNotes(top.string("about")?.trim().orEmpty(), notes)
    }

    /** [text] read, or why it couldn't be; no text at all (no file, or an empty one) is no notes. */
    fun read(text: String?): ReadNotes {
        if (text.isNullOrBlank()) return ReadNotes(TourNotes())
        return try {
            ReadNotes(parse(text.removePrefix("\uFEFF")))
        } catch (e: IllegalArgumentException) {
            ReadNotes(TourNotes(), e.message?.let(::withoutHelpLink) ?: "not a tour file")
        }
    }

    /**
     * Gson ends a syntax error with a line pointing programmers at its troubleshooting page ("See https://github.com/
     * google/gson/…"): no help to an author fixing their file, and wider than the tool window.
     */
    private fun withoutHelpLink(reason: String): String = reason.replace(HELP_LINK, "").trim()

    private val HELP_LINK = Regex("""\s*See https?://\S+\s*$""")

    fun write(notes: TourNotes): String {
        val top = JsonObject()
        if (notes.about.isNotBlank()) top.addProperty("about", notes.about)
        top.add("notes", JsonArray().apply {
            notes.notes.forEach { note ->
                add(JsonObject().apply {
                    addProperty("file", note.file)
                    note.member?.let { addProperty("member", it) }
                    addProperty("label", note.label)
                    addProperty("note", note.text)
                })
            }
        })
        return gson.toJson(top).replace("\r\n", "\n") + "\n"
    }

    /** `shop.Prices#price()` → "Prices.price()"; a note on a whole file is named by its path. */
    fun label(file: String, member: String?): String =
        member?.let { "${it.substringBefore('#').substringAfterLast('.')}.${it.substringAfter('#')}" } ?: file

    private fun JsonObject.string(name: String): String? {
        val value: JsonElement = get(name) ?: return null
        return if (value.isJsonPrimitive && value.asJsonPrimitive.isString) value.asString else null
    }

    private fun JsonArray?.orEmpty(): List<JsonElement> = this?.toList() ?: emptyList()
}
