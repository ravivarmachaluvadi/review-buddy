package io.github.ravivarmachaluvadi.reviewbuddy.ui

import com.intellij.openapi.components.service
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.testFramework.IndexingTestUtil
import com.intellij.testFramework.PsiTestUtil
import com.intellij.testFramework.fixtures.LightJavaCodeInsightFixtureTestCase
import com.intellij.testFramework.runInEdtAndWait
import io.github.ravivarmachaluvadi.reviewbuddy.GitFolder
import io.github.ravivarmachaluvadi.reviewbuddy.diff.CompareScope
import io.github.ravivarmachaluvadi.reviewbuddy.graph.FlowMap
import io.github.ravivarmachaluvadi.reviewbuddy.graph.FlowText
import io.github.ravivarmachaluvadi.reviewbuddy.graph.SpringStubs
import io.github.ravivarmachaluvadi.reviewbuddy.settings.CompareSettings
import java.io.File

/**
 * Flows of one commit (phase 7b) with the real steps on a real repository whose files are the open project's. IntelliJ knows
 * only the code on disk: a way that goes through code the commit didn't have must not be shown as the commit's.
 */
class CommitInTodaysCodeTest : LightJavaCodeInsightFixtureTestCase() {

    override fun getProjectDescriptor() = SpringStubs.projectDescriptor
    override fun runInDispatchThread() = false

    private val repo by lazy { GitFolder() }
    private var source: VirtualFile? = null

    override fun tearDown() {
        try {
            runInEdtAndWait { source?.let { PsiTestUtil.removeContentEntry(module, it) } }
            CompareSettings.getInstance(project).setScope(repo.root, CompareScope.Branch)
            repo.delete()
        } finally {
            super.tearDown()
        }
    }

    private fun controller(vararg methods: String) = "package shop;\nimport org.springframework.web.bind.annotation.*;\n@RestController\npublic class Api {\n    private Service service;\n${methods.joinToString("") { "    $it\n" }}}\n"
    private fun service(vararg methods: String) = "package shop;\npublic class Service {\n${methods.joinToString("") { "    $it\n" }}}\n"

    private fun openProject() {
        val dir = LocalFileSystem.getInstance().refreshAndFindFileByIoFile(File(repo.dir, "src"))!!
        source = dir
        runInEdtAndWait {
            PsiTestUtil.addSourceRoot(module, dir)
            IndexingTestUtil.waitUntilIndexesAreReady(project)
        }
    }

    private fun ready(scope: CompareScope): ReviewSnapshot.Ready {
        CompareSettings.getInstance(project).setScope(repo.root, scope)
        val shown = ArrayList<ReviewSnapshot>()
        ReviewSteps(project).run(repo.root, null) { shown += it }
        val ready = shown.last() as ReviewSnapshot.Ready
        assertNull(ready.flowError)
        return ready
    }

    private fun paths(flows: FlowMap?) = flows!!.flows.flatMap(FlowText::paths)

    /** commit "save": save() changes, reached from POST /orders. Later: GET /new calls it too, and POST /orders is as it was. */
    fun testACallerWrittenAfterTheCommitIsLeftOut() {
        val create = "@PostMapping(\"/orders\") public void create() { service.save(); }"
        repo.write("src/shop/Api.java", controller(create))
        repo.write("src/shop/Service.java", service("void save() { }"))
        repo.commit("base")
        repo.git("checkout", "-q", "-b", "feature/x")
        repo.write("src/shop/Service.java", service("void save() { int a = 1; }"))
        val save = repo.commit("save")
        repo.write("src/shop/Api.java", controller("@GetMapping(\"/new\") public void later() { service.save(); }", create))
        repo.commit("later")
        openProject()

        assertEquals("the whole branch has both", setOf("POST /orders → Service.save", "GET /new → Service.save"), paths(ready(CompareScope.Branch).flows).toSet())
        val commit = ready(CompareScope.Commit(save))
        assertEquals(listOf("POST /orders → Service.save"), paths(commit.flows))
        assertEquals("and it says that something is left out", 1, commit.flows!!.leftOut)
    }

