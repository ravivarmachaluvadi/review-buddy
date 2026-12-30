package io.github.ravivarmachaluvadi.reviewbuddy.graph

import com.intellij.pom.java.LanguageLevel
import com.intellij.psi.JavaPsiFacade
import com.intellij.psi.PsiMethod
import com.intellij.psi.search.GlobalSearchScope
import com.intellij.testFramework.IdeaTestUtil
import com.intellij.testFramework.fixtures.LightJavaCodeInsightFixtureTestCase

/**
 * Phase 7j: which methods a call can run, when several classes have their own version of it. The Flows tab's walks up and
 * down and "Flow from here" have to agree, so each case is asked of all three.
 */
class WhichMethodRunsTest : LightJavaCodeInsightFixtureTestCase() {

    override fun getProjectDescriptor() = SpringStubs.projectDescriptor

    /** One file for each class, named by the first type each text declares. */
    private fun add(vararg types: String) = types.forEach { code ->
        val name = Regex("(?:class|interface|enum|record) (\\w+)").find(code)!!.groupValues[1]
        myFixture.addFileToProject("shop/$name.java", "package shop;\nimport org.springframework.web.bind.annotation.*;\n${code.trimIndent()}")
    }

    /** A controller whose one address, GET /run, does [body]. */
    private fun controller(body: String, fields: String = "") = add("@RestController public class Web { $fields @GetMapping(\"/run\") public void run() { $body } }")

    private fun method(name: String): PsiMethod =
        JavaPsiFacade.getInstance(project).findClass("shop." + name.substringBeforeLast('.'), GlobalSearchScope.projectScope(project))!!.methods.single { it.name == name.substringAfterLast('.') }

    private fun up(name: String): List<String> = CallGraphBuilder(project).callersUp(method(name)).entryPaths.map { path -> path.methods.joinToString(" → ") { it.display } }

    private fun down(name: String): List<String> = CallGraphBuilder(project, GraphLimits(calleeDepth = 1)).calleesDown(method(name)).map { it.method.display }

    private fun sequence(name: String): List<String> {
        fun names(events: List<SeqEvent>): List<String> = events.flatMap { event ->
            when (event) {
                is SeqCall -> listOf(event.method.display)
                is SeqBlock -> event.branches.flatMap { names(it.events) }
                is SeqSend -> emptyList()
            }
        }
        return names(CallSequenceBuilder(project, 1).build(method(name)).events)
    }

    private fun calls(name: String, vararg expected: String) {
        assertEquals("down from $name", expected.toList(), down(name))
        assertEquals("in order from $name", expected.toList(), sequence(name))
    }

    fun testACallOfOneImplementationIsNotACallOfAnother() {
        add(
            "public interface Rule { boolean ok(); }",
            "public class PriceRule implements Rule { public boolean ok() { return true; } }",
            "public class StockRule implements Rule { public boolean ok() { return false; } }",
        )
        controller("price.ok();", "private PriceRule price;")
        calls("Web.run", "PriceRule.ok")
        assertEquals(listOf("Web.run → PriceRule.ok"), up("PriceRule.ok"))
        assertEquals(emptyList<String>(), up("StockRule.ok"))
    }

    fun testACallOfTheChildsVersionIsNotACallOfTheParents() {
        add(
            "public class Importer { public void load() { int a = 1; } }",
            "public class CsvImporter extends Importer { @Override public void load() { int b = 2; } }",
        )
        controller("csv.load();", "private CsvImporter csv;")
        calls("Web.run", "CsvImporter.load")
        assertEquals(emptyList<String>(), up("Importer.load"))
    }

    fun testACallOfAMethodWithCodeCanRunTheChildsVersion() {
        add(
            "public class Importer { public void load() { int a = 1; } }",
            "public class CsvImporter extends Importer { @Override public void load() { int b = 2; } }",
        )
        controller("any.load();", "private Importer any;")
        calls("Web.run", "Importer.load", "CsvImporter.load")
        assertEquals(listOf("Web.run → Importer.load"), up("Importer.load"))
        assertEquals(listOf("Web.run → CsvImporter.load"), up("CsvImporter.load"))
        val graph = CallGraphBuilder(project)
        graph.callersUp(method("CsvImporter.load"))
        assertEquals("one of these runs: Importer, CsvImporter", graph.conditions.getValue("shop.Web#run()" to "shop.CsvImporter#load()").single().single().full)
    }

