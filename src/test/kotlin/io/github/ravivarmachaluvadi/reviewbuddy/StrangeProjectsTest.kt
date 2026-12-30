package io.github.ravivarmachaluvadi.reviewbuddy

import com.intellij.openapi.components.service
import com.intellij.openapi.module.Module
import com.intellij.openapi.progress.ProcessCanceledException
import com.intellij.openapi.roots.ModuleRootModificationUtil
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.openapi.vfs.VfsUtil
import com.intellij.openapi.vfs.newvfs.impl.VfsRootAccess
import com.intellij.psi.PsiMethod
import com.intellij.testFramework.IndexingTestUtil
import com.intellij.testFramework.PsiTestUtil
import com.intellij.testFramework.fixtures.LightJavaCodeInsightFixtureTestCase
import io.github.ravivarmachaluvadi.reviewbuddy.changes.ChangeMap
import io.github.ravivarmachaluvadi.reviewbuddy.changes.ChangeMapBuilder
import io.github.ravivarmachaluvadi.reviewbuddy.changes.OverviewText
import io.github.ravivarmachaluvadi.reviewbuddy.diagram.FlowFromHere
import io.github.ravivarmachaluvadi.reviewbuddy.diagram.MermaidGenerator
import io.github.ravivarmachaluvadi.reviewbuddy.diff.BranchDiff
import io.github.ravivarmachaluvadi.reviewbuddy.diff.BranchDiffService
import io.github.ravivarmachaluvadi.reviewbuddy.diff.CompareScope
import io.github.ravivarmachaluvadi.reviewbuddy.diff.NoBaseBranch
import io.github.ravivarmachaluvadi.reviewbuddy.graph.FlowBuilder
import io.github.ravivarmachaluvadi.reviewbuddy.graph.FlowMap
import io.github.ravivarmachaluvadi.reviewbuddy.graph.FlowText
import io.github.ravivarmachaluvadi.reviewbuddy.graph.ProjectEntryPoints
import io.github.ravivarmachaluvadi.reviewbuddy.graph.SpringStubs
import io.github.ravivarmachaluvadi.reviewbuddy.graph.WayFinder
import io.github.ravivarmachaluvadi.reviewbuddy.hints.Hint
import io.github.ravivarmachaluvadi.reviewbuddy.hints.HintEngine
import io.github.ravivarmachaluvadi.reviewbuddy.psi.ChangeKind
import io.github.ravivarmachaluvadi.reviewbuddy.psi.MemberLocator
import io.github.ravivarmachaluvadi.reviewbuddy.psi.readPsiInSmartMode
import io.github.ravivarmachaluvadi.reviewbuddy.testing.TestMap
import io.github.ravivarmachaluvadi.reviewbuddy.testing.TestMapBuilder
import java.io.File

/**
 * Phase 7m: strange but legal projects, each a real git repository opened in IntelliJ, asked of every tab. None may end in an
 * exception (IntelliJ's test framework also fails a test for an error written to the log), stand still, or be told something wrong.
 */
class StrangeProjectsTest : LightJavaCodeInsightFixtureTestCase() {

    override fun runInDispatchThread() = false

    override fun getProjectDescriptor() = SpringStubs.projectDescriptor

    private val repo by lazy { GitFolder(firstBranch).also { VfsRootAccess.allowRootAccess(testRootDisposable, it.dir.path) } }
    private var firstBranch = "master"

    override fun tearDown() {
        try {
            ModuleRootModificationUtil.updateModel(module) { model -> model.contentEntries.filter { repo.dir.name in it.url }.forEach(model::removeContentEntry) }
            repo.delete()
        } finally {
            super.tearDown()
        }
    }

    /** What the tabs show, taken from the same places. */
    private class Shown(val map: ChangeMap, val flows: FlowMap, val hints: List<Hint>, val tests: TestMap, val ways: Map<String, List<String>>, val why: Map<String, String>) {
        val members get() = map.files.flatMap { file -> file.members.map { "${it.key.substringAfter("shop.")} ${it.kind}" } }
        val paths get() = flows.flows.flatMap(FlowText::paths)
        val notes get() = flows.readingOrder.mapNotNull { item -> item.note?.let { "${item.member.key.substringAfter("shop.")}: $it" } }
        override fun toString() = listOf(OverviewText.counts(map), FlowText.entryPoints(flows), members, paths, notes, ways, why, hints, tests).joinToString("\n") { it.toString().take(4_000) }
    }