    /** Phase 7o: after the commit an overload came whose type has the same short name; the older one is still the one of the commit. */
    fun testAnOverloadOfTheSameShortNameThatCameLater() {
        val create = "@PostMapping(\"/orders\") public void create(Store.Event e) { service.on(e); }"
        val store = "void on(Store.Event e) { save(); }"
        repo.write("src/shop/Store.java", "package shop;\npublic class Store { public enum Event { KEPT } }\n")
        repo.write("src/shop/Order.java", "package shop;\npublic class Order { public enum Event { SENT } }\n")
        repo.write("src/shop/Api.java", controller(create))
        repo.write("src/shop/Service.java", service(store, "void save() { }"))
        repo.commit("base")
        repo.git("checkout", "-q", "-b", "feature/x")
        repo.write("src/shop/Service.java", service(store, "void save() { int a = 1; }"))
        val save = repo.commit("save")
        repo.write("src/shop/Service.java", service("void on(Order.Event e) { save(); }", store, "void save() { int a = 1; }"))
        repo.write("src/shop/Api.java", controller(create.replace("service.on(e);", "service.on(e); service.on(Order.Event.SENT);")))
        repo.commit("later")
        openProject()

        val commit = ready(CompareScope.Commit(save))
        assertEquals("one way, not two", listOf("POST /orders → Service.on → Service.save"), paths(commit.flows))
        assertEquals("the new overload is left out", 1, commit.flows!!.leftOut)
    }

    /** Phase 7c: after commit "save" the sender's code changed and another listener came to the topic. */
    fun testAMessageCountsOnlyWhenBothSidesWereTheSameInTheCommit() {
        fun listener(name: String, topic: String, body: String = "") = "package shop;\npublic class $name {\n    @org.springframework.kafka.annotation.KafkaListener(topics = \"$topic\") public void on(String m) { $body }\n}\n"
        fun sender(name: String, topic: String) = "package shop;\npublic class $name {\n    org.springframework.kafka.core.KafkaTemplate<String, String> kafka;\n    @org.springframework.scheduling.annotation.Scheduled(cron = \"$name\") public void go() { kafka.send(\"$topic\", \"x\"); }\n}\n"
        repo.write("src/shop/Pay.java", listener("Pay", "orders"))
        repo.write("src/shop/Old.java", sender("Old", "orders"))
        repo.write("src/shop/Changed.java", sender("Changed", "other"))
        repo.commit("base")
        repo.git("checkout", "-q", "-b", "feature/x")
        repo.write("src/shop/Pay.java", listener("Pay", "orders", "int a = 1;"))
        val pay = repo.commit("pay")
        repo.write("src/shop/Changed.java", sender("Changed", "orders"))
        repo.commit("later")
        openProject()

        assertEquals(setOf("Kafka orders", "Scheduled cron Old → Pay.on", "Scheduled cron Changed → Pay.on"), paths(ready(CompareScope.Branch).flows).toSet())
        val commit = ready(CompareScope.Commit(pay)).flows
        assertEquals(setOf("Kafka orders", "Scheduled cron Old → Pay.on"), paths(commit).toSet())
        assertEquals(1, commit!!.leftOut)
    }

    /** The same downwards: the commit changes the sender, and later one listener is new and one has moved to its topic. */
    fun testAListenerThatCameLaterGetsNothingFromTheCommitsSender() {
        fun listener(name: String, topic: String) = "package shop;\npublic class $name {\n    @org.springframework.kafka.annotation.KafkaListener(topics = \"$topic\") public void on(String m) { }\n}\n"
        fun sender(body: String) = "package shop;\npublic class Out {\n    org.springframework.kafka.core.KafkaTemplate<String, String> kafka;\n    @org.springframework.scheduling.annotation.Scheduled(cron = \"x\") public void go() { $body kafka.send(\"orders\", \"x\"); }\n}\n"
        repo.write("src/shop/There.java", listener("There", "orders"))
        repo.write("src/shop/Moved.java", listener("Moved", "refunds"))
        repo.write("src/shop/Out.java", sender(""))
        repo.commit("base")
        repo.git("checkout", "-q", "-b", "feature/x")
        repo.write("src/shop/Out.java", sender("int a = 1;"))
        val out = repo.commit("out")
        repo.write("src/shop/Moved.java", listener("Moved", "orders"))
        repo.write("src/shop/New.java", listener("New", "orders"))
        repo.commit("later")
        openProject()

        assertEquals(setOf("There", "Moved", "New").map { "Scheduled cron x → $it.on" }.toSet(), paths(ready(CompareScope.Branch).flows).filter { it.startsWith("Scheduled") }.toSet())
        val commit = ready(CompareScope.Commit(out)).flows
        assertEquals(listOf("Scheduled cron x → There.on"), paths(commit))
        assertEquals(2, commit!!.leftOut)
    }

