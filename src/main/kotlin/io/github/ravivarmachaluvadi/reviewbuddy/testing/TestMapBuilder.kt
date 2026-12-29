package io.github.ravivarmachaluvadi.reviewbuddy.testing

import com.intellij.openapi.progress.ProgressManager
import com.intellij.openapi.project.Project
import com.intellij.psi.PsiMethod
import io.github.ravivarmachaluvadi.reviewbuddy.changes.ChangeMap
import io.github.ravivarmachaluvadi.reviewbuddy.changes.FileReview
import io.github.ravivarmachaluvadi.reviewbuddy.changes.ImportanceGroups
import io.github.ravivarmachaluvadi.reviewbuddy.hints.HintEngine
import io.github.ravivarmachaluvadi.reviewbuddy.hints.HintInput
import io.github.ravivarmachaluvadi.reviewbuddy.hints.rules.ChangedText
import io.github.ravivarmachaluvadi.reviewbuddy.psi.ChangeKind
import io.github.ravivarmachaluvadi.reviewbuddy.psi.ChangedMember
import io.github.ravivarmachaluvadi.reviewbuddy.psi.MemberLocator
import io.github.ravivarmachaluvadi.reviewbuddy.psi.readPsi
import io.github.ravivarmachaluvadi.reviewbuddy.psi.readPsiInSmartMode
import io.github.ravivarmachaluvadi.reviewbuddy.sql.MapperLinks
import io.github.ravivarmachaluvadi.reviewbuddy.sql.MapperStatement
import java.nio.file.Path

/**
 * Works out what to test on a branch (phase 7a): for each changed method and query of the main code the nearest tests that
 * reach it ([TestFinder]), and what a test should try ([TestPoints]). Searches the indexes: off the UI thread, or in a test.
 */
class TestMapBuilder(private val project: Project) {

    /** Reads the texts of the changed Java files from git in one call. */
    fun build(root: Path, map: ChangeMap): TestMap = build(map, HintEngine.inputs(project, root, map) { it.endsWith(".java") })

    fun build(map: ChangeMap, inputs: List<HintInput>): TestMap {
        val points = LinkedHashMap<String, List<TestPoint>>()
        for (input in inputs) {
            ProgressManager.checkCanceled()
            points += readPsi { TestPoints.of(ChangedText(project, input)) }
        }
        val finder = TestFinder(project)
        val methods = LinkedHashMap<String, MethodTests?>()
        for (file in map.files) {
            if (ImportanceGroups.isTestPath(file.file.path)) continue
            for (member in file.members) {
                if (member.kind == ChangeKind.DELETED || member.kind == ChangeKind.MECHANICAL) continue
                ProgressManager.checkCanceled()
                // One read action per method, as for the flows: typing restarts only the one being looked at
                when {
                    member.isMethod -> readPsiInSmartMode(project) {
                        val method = MemberLocator.findInProject(project, member) as? PsiMethod
                        // A method with neither a body nor a query (an interface's) has nothing a test could run
                        val runs = method == null || method.body != null || member.key in points
                        runs to method?.takeIf { runs }?.let(finder::find)
                    }.let { (runs, tests) -> if (runs) methods[member.key] = tests }
                    member.isStatement -> {
                        if (member.key !in points) points[member.key] = listOf(TestPoints.query(member))
                        methods[member.key] = readPsiInSmartMode(project) { statement(file, member, finder) }
                    }
                }
            }
        }
        return TestMap(methods, points, readPsiInSmartMode(project) { TestFinder.hasTestCode(project) })
    }

    /**
     * A statement of a mapper XML file runs when its mapper method is called; a `<sql>` fragment when that of a statement
     * that includes it is. The nearest of their tests; null when the project has no such method.
     */
    private fun statement(file: FileReview, member: ChangedMember, finder: TestFinder): MethodTests? {
        val mapper = file.mapperFile
        val ids = if (mapper != null && mapper.statement(member.name)?.tag == "sql") MapperLinks.including(mapper, member.name).map { it.id } else listOf(MapperStatement.id(member.name))
        val found = ids.flatMap { MapperLinks.methods(project, member.classFqn, it) }.map(finder::find)
        val nearest = found.filter { it.found }.minOfOrNull { it.steps } ?: return if (found.isEmpty()) null else MethodTests(cut = found.any { it.cut })
        return MethodTests(found.filter { it.found && it.steps == nearest }.flatMap { it.tests }.distinctBy { it.key }.sortedBy { it.display }, nearest)
    }
}
