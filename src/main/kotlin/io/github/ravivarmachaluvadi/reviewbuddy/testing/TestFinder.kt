package io.github.ravivarmachaluvadi.reviewbuddy.testing

import com.intellij.ide.highlighter.JavaFileType
import com.intellij.openapi.module.Module
import com.intellij.openapi.module.ModuleUtilCore
import com.intellij.openapi.progress.ProgressManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.psi.JavaPsiFacade
import com.intellij.psi.PsiManager
import com.intellij.psi.PsiMethod
import com.intellij.psi.search.FileTypeIndex
import com.intellij.psi.search.GlobalSearchScope
import com.intellij.psi.util.PsiModificationTracker
import com.intellij.psi.util.PsiUtil
import io.github.ravivarmachaluvadi.reviewbuddy.graph.CallGraphBuilder
import io.github.ravivarmachaluvadi.reviewbuddy.graph.GraphLimits
import io.github.ravivarmachaluvadi.reviewbuddy.graph.ProjectCode
import java.util.IdentityHashMap

/**
 * Finds the nearest tests that reach a method (phase 7a): walks up its callers, in main code and test code, one call at a
 * time, until a level has a test on it. The callers are [CallGraphBuilder]'s, so a call through an interface counts for the
 * implementation, as in the flows; and so does no way on which each call can happen but not on one object (phase 7k). A way that
 * goes through what the test replaces by a mock doesn't count ([Mocks]), nor does one through a class that isn't on the class path of
 * the test's module ([ClassPath]).
 *
 * "No test found" is not "not tested": reflection, a request sent to a URL and tests in other repositories aren't seen.
 *
 * Searches the indexes: each [find] in one read action, in smart mode. One finder serves a whole branch, because the
 * changed methods of a branch share most of their callers.
 */
class TestFinder(private val project: Project, private val depth: Int = GraphLimits.CALLER_DEPTH) {

    private val graph = CallGraphBuilder(project, withTests = true)

    // Kept from one method to the next while no code changes in between: they hold IntelliJ's parsed code
    private var stamp = -1L
    private val callers = HashMap<String, List<CallGraphBuilder.Caller>>()
    private val above = HashMap<String, List<CallGraphBuilder.Reaching>>()
    private val runs = HashMap<String, Boolean>()
    private val mocks = HashMap<String, Mocks>()
    private val sameMocks = HashMap<Mocks, Mocks>() // most tests of a class have the same ones
    private val receivers = IdentityHashMap<CallGraphBuilder.Caller, List<Receiver>>()
    private val classPaths = HashMap<Module?, ClassPath>()

    fun find(method: PsiMethod): MethodTests {
        val now = PsiModificationTracker.getInstance(project).modificationCount
        if (now != stamp) {
            listOf(callers, above, runs, mocks, sameMocks, receivers, classPaths).forEach { it.clear() }
            stamp = now
        }
        return Walk(CallGraphBuilder.MethodCode(method)).nearest()
    }

    /** Code on the way up, and what its object can be there ([CallGraphBuilder.reaching]). */
    private class At(val code: CallGraphBuilder.Code, caller: CallGraphBuilder.Reaching?) {
        val self = caller?.self
        val key = CallGraphBuilder.keyOn(code.node.key, self?.id.orEmpty())
    }