    /** Phase 8a: who publishes and who hears it are as they were, but the project's own method between them calls Spring only since a later commit. */
    fun testAnEventThatWasNotHandedOnThen() {
        fun events(body: String) = "package shop;\npublic class Events {\n    org.springframework.context.ApplicationEventPublisher publisher;\n    public void publish(Object event) { $body }\n}\n"
        fun bills(body: String) = "package shop;\npublic class Bills {\n    @org.springframework.context.event.EventListener public void on(Paid paid) { $body }\n}\n"
        fun job(body: String) = "package shop;\npublic class Job {\n    Events events;\n    @org.springframework.scheduling.annotation.Scheduled(cron = \"x\") public void go() { $body events.publish(new Paid()); }\n}\n"
        repo.write("src/shop/Paid.java", "package shop;\npublic class Paid { }\n")
        repo.write("src/shop/Events.java", events(""))
        repo.write("src/shop/Bills.java", bills(""))
        repo.write("src/shop/Job.java", job(""))
        repo.commit("base")
        repo.git("checkout", "-q", "-b", "feature/x")
        repo.write("src/shop/Bills.java", bills("int a = 1;"))
        repo.write("src/shop/Job.java", job("int a = 1;"))
        val both = repo.commit("both sides")
        repo.write("src/shop/Events.java", events("publisher.publishEvent(event);"))
        repo.commit("later")
        openProject()

        assertTrue(paths(ready(CompareScope.Branch).flows).toString(), "Scheduled cron x → Bills.on" in paths(ready(CompareScope.Branch).flows))
        assertEquals(setOf("Event Paid", "Scheduled cron x → Events.publish"), paths(ready(CompareScope.Commit(both)).flows).toSet())
    }

    /** The way that was there in the commit goes first through a method that no longer makes the call, then through another. */
    fun testTheWayTakenMustBeOneTheCommitHadNotJustAnEndpointItHad() {
        repo.write("src/shop/Api.java", controller("@PostMapping(\"/orders\") public void create() { service.outer(); }"))
        repo.write("src/shop/Service.java", service("void outer() { save(); }", "void save() { }"))
        repo.commit("base")
        repo.git("checkout", "-q", "-b", "feature/x")
        repo.write("src/shop/Service.java", service("void outer() { save(); }", "void save() { int a = 1; }"))
        val save = repo.commit("save")
        // Now there is a shorter way too. The commit didn't have it, and the longer one is still there
        repo.write("src/shop/Api.java", controller("@PostMapping(\"/orders\") public void create() { service.outer(); int b = 2; service.save(); }"))
        repo.commit("later")
        openProject()

        assertEquals(listOf("POST /orders → Service.outer → Service.save"), paths(ready(CompareScope.Commit(save)).flows))
    }

    /** Its only caller came later. "Called dynamically" would be a guess: today's code does call it. */
    fun testAMethodWhoseOnlyCallerCameLaterSaysSo() {
        repo.write("src/shop/Api.java", controller(""))
        repo.write("src/shop/Service.java", service("void save() { }"))
        repo.commit("base")
        repo.git("checkout", "-q", "-b", "feature/x")
        repo.write("src/shop/Service.java", service("void save() { int a = 1; }"))
        val save = repo.commit("save")
        repo.write("src/shop/Api.java", controller("@PostMapping(\"/orders\") public void create() { service.save(); }"))
        repo.commit("later")
        openProject()

        val flows = ready(CompareScope.Commit(save)).flows!!
        assertEquals(emptyList<String>(), paths(flows))
        assertEquals(listOf("today's ways to it weren't there in this commit, or can't be checked"), flows.readingOrder.map { it.note })
    }

    /** Phase 7d: when a call runs is read from the commit's own code, not from today's. */
    fun testTheConditionOfACallIsTheCommitsNotTodays() {
        repo.write("src/shop/Api.java", controller("@PostMapping(\"/orders\") public void create(int n) { if (n > 1) service.save(); }"))
        repo.write("src/shop/Service.java", service("void save() { }"))
        repo.commit("base")
        repo.git("checkout", "-q", "-b", "feature/x")
        repo.write("src/shop/Service.java", service("void save() { int a = 1; }"))
        val save = repo.commit("save")
        repo.write("src/shop/Api.java", controller("@PostMapping(\"/orders\") public void create(int n) { if (n > 2) service.save(); }"))
        repo.commit("later")
        openProject()

        fun shown(scope: CompareScope) = ready(scope).flows!!.flows.single().root.children.single().under.single().single().full
        assertEquals("if n > 1", shown(CompareScope.Commit(save)))
        assertEquals("if n > 2", shown(CompareScope.Branch))
    }

