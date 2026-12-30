package io.github.ravivarmachaluvadi.reviewbuddy.hints

import com.intellij.openapi.components.service
import com.intellij.openapi.progress.ProgressManager
import com.intellij.openapi.project.Project
import io.github.ravivarmachaluvadi.reviewbuddy.changes.ChangeMap
import io.github.ravivarmachaluvadi.reviewbuddy.changes.ImportanceGroups
import io.github.ravivarmachaluvadi.reviewbuddy.dependencies.DependencyHints
import io.github.ravivarmachaluvadi.reviewbuddy.dependencies.GradleHints
import io.github.ravivarmachaluvadi.reviewbuddy.dependencies.LocalGradleCache
import io.github.ravivarmachaluvadi.reviewbuddy.dependencies.LocalMavenRepository
import io.github.ravivarmachaluvadi.reviewbuddy.diff.BranchDiffService
import io.github.ravivarmachaluvadi.reviewbuddy.diff.FileChangeStatus
import io.github.ravivarmachaluvadi.reviewbuddy.graph.CallerCounter
import io.github.ravivarmachaluvadi.reviewbuddy.graph.NamedMethods
import io.github.ravivarmachaluvadi.reviewbuddy.graph.NoEntryPoint
import io.github.ravivarmachaluvadi.reviewbuddy.hints.rules.ChangedText
import io.github.ravivarmachaluvadi.reviewbuddy.hints.rules.Code
import io.github.ravivarmachaluvadi.reviewbuddy.hints.rules.ConfigKeyRule
import io.github.ravivarmachaluvadi.reviewbuddy.hints.rules.EmptyCatchRule
import io.github.ravivarmachaluvadi.reviewbuddy.hints.rules.HintRule
import io.github.ravivarmachaluvadi.reviewbuddy.hints.rules.KafkaRule
import io.github.ravivarmachaluvadi.reviewbuddy.hints.rules.KeysBefore
import io.github.ravivarmachaluvadi.reviewbuddy.hints.rules.MigrationRule
import io.github.ravivarmachaluvadi.reviewbuddy.hints.rules.OutboundCallRule
import io.github.ravivarmachaluvadi.reviewbuddy.hints.rules.ParentClasses
import io.github.ravivarmachaluvadi.reviewbuddy.hints.rules.PublicMethodDeletedRule
import io.github.ravivarmachaluvadi.reviewbuddy.hints.rules.PublicSignatureRule
import io.github.ravivarmachaluvadi.reviewbuddy.hints.rules.RepositoryQueryRule
import io.github.ravivarmachaluvadi.reviewbuddy.hints.rules.TransactionalRule
import io.github.ravivarmachaluvadi.reviewbuddy.psi.ChangeKind
import io.github.ravivarmachaluvadi.reviewbuddy.psi.ChangedMember
import io.github.ravivarmachaluvadi.reviewbuddy.psi.MemberType
import io.github.ravivarmachaluvadi.reviewbuddy.psi.readPsi
import io.github.ravivarmachaluvadi.reviewbuddy.psi.readPsiInSmartMode
import java.nio.file.Path

/**
 * Runs the risk rules over a branch's changes. Test code is never checked: the hints are about what runs in production.
 *
 * The rules read both versions of each file from its text alone, so they work before IntelliJ has indexed the project.
 * Only the caller count of a changed public signature searches the indexes (it waits for them). [beforeCounting] runs once
 * before that, and not at all when nothing is counted.
 */
class HintEngine(private val project: Project, private val beforeCounting: () -> Unit = {}) {

    /** The same count as the gutter markers', so the two never disagree about one method. */
    private val counter = CallerCounter(project)

    private val rules: List<HintRule> = listOf(
        PublicSignatureRule, PublicMethodDeletedRule, TransactionalRule, RepositoryQueryRule, OutboundCallRule, KafkaRule, MigrationRule,
        EmptyCatchRule, ConfigKeyRule,
    )

    /** Reads the texts the rules need from git in one call, then [find]. Not on the UI thread. */
    fun build(root: Path, map: ChangeMap): List<Hint> {
        val inputs = inputs(project, root, map) { path -> rules.any { it.reads(path) } }
        return (find(inputs, keysBefore(root, map, inputs)) + changedVersions(root, map)).sortedWith(order)
    }

    /** What the configuration set at the base. Read only when a changed class asks for a value it didn't ask for before. */
    private fun keysBefore(root: Path, map: ChangeMap, inputs: List<HintInput>): KeysBefore {
        if (inputs.none(ConfigKeyRule::asksForMore)) return KeysBefore(emptyMap())
        val service = project.service<BranchDiffService>()
        val requests = service.filesAt(root, map.diff.mergeBase, KeysBefore::counts).map { map.diff.mergeBase to it }
        return KeysBefore(requests.zip(service.fileTexts(root, requests)).mapNotNull { (request, text) -> text?.let { request.second to it } }.toMap())
    }

