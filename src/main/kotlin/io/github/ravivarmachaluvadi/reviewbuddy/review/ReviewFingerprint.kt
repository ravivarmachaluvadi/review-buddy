package io.github.ravivarmachaluvadi.reviewbuddy.review

import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.vfs.VfsUtilCore
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.psi.PsiClass
import io.github.ravivarmachaluvadi.reviewbuddy.psi.ChangedMember
import io.github.ravivarmachaluvadi.reviewbuddy.psi.JavaMembers
import io.github.ravivarmachaluvadi.reviewbuddy.psi.MemberLocator
import io.github.ravivarmachaluvadi.reviewbuddy.psi.MemberType
import io.github.ravivarmachaluvadi.reviewbuddy.sql.MapperStatements
import io.github.ravivarmachaluvadi.reviewbuddy.sql.MapperXml
import java.security.MessageDigest

/**
 * A fingerprint (hash) of a changed member's code as it is now in the project, unsaved edits included once IntelliJ has
 * parsed them. Whitespace between tokens is left out, so reformatting doesn't change it (the same rule as the Mechanical
 * label); any other edit, a comment included, does.
 */
object ReviewFingerprint {

    /** The fingerprint of a member that isn't in the project (deleted on the branch), so a deletion can be ticked too. */
    const val ABSENT = "absent"

    /** For everything in one commit, whose code can't change. */
    const val AT_COMMIT = "commit"

    /**
     * The fingerprint of a whole file (a mapper XML, a config file: a Tour step with no member to stop at), unsaved edits
     * included. A text file's whitespace is left out, as above, so reformatting keeps the tick; a binary file's bytes
     * count as they are. [ABSENT] when the file isn't there (deleted on the branch). Call inside a read action.
     */
    fun ofFile(file: VirtualFile?): String {
        if (file == null || !file.isValid || file.isDirectory) return ABSENT
        val bytes = if (file.fileType.isBinary) {
            file.contentsToByteArray()
        } else {
            val text = FileDocumentManager.getInstance().getCachedDocument(file)?.text ?: VfsUtilCore.loadText(file)
            text.filterNot(Char::isWhitespace).toByteArray(Charsets.UTF_8)
        }
        return hash(bytes)
    }

    /**
     * The fingerprint of one SQL statement of a mapper XML [file] (phase 4f), unsaved edits included: its own text with
     * whitespace left out, so an edit to another statement, or reformatting, keeps its tick. [ABSENT] when the file or
     * the statement isn't there. Call inside a read action.
     */
    fun ofStatement(file: VirtualFile?, member: ChangedMember): String {
        if (file == null || !file.isValid || file.isDirectory) return ABSENT
        return ofStatement(FileDocumentManager.getInstance().getCachedDocument(file)?.text ?: VfsUtilCore.loadText(file), member)
    }

    /** The same, from the file's [text]. */
    fun ofStatement(text: String?, member: ChangedMember): String {
        val statement = MapperXml.parse(text)?.statement(member.name) ?: return ABSENT
        return hash(MapperStatements.tokens(statement.text).joinToString("\u0000").toByteArray(Charsets.UTF_8))
    }

    private fun hash(bytes: ByteArray): String = MessageDigest.getInstance("SHA-256").digest(bytes).take(12).joinToString("") { "%02x".format(it) }

    /** Call inside a read action, in smart mode: the member is found through the project's indexes. */
    fun of(project: Project, member: ChangedMember): String {
        val psi = MemberLocator.findInProject(project, member) ?: return ABSENT
        // A class's own code only (annotations, declaration, braces): its members have ticks of their own
        val tokens = if (member.type == MemberType.CLASS && psi is PsiClass) JavaMembers.ownTokens(psi) else JavaMembers.tokens(psi)
        return hash(tokens.joinToString("\u0000").toByteArray(Charsets.UTF_8))
    }
}
