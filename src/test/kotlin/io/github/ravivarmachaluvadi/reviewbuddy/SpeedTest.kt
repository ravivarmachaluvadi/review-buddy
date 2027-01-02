package io.github.ravivarmachaluvadi.reviewbuddy

import com.intellij.openapi.command.WriteCommandAction
import com.intellij.openapi.components.service
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.util.Disposer
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.psi.JavaPsiFacade
import com.intellij.psi.PsiDocumentManager
import com.intellij.psi.PsiManager
import com.intellij.psi.search.GlobalSearchScope
import com.intellij.testFramework.PlatformTestUtil
import com.intellij.testFramework.fixtures.LightJavaCodeInsightFixtureTestCase
import io.github.ravivarmachaluvadi.reviewbuddy.diagram.FlowFromHere
import io.github.ravivarmachaluvadi.reviewbuddy.diagram.FromHere
import io.github.ravivarmachaluvadi.reviewbuddy.graph.CallGraphBuilder
import io.github.ravivarmachaluvadi.reviewbuddy.graph.CallerWalk
import io.github.ravivarmachaluvadi.reviewbuddy.graph.SpringStubs
import io.github.ravivarmachaluvadi.reviewbuddy.graph.WayFinder
import io.github.ravivarmachaluvadi.reviewbuddy.graph.Ways
import io.github.ravivarmachaluvadi.reviewbuddy.psi.ChangeKind
import io.github.ravivarmachaluvadi.reviewbuddy.psi.ChangedMember
import io.github.ravivarmachaluvadi.reviewbuddy.psi.MemberType
import io.github.ravivarmachaluvadi.reviewbuddy.review.ReviewState
import io.github.ravivarmachaluvadi.reviewbuddy.review.ReviewTicks
import io.github.ravivarmachaluvadi.reviewbuddy.review.Tickable

/**
 * Phase 4j-1: how long the two things that run again after every edit take on very large code: drawing "Flow from here"
 * (3b-1 tested only that it stops at 500 calls) and re-checking the Reviewed ticks (2b: "it felt instant, but it wasn't
 * timed"). Each prints its times ("SPEED …", in the test's output) and fails only far above what was measured on
 * 21 Dec 2026, so it catches code that became many times slower, not a busy PC.
 */
class SpeedTest : LightJavaCodeInsightFixtureTestCase() {

    override fun getProjectDescriptor() = SpringStubs.projectDescriptor

    /** One method of about 2,000 lines whose calls stay under the 500-call limit: all of them are walked and drawn. */
    fun testDrawingAVeryLongMethod() {
        val file = addBigMethod("Long", blocks = 80, plainLines = 17)
        val (first, again) = timeDrawing("Long", file)
        println("SPEED very long method: ${lineCount(file)} lines, ${first.second.size}; first draw ${first.first} ms, redraws after an edit $again ms")
        assertTrue("about 2,000 lines: ${lineCount(file)}", lineCount(file) in 1_800..2_300)
        assertFalse("every call is drawn: ${first.second.size}", "stopped at" in first.second.size)
        assertWithin(first.first, again)
    }

    /** Twice the calls that fit: the walk stops at the limit, and the time stops growing with it. */
    fun testDrawingAMethodWithMoreCallsThanTheLimit() {
        val file = addBigMethod("Wide", blocks = 250, plainLines = 2)
        val (first, again) = timeDrawing("Wide", file)
        println("SPEED method over the call limit: ${lineCount(file)} lines, ${first.second.size}; first draw ${first.first} ms, redraws after an edit $again ms")
        assertTrue("it stopped at the limit: ${first.second.size}", "stopped at 500 calls" in first.second.size)
        assertWithin(first.first, again)
    }

