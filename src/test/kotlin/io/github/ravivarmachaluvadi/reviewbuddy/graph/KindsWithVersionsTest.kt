package io.github.ravivarmachaluvadi.reviewbuddy.graph

import com.intellij.psi.PsiClass
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiEnumConstantInitializer
import com.intellij.psi.PsiJavaFile
import com.intellij.psi.PsiMethod
import com.intellij.psi.util.PsiTreeUtil
import com.intellij.testFramework.fixtures.LightJavaCodeInsightFixtureTestCase

/**
 * Phase 7k: kinds of calls that large projects are full of. For each, a small case and what Java's rules say about it, written before
 * the plugin was asked: every step between the case's methods, and no other one. The walk down, the walk up and "Flow from here"
 * are asked the same question and have to give the same steps. These need the rules of phase 7j too, so they came with the join.
 */
class KindsWithVersionsTest : LightJavaCodeInsightFixtureTestCase() {

    override fun getProjectDescriptor() = SpringStubs.projectDescriptor

    private fun code(text: String, path: String = "shop/Case.java"): PsiJavaFile {
        val head = if (text.trimStart().startsWith("package")) "" else "package shop;\nimport java.util.*;\nimport java.util.function.*;\nimport java.util.concurrent.*;\nimport org.springframework.web.bind.annotation.*;\n"
        return myFixture.addFileToProject(path, head + text.trimIndent()) as PsiJavaFile
    }

    /** `shop.Web#run(int)` as `Web.run(int)`. */
    private fun name(node: MethodNode) = node.key.removePrefix("shop.").replace('#', '.')

    private fun methods(vararg files: PsiJavaFile) = files.flatMap { PsiTreeUtil.findChildrenOfType(it, PsiMethod::class.java) }

    /** Every step between methods, as the three walks see it: "caller → called · when". */
    private fun assertSteps(expected: String, vararg files: PsiJavaFile) {
        val wanted = expected.trimIndent().lines().filter(String::isNotBlank).sorted().joinToString("\n")
        val methods = methods(*files)
        fun line(from: MethodNode, to: MethodNode, under: List<Condition>) = "${name(from)} → ${name(to)}" + if (under.isEmpty()) "" else " · " + under.joinToString(" › ") { it.full }

        val down = methods.flatMap { method ->
            val graph = CallGraphBuilder(project, GraphLimits(calleeDepth = 1))
            val from = CallTargets.node(method)
            graph.calleesDown(method).filterNot { it.method.outsideProject }.flatMap { to -> graph.conditions.getValue(from.key to to.method.key).map { line(from, to.method, it) } }
        }
        assertEquals("down", wanted, down.sorted().joinToString("\n"))

        val here = methods.flatMap { method ->
            val found = LinkedHashSet<String>()
            fun visit(events: List<SeqEvent>) {
                for (event in events) when (event) {
                    is SeqCall -> if (!event.method.outsideProject && !event.recursive) found += line(CallTargets.node(method), event.method, event.under)
                    is SeqBlock -> event.branches.forEach { visit(it.events) }
                    is SeqSend -> Unit
                }
            }
            visit(CallSequenceBuilder(project, 1).build(method).events)
            found
        }
        assertEquals("Flow from here", wanted, here.sorted().joinToString("\n"))

        // A call of an interface's method is a call of the versions it can run
        val up = methods.filterNot { CallTargets.isAbstract(it) && CallTargets.implementationsOf(it).isNotEmpty() }.flatMap { method ->
            val graph = CallGraphBuilder(project)
            val code = CallGraphBuilder.MethodCode(method)
            graph.callers(code).filter { it.code is CallGraphBuilder.MethodCode }.flatMap { caller -> graph.conditions(caller, code).map { line(caller.code.node, code.node, it) } }
        }
        assertEquals("up", wanted, up.sorted().joinToString("\n"))
    }

    private fun method(file: PsiElement, name: String): PsiMethod =
        PsiTreeUtil.findChildrenOfType(file, PsiMethod::class.java).filter { "${className(it.containingClass)}.${it.name}" == name }.let { found -> found.singleOrNull() ?: error("$name: ${found.size}") }

    private fun className(cls: PsiClass?) = if (cls is PsiEnumConstantInitializer) "${cls.enumConstant.containingClass?.name}.${cls.enumConstant.name}" else cls?.name

    /** The ways from entry points to a method, as the Flows tab has them. */
    private fun up(file: PsiElement, name: String): List<String> =
        CallGraphBuilder(project).callersUp(method(file, name)).entryPaths.map { path -> "${path.entryPoint.label}: " + path.methods.joinToString(" → ") { it.display } }.sorted()

    /** The same from "How work gets here". */
    private fun ways(file: PsiElement, name: String): List<String> =
        WayFinder(project).find(method(file, name)).ways.filter { it.entryPoint != null }.map { way -> "${way.entryPoint!!.label}: " + way.methods.joinToString(" → ") { it.display } }.sorted()

