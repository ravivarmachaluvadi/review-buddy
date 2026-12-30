package io.github.ravivarmachaluvadi.reviewbuddy.graph

import com.intellij.openapi.application.WriteAction
import com.intellij.openapi.module.JavaModuleType
import com.intellij.openapi.module.Module
import com.intellij.openapi.module.ModuleManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.roots.LanguageLevelModuleExtension
import com.intellij.openapi.roots.ModuleRootModificationUtil
import com.intellij.pom.java.LanguageLevel
import com.intellij.psi.JavaPsiFacade
import com.intellij.psi.PsiMethod
import com.intellij.psi.search.GlobalSearchScope
import com.intellij.testFramework.IdeaTestUtil
import com.intellij.testFramework.PsiTestUtil
import com.intellij.testFramework.fixtures.DefaultLightProjectDescriptor
import com.intellij.testFramework.fixtures.LightJavaCodeInsightFixtureTestCase
import java.util.function.Supplier

/**
 * Phase 7k: long flows that mix kinds of calls and cross modules (`web` uses `core`, both use `data`), as in a large project. What runs
 * was written down from Java's and Spring's rules before the plugin was asked. "Flow from here" has to draw every step in run
 * order, and both walks up have to find the same ways back to where work comes in, and no other ones.
 */
class MixedFlowsTest : LightJavaCodeInsightFixtureTestCase() {

    override fun getProjectDescriptor() = MODULES

    /** Classes of one module, a file each, all in the package `shop`. */
    private fun add(module: String, vararg classes: String) = classes.forEach { text ->
        val name = Regex("(?:class|interface|enum|record) (\\w+)").find(text)!!.groupValues[1]
        myFixture.addFileToProject("$module/shop/$name.java", "package shop;\nimport java.util.*;\nimport java.util.function.*;\nimport java.util.concurrent.*;\nimport org.springframework.web.bind.annotation.*;\n${text.trimIndent()}\n")
    }

    private fun method(name: String): PsiMethod =
        JavaPsiFacade.getInstance(project).findClass("shop." + name.substringBeforeLast('.'), GlobalSearchScope.projectScope(project))!!
            .methods.single { it.name == name.substringAfterLast('.') }

    private fun assertRuns(expected: String, name: String) {
        fun lines(events: List<SeqEvent>, indent: String): List<String> = events.flatMap { event ->
            when (event) {
                is SeqCall -> listOf(indent + event.method.display + (if (event.recursive) " (again)" else "") + (event.message?.let { " (message)" } ?: "")) + lines(event.inner, "$indent  ")
                is SeqSend -> listOf("${indent}sends to ${event.send.message.text}")
                is SeqBlock -> event.branches.flatMap { listOf("$indent[${it.label}]") + lines(it.events, "$indent  ") }
            }
        }
        assertEquals(expected.trimIndent(), lines(CallSequenceBuilder(project, 10).build(method(name)).events, "").joinToString("\n"))
    }

    /** The ways to a method, from the Flows tab's walk (one for each entry point) and from "How work gets here" (all of them). */
    private fun assertWays(name: String, vararg expected: String) {
        val up = CallGraphBuilder(project).callersUp(method(name)).entryPaths.map { path -> "${path.entryPoint.label}: " + path.methods.joinToString(" → ") { it.display } }
        assertEquals("Flows", expected.filterNot { it.startsWith("may be") || it.startsWith("no way") }.sorted().joinToString("\n"), up.sorted().joinToString("\n"))
        val ways = WayFinder(project).find(method(name)).ways.map { way -> "${way.entryPoint?.label ?: way.reason}: " + way.methods.joinToString(" → ") { it.display } }
        assertEquals("How work gets here", expected.sorted().joinToString("\n"), ways.sorted().joinToString("\n"))
    }

    private fun data() = add(
        "data",
        "public class Order { public int lines; public Order parent; }",
        "public class User { }",
        "public class Sql { public static void run(String text) { Audit.line(text); } }",
        "public class Audit { public static void line(String text) { int a = 1; } }",
        "public interface Dao<T> { void insert(T row); }",
        "public class OrderDao implements Dao<Order> { public void insert(Order row) { Sql.run(\"order\"); } }",
        "public class UserDao implements Dao<User> { public void insert(User row) { Sql.run(\"user\"); } }",
    )