    fun testADefaultMethodCanRunItsOverridersVersion() {
        add(
            "public interface Watcher { default void added(String name) { int a = 1; } }",
            "public class IndexWatcher implements Watcher { @Override public void added(String name) { int b = 2; } }",
            "public class QuietWatcher implements Watcher { }",
        )
        controller("watcher.added(\"x\");", "private Watcher watcher;")
        calls("Web.run", "Watcher.added", "IndexWatcher.added")
        assertEquals(listOf("Web.run → IndexWatcher.added"), up("IndexWatcher.added"))
    }

    fun testASuperCallRunsTheParentsVersionOnly() {
        add(
            "public class Importer { public void load() { int a = 1; } }",
            "public class CsvImporter extends Importer { @Override public void load() { super.load(); } }",
            "public class XmlImporter extends Importer { @Override public void load() { int b = 2; } }",
        )
        controller("csv.load();", "private CsvImporter csv;")
        calls("CsvImporter.load", "Importer.load")
        assertEquals(listOf("Web.run → CsvImporter.load → Importer.load"), up("Importer.load"))
        assertEquals(emptyList<String>(), up("XmlImporter.load"))
    }

    fun testACallOnANarrowerTypeRunsOnlyWhatFitsIt() {
        add(
            "public interface Store { void save(String key); }",
            "public interface FastStore extends Store { }",
            "public class DiskStore implements Store { public void save(String key) { int a = 1; } }",
            "public class MemoryStore implements FastStore { public void save(String key) { int b = 2; } }",
        )
        controller("store.save(\"k\");", "private FastStore store;")
        calls("Web.run", "MemoryStore.save")
        assertEquals(listOf("Web.run → MemoryStore.save"), up("MemoryStore.save"))
        assertEquals(emptyList<String>(), up("DiskStore.save"))
    }

    /** A class that has the method from its parent and says so by an interface: the parent's version runs. */
    fun testAParentsMethodServesTheInterfaceOfItsChild() {
        add(
            "public interface Named { String title(); }",
            "public class Item { public String title() { return \"t\" + 1; } }",
            "public class Book extends Item implements Named { }",
            "public class Shelf implements Named { public String title() { return \"s\" + 1; } }",
        )
        controller("named.title();", "private Named named;")
        calls("Web.run", "Item.title", "Shelf.title")
        assertEquals(listOf("Web.run → Item.title"), up("Item.title"))
    }

    /**
     * Phase 7m, gravitee-api-management #25185: the child's interface declares the method again with its own types, so the
     * parent's `update(T)` and the interface's `update(User)` only look alike in the child.
     */
    fun testAParentsMethodServesAnInterfaceThatNamesItsTypes() {
        add(
            "public class User { }",
            "public interface Crud<T> { T update(T item); }",
            "public interface UserRepository extends Crud<User> { @Override User update(User user); }",
            "public abstract class JdbcCrud<T> { public T update(T item) { statement(item); return item; } protected void statement(T item) { int a = 1; } }",
            "public class JdbcUsers extends JdbcCrud<User> implements UserRepository { @Override protected void statement(User user) { int b = 2; } }",
            "public class JdbcNames extends JdbcCrud<String> { @Override protected void statement(String name) { int c = 3; } }",
        )
        controller("users.update(new User());", "private UserRepository users;")
        assertEquals(listOf("Web.run → JdbcCrud.update"), up("JdbcCrud.update"))
        assertEquals(listOf("Web.run → JdbcCrud.update → JdbcUsers.statement"), up("JdbcUsers.statement"))
        assertEquals("a table of names is no table of users", emptyList<String>(), up("JdbcNames.statement"))
    }