    /**
     * Phase 7m, flowable #4206: a `Command<T>` with hundreds of versions, all run by one executor. For each of them every other
     * one was asked again whether its types fit, and the flows weren't there after 8 minutes.
     */
    fun testAnInterfaceWithHundredsOfVersions() {
        val versions = 400
        fun add(name: String, code: String) = myFixture.addFileToProject("big/$name.java", "package big;\n$code")
        add("Command", "public interface Command<T> { T execute(int context); }")
        add("Entry", "public class Entry { }")
        add("Store", "public class Store { public int save(int x) { int y = x * 2; return y + 1; } }")
        add("Executor", "public class Executor { public <T> T run(Command<T> command) { T made = command.execute(1); return made; } public <T> T again(Command<T> command) { T made = command.execute(2); return made; } }")
        for (i in 0 until versions) {
            add("Command$i", "public class Command$i implements Command<${if (i % 2 == 0) "Entry" else "java.util.List<Entry>"}> { Store store; public ${if (i % 2 == 0) "Entry" else "java.util.List<Entry>"} execute(int context) { store.save($i); return null; } }")
        }
        for (i in 0 until 45) add("Start$i", "public class Start$i { Executor executor; public static void main(String[] args) { new Start$i().go(); } void go() { executor.run(new Command$i()); } }")
        val save = JavaPsiFacade.getInstance(project).findClass("big.Store", GlobalSearchScope.projectScope(project))!!.methods.single { it.name == "save" }
        lateinit var walk: CallerWalk
        val took = quickest { walk = CallGraphBuilder(project).callersUp(save) }
        println("SPEED an interface with $versions versions: $took ms")
        assertEquals(listOf("Executor.again"), walk.dynamicTops.map { it.display })
        assertEquals(45, walk.entryPaths.size)
        assertTrue("took $took ms", took < AGAIN_LIMIT_MS)
        lateinit var ways: Ways
        val waysTook = quickest { ways = WayFinder(project).find(save) }
        println("SPEED every way through an interface with $versions versions: $waysTook ms")
        assertEquals(45, ways.entryLabels.size) // with the versions just under the 500 methods it looks at
        assertFalse(ways.searchCut)
        assertTrue("the ways took $waysTook ms", waysTook < AGAIN_LIMIT_MS)
    }

    /** Too slow only when it is slow three times, each from the start: once can be the machine, as on the Intel Macs of GitHub. */
    private fun quickest(work: () -> Unit): Long {
        var best = time(work)
        repeat(2) {
            if (best < AGAIN_LIMIT_MS || best > 4 * AGAIN_LIMIT_MS) return best // so slow is never the machine
            PsiManager.getInstance(project).dropPsiCaches()
            best = minOf(best, time(work))
        }
        return best
    }

    /** A branch with 400 changed methods in 40 files, all ticked: the re-check after an edit fingerprints every one. */
    fun testReCheckingTheTicksOfABigBranch() {
        project.service<ReviewState>().loadState(ReviewState.Data())
        val members = (0 until 40).flatMap { c ->
            val methods = (0 until 10).joinToString("\n") { m ->
                "    public int m$m(int x) {\n" + (0 until 30).joinToString("\n") { "        x = x + helper(x, $it) * $m;" } + "\n        return x;\n    }"
            }
            myFixture.addFileToProject("big/Service$c.java", "package big;\npublic class Service$c {\n$methods\n    int helper(int a, int b) { return a + b; }\n}\n")
            (0 until 10).map { m -> ChangedMember(MemberType.METHOD, "big.Service$c", "m$m", "m$m(int)", "big.Service$c#m$m(int)", ChangeKind.MODIFIED, 2, 2) }
        }
        val parent = Disposer.newDisposable(testRootDisposable, "ticks")
        val ticks = ReviewTicks(project, parent)
        val items = members.map { Tickable.Member(it) }
        val first = time { ticks.track("feature/big", items); settle(ticks) }
        ticks.tick(members.map { it.key })
        settle(ticks)
        assertEquals(400, ticks.reviewedCount(members.map { it.key }))

        val file = myFixture.findFileInTempDir("big/Service7.java")!!
        val again = (1..3).map { n ->
            edit(file) { it.replaceFirst("return x;", "return x + $n - $n;") } // the first method not edited yet
            time { ticks.track("feature/big", items); settle(ticks) } // the same work the timer starts after an edit
        }
        println("SPEED re-checking ticks: 400 methods of 32 lines in 40 files; first ${first} ms, after an edit $again ms")
        assertEquals("the 3 edited methods lost their ticks, the others kept theirs", 397, ticks.reviewedCount(members.map { it.key }))
        assertWithin(first, again)
    }

