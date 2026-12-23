package io.github.ravivarmachaluvadi.reviewbuddy.hints

import com.intellij.testFramework.fixtures.LightJavaCodeInsightFixtureTestCase
import io.github.ravivarmachaluvadi.reviewbuddy.diff.FileChangeStatus
import io.github.ravivarmachaluvadi.reviewbuddy.graph.SpringStubs
import io.github.ravivarmachaluvadi.reviewbuddy.psi.ChangedSymbolMapper
import io.github.ravivarmachaluvadi.reviewbuddy.sql.MapperStatements

/**
 * Shared set-up for the rule tests. Each test makes a base and a branch text, lets phase 1's own mapper find the
 * changed members (exactly as the Overview does), runs the engine and checks the exact hints of one rule, so a wrong
 * extra hint shows up as clearly as a missing one.
 */
abstract class HintTestCase : LightJavaCodeInsightFixtureTestCase() {

    override fun getProjectDescriptor() = SpringStubs.projectDescriptor

    /**
     * One changed file: [base] null means added, [branch] null means deleted. With [inProject] the branch text is also
     * added to the test project (main code at the source root, so packages match folders), so callers can be counted.
     */
    protected fun changed(path: String, base: String?, branch: String?, inProject: Boolean = false, basePath: String = path): HintInput {
        val baseText = base?.trimIndent()
        val branchText = branch?.trimIndent()
        if (inProject && branchText != null) myFixture.addFileToProject(path.removePrefix("src/main/java/"), branchText)
        val members = when {
            path.endsWith(".java") -> ChangedSymbolMapper(project).map(path.substringAfterLast('/'), baseText, branchText).members
            // A mapper XML file's statements, as the change map finds them (phase 4f-1)
            path.endsWith(".xml") -> MapperStatements.map(baseText, branchText)?.members.orEmpty()
            else -> emptyList()
        }
        val status = when {
            base == null -> FileChangeStatus.ADDED
            branch == null -> FileChangeStatus.DELETED
            basePath != path -> FileChangeStatus.RENAMED
            else -> FileChangeStatus.MODIFIED
        }
        return HintInput(path, basePath, status, baseText, branchText, members)
    }

    /** A file the test project holds but the branch didn't change, e.g. a caller. */
    protected fun unchanged(path: String, text: String) {
        myFixture.addFileToProject(path.removePrefix("src/main/java/"), text.trimIndent())
    }

    protected fun all(vararg files: HintInput): List<Hint> = HintEngine(project).find(files.toList())

    /** The text of each hint of [kind], in the engine's order. */
    protected fun hints(kind: HintKind, vararg files: HintInput): List<String> = all(*files).filter { it.kind == kind }.map { it.text }

    /** The same, each with its 1-based line, e.g. "7: Loader.load(String): ...". */
    protected fun hintsWithLines(kind: HintKind, vararg files: HintInput): List<String> =
        all(*files).filter { it.kind == kind }.map { "${it.line?.plus(1)}: ${it.text}" }

    protected fun String.edit(old: String, new: String): String {
        assertTrue("fixture text must contain: $old", contains(old))
        return replace(old, new)
    }
}