    /** Phase 7m: steps are kept for the next way. One step on two objects, and one caller with two callees, are each two. */
    fun testAStepThatIsKeptIsOnlyUsedForTheSameObjectAndTheSameCall() {
        add(
            "public abstract class Base { public void run() { hook(); } abstract void hook(); }",
            "public class One extends Base { void hook() { int a = 1; } void work(int n) { int c = n; } }",
            "public class Two extends Base { void hook() { int b = 2; } }",
            "@RestController public class Web { One one; Base any; int n; @GetMapping(\"/one\") public void one() { if (n > 1) one.run(); if (n > 2) one.work(n); } @GetMapping(\"/any\") public void any() { any.run(); } }",
        )
        val graph = CallGraphBuilder(project)
        for (name in listOf("One.hook", "One.work")) graph.callersUp(method(name))
        fun under(from: String, to: String) = graph.conditions.entries.filter { from in it.key.first && to in it.key.second }.flatMap { it.value }.map { one -> one.joinToString { it.full } }.toSet()
        assertEquals("known on /one, not on /any", setOf("", "one of these runs: One, Two"), under("Base#run", "One#hook"))
        assertEquals(setOf("if n > 1"), under("Web#one", "Base#run"))
        assertEquals(setOf("if n > 2"), under("Web#one", "One#work"))

        val ways = WayFinder(project).find(method("One.hook")).ways.associate { way -> way.entryPoint!!.label to way.calls.map { call -> call.under.joinToString { it.full } } }
        assertEquals(mapOf("GET /one" to listOf("if n > 1", ""), "GET /any" to listOf("", "one of these runs: One, Two")), ways)
    }

    /** Phase 7m: what a type can be is kept too; two types of one class in angle brackets are two. */
    fun testWhatATypeCanBeIsKeptForThatTypeOnly() {
        add(
            "public class Master { }", "public class Worker { }",
            "public abstract class Handler<T> { public void run(T what) { on(what); } abstract void on(T what); }",
            "public class MasterHandler extends Handler<Master> { void on(Master what) { int a = 1; } }",
            "public class WorkerHandler extends Handler<Worker> { void on(Worker what) { int b = 2; } }",
            "@RestController public class Web { Handler<Master> masters; Handler<Worker> workers; @GetMapping(\"/masters\") public void a() { masters.run(new Master()); } @GetMapping(\"/workers\") public void b() { workers.run(new Worker()); } }",
        )
        assertEquals(listOf("Web.a → Handler.run → MasterHandler.on"), up("MasterHandler.on"))
        assertEquals(listOf("Web.b → Handler.run → WorkerHandler.on"), up("WorkerHandler.on"))
    }

    /** Phase 7m: the same name isn't enough, the interface may have an overload of its own. */
    fun testAnOverloadOfAChildsInterfaceIsNotServedByTheParent() {
        add(
            "public class User { }",
            "public interface UserRepository { User update(User user); User update(User user, int version); }",
            "public abstract class JdbcCrud<T> { public T update(T item) { return item; } }",
            "public class JdbcUsers extends JdbcCrud<User> implements UserRepository { @Override public User update(User user, int version) { return user; } }",
        )
        controller("users.update(new User(), 3);", "private UserRepository users;")
        assertEquals(emptyList<String>(), up("JdbcCrud.update"))
        assertEquals(listOf("Web.run → JdbcUsers.update"), up("JdbcUsers.update"))
    }