    /** What a changed method calls: today's body calls audit(), the commit's didn't. */
    fun testACallAddedToTheMethodLaterIsLeftOut() {
        repo.write("src/shop/Api.java", controller("@PostMapping(\"/orders\") public void create() { service.save(); }"))
        val rest = arrayOf("void check() { System.out.println(1); }", "void audit() { System.out.println(2); }")
        repo.write("src/shop/Service.java", service("void save() { }", *rest))
        repo.commit("base")
        repo.git("checkout", "-q", "-b", "feature/x")
        repo.write("src/shop/Service.java", service("void save() { check(); }", *rest))
        val save = repo.commit("save")
        repo.write("src/shop/Service.java", service("void save() { check(); audit(); }", *rest))
        repo.commit("later")
        openProject()

        assertEquals(listOf("POST /orders → Service.save → Service.check"), paths(ready(CompareScope.Commit(save)).flows))
    }

    /** The endpoint had another address in the commit: today's would be a wrong name for the commit's flow. */
    fun testAnEndpointWhoseAddressChangedLaterIsLeftOutAndTheMethodSaysWhy() {
        repo.write("src/shop/Api.java", controller("@PostMapping(\"/orders\") public void create() { service.save(); }"))
        repo.write("src/shop/Service.java", service("void save() { }"))
        repo.commit("base")
        repo.git("checkout", "-q", "-b", "feature/x")
        repo.write("src/shop/Service.java", service("void save() { int a = 1; }"))
        val save = repo.commit("save")
        repo.write("src/shop/Api.java", controller("@PostMapping(\"/v2/orders\") public void create() { service.save(); }"))
        repo.commit("later")
        openProject()

        val flows = ready(CompareScope.Commit(save)).flows!!
        assertEquals(emptyList<String>(), paths(flows))
        assertEquals(listOf("today's ways to it weren't there in this commit, or can't be checked"), flows.readingOrder.map { it.note })
    }

    /** A method renamed later isn't in today's code: it is still listed, with its lines and hints, and says so. */
    fun testAMethodThatIsGoneTodayIsListedAndSaysSo() {
        repo.write("src/shop/Service.java", service("void save() { }"))
        repo.commit("base")
        repo.git("checkout", "-q", "-b", "feature/x")
        repo.write("src/shop/Service.java", service("void save() { try { hashCode(); } catch (RuntimeException e) { } }"))
        val save = repo.commit("save")
        repo.write("src/shop/Service.java", service("void store() { }"))
        repo.commit("later")
        openProject()

        val ready = ready(CompareScope.Commit(save))
        assertEquals(listOf("not in today's code: renamed, moved or deleted since this commit"), ready.flows!!.readingOrder.map { it.note })
        assertEquals("the hints are read from the commit", 1, ready.hints!!.size)
        assertEquals(mapOf("shop.Service#save()" to null), ready.tests!!.methods)
    }

    /** Constructors, fields and library methods: a `new` written later isn't followed, one that was there is. */
    fun testConstructorsFieldsAndLibraryCallsOfTheCommitOnly() {
        val order = { body: String -> "package shop;\npublic class Order {\n    int total;\n    public Order() { $body }\n}\n" }
        repo.write("src/shop/Order.java", order(""))
        repo.write("src/shop/Repo.java", "package shop;\npublic interface Repo extends org.springframework.data.repository.CrudRepository<Order, Long> { }\n")
        repo.write("src/shop/Service.java", service("private Repo repo;", "void save() { }"))
        repo.write("src/shop/Api.java", controller("@PostMapping(\"/orders\") public void create() { new Order(); }", "@GetMapping(\"/other\") public void other() { service.save(); }"))
        repo.commit("base")
        repo.git("checkout", "-q", "-b", "feature/x")
        repo.write("src/shop/Order.java", order("total = 1;"))
        repo.write("src/shop/Service.java", service("private Repo repo;", "void save() { repo.findById(1L); }"))
        val commit = repo.commit("total")
        repo.write("src/shop/Service.java", service("private Repo repo;", "private Order first = new Order();", "void save() { repo.findById(1L); repo.save(null); }"))
        repo.write("src/shop/Api.java", controller("@PostMapping(\"/orders\") public void create() { int a = 1; new Order(); }", "@GetMapping(\"/other\") public void other() { new Order(); service.save(); }"))
        repo.commit("later")
        openProject()

        assertEquals(listOf("GET /other → Service.save → Repo.findById [outside this project]", "POST /orders → new Order"), paths(ready(CompareScope.Commit(commit)).flows).sorted())
    }