    /** Opens the repository's source folders (all of them, or [opened]) and asks every tab. */
    private fun look(vararg opened: String, compareWith: String? = null, scope: CompareScope = CompareScope.Branch, open: Boolean = true): Shown {
        if (open) open(opened.toList())
        val map = ChangeMapBuilder.build(project, repo.root, project.service<BranchDiffService>().compare(repo.root, compareWith, scope) as BranchDiff)
        val flows = FlowBuilder(project).build(map, root = repo.root)
        for (flow in flows.flows) for (simple in listOf(true, false)) {
            assertTrue(MermaidGenerator.flowchart(flow, simple).source.isNotEmpty())
            assertTrue(MermaidGenerator.sequence(flow, simple).isNotEmpty())
        }
        val hints = HintEngine(project).build(repo.root, map)
        val tests = TestMapBuilder(project).build(repo.root, map)
        ProjectEntryPoints(project).find()
        val ways = LinkedHashMap<String, List<String>>()
        val why = LinkedHashMap<String, String>()
        for (member in map.files.flatMap { it.members }.filter { it.isMethod && it.kind != ChangeKind.DELETED }.take(20)) readPsiInSmartMode(project) {
            val method = MemberLocator.findInProject(project, member) as? PsiMethod ?: return@readPsiInSmartMode
            val key = member.key.substringAfter("shop.")
            WayFinder(project).find(method).let { found ->
                ways[key] = found.ways.map { way -> listOfNotNull(way.entryPoint?.label).plus(way.methods.map { it.display }).joinToString(" > ") }
                why[key] = found.why
            }
            assertTrue(key, FlowFromHere.draw(project, method).diagram.source.isNotEmpty())
        }
        return Shown(map, flows, hints, tests, ways, why)
    }

    private fun open(opened: List<String>) {
        val root = LocalFileSystem.getInstance().refreshAndFindFileByIoFile(repo.dir)!!
        refresh()
        val folders = repo.dir.walkTopDown().onEnter { it.name != ".git" }.filter { it.isDirectory && Regex(".*/src/(main|test)/(java|kotlin)|.*/generated-sources/[a-z]+").matches(it.invariantSeparatorsPath) }
            .filter { folder -> opened.isEmpty() || opened.any { folder.relativeTo(repo.dir).invariantSeparatorsPath.startsWith(it) } }.toList()
        ModuleRootModificationUtil.updateModel(module) { model ->
            val content = model.addContentEntry(root)
            for (folder in folders) content.addSourceFolder(LocalFileSystem.getInstance().refreshAndFindFileByIoFile(folder)!!, "/src/test/" in folder.invariantSeparatorsPath + "/")
        }
        IndexingTestUtil.waitUntilIndexesAreReady(project)
    }

    private fun java(name: String, code: String, folder: String = "src/main/java", pkg: String = "shop") = repo.write("$folder/${pkg.replace('.', '/')}/$name.java", "package $pkg;\n${IMPORTS}${code.trimIndent()}\n")

    /** GET /orders → OrderService.place → OrderStore.save. */
    private fun shop() {
        java("OrderStore", "@org.springframework.stereotype.Service\npublic class OrderStore {\n    public int save(int order) {\n        return order + 1;\n    }\n}")
        java("OrderService", "public class OrderService {\n    OrderStore store;\n    public int place(int order) {\n        return store.save(order);\n    }\n}")
        java("OrderController", "@RestController\npublic class OrderController {\n    OrderService service;\n    @GetMapping(\"/orders\")\n    public int orders() {\n        return service.place(1);\n    }\n}")
    }

    private fun edit(name: String, old: String, new: String, folder: String = "src/main/java/shop") {
        val file = File(repo.dir, "$folder/$name")
        val text = file.readText()
        assertTrue("$name must contain: $old", old in text)
        file.writeText(text.replace(old, new))
    }

    private fun changedStore() = edit("OrderStore.java", "order + 1", "order + 2")

    private val onlyTheStore = listOf("OrderStore#save(int) MODIFIED")
    private val toTheStore = "GET /orders → OrderService.place → OrderStore.save"