    /** Phase 7m: with many versions the calls are looked up once for all of them. That must find what the search for one finds. */
    fun testTheCallsOfOneOfManyVersionsAreFoundAsThoseOfOneOfTwo() {
        add("public interface Command { int execute(int n); default int execute(String s) { return s.length() + 1; } }", "public class Two extends One { @Override public int execute(int n) { return super.execute(n) + 2; } }")
        add("public class One implements Command { public int execute(int n) { return n + 1; } int twice(int n) { return execute(n) + this.execute(n); } }")
        add("public class Uses { Command any; One one; Two two; void any() { any.execute(1); } void lost() { missing.execute(1); } void text() { any.execute(\"a\"); } void one() { one.execute(1); } void two() { two.execute(1); } java.util.function.IntUnaryOperator ref() { return one::execute; } int execute(int n) { return n; } void own() { execute(1); } }")
        val expected = setOf("Uses.any", "Uses.one", "Uses.ref", "One.twice", "Two.execute")
        fun callers() = CallGraphBuilder(project).callers(CallGraphBuilder.MethodCode(method("One.execute"))).map { it.code.node.display }.toSet()
        assertEquals(expected, callers())
        fun ofText() = CallGraphBuilder(project).callers(CallGraphBuilder.MethodCode(JavaPsiFacade.getInstance(project).findClass("shop.Command", GlobalSearchScope.projectScope(project))!!.methods.single { !CallTargets.isAbstract(it) })).map { it.code.node.display }
        assertEquals(listOf("Uses.text"), ofText())
        // The calls of the interface's method with those of what implements it, as the Flows tab reads them
        fun ofAny() = CallGraphBuilder(project).callers(CallGraphBuilder.MethodCode(JavaPsiFacade.getInstance(project).findClass("shop.Command", GlobalSearchScope.projectScope(project))!!.methods.single { CallTargets.isAbstract(it) }), viaImplementations = true).map { it.code.node.display }.toSet()
        val any = setOf("Uses.any", "Uses.one", "Uses.ref", "Uses.two", "One.twice", "Two.execute")
        assertEquals(any, ofAny())
        for (i in 1..25) add("public class Other$i implements Command { public int execute(int n) { return n + $i; } }")
        // The first place with this name means another method: each place is asked for itself
        add("public class Apart { int execute(int n) { return n; } int own() { return execute(1); } }")
        assertEquals(expected, callers())
        assertEquals(listOf("Uses.text"), ofText())
        assertEquals(any, ofAny())
    }

    fun testATemplateMethodRunsTheStepsOfEachChild() {
        add(
            "public abstract class Export { public final void write() { row(); } protected abstract void row(); }",
            "public class CsvExport extends Export { protected void row() { int a = 1; } }",
            "public class PdfExport extends Export { protected void row() { int b = 2; } }",
        )
        controller("csv.write();", "private CsvExport csv;")
        calls("Web.run", "Export.write")
        calls("Export.write", "CsvExport.row", "PdfExport.row")
        assertEquals(listOf("Web.run → Export.write → CsvExport.row"), up("CsvExport.row"))
    }

    /** Without a class before it, a call is made on the class it stands in: not on that class's parents' other children. */
    fun testACallWithoutAClassBeforeItIsMadeOnItsOwnClass() {
        add(
            "public class Import { protected void check() { int a = 1; } }",
            "public class CsvImport extends Import { public void load() { check(); } }",
            "public class XmlImport extends Import { @Override protected void check() { int b = 2; } }",
        )
        controller("csv.load();", "private CsvImport csv;")
        calls("CsvImport.load", "Import.check")
        assertEquals(emptyList<String>(), up("XmlImport.check"))
    }

    fun testTheTypesInAngleBracketsHaveToFit() {
        add(
            "public class Master { }",
            "public class Worker { }",
            "public interface Listener<T> { void on(T what); }",
            "public class MasterListener implements Listener<Master> { public void on(Master what) { int a = 1; } }",
            "public class WorkerListener implements Listener<Worker> { public void on(Worker what) { int b = 2; } }",
        )
        controller("masters.on(new Master());", "private Listener<Master> masters;")
        calls("Web.run", "MasterListener.on")
        assertEquals(listOf("Web.run → MasterListener.on"), up("MasterListener.on"))
        assertEquals(emptyList<String>(), up("WorkerListener.on"))
    }

    /** Kafka #24501: a `Consumer<String, String>` isn't the wrapper written for `byte[]`. */
    fun testAnArrayInAngleBracketsFitsOnlyAnArrayOfItsKind() {
        add(
            "public interface Reader<T> { void read(T what); }",
            "public class TextReader implements Reader<String> { public void read(String what) { int a = 1; } }",
            "public class ByteReader implements Reader<byte[]> { public void read(byte[] what) { int b = 2; } }",
            "public class LongReader implements Reader<long[]> { public void read(long[] what) { int c = 3; } }",
            "public class NamesReader implements Reader<String[]> { public void read(String[] what) { int d = 4; } }",
            "public class AnyReader<T> implements Reader<T> { public void read(T what) { int e = 5; } }",
        )
        controller("texts.read(\"a\"); more();", "private Reader<String> texts; private Reader<byte[]> bytes; private Reader<Object> all; void more() { bytes.read(null); } void every() { all.read(null); } void keep(Object given) { all = (Reader<Object>) given; }" +
            " private Reader<java.io.Serializable> kept; private Reader<Number> counts; void stored() { kept.read(null); } void counted() { counts.read(null); }")
        calls("Web.run", "AnyReader.read", "TextReader.read", "Web.more")
        calls("Web.more", "AnyReader.read", "ByteReader.read")
        assertEquals(emptyList<String>(), up("LongReader.read"))
        assertEquals(emptyList<String>(), up("NamesReader.read"))
        // Kept as a wider type with a cast, as with classes
        assertEquals(5, down("Web.every").size)
        assertEquals("an array is Serializable too", 5, down("Web.stored").size)
        calls("Web.counted", "AnyReader.read")
    }