    /** An interface in front of a service whose parent class does the work with a generic DAO, and asks the child on the way. */
    fun testAServiceBelowAGenericParentClass() {
        data()
        add(
            "core",
            "public abstract class BaseService<T, D extends Dao<T>> { protected D dao; public void save(T row) { before(row); write(row); } protected void before(T row) { int a = 1; } protected void write(T row) { dao.insert(row); } }",
            "public interface Orders { void place(Order order); }",
            "public class OrderService extends BaseService<Order, OrderDao> implements Orders { public void place(Order order) { if (order != null) save(order); } @Override protected void before(Order order) { Checks.some(order); } }",
            "public class UserService extends BaseService<User, UserDao> { public void register(User user) { save(user); } }",
            "public class Checks { public static void some(Order order) { Audit.line(\"checked\"); } }",
        )
        add(
            "web",
            "@RestController public class OrderApi { Orders orders; @PostMapping(\"/orders\") public void create(Order order) { orders.place(order); } }",
            "@RestController public class UserApi { UserService users; @PostMapping(\"/users\") public void create(User user) { users.register(user); } }",
        )
        assertRuns(
            """
            OrderService.place
              [if order != null]
                BaseService.save
                  OrderService.before
                    Checks.some
                      Audit.line
                  BaseService.write
                    OrderDao.insert
                      Sql.run
                        Audit.line
            """,
            "OrderApi.create",
        )
        assertRuns(
            """
            UserService.register
              BaseService.save
                BaseService.before
                BaseService.write
                  UserDao.insert
                    Sql.run
                      Audit.line
            """,
            "UserApi.create",
        )
        assertWays("OrderDao.insert", "POST /orders: OrderApi.create → OrderService.place → BaseService.save → BaseService.write → OrderDao.insert")
        assertWays("Checks.some", "POST /orders: OrderApi.create → OrderService.place → BaseService.save → OrderService.before → Checks.some")
        assertWays(
            "Sql.run",
            "POST /orders: OrderApi.create → OrderService.place → BaseService.save → BaseService.write → OrderDao.insert → Sql.run",
            "POST /users: UserApi.create → UserService.register → BaseService.save → BaseService.write → UserDao.insert → Sql.run",
        )
        assertWays("BaseService.before", "POST /users: UserApi.create → UserService.register → BaseService.save → BaseService.before")
    }

    /** A job that streams, retries through a handed-over function, and asks each rule, one of which starts with its parent's. */
    fun testANightlyJobWithRules() {
        data()
        add(
            "core",
            "public interface Rule { void apply(String id); }",
            "public class AgeRule implements Rule { public void apply(String id) { check(id); } protected void check(String id) { Sql.run(\"age\"); } }",
            "public class SizeRule extends AgeRule { @Override public void apply(String id) { super.apply(id); after(); } @Override protected void check(String id) { Sql.run(\"size\"); } private void after() { Audit.line(\"size\"); } }",
            "public class Retry { public void times(int n, Runnable work) { if (n > 0) work.run(); } }",
            "public class Cleaner { List<Rule> rules; Retry retry; public void clean(List<String> ids) { ids.stream().filter(this::old).forEach(id -> retry.times(3, () -> remove(id))); report(); } boolean old(String id) { return id.length() > 1; } void remove(String id) { for (Rule rule : rules) rule.apply(id); } void report() { Audit.line(\"done\"); } }",
        )
        add("web", "public class Night { Cleaner cleaner; @org.springframework.scheduling.annotation.Scheduled(fixedRate = 1000) public void run() { cleaner.clean(List.of(\"a\")); } }")
        assertRuns(
            """
            Cleaner.clean
              Cleaner.old
              Retry.times
              Cleaner.remove
                [for each rule in rules]
                  [one of these runs: AgeRule]
                    AgeRule.apply
                      AgeRule.check
                        Sql.run
                          Audit.line
                  [SizeRule]
                    SizeRule.apply
                      AgeRule.apply
                        SizeRule.check
                          Sql.run
                            Audit.line
                      SizeRule.after
                        Audit.line
              Cleaner.report
                Audit.line
            """,
            "Night.run",
        )
        val start = "Scheduled every 1000 ms: Night.run → Cleaner.clean → Cleaner.remove →"
        assertWays("SizeRule.check", "$start SizeRule.apply → AgeRule.apply → SizeRule.check")
        assertWays("AgeRule.check", "$start AgeRule.apply → AgeRule.check")
    }