    private fun assertTheOneChange(shown: Shown) {
        assertEquals(shown.toString(), onlyTheStore, shown.members)
        assertEquals(listOf(toTheStore), shown.paths)
        assertEquals(mapOf("OrderStore#save(int)" to listOf("GET /orders > OrderController.orders > OrderService.place > OrderStore.save")), shown.ways)
        assertEquals("nothing is left unread", emptyList<String>(), shown.flows.notRead)
    }

    private fun branch() {
        repo.commit("base")
        repo.git("checkout", "-q", "-b", "feature/x")
    }

    private fun refresh() = VfsUtil.markDirtyAndRefresh(false, true, true, LocalFileSystem.getInstance().findFileByIoFile(repo.dir)!!)

    fun testABranchPointThatIsNotCalledMaster() {
        firstBranch = "trunk"
        shop(); branch(); changedStore(); repo.commit("change")
        val none = project.service<BranchDiffService>().compare(repo.root) as NoBaseBranch
        assertEquals("No master or main branch found (tried master, main, origin/master, origin/main)", OverviewText.noBase(none))
        assertTheOneChange(look(compareWith = "trunk"))
    }

    /** A branch started with --orphan (gh-pages), or a clone cut off too early: git only ends with exit code 1. */
    fun testABranchThatSharesNoCommitSaysSo() {
        shop(); repo.commit("base"); repo.git("checkout", "-q", "--orphan", "gh-pages"); repo.commit("alone")
        val error = runCatching { project.service<BranchDiffService>().compare(repo.root) }.exceptionOrNull()
        assertTrue("$error", error!!.message!!.startsWith("gh-pages and master have no commit in common, so there is nothing to compare."))
    }

    fun testADetachedHead() {
        shop(); branch(); changedStore(); val at = repo.commit("change"); repo.git("checkout", "-q", at)
        val shown = look()
        assertTheOneChange(shown)
        assertTrue(OverviewText.title(shown.map.diff), OverviewText.title(shown.map.diff).startsWith("${at.take(7)} compared with master"))
    }

    fun testAMergeCommitInTheBranch() {
        shop(); branch(); changedStore(); repo.commit("change")
        repo.git("checkout", "-q", "master"); edit("OrderService.java", "store.save(order)", "store.save(order) + 0"); repo.commit("on master"); repo.git("checkout", "-q", "feature/x")
        repo.git("merge", "-q", "--no-edit", "master")
        val shown = look()
        assertTheOneChange(shown) // not what master brought
        assertEquals(listOf("change"), shown.map.diff.commits.map { it.subject })
    }

    fun testWindowsLineEndsAndNoLastLine() {
        shop(); branch()
        for (name in listOf("OrderStore", "OrderService", "OrderController")) File(repo.dir, "src/main/java/shop/$name.java").let { it.writeText(it.readText().trimEnd().replace("\n", "\r\n")) }
        changedStore(); repo.commit("line ends")
        val shown = look()
        assertEquals("git's own count", 3, shown.map.diff.files.size)
        assertTheOneChange(shown)
    }

    /** Only Java is read. "Nothing in the code calls it" would be false of what Kotlin calls, also as a property. */
    fun testKotlinBesideJava() {
        shop()
        java("Audit", "public class Audit {\n    public void write(String line) {\n        System.out.println(line);\n    }\n    public String getName() {\n        String s = \"a\";\n        return s + 1;\n    }\n    public void nobody() {\n        int a = 1;\n    }\n}")
        java("Desk", "public class Desk {\n    public Desk() {\n        int a = 1;\n    }\n}")
        repo.write("src/main/kotlin/shop/Job.kt", "package shop\n\nclass Job(private val audit: Audit) {\n    fun run() {\n        audit.write(audit.name)\n        Desk()\n    }\n}\n")
        repo.write("src/test/kotlin/shop/AuditTest.kt", "package shop\n\nclass AuditTest {\n    fun saysNothing() = Audit().nobody()\n}\n") // a test is no caller
        branch(); changedStore()
        edit("Audit.java", "println(line)", "println(line + 1)"); edit("Audit.java", "s + 1", "s + 2"); edit("Audit.java", "int a = 1", "int a = 2"); edit("Desk.java", "int a = 1", "int a = 2")
        repo.commit("change")
        val shown = look()
        assertEquals(listOf(toTheStore), shown.paths)
        val why = mapOf(
            "Audit#write(String)" to "may be called from Job.kt: only Java code is read (Audit.write)",
            "Audit#getName()" to "may be called from Job.kt: only Java code is read (Audit.getName)",
            "Audit#nobody()" to "may be called dynamically (nothing in the code calls Audit.nobody)",
            "Desk#Desk()" to "may be created from Job.kt: only Java code is read (Desk)",
        )
        assertEquals(why.map { (key, text) -> "$key: $text" }, shown.notes)
        assertEquals("Flow from here says the same", why, shown.why.filterKeys { it in why })
        assertEquals(listOf("2 Kotlin files: calls and tests in them aren't found"), shown.flows.notRead)
    }