    /** `catch (StockException | PriceException e)` holds one of these two, or of their children, and no other of the shop's exceptions (phase 7o). */
    fun testSeveralExceptionsCaughtTogetherAreOnlyThese() {
        add(
            "public abstract class ShopException extends RuntimeException { public abstract int code(); public int status() { return 0; } }",
            "public class StockException extends ShopException { public int code() { return 1; } }",
            "public class EmptyException extends StockException { public int code() { return 2; } }",
            "public class PriceException extends ShopException { public int code() { return 3; } @Override public int status() { return 5; } }",
            "public class LateException extends ShopException { public int code() { return 4; } @Override public int status() { return 6; } }",
        )
        controller("try { a(); } catch (StockException | PriceException e) { e.code(); e.status(); }", "static void a() { }")
        calls("Web.run", "Web.a", "EmptyException.code", "PriceException.code", "StockException.code", "ShopException.status", "PriceException.status")
        for (name in listOf("StockException.code", "EmptyException.code", "PriceException.code", "ShopException.status", "PriceException.status")) assertEquals(listOf("Web.run → $name"), up(name))
        for (name in listOf("LateException.code", "LateException.status")) assertEquals("not caught there", emptyList<String>(), up(name))
    }

    /** What stands in the body of an enum constant runs when it is called, and not when the enum is loaded (phase 7o). */
    fun testTheBodyOfAnEnumConstantIsCalledLikeAnyClass() {
        add(
            "public enum Shipping { POST { @Override public int price() { return stamps(); } }, PICKUP { private final int most = limit(); @Override public int price() { Runnable later = () -> free(); return 0; } };" +
                " public abstract int price(); int stamps() { return 1; } int free() { return 0; } static int limit() { return 9; } }",
        )
        controller("any.price();", "private Shipping any;")
        calls("Web.run", "Shipping.PICKUP.price", "Shipping.POST.price")
        assertEquals(listOf("Web.run → Shipping.POST.price → Shipping.stamps"), up("Shipping.stamps"))
        assertEquals(listOf("Web.run → Shipping.PICKUP.price → Shipping.free"), up("Shipping.free"))
        assertEquals("its fields are filled with the enum", "runs when Shipping is first used", NoEntryPoint.why(listOf(CallGraphBuilder(project).callersUp(method("Shipping.limit"))), callerDepth = 8))
        assertEquals(listOf("GET /run"), WayFinder(project).find(method("Shipping.stamps")).ways.mapNotNull { it.entryPoint?.label })
    }

    fun testAMethodReferenceFollowsTheSameRule() {
        add(
            "public interface Rule { boolean ok(); }",
            "public class PriceRule implements Rule { public boolean ok() { return true; } }",
            "public class StockRule implements Rule { public boolean ok() { return false; } }",
        )
        controller("java.util.function.Predicate<StockRule> p = StockRule::ok; java.util.function.Supplier<Boolean> s = price::ok;", "private PriceRule price;")
        assertEquals(listOf("Web.run → PriceRule.ok"), up("PriceRule.ok"))
        assertEquals(listOf("StockRule.ok", "PriceRule.ok"), down("Web.run"))
    }