    private inner class Walk(start: CallGraphBuilder.Code) {
        private val start = At(start, null)
        private val asked = HashSet<String>()

        /** Each test met, with the code it calls. */
        private val met = ArrayList<Pair<At, CallGraphBuilder.Caller>>()

        fun nearest(): MethodTests {
            val seen = hashSetOf(start.key)
            var level = listOf(start)
            repeat(depth) {
                val next = ArrayList<At>()
                for (at in level) {
                    ProgressManager.checkCanceled()
                    if (asked.size >= GraphLimits.MOST_METHODS) return reaching() ?: MethodTests(cut = true)
                    asked += at.key
                    for (caller in callersOf(at)) {
                        if (isRun(caller.caller.code)) met += at to caller.caller
                        else At(caller.caller.code, caller).let { if (it.code.node.key !in seen && seen.add(it.key)) next += it }
                    }
                }
                reaching()?.let { return it }
                if (next.isEmpty()) return MethodTests()
                level = next
            }
            return MethodTests(cut = true)
        }

        /**
         * The nearest of the tests met so far that really run [start], along calls none of which the test replaces by a
         * mock, through classes its module has; null when none does.
         */
        private fun reaching(): MethodTests? = met
            .groupBy { (_, test) -> mocks.getOrPut(test.code.node.key) { Mocks.of(test.code).let { sameMocks.getOrPut(it) { it } } } to classPathOf(test.code) }
            .flatMap { (its, tests) ->
                val (mocks, classPath) = its
                val open = tests.filterNot { (_, test) -> mocks.stop(callsOf(test)) }
                val run = if (open.isEmpty()) emptyMap() else runWith(mocks, classPath)
                open.mapNotNull { (called, test) -> run[called.key]?.let { it + 1 to test.code.node } }
            }
            .groupBy({ (steps, _) -> steps }, { (_, test) -> test })
            .minByOrNull { (steps, _) -> steps }
            ?.let { (steps, tests) -> MethodTests(tests.distinctBy { it.key }.sortedBy { it.display }, steps) }

        /** The code walked so far that leads to [start] without a call that [mocks] stop, all of it on [classPath], with how many calls it takes. */
        private fun runWith(mocks: Mocks, classPath: ClassPath): Map<String, Int> {
            if (!classPath.has(start.code)) return emptyMap()
            val found = hashMapOf(start.key to 0)
            val queue = ArrayDeque(listOf(start))
            while (queue.isNotEmpty()) {
                val at = queue.removeFirst()
                if (at.key !in asked) continue
                for (caller in callersOf(at)) {
                    val next = At(caller.caller.code, caller)
                    // The walk went on from it on any object, where it came by that first
                    val key = if (next.key in asked) next.key else next.code.node.key
                    if (!isRun(next.code) && key !in found && classPath.has(next.code) && !mocks.stop(callsOf(caller.caller))) {
                        found[key] = found.getValue(at.key) + 1
                        queue += if (key == next.key) next else At(next.code, null)
                    }
                }
            }
            return found
        }
    }

    private fun callersOf(at: At) = above.getOrPut(at.key) {
        graph.reaching(at.code, at.self, callers.getOrPut(at.code.node.key) { graph.callers(at.code) })
    }

    private fun callsOf(caller: CallGraphBuilder.Caller) = receivers.getOrPut(caller) { caller.references.map(Receiver::of) }

    private fun classPathOf(test: CallGraphBuilder.Code): ClassPath =
        ModuleUtilCore.findModuleForPsiElement(test.element).let { classPaths.getOrPut(it) { ClassPath(it) } }

    /**
     * What is there when the tests of [module] run: its own code, and that of the modules it depends on in any scope, also through others, as
     * the build's import wrote it down. Code that no module has, or a test that is in none, counts as there: nothing is known about it.
     */
    private inner class ClassPath(private val module: Module?) {
        private val scope = module?.let { GlobalSearchScope.moduleRuntimeScope(it, true) }
        private val known = HashMap<VirtualFile, Boolean>()

        /** Two modules can have a class of one name, and [code] can be in either: the one that is there counts for it. */
        fun has(code: CallGraphBuilder.Code): Boolean {
            val file = code.element.containingFile?.virtualFile ?: return true
            if (scope == null || scope.contains(file)) return true
            return known.getOrPut(file) {
                val home = ModuleUtilCore.findModuleForPsiElement(code.element)
                val name = PsiUtil.getTopLevelClass(code.element)?.qualifiedName
                home == null || home == module || name != null && JavaPsiFacade.getInstance(project).findClass(name, scope) != null
            }
        }
    }

    private fun isRun(code: CallGraphBuilder.Code) = runs.getOrPut(code.node.key) { TestCode.runs(code) }

    companion object {
        /** Whether [project] has any Java test code. In a read action, in smart mode. */
        fun hasTestCode(project: Project): Boolean {
            val psi = PsiManager.getInstance(project)
            return !FileTypeIndex.processFiles(JavaFileType.INSTANCE, { file -> psi.findFile(file)?.let(ProjectCode::isTest) != true }, GlobalSearchScope.projectScope(project))
        }
    }
}