    /**
     * Changed versions in the poms (phase 6c-1) and in Gradle's files (6c-2). Unlike the rules, this needs files the branch
     * didn't change: who uses a version is in the other modules' files. They are read as committed, like everything else, and
     * only when a build file of that kind changed.
     */
    private fun changedVersions(root: Path, map: ChangeMap): List<Hint> {
        fun isPom(path: String) = path.substringAfterLast('/') == "pom.xml"
        val kinds = listOf(::isPom, GradleHints::isGradleFile).mapNotNull { isKind ->
            val changed = map.files.map { it.file }.filter { isKind(it.path) && !ImportanceGroups.isTestPath(it.path) && it.status != FileChangeStatus.ADDED }
            if (changed.any { it.status != FileChangeStatus.DELETED }) isKind to changed else null
        }
        if (kinds.isEmpty()) return emptyList()

        val service = project.service<BranchDiffService>()
        val (base, head) = map.diff.mergeBase to map.diff.head
        val paths = service.filesAt(root, head) { path -> kinds.any { (isKind, _) -> isKind(path) } && !ImportanceGroups.isTestPath(path) }
        val requests = paths.map { head to it } + kinds.flatMap { (_, changed) -> changed.map { base to it.basePath } }
        val texts = requests.zip(service.fileTexts(root, requests)).mapNotNull { (request, text) -> text?.let { request to it } }.toMap()
        ProgressManager.checkCanceled()
        val maven = LocalMavenRepository.find()
        val gradle = LocalGradleCache.find()
        return kinds.flatMap { (isKind, changed) ->
            val branch = paths.filter { isKind(it) }.mapNotNull { path -> texts[head to path]?.let { path to it } }.toMap()
            // A file the branch added is in here too: the same text on both sides is never a changed version
            val before = branch - changed.map { it.path }.toSet() + changed.mapNotNull { file -> texts[base to file.basePath]?.let { file.basePath to it } }
            val moved = changed.filter { it.status != FileChangeStatus.DELETED }.associate { it.path to it.basePath }
            if (isKind("pom.xml")) DependencyHints.find(before, branch, moved, maven)
            else GradleHints.find(before, branch, moved) { group, artifact, version -> maven.pom(group, artifact, version) ?: gradle.pom(group, artifact, version) }
        }
    }

    private val order = compareBy<Hint>({ it.kind.ordinal }, { it.path }, { it.line ?: it.baseLine ?: -1 })

    /** Runs every rule over [files], ordered by rule, then file, then line. */
    fun find(files: List<HintInput>): List<Hint> = find(files, KeysBefore(emptyMap()))

    private fun find(files: List<HintInput>, keysBefore: KeysBefore): List<Hint> {
        val checked = files.filterNot { ImportanceGroups.isTestPath(it.path) }
        val found = readPsi {
            val parents = ParentClasses(project)
            checked.flatMap { input ->
                ProgressManager.checkCanceled()
                val file = ChangedText(project, input, parents, checked, keysBefore)
                rules.flatMap { it.check(file) }
            }
        }
        val deleted = checked.flatMap { file -> file.members.filter { it.type == MemberType.METHOD && it.kind == ChangeKind.DELETED }.map { file to it } }
        fun counts(hint: Hint) = hint.kind == HintKind.PUBLIC_SIGNATURE && hint.member != null
        if (deleted.isNotEmpty() || found.any(::counts)) beforeCounting()
        return (found.map { if (counts(it)) it.copy(callers = counter.count(it.member!!)) else it } + deleted.mapNotNull { (file, member) -> stillNamed(file, member) })
            .sortedWith(order)
    }

    /** A deleted method that a call by reflection still names (phase 8c): nothing else tells. */
    private fun stillNamed(file: HintInput, member: ChangedMember): Hint? {
        val places = readPsiInSmartMode(project) { NamedMethods.placesOfDeleted(project, member.classFqn, member.name, member.signature.count { it == ',' } + if ("()" in member.signature) 0 else 1) }
        if (places.isEmpty()) return null
        return Hint(HintKind.NAMED_METHOD_DELETED, "${Code.describe(member)} deleted · ${NoEntryPoint.named(member.name, places)}", file.path, null, member.baseLine, member, basePath = file.basePath)
    }

    companion object {
        /**
         * The changed main-code files of [map], with both texts, as committed, of those whose path [reads] accepts: all in one
         * call to git.
         */
        fun inputs(project: Project, root: Path, map: ChangeMap, reads: (String) -> Boolean): List<HintInput> {
            val files = map.files.filter { !it.file.binary && !ImportanceGroups.isTestPath(it.file.path) }
            val requests = files
                .filter { review -> reads(review.file.path) || reads(review.file.basePath) }
                .flatMap { review ->
                    listOfNotNull(
                        (map.diff.mergeBase to review.file.basePath).takeIf { review.file.status != FileChangeStatus.ADDED },
                        (map.diff.head to review.file.path).takeIf { review.file.status != FileChangeStatus.DELETED },
                    )
                }
            val texts = requests.zip(project.service<BranchDiffService>().fileTexts(root, requests)).toMap()
            return files.map { review ->
                HintInput(
                    path = review.file.path,
                    basePath = review.file.basePath,
                    status = review.file.status,
                    baseText = texts[map.diff.mergeBase to review.file.basePath],
                    branchText = texts[map.diff.head to review.file.path],
                    members = review.members,
                )
            }
        }
    }
}