    /** Two anonymous versions are two, each named by what it is one of. */
    fun testAnonymousAndLocalClassesHaveNames() {
        add(
            "public interface Rule { boolean ok(); }",
            """
            public class Rules {
                Rule first() { return new Rule() { public boolean ok() { return a(); } }; }
                Rule second() { return new Rule() { public boolean ok() { return b(); } }; }
                Rule third() { class Late implements Rule { public boolean ok() { return a(); } } return new Late(); }
                boolean a() { return hashCode() > 1; }
                boolean b() { return hashCode() > 2; }
            }
            """,
            "public enum Size implements Rule { SMALL { public boolean ok() { return hashCode() > 3; } } }",
        )
        controller("rule.ok();", "private Rule rule;")
        assertEquals(listOf("Late.ok", "Size.SMALL.ok", "anonymous Rule.ok", "anonymous Rule.ok"), down("Web.run").sorted())
        assertEquals(4, CallGraphBuilder(project).calleesDown(method("Web.run")).map { it.method.key }.distinct().size)
        assertEquals(4, sequence("Web.run").size)
    }

    /** Code that every class which can be meant replaces never runs by that call. */
    fun testAVersionThatEveryChildReplacesDoesNotRun() {
        add(
            "public abstract class Strategy { public void apply() { int a = 1; } }",
            "public class Online extends Strategy { @Override public void apply() { super.apply(); } }",
            "public class Offline extends Strategy { @Override public void apply() { int b = 2; } }",
        )
        controller("strategy.apply();", "private Strategy strategy;")
        calls("Web.run", "Offline.apply", "Online.apply")
        assertEquals(listOf("Web.run → Online.apply → Strategy.apply"), up("Strategy.apply"))
    }

    /** gravitee, phase 7m: `users.update(…)` stands there, and runs the version of the class. "Nothing calls it" would be wrong. */
    fun testAReplacedVersionSaysWhichOneItsCallsRun() {
        fun why(name: String) = method(name).let { called -> NoEntryPoint.why(listOf(CallGraphBuilder(project).callersUp(called)), 8) to WayFinder(project).find(called).why }
        add(
            "public interface Users { default void update() { int a = 1; } default void delete() { int b = 2; } }",
            "public class DbUsers implements Users { public void update() { int c = 3; } public void delete() { int d = 4; } }",
        )
        controller("users.update();", "private Users users;")
        val update = "every call of it runs DbUsers.update instead (Users.update)"
        assertEquals(update to update, why("Users.update"))
        val delete = "may be called dynamically (nothing in the code calls Users.delete)"
        assertEquals("no call at all", delete to delete, why("Users.delete"))
    }

    /**
     * Seen on hawkbit #2833: the parent class serves every kind of manager, but the one kind asked for here has its own version. The other
     * kind keeps the parent's.
     */
    fun testAParentsVersionCountsOnlyWhereAChildOfThatKindKeepsIt() {
        add(
            "public interface Manager { void update(); }",
            "public interface SetManager extends Manager { }",
            "public interface TagManager extends Manager { }",
            "public abstract class BaseManager implements Manager { public void update() { int a = 1; } }",
            "public class SetManagerImpl extends BaseManager implements SetManager { @Override public void update() { int b = 2; } }",
            "public class TagManagerImpl extends BaseManager implements TagManager { }",
        )
        add("@RestController public class Web { private SetManager sets; private TagManager tags; @GetMapping(\"/s\") public void set() { sets.update(); } @GetMapping(\"/t\") public void tag() { tags.update(); } }")
        calls("Web.set", "SetManagerImpl.update")
        calls("Web.tag", "BaseManager.update")
        assertEquals(listOf("Web.tag → BaseManager.update"), up("BaseManager.update"))
    }

    /** Seen on hawkbit #2833: `sets.find()` gives a `? extends SetModel`, and only what a SetModel can be runs. */
    fun testAValueHeldAsAnUnknownKindOfAClassRunsOnlyThatKind() {
        add(
            "public interface Named { String title(); }",
            "public interface SetModel extends Named { }",
            "public class SetEntity implements SetModel { public String title() { String s = \"a\"; return s + 1; } }",
            "public class TagEntity implements Named { public String title() { String s = \"b\"; return s + 2; } }",
            "public interface Sets<T extends SetModel> { T find(); }",
        )
        controller("sets.find().title();", "private Sets<? extends SetModel> sets;")
        calls("Web.run", "Sets.find", "SetEntity.title")
        assertEquals(emptyList<String>(), up("TagEntity.title"))
    }