    /** A request that sends a message; its listener in another module works on, in a transaction's callback, through a chain of constructors. */
    fun testAMessageBetweenModules() {
        data()
        add(
            "core",
            "public interface Work<T> { T run(); }",
            "public class Tx { public <T> T in(Work<T> work) { begin(); T result = work.run(); end(); return result; } void begin() { Sql.run(\"begin\"); } void end() { Sql.run(\"commit\"); } }",
            "public class Document { public Document(String text) { layout(); } protected void layout() { int a = 1; } }",
            "public class Bill extends Document { public Bill(String text) { super(text); total(); } @Override protected void layout() { header(); } void header() { Audit.line(\"header\"); } void total() { int a = 1; } }",
            "public class Shop { org.springframework.kafka.core.KafkaTemplate<String, String> kafka; public void sell(String id) { check(id); kafka.send(\"sold\", id); } void check(String id) { Audit.line(id); } }",
        )
        add("web", "@RestController public class ShopApi { Shop shop; @PostMapping(\"/sell\") public void sell(String id) { shop.sell(id); } }")
        add("jobs", "public class Billing { Tx tx; @org.springframework.kafka.annotation.KafkaListener(topics = \"sold\") public void on(String id) { tx.in(() -> new Bill(id)); } }")
        assertRuns(
            """
            Shop.sell
              Shop.check
                Audit.line
              Billing.on (message)
                Tx.in
                  Tx.begin
                    Sql.run
                      Audit.line
                  Work.run
                  Tx.end
                    Sql.run
                      Audit.line
                new Bill
                  new Document
                    Bill.layout
                      Bill.header
                        Audit.line
                  Bill.total
            """,
            "ShopApi.sell",
        )
        assertWays(
            "Bill.header",
            "Kafka sold: Billing.on → new Bill → new Document → Bill.layout → Bill.header",
            "POST /sell: ShopApi.sell → Shop.sell → Billing.on → new Bill → new Document → Bill.layout → Bill.header",
        )
        assertWays("Document.layout", "no way found: all calls of new Document are on objects of other classes: new Document → Document.layout")
    }

    /** A tree walked in a circle, a default method that asks its class, a resource that closes, and a catch. */
    fun testATreeInALockedBlock() {
        data()
        add(
            "core",
            "public interface Visitor { void visit(Order order); default void enter(Order order) { visit(order); left(); } default void left() { int a = 1; } }",
            "public class Totals implements Visitor { public void visit(Order order) { Audit.line(\"total\"); } }",
            "public class Names implements Visitor { public void visit(Order order) { int a = 1; } @Override public void left() { Audit.line(\"left\"); } }",
            "public class Lock implements AutoCloseable { public Lock() { take(); } void take() { Sql.run(\"lock\"); } @Override public void close() { Sql.run(\"free\"); } }",
            "public class Tree { public void walk(Order order, Totals totals) { if (order == null) return; up(order, totals); totals.enter(order); } private void up(Order order, Totals totals) { walk(order.parent, totals); } }",
        )
        add(
            "web",
            "@RestController public class TreeApi { Tree tree; @GetMapping(\"/tree\") public void show(Order order) { try (Lock lock = new Lock()) { tree.walk(order, new Totals()); } catch (Exception e) { failed(e); } } private void failed(Exception e) { Audit.line(\"failed\"); } }",
        )
        assertRuns(
            """
            new Lock
              Lock.take
                Sql.run
                  Audit.line
            Tree.walk
              Tree.up
                Tree.walk (again)
              Visitor.enter
                Totals.visit
                  Audit.line
                Visitor.left
            Lock.close
              Sql.run
                Audit.line
            [on Exception]
              TreeApi.failed
                Audit.line
            """,
            "TreeApi.show",
        )
        assertWays("Totals.visit", "GET /tree: TreeApi.show → Tree.walk → Visitor.enter → Totals.visit")
        assertWays("Visitor.left", "GET /tree: TreeApi.show → Tree.walk → Visitor.enter → Visitor.left")
        assertWays("Lock.close", "GET /tree: TreeApi.show → Lock.close")
        assertEquals("no Names comes by", emptyList<String>(), CallGraphBuilder(project).callersUp(method("Names.left")).entryPaths.map { it.entryPoint.label })
    }