    private fun assertWithin(first: Long, again: List<Long>) {
        assertTrue("first: $first ms", first < FIRST_LIMIT_MS)
        assertTrue("again after an edit: $again ms", again.sorted()[1] < AGAIN_LIMIT_MS) // the middle one: one slow run is the PC
    }

    /**
     * A method `top` made of [blocks] blocks, each an `if` with a loop in it, 4 calls and [plainLines] lines without calls;
     * two of the calls go one level further down.
     */
    private fun addBigMethod(name: String, blocks: Int, plainLines: Int): VirtualFile {
        val body = (0 until blocks).joinToString("\n") { b ->
            """
            |        if (load(x, $b) > $b) {
            |            for (int i = 0; i < x; i++) {
            |                sum += store.find(i, "$b");
            |            }
            |            sum += price(sum);
            |        } else {
            |            sum -= discount(sum, x);
            |        }
            """.trimMargin() + "\n" + (0 until plainLines).joinToString("\n") { "        sum = sum * 31 + (x ^ $it);" }
        }
        myFixture.addFileToProject(
            "big/$name.java",
            """
            |package big;
            |public class $name {
            |    private final ${name}Store store = new ${name}Store();
            |    public int top(int x) {
            |        int sum = 0;
            |$body
            |        return sum;
            |    }
            |    private int load(int a, int b) { int c = a * b; return c + 1; }
            |    private int price(int a) { int c = a * 3; return c + 1; }
            |    private int discount(int a, int b) { int c = a - b; return c + 1; }
            |}
            """.trimMargin(),
        )
        myFixture.addFileToProject("big/${name}Store.java", "package big; public class ${name}Store { int find(int i, String s) { int c = i + s.length(); return c * 2; } }")
        return myFixture.findFileInTempDir("big/$name.java")!!
    }

    /** The first drawing with its time, then the times of three more, each after an edit in the method (which drops IntelliJ's caches). */
    private fun timeDrawing(name: String, file: VirtualFile): Pair<Pair<Long, FromHere>, List<Long>> {
        fun draw(): Pair<Long, FromHere> {
            val method = JavaPsiFacade.getInstance(project).findClass("big.$name", GlobalSearchScope.projectScope(project))!!.methods.single { it.name == "top" }
            val started = System.nanoTime()
            val drawn = FlowFromHere.draw(project, method)
            return (System.nanoTime() - started) / 1_000_000 to drawn
        }
        val first = draw()
        val again = (1..3).map { n ->
            edit(file) { it.replaceFirst("int sum = ", "int sum = $n + ") }
            draw().first
        }
        return first to again
    }

    private fun edit(file: VirtualFile, change: (String) -> String) {
        val document = FileDocumentManager.getInstance().getDocument(file)!!
        WriteCommandAction.runWriteCommandAction(project) {
            document.setText(change(document.text))
            PsiDocumentManager.getInstance(project).commitAllDocuments()
        }
    }

    private fun lineCount(file: VirtualFile): Int = String(file.contentsToByteArray()).lines().size

    private fun time(work: () -> Unit): Long {
        val started = System.nanoTime()
        work()
        return (System.nanoTime() - started) / 1_000_000
    }

    private fun settle(ticks: ReviewTicks) = PlatformTestUtil.waitWithEventsDispatching("the ticks never settled", { !ticks.isBusy }, 60)

    private companion object {
        /** About 10 times the slowest of 4 runs (2.0 s for a first drawing, 1.1 s for a redraw or a re-check after an edit). */
        const val FIRST_LIMIT_MS = 20_000L
        const val AGAIN_LIMIT_MS = 10_000L
    }
}