    fun testALibraryCallOnAnUnknownKindOfARepositoryKeepsItsName() {
        add(
            "public class Order { }",
            "public interface OrderRepository extends org.springframework.data.jpa.repository.JpaRepository<Order, Long> { }",
            "public interface Stores<T extends OrderRepository> { T find(); }",
        )
        controller("stores.find().save(new Order());", "private Stores<? extends OrderRepository> stores;")
        assertEquals(listOf("Stores.find", "OrderRepository.save"), sequence("Web.run").filter { !it.startsWith("new ") })
    }

    /** Seen on halo #7822: every class has its own `added`; only a lambda would keep the interface's. */
    fun testADefaultMethodEveryClassReplacesRunsOnlyWhereALambdaIsWritten() {
        add(
            "public interface Watcher { void stop(); default void added() { int a = 1; } }",
            "public class LogWatcher implements Watcher { public void stop() { } @Override public void added() { int b = 2; } }",
        )
        controller("watcher.added();", "private Watcher watcher;")
        calls("Web.run", "LogWatcher.added")
        add("public class Wiring { Watcher quiet() { return () -> { }; } }")
        calls("Web.run", "Watcher.added", "LogWatcher.added")
    }

    /** Quiet cases: a child that keeps it, or no child in the project at all (a library may make one). */
    /** Spring Data makes the class of an interface nobody implements, and it keeps the `default` method another class replaces. */
    fun testAnInterfaceWhoseClassALibraryMakesKeepsItsDefaultMethod() {
        add(
            "public interface Repo { default int find() { int a = 1; return a; } }",
            "public interface OrderRepo extends Repo { }",
            "public class FileRepo implements Repo { public int find() { int b = 2; return b; } }",
        )
        controller("orders.find();", "private OrderRepo orders;")
        calls("Web.run", "Repo.find")
        assertEquals(listOf("Web.run → Repo.find"), up("Repo.find"))
        assertEquals(emptyList<String>(), up("FileRepo.find"))
        add("public class Report { Repo any; public Report(Repo any) { this.any = any; any.find(); } int all() { return any.find(); } }")
        calls("Report.all", "Repo.find", "FileRepo.find")
    }

    fun testAVersionThatOneChildKeepsOrThatHasNoChildStays() {
        add(
            "public abstract class Strategy { public void apply() { int a = 1; } }",
            "public class Online extends Strategy { @Override public void apply() { int c = 3; } }",
            "public class Offline extends Strategy { }",
            "public interface Repo { default void find() { int b = 2; } void other(); }",
        )
        controller("strategy.apply(); repo.find();", "private Strategy strategy; private Repo repo;")
        calls("Web.run", "Strategy.apply", "Online.apply", "Repo.find")
        assertEquals(listOf("Web.run → Repo.find"), up("Repo.find"))
    }

    /** A narrower interface that only declares the method again has no code a call on the wider one could run. */
    fun testAMethodWithoutCodeIsNotRunByACallOnAWiderType() {
        add(
            "public interface Condition { default Condition not() { return null; } }",
            "public interface LabelCondition extends Condition { @Override LabelCondition not(); }",
            "public class HasLabel implements LabelCondition { public LabelCondition not() { return new HasLabel(); } }",
            "public class LacksLabel implements LabelCondition { public LabelCondition not() { return new LacksLabel(); } }",
            "public class Equal implements Condition { }",
            "public interface OpenCondition extends Condition { @Override Condition not(); }",
        )
        controller("any.not();", "private Condition any;")
        calls("Web.run", "Condition.not", "HasLabel.not", "LacksLabel.not")
        assertEquals(emptyList<String>(), up("LabelCondition.not"))
        assertEquals("nor one no class of the project has", emptyList<String>(), up("OpenCondition.not"))
    }

    /** A record's own methods are written nowhere: their step opens at the value they give, not at the top of the file. */
    fun testAMethodJavaWritesOpensWhereItsValueIsDeclared() {
        myFixture.addFileToProject("shop/Price.java", "package shop;\n\npublic record Price(\n    long amount,\n    String currency) {\n}\n")
        controller("price.currency();", "private Price price;")
        IdeaTestUtil.withLevel(module, LanguageLevel.JDK_21) {
            val step = CallGraphBuilder(project).calleesDown(method("Web.run")).single().method
            assertEquals("Price.currency" to 4, step.display to step.line)
        }
    }