    fun testGeneratedFolders() {
        shop()
        java("OrderDto", "@javax.annotation.processing.Generated(\"tool\")\npublic class OrderDto {\n    OrderStore store;\n    public int load() {\n        return store.save(5);\n    }\n}", "target/generated-sources/annotations")
        branch(); changedStore()
        edit("OrderDto.java", "save(5)", "save(6)", "target/generated-sources/annotations/shop"); repo.commit("change")
        val shown = look()
        assertEquals(onlyTheStore + "OrderDto#load() MODIFIED", shown.members)
        assertEquals(listOf(toTheStore), shown.paths)
        assertEquals(listOf("OrderDto#load(): may be called dynamically (nothing in the code calls OrderDto.load)"), shown.notes)
    }

    fun testAClassOfFiveThousandLines() {
        shop()
        fun big(plus: Int) = java("Big", "public class Big {\n    OrderStore store;\n" + (0 until 830).joinToString("\n") { "    public int m$it(int x) {\n        if (x > $it) {\n            return ${if (it < 829) "m${it + 1}(x)" else "store.save(x)"} + ${if (it % 100 == 0) plus else 1};\n        }\n        return x;\n    }" } + "\n}")
        big(1)
        java("BigController", "@RestController\npublic class BigController {\n    Big big;\n    @GetMapping(\"/big\")\n    public int big() {\n        return big.m0(1);\n    }\n}")
        branch(); big(2); repo.commit("change")
        val shown = look()
        assertEquals((0..8).map { "Big#m${it * 100}(int) MODIFIED" }, shown.members)
        assertEquals(listOf("GET /big → Big.m0 → Big.m1 → Big.m2"), shown.paths)
        assertEquals((1..8).map { "Big#m${it * 100}(int): no entry point within 8 calls" }, shown.notes)
        assertEquals("no entry point within 20 calls", shown.why["Big#m800(int)"])
    }

    fun testAMethodCalledFromFiveHundredPlaces() {
        shop()
        for (c in 0 until 50) java("Caller$c", "@RestController\npublic class Caller$c {\n    OrderStore store;\n" + (0 until 10).joinToString("\n") { "    @GetMapping(\"/c$c/$it\")\n    public int go$it() {\n        return store.save($it);\n    }" } + "\n}")
        branch(); changedStore(); repo.commit("change")
        val shown = look()
        assertEquals((0 until 50).flatMap { c -> (0 until 10).map { "GET /c$c/$it → OrderStore.save" } }.plus(toTheStore).sorted(), shown.paths.sorted())
        assertEquals("the list stops, and says how many there are", 50, shown.ways.getValue("OrderStore#save(int)").size)
    }

    fun testAModuleThatIsNotImported() {
        shop()
        java("Lost", "public class Lost {\n    public int find(int a) {\n        return a + 1;\n    }\n}", "other/src/main/java")
        java("LostController", "@RestController\npublic class LostController {\n    OrderStore store;\n    @GetMapping(\"/lost\")\n    public int lost() {\n        return store.save(1);\n    }\n}", "other/src/main/java")
        branch(); changedStore(); edit("Lost.java", "a + 1", "a + 2", "other/src/main/java/shop"); repo.commit("change")
        val shown = look("src")
        assertEquals(listOf("Lost#find(int) MODIFIED") + onlyTheStore, shown.members)
        assertEquals(listOf(toTheStore), shown.paths)
        assertEquals(listOf("Lost#find(int): not found in the project"), shown.notes)
        assertEquals(listOf("2 Java files outside the project's source folders: calls in them aren't found"), shown.flows.notRead)
    }