    private fun lines(events: List<SeqEvent>, indent: String = ""): List<String> = events.flatMap { event ->
        when (event) {
            is SeqCall -> listOf(indent + event.method.display + if (event.recursive) " (again)" else "") + lines(event.inner, "$indent  ")
            is SeqSend -> listOf("${indent}sends to ${event.send.message.text}")
            is SeqBlock -> event.branches.flatMap { listOf("$indent[${it.label}]") + lines(it.events, "$indent  ") }
        }
    }

    /** What "Flow from here" draws below a method, in run order. */
    private fun assertRuns(expected: String, file: PsiElement, name: String, depth: Int = 6) =
        assertEquals(expected.trimIndent(), lines(CallSequenceBuilder(project, depth).build(method(file, name)).events).joinToString("\n"))

    fun testAnEnumsConstantsWithBodies() {
        val file = code(
            """
            enum Op {
                ADD { int go() { return add(); } }, SUB { int go() { return 2 + 1; } }, NONE;
                int go() { return 0 + 1; }
                static int add() { return 1 + 1; }
            }
            class Calc {
                int any(Op op) { return op.go(); }
                int one() { return Op.ADD.go(); }
                int plain() { return Op.NONE.go(); }
            }
            """,
        )
        val steps = CallGraphBuilder(project, GraphLimits(calleeDepth = 1))
        fun runs(name: String) = steps.calleesDown(method(file, name)).map { it.method.display }
        assertEquals(listOf("Op.go", "Op.ADD.go", "Op.SUB.go"), runs("Calc.any"))
        assertEquals("the constant is named", listOf("Op.ADD.go"), runs("Calc.one"))
        assertEquals("the constant without a body has the enum's own", listOf("Op.go"), runs("Calc.plain"))
        assertEquals(listOf("Op.add"), runs("Op.ADD.go"))
    }

    fun testRecords() {
        val file = code(
            """
            record Range(int low, int high) {
                Range { check(low, high); }
                Range(int high) { this(0, high); }
                static void check(int a, int b) { }
                public int low() { return limit(low); }
                int limit(int a) { return a + 1; }
            }
            class Web { int run() { return new Range(5).low(); } }
            """,
        )
        assertSteps(
            """
            Range.Range(int,int) → Range.check(int,int)
            Range.Range(int) → Range.Range(int,int)
            Range.low() → Range.limit(int)
            Web.run() → Range.Range(int)
            Web.run() → Range.low()
            """,
            file,
        )
    }

    /** `close()` runs the version of the resource's own class: a sister class's never, a child's when the type allows one. */
    fun testATryBlockClosesOnlyWhatItCanHold() {
        val file = code(
            """
            class Base implements AutoCloseable { public void close() { free(); } void free() { } }
            class Plain extends Base { }
            class Net extends Base { public void close() { hangUp(); } void hangUp() { } }
            @RestController class Web {
                @GetMapping("/plain") void plain() { try (Plain p = new Plain()) { } }
                @GetMapping("/any") void any(Base given) { try (Base b = given) { } }
                @GetMapping("/some") void some(Base given, AutoCloseable other) throws Exception { try (AutoCloseable c = other) { } }
                <T extends Plain> void typed(T given) { try (T t = given) { } }
            }
            """,
        )
        assertSteps(
            """
            Base.close() → Base.free()
            Net.close() → Net.hangUp()
            Web.plain() → Base.close()
            Web.typed(T) → Base.close()
            Web.any(Base) → Base.close() · one of these runs: Base, Net
            Web.any(Base) → Net.close() · one of these runs: Base, Net
            """,
            file,
        )
        assertEquals(listOf("GET /any: Web.any → Net.close → Net.hangUp"), up(file, "Net.hangUp"))
        assertEquals(listOf("GET /any: Web.any → Net.close → Net.hangUp"), ways(file, "Net.hangUp"))
    }

    /** At the limit, callers the walk has been at already are nothing that is left out. */
    fun testTheLimitIsSaidOnlyWhenACallerIsLeftOut() {
        val file = code(
            """
            class Work { void end() { } void step() { end(); again(); } void again() { step(); } }
            @RestController class Web { Work work; @GetMapping("/go") void go() { work.step(); } }
            """,
        )
        fun walk(depth: Int) = CallGraphBuilder(project, GraphLimits(callerDepth = depth)).callersUp(method(file, "Work.end"))
        assertEquals(listOf("GET /go"), walk(2).entryPaths.map { it.entryPoint.label })
        assertFalse("again() is called by step() only, which was looked at", walk(2).cutAtDepth)
        assertTrue("the callers of step() aren't looked at", walk(1).cutAtDepth)
    }

    /** The same for a circle on an object that is known: the walk has been at it on that object. */
    fun testACircleOnAKnownObjectIsNothingLeftOut() {
        val file = code(
            """
            abstract class Base { void go() { work(); again(); } void again() { go(); } abstract void work(); }
            class One extends Base { void work() { } }
            class Two extends Base { void work() { } }
            """,
        )
        assertFalse(CallGraphBuilder(project, GraphLimits(callerDepth = 2)).callersUp(method(file, "One.work")).cutAtDepth)
    }
}