    /** What "Flow from here" lists from [name], a level more for each arrow. */
    private fun lines(name: String): List<String> {
        fun lines(events: List<SeqEvent>, indent: String): List<String> = events.flatMap { event ->
            when (event) {
                is SeqCall -> listOf(indent + event.method.display + if (event.recursive) " (recursive)" else "") + lines(event.inner, "$indent> ")
                is SeqBlock -> event.branches.flatMap { lines(it.events, indent) }
                is SeqSend -> emptyList()
            }
        }
        return lines(CallSequenceBuilder(project, 8).build(method(name)).events, "")
    }

    private fun below(name: String, depth: Int): List<String> {
        fun lines(nodes: List<CalleeNode>, indent: String): List<String> = nodes.flatMap { listOf(indent + it.method.display) + lines(it.callees, "$indent> ") }
        return lines(CallGraphBuilder(project, GraphLimits(calleeDepth = depth)).calleesDown(method(name)), "")
    }

    private fun addConfigs() {
        add(
            "public abstract class Config { public void build() { init(); } abstract void init(); }",
            "public class Inner extends Config { void init() { work(); } void work() { int a = 1; } }",
            "public class Outer extends Config { Inner inner; void init() { inner.build(); } }",
        )
        controller("outer.build();", "private Outer outer;")
    }

    /**
     * Phase 7m, seen in the IDE: one engine sets up another by the method both inherit. That is no circle, so the way goes on, and no
     * call of it is "recursive".
     */
    fun testAMethodRunsAgainOnAnotherObject() {
        addConfigs()
        assertEquals(listOf("Web.run → Config.build → Outer.init → Config.build → Inner.init → Inner.work"), up("Inner.work"))
        assertEquals(listOf("Config.build", "> Outer.init", "> > Config.build", "> > > Inner.init", "> > > > Inner.work"), lines("Web.run"))
        assertEquals(lines("Web.run"), below("Web.run", 8))
        assertEquals(listOf("Config.build", "> Inner.init", "> > Inner.work"), below("Outer.init", 8))
    }

    /** The way is 5 calls long: with a limit of 4 its end isn't seen, and that is said. With 3 the next step up would be `build` again. */
    fun testAWayOverTwoObjectsPastTheLimitIsSaid() {
        addConfigs()
        for (limit in 3..4) {
            val walk = CallGraphBuilder(project, GraphLimits(callerDepth = limit)).callersUp(method("Inner.work"))
            assertEquals(emptyList<EntryPath>(), walk.entryPaths)
            assertTrue("limit $limit", walk.cutAtDepth)
        }
        assertFalse(CallGraphBuilder(project, GraphLimits(callerDepth = 5)).callersUp(method("Inner.work")).cutAtDepth)
    }

    /** A leaf that visits the next leaf can be the same one, as far as anybody can tell: it goes round, and each walk ends. */
    fun testAMethodThatCanRunOnTheSameObjectIsRecursive() {
        add(
            "public abstract class Node { public void visit() { each(); } abstract void each(); }",
            "public class Leaf extends Node { Leaf next; void each() { work(); next.visit(); } void work() { int a = 1; } }",
        )
        controller("leaf.visit();", "private Leaf leaf;")
        assertEquals(listOf("Web.run → Node.visit → Leaf.each → Leaf.work"), up("Leaf.work"))
        assertEquals(listOf("Node.visit", "> Leaf.each", "> > Leaf.work", "> > Node.visit (recursive)"), lines("Web.run"))
        assertEquals(listOf("Node.visit", "> Leaf.each", "> > Leaf.work"), below("Web.run", 8))
        assertEquals("from any node", listOf("Leaf.each", "> Leaf.work", "> Node.visit (recursive)"), lines("Node.visit"))
        // A bud's next one is a leaf or a bud: maybe itself
        add("public class Bud extends Leaf { }", "public class Twig extends Node { void each() { int a = 1; } }", "public class Garden { Bud bud; void walk() { bud.visit(); } }")
        assertEquals(listOf("Node.visit", "> Leaf.each", "> > Leaf.work", "> > Node.visit (recursive)"), lines("Garden.walk"))
    }
}