    /** IntelliJ's index of words leaves such files out, so "nothing in the code calls it" was said of what they call. Seen in the IDE. */
    fun testACallInAModuleThatIsNotImportedIsSaid() {
        shop()
        java("Audit", "public class Audit {\n    public void write() {\n        int a = 1;\n    }\n    public void prüfen() {\n        int a = 1;\n    }\n    public void tested() {\n        int a = 1;\n    }\n}")
        java("Desk", "public class Desk {\n    public Desk() {\n        int a = 1;\n    }\n}")
        java("Far", "public class Far {\n    void go(Audit audit) {\n        audit.write();\n        new Desk();\n    }\n}", folder = "other/src/main/java")
        java("FarTest", "public class FarTest {\n    void go(Audit audit) {\n        audit.tested();\n    }\n}", folder = "other/src/test/java") // a test is no caller
        branch(); changedStore()
        val audit = File(repo.dir, "src/main/java/shop/Audit.java")
        audit.writeText(audit.readText().replace("int a = 1", "int a = 2")); edit("Desk.java", "int a = 1", "int a = 2")
        repo.commit("change")
        fun reasons(name: String) = "Audit#$name(): may be called dynamically (nothing in the code calls Audit.$name)"
        val shown = look("src")
        assertEquals(
            listOf(
                "Audit#write(): may be called from Far.java: it is outside the project's source folders (Audit.write)", reasons("prüfen"), reasons("tested"),
                "Desk#Desk(): may be created from Far.java: it is outside the project's source folders (Desk)",
            ),
            shown.notes,
        )
        assertEquals(listOf("1 Java file outside the project's source folders: calls in it aren't found"), shown.flows.notRead)
        // Once more after an edit there: what was read before isn't kept
        val far = File(repo.dir, "other/src/main/java/shop/Far.java")
        far.writeText(far.readText().replace("audit.write()", "audit.prüfen()"))
        refresh()
        assertEquals(listOf(reasons("write"), "Audit#prüfen(): may be called from Far.java: it is outside the project's source folders (Audit.prüfen)"), look(open = false).notes.take(2))
    }

    /** A library that isn't loaded: the flow ends at the call, and the Overview says so (phase 7q). In the class above, nothing is missing. */
    fun testALibraryThatIsNotLoaded() {
        shop()
        java("OrderService", "public class OrderService {\n    OrderStore store;\n    com.acme.Engine engine;\n    public int place(int order) {\n        engine.start().go();\n        return store.save(order);\n    }\n}")
        java("Alone", "public class Alone {\n    com.acme.Wheel wheel;\n    void turn() {\n        wheel.turn();\n    }\n    void never() {\n        new com.acme.Gear();\n    }\n}")
        branch(); changedStore(); edit("Alone.java", "wheel.turn()", "wheel.turn(1)"); repo.commit("change")
        val shown = look()
        assertEquals(listOf(toTheStore), shown.paths)
        assertEquals( // the changed method on no flow counts, too; one that is neither changed nor shown doesn't
            listOf("3 of 5 calls need the classes Engine and Wheel, which IntelliJ doesn't know: what they run isn't shown. Is a library or a language plugin missing, or a build needed?"),
            shown.flows.notRead,
        )
    }

    /** A file somebody is typing in, and one with a merge's conflict marks: each tab answers, and says what it can't know. */
    fun testBrokenJavaInTheMiddleOfAnEdit() {
        shop(); branch(); changedStore(); repo.commit("change")
        open(emptyList())
        val file = File(repo.dir, "src/main/java/shop/OrderService.java")
        val good = file.readText()
        fun with(text: String, scope: CompareScope): Shown {
            file.writeText(text)
            refresh()
            return look(open = false, scope = scope)
        }
        val broken = listOf("Syntax errors in OrderService.java: what changed there may be wrong")
        for (text in listOf(good.substringBeforeLast("store.save"), good.replace("}", ""), good.replace("store.save(order);", "store.gone(order"), "<<<<<<< HEAD\n$good=======\n$good>>>>>>> master\n")) assertEquals(text, broken, with(text, CompareScope.Uncommitted).flows.notRead)
        assertEquals("the call is there, but not what it is called on", listOf("OrderStore#save(int): may be called from OrderService.java: it has syntax errors (OrderStore.save)"), with(good.replace("place(int order) {", "place(int"), CompareScope.Branch).notes)
        assertEquals(listOf("OrderService.java: binary to git, so not compared"), with("\u0000\u0001 {{{ class", CompareScope.Uncommitted).flows.notRead)
    }