    /** The commit's caller is gone today, so IntelliJ can't find it: "nothing in the code calls it" would be untrue of the commit. */
    fun testACallThatIsGoneTodayIsNotDenied() {
        repo.write("src/shop/Api.java", controller("@PostMapping(\"/orders\") public void create() { service.save(); }"))
        repo.write("src/shop/Service.java", service("void save() { }"))
        repo.commit("base")
        repo.git("checkout", "-q", "-b", "feature/x")
        repo.write("src/shop/Service.java", service("void save() { int a = 1; }"))
        val save = repo.commit("save")
        repo.write("src/shop/Api.java", controller("@PostMapping(\"/orders\") public void create() { }"))
        repo.commit("later")
        openProject()

        assertEquals(listOf("may be called dynamically (nothing in today's code calls Service.save)"), ready(CompareScope.Commit(save)).flows!!.readingOrder.map { it.note })
        assertEquals("the whole branch is today's code", listOf("may be called dynamically (nothing in the code calls Service.save)", null), ready(CompareScope.Branch).flows!!.readingOrder.map { it.note }.sortedBy { it == null })
    }

    /** The newest commit, nothing edited since: today's code is the commit's, and nothing is left out. */
    fun testTheNewestCommitHasEveryFlow() {
        val create = "@PostMapping(\"/orders\") public void create() { service.save(); }"
        repo.write("src/shop/Api.java", controller(create))
        repo.write("src/shop/Service.java", service("void save() { }"))
        repo.commit("base")
        repo.git("checkout", "-q", "-b", "feature/x")
        repo.write("src/shop/Service.java", service("void save() { int a = 1; }"))
        repo.commit("save")
        repo.write("src/shop/Api.java", controller(create, "@GetMapping(\"/new\") public void later() { service.save(); }"))
        val last = repo.commit("later")
        openProject()

        val flows = ready(CompareScope.Commit(last)).flows!!
        assertEquals(listOf("GET /new → Service.save"), paths(flows))
        assertEquals(0, flows.leftOut)
    }

    /** Uncommitted work is what IntelliJ knows: a new caller in a file git doesn't know yet starts a flow. */
    fun testUncommittedWorkHasItsFlows() {
        repo.write("src/shop/Service.java", service("void save() { }"))
        repo.commit("base")
        repo.git("checkout", "-q", "-b", "feature/x")
        repo.write("src/shop/Service.java", service("void save() { }", "void committed() { }"))
        repo.commit("committed")
        repo.write("src/shop/Service.java", service("void save() { int a = 1; }", "void committed() { }"))
        repo.write("src/shop/Api.java", controller("@PostMapping(\"/orders\") public void create() { service.save(); }"))
        openProject()

        val ready = ready(CompareScope.Uncommitted)
        assertEquals(listOf("POST /orders → Service.save"), paths(ready.flows))
        assertEquals(listOf("Api.create()", "Service.save()"), ready.flows!!.readingOrder.filter { it.member.isMethod }.map { "${it.member.classFqn.substringAfter('.')}.${it.member.signature}" }.sorted())
        assertEquals("the save isn't committed, the callers are counted in it", 1, ready.callers!!["shop.Service#save()"]?.main)
    }

    /** A commit that is gone says what to do; nothing stale is left on the tabs. */
    fun testACommitThatIsGoneSaysWhatToDo() {
        repo.write("src/shop/Service.java", service())
        repo.commit("base")
        CompareSettings.getInstance(project).setScope(repo.root, CompareScope.Commit("0123456789012345678901234567890123456789"))
        val shown = ArrayList<ReviewSnapshot>()
        ReviewSteps(project).run(repo.root, null) { shown += it }
        assertEquals(
            listOf(ReviewSnapshot.Message("Commit 0123456 is not on master", "Pick another commit in \"Compare with\", or a branch to see the whole branch again.")),
            shown,
        )
    }
}
