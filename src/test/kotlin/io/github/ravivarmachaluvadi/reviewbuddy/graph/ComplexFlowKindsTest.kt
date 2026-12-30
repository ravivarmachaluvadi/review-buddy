package io.github.ravivarmachaluvadi.reviewbuddy.graph

import com.intellij.psi.JavaPsiFacade
import com.intellij.psi.PsiMethod
import com.intellij.psi.search.GlobalSearchScope
import com.intellij.testFramework.fixtures.LightJavaCodeInsightFixtureTestCase

/**
 * Phase 7j: the kinds of complex code that large pull requests are full of, each with the whole flow it has to give. Which version of a method
 * runs has its own tests ([WhichMethodRunsTest]), and so have messages ([MessageFlowsTest]).
 */
class ComplexFlowKindsTest : LightJavaCodeInsightFixtureTestCase() {

    override fun getProjectDescriptor() = SpringStubs.projectDescriptor

    private fun add(vararg types: String) = types.forEach { code ->
        val name = Regex("(?:class|interface|enum|record) (\\w+)").find(code)!!.groupValues[1]
        myFixture.addFileToProject("shop/$name.java", "package shop;\nimport java.util.*;\nimport java.util.concurrent.*;\nimport org.springframework.web.bind.annotation.*;\n${code.trimIndent()}")
    }

    private fun controller(body: String, fields: String = "", more: String = "") =
        add("@RestController public class Web { $fields @GetMapping(\"/run\") public void run() { $body } $more }")

    private fun method(name: String): PsiMethod = methods(name).single()

    private fun methods(name: String): List<PsiMethod> =
        JavaPsiFacade.getInstance(project).findClass("shop." + name.substringBeforeLast('.'), GlobalSearchScope.projectScope(project))!!.methods.filter { it.name == name.substringAfterLast('.') }

    private fun up(method: PsiMethod): List<String> =
        CallGraphBuilder(project).callersUp(method).entryPaths.map { path -> "${path.entryPoint.label}: " + path.methods.joinToString(" → ") { it.display } }.sorted()

    private fun up(name: String) = up(method(name))

    private fun down(name: String): List<String> = CallGraphBuilder(project, GraphLimits(calleeDepth = 1)).calleesDown(method(name)).map { it.method.display }

    fun testOverloadsAreToldApartByTheirArguments() {
        add("public class Prices { public void set(int a) { int x = 1; } public void set(String a) { int y = 2; } public void set(Object a) { int z = 3; } }")
        controller("prices.set(\"5\");", "private Prices prices;")
        val byParameter = methods("Prices.set").associate { it.parameterList.parameters.single().type.presentableText to up(it).size }
        assertEquals(mapOf("int" to 0, "String" to 1, "Object" to 0), byParameter)
    }

    fun testStreamsLambdasAndMethodReferencesBelongToTheMethodAroundThem() {
        add("public class Rows { public boolean keep(String a) { return a.length() > 1; } public String name(String a) { return a + 1; } public void send(String a) { int x = 1; } }")
        controller("ids.stream().filter(rows::keep).map(id -> rows.name(id)).forEach(id -> { if (id != null) rows.send(id); });", "private List<String> ids; private Rows rows;")
        assertEquals(listOf("Rows.keep", "Rows.name", "Rows.send"), down("Web.run"))
        assertEquals(listOf("GET /run: Web.run → Rows.send"), up("Rows.send"))
    }

    fun testCompletableFutureStepsRunInTheOrderOfTheChain() {
        add("public class Load { public String fetch() { return \"a\" + 1; } public String clean(String a) { return a + 2; } public void store(String a) { int x = 1; } public Void failed(Throwable t) { return null; } }")
        controller("CompletableFuture.supplyAsync(load::fetch).thenApply(load::clean).thenAccept(s -> load.store(s)).exceptionally(load::failed);", "private Load load;")
        assertEquals(listOf("Load.fetch", "Load.clean", "Load.store", "Load.failed"), down("Web.run"))
        assertEquals(listOf("GET /run: Web.run → Load.store"), up("Load.store"))
    }

    fun testAReactiveChainsStepsAreSteps() {
        add(
            "public class Mono<T> { public <R> Mono<R> flatMap(java.util.function.Function<T, Mono<R>> f) { return null; } public Mono<T> doOnNext(java.util.function.Consumer<T> c) { return this; } }",
            "public class Posts { public Mono<String> find() { return null; } public Mono<String> publish(String a) { return new Mono<String>(); } public void log(String a) { int x = 1; } }",
        )
        controller("posts.find().flatMap(p -> posts.publish(p).doOnNext(posts::log));", "private Posts posts;")
        assertEquals(listOf("Posts.find", "Mono.flatMap", "Posts.publish", "Mono.doOnNext", "Posts.log"), down("Web.run"))
        assertEquals(listOf("GET /run: Web.run → Posts.log"), up("Posts.log"))
    }