    /** A text nobody thought of: in 7m and 7o a single file of a pull request ended in an error, and nothing at all was shown (phase 7o). */
    fun testAFileThatCannotBeComparedDoesNotHideTheOthers() {
        shop(); File(repo.dir, "notes.xml").writeText("<a/>"); branch()
        changedStore(); edit("OrderService.java", "save(order)", "save(order + 1)"); File(repo.dir, "notes.xml").writeText("<b/>"); repo.commit("change")
        open(emptyList())
        val diff = project.service<BranchDiffService>().compare(repo.root, null, CompareScope.Branch) as BranchDiff
        val usual = ChangeMapBuilder.build(project, repo.root, diff)
        val map = ChangeMapBuilder.build(project, repo.root, diff) { file, _, _ ->
            when (val name = file.path.substringAfterLast('/')) {
                "OrderService.java" -> throw IllegalStateException("what nobody thought of")
                "notes.xml" -> throw StackOverflowError()
                else -> usual.files.first { it.file.path.endsWith(name) }
            }
        }
        assertEquals(listOf("notes.xml", "OrderService.java"), map.files.filter { it.failed }.map { it.file.path.substringAfterLast('/') }.sortedBy(String::lowercase))
        val flows = FlowBuilder(project).build(map, root = repo.root)
        assertEquals(listOf(toTheStore), flows.flows.flatMap(FlowText::paths))
        assertEquals(listOf("notes.xml and OrderService.java couldn't be compared, so what changed there isn't shown (IntelliJ's log says why)"), flows.notRead)
        assertEquals(listOf("not compared", "not compared", "1 changed"), map.files.sortedBy { it.file.path.lowercase().substringAfterLast('/') }.map { OverviewText.methods(it, emptySet()) }.let { listOf(it[0], it[1], it[2]) })
        assertEquals("not compared", OverviewText.methodsInWords(map.files.first { it.failed }, emptySet()))
        try {
            ChangeMapBuilder.build(project, repo.root, diff) { _, _, _ -> throw ProcessCanceledException() }
            fail("stopping the review isn't a file that can't be compared")
        } catch (_: ProcessCanceledException) {
        }
    }

    /** Java allows a name of 65,535 characters. */
    fun testVeryLongNames() {
        val long = "x".repeat(3_000)
        shop()
        java("Long", "public class Long {\n    OrderStore store;\n    public int $long(int a) {\n        return store.save(a);\n    }\n}")
        java("LongController", "@RestController\npublic class LongController {\n    Long it;\n    @GetMapping(\"/$long\")\n    public int go() {\n        if (it.$long(1) > 2) {\n            return it.$long(2);\n        }\n        return 1;\n    }\n}")
        branch(); edit("Long.java", "save(a)", "save(a + 1)"); repo.commit("change")
        assertEquals(listOf("GET /LONG → Long.LONG → OrderStore.save"), look().paths.map { it.replace(long, "LONG") })
    }

    /** Here 200 files; 2,000 were tried by hand (`7m-evidence/attacks-*.txt`), which takes minutes. Chains of ten classes, so that ways cross files. */
    fun testABranchWithManyFiles() {
        val files = System.getProperty("strange.files")?.toInt() ?: 200
        shop()
        fun all(plus: Int) { for (c in 0 until files) java("C$c", "public class C$c {\n    OrderStore store;\n    ${if (c % 10 == 0) "" else "C${c - 1} up;"}\n    public int go(int x) {\n        return ${if (c % 10 == 0) "store.save(x)" else "up.go(x)"} + $plus + $c;\n    }\n}", pkg = "shop.p") }
        all(1); branch(); all(2); changedStore(); repo.commit("change")
        val shown = look()
        assertEquals((0 until files).map { "p.C$it#go(int) MODIFIED" }.plus(onlyTheStore).sorted(), shown.members.sorted())
        assertEquals(listOf(toTheStore), shown.paths)
        val top = (0 until files).associate { c -> "p.C$c#go(int)" to if (c % 10 == 0) "no entry point within 8 calls" else "may be called dynamically (nothing in the code calls C${c / 10 * 10 + 9}.go)" }
        assertEquals(top, shown.notes.associate { it.substringBefore(": ") to it.substringAfter(": ") })
    }

    private companion object {
        const val IMPORTS = "import org.springframework.web.bind.annotation.*;\nimport shop.*;\n"
    }
}