    /** Futures, an enum that picks the class, overloads, and a decorator around the real one, reached by two entry points. */
    fun testADecoratorBehindAnEnumAndTwoWaysIn() {
        data()
        add(
            "core",
            "public interface Store { void put(String key); }",
            "public class DiskStore implements Store { public void put(String key) { put(key, 1); } private void put(String key, int copies) { Sql.run(key); } }",
            "public class CachedStore implements Store { private final DiskStore inner; public CachedStore(DiskStore inner) { this.inner = inner; } public void put(String key) { forget(key); inner.put(key); } private void forget(String key) { Audit.line(key); } }",
            "public enum Kind { FAST, SAFE; public CachedStore open() { return new CachedStore(new DiskStore()); } }",
            "public class Uploads { public CompletableFuture<Void> upload(String key) { return CompletableFuture.supplyAsync(() -> name(key)).thenAccept(name -> Kind.FAST.open().put(name)); } String name(String key) { return key.trim() + 1; } }",
        )
        add("web", "@RestController public class UploadApi { Uploads uploads; @PostMapping(\"/upload\") public void upload(String key) { uploads.upload(key); } }")
        add("jobs", "public class Importer { public static void main(String[] args) { new Uploads().upload(args[0]); } }")
        assertRuns(
            """
            Uploads.upload
              Uploads.name
              Kind.open
                new CachedStore
              CachedStore.put
                CachedStore.forget
                  Audit.line
                DiskStore.put
                  DiskStore.put
                    Sql.run
                      Audit.line
            """,
            "UploadApi.upload",
        )
        assertWays(
            "CachedStore.forget",
            "POST /upload: UploadApi.upload → Uploads.upload → CachedStore.put → CachedStore.forget",
            "main Importer: Importer.main → Uploads.upload → CachedStore.put → CachedStore.forget",
        )
        assertWays(
            "Sql.run",
            "POST /upload: UploadApi.upload → Uploads.upload → CachedStore.put → DiskStore.put → DiskStore.put → Sql.run",
            "main Importer: Importer.main → Uploads.upload → CachedStore.put → DiskStore.put → DiskStore.put → Sql.run",
            // Nobody in this shop calls the DAOs
            "may be called dynamically (nothing in the code calls OrderDao.insert): OrderDao.insert → Sql.run",
            "may be called dynamically (nothing in the code calls UserDao.insert): UserDao.insert → Sql.run",
        )
    }

    private companion object {
        /** Modules can't be added while such a test runs, so they come with the project, inside its own source folder. */
        val MODULES = object : DefaultLightProjectDescriptor(Supplier { IdeaTestUtil.getMockJdk21() }) {
            override fun setUpProject(project: Project, handler: SetupHandler) {
                super.setUpProject(project, handler)
                val data = add(project, "data")
                val core = add(project, "core", data)
                add(project, "web", core, data)
                add(project, "jobs", core, data)
            }

            private fun add(project: Project, name: String, vararg uses: Module): Module {
                val module = WriteAction.compute<Module, Throwable> { ModuleManager.getInstance(project).newNonPersistentModule(name, JavaModuleType.getModuleType().id) }
                ModuleRootModificationUtil.updateModel(module) { model ->
                    model.sdk = sdk
                    model.getModuleExtension(LanguageLevelModuleExtension::class.java).languageLevel = LanguageLevel.JDK_21
                    model.addContentEntry("temp:///src/$name").addSourceFolder("temp:///src/$name", false)
                    PsiTestUtil.addProjectLibrary(model, "spring for $name", listOf(System.getProperty("reviewbuddy.springStubs").replace('\\', '/')))
                    uses.forEach(model::addModuleOrderEntry)
                }
                return module
            }
        }
    }
}