    /** What runs inside a transaction's callback is a step of the method that hands the callback over. */
    fun testATransactionsCallbackBelongsToItsMethod() {
        add(
            "public interface Callback<T> { T inTransaction(Object status); }",
            "public class Tx { public <T> T execute(Callback<T> action) { return action.inTransaction(this); } }",
            "public class Orders { public String save() { return \"o\" + 1; } public void audit() { int x = 1; } }",
        )
        controller("tx.execute(status -> { orders.save(); return null; }); tx.execute(new Callback<Object>() { public Object inTransaction(Object s) { orders.audit(); return null; } });", "private Tx tx; private Orders orders;")
        assertEquals(listOf("Tx.execute", "Orders.save", "Orders.audit"), down("Web.run"))
        assertTrue(up("Orders.save").contains("GET /run: Web.run → Orders.save"))
        assertTrue(up("Orders.audit").contains("GET /run: Web.run → Orders.audit"))
    }

    /** `@Async` starts another thread, but the call is written like any other. */
    fun testAnAsyncMethodIsAStepOfItsCaller() {
        myFixture.addFileToProject("org/springframework/scheduling/annotation/Async.java", "package org.springframework.scheduling.annotation; public @interface Async { }")
        add("public class Mails { @org.springframework.scheduling.annotation.Async public void send() { build(); } private void build() { int x = 1; } }")
        controller("mails.send();", "private Mails mails;")
        assertEquals(listOf("GET /run: Web.run → Mails.send → Mails.build"), up("Mails.build"))
    }

    /** Spring gives an event to its listener by type: no call says so, so the listener is where its own flow starts, and the sender's says that it sends. */
    fun testAnApplicationEventsListenerStartsItsOwnFlow() {
        add(
            "public class Paid { }",
            "public class Bills { @org.springframework.context.event.EventListener public void on(Paid paid) { print(); } void print() { int x = 1; } }",
        )
        myFixture.addFileToProject("org/springframework/context/ApplicationEventPublisher.java", "package org.springframework.context; public interface ApplicationEventPublisher { void publishEvent(Object event); }")
        controller("bus.publishEvent(new Paid());", "private org.springframework.context.ApplicationEventPublisher bus;")
        assertEquals(1, up("Bills.print").size)
        assertTrue(up("Bills.print").single().endsWith(": Bills.on → Bills.print"))
        val graph = CallGraphBuilder(project).also { it.calleesDown(method("Web.run")) }
        val said = UnlinkedSend(MessageName("event Paid"), "the listeners of an application's own events aren't looked for; each has a flow of its own")
        assertEquals(listOf(said), graph.unlinkedSends["shop.Web#run()"])
        assertEquals(said, CallSequenceBuilder(project, 1).build(method("Web.run")).events.filterIsInstance<SeqSend>().single().send)
    }

    fun testACircleEndsAndBothEntryPointsAreFound() {
        add(
            "public class Tree { public void walk(int n) { if (n > 0) child(n); } void child(int n) { walk(n - 1); leaf(); } void leaf() { int x = 1; } }",
            "public class Night { @org.springframework.scheduling.annotation.Scheduled(cron = \"0 0 1 * * *\") public void clean() { tree.walk(3); } private Tree tree; }",
        )
        controller("tree.walk(1);", "private Tree tree;")
        val found = up("Tree.leaf")
        assertEquals(found.toString(), 2, found.size)
        assertTrue(found.contains("GET /run: Web.run → Tree.walk → Tree.child → Tree.leaf"))
        assertTrue(found.any { it.endsWith("Night.clean → Tree.walk → Tree.child → Tree.leaf") })
    }

    fun testInnerAndNestedClassesAreClassesOfTheirOwn() {
        add("public class Outer { public class Part { public void run() { helper(); } } public static class Tool { public void run() { int x = 1; } } void helper() { int y = 2; } }")
        controller("part.run();", "private Outer.Part part;")
        assertEquals(listOf("GET /run: Web.run → Part.run → Outer.helper"), up("Outer.helper"))
        assertEquals(emptyList<String>(), up("Outer.Tool.run"))
    }

    /** What a handler does for a thrown exception is its own flow; the method that throws only makes the exception. */
    fun testAnExceptionHandlerStartsItsOwnFlow() {
        add(
            "public class NoStock extends RuntimeException { public NoStock(String why) { super(why); } }",
            "public class Errors { public String text() { return \"e\" + 1; } }",
            "@RestControllerAdvice public class Advice { private Errors errors; @ExceptionHandler(NoStock.class) public String handle(NoStock e) { return errors.text(); } }",
        )
        controller("throw new NoStock(\"none\");")
        assertEquals(1, up("Errors.text").size)
        assertTrue(up("Errors.text").single().endsWith("Advice.handle → Errors.text"))
        assertEquals(listOf("new NoStock"), down("Web.run"))
    }

    /** MyBatis and JPA make the class at run time: the interface's method is the last step, never a dead end without a word. */
    fun testAMapperAndARepositoryAreTheLastSteps() {
        add(
            "public interface OrderMapper { int insert(String row); }",
            "public interface OrderRepository extends org.springframework.data.jpa.repository.JpaRepository<String, Long> { List<String> findByName(String name); }",
        )
        controller("mapper.insert(\"a\"); repository.findByName(\"b\"); repository.save(\"c\");", "private OrderMapper mapper; private OrderRepository repository;")
        assertEquals(listOf("OrderMapper.insert", "OrderRepository.findByName", "OrderRepository.save"), down("Web.run"))
        assertEquals(listOf("GET /run: Web.run → OrderMapper.insert"), up("OrderMapper.insert"))
    }
}
