package io.github.ravivarmachaluvadi.reviewbuddy.graph

import com.intellij.psi.JavaPsiFacade
import com.intellij.psi.PsiMethod
import com.intellij.psi.search.GlobalSearchScope
import com.intellij.testFramework.fixtures.LightJavaCodeInsightFixtureTestCase
import io.github.ravivarmachaluvadi.reviewbuddy.diagram.DiagramKind
import io.github.ravivarmachaluvadi.reviewbuddy.diagram.FlowFromHere
import io.github.ravivarmachaluvadi.reviewbuddy.diagram.FromHereOptions
import io.github.ravivarmachaluvadi.reviewbuddy.diagram.MermaidGenerator
import io.github.ravivarmachaluvadi.reviewbuddy.hints.TransactionHints
import io.github.ravivarmachaluvadi.reviewbuddy.ui.FlowsTree

/** Phase 8d: where a transaction starts and ends and another thread takes over, wherever flows are shown; and the calls to other services inside one. */
class TransactionFlowsTest : LightJavaCodeInsightFixtureTestCase() {

    override fun getProjectDescriptor() = SpringStubs.projectDescriptor

    private val api = "@RestController public class Api { Service service; @PostMapping(\"/orders\") public void create() { service.place(); } }"

    private fun files(classes: Array<out String>): Map<String, String> = classes.associate { text ->
        val imports = listOf(
            "org.springframework.transaction.annotation.*", "org.springframework.transaction.event.*", "org.springframework.transaction.support.*", "org.springframework.scheduling.annotation.*",
            "org.springframework.web.bind.annotation.*", "org.springframework.web.client.*", "org.springframework.context.*", "org.springframework.context.event.*", "org.springframework.kafka.core.*",
            "org.springframework.kafka.annotation.*", "java.util.*", "java.util.concurrent.*",
        )
        "shop/${Regex("(?:class|interface) (\\w+)").find(text)!!.groupValues[1]}.java" to "package shop;\n${imports.joinToString("\n") { "import $it;" }}\n${text.trimIndent()}"
    }

    /** The flows of a branch that changed the methods [changed], "Service.place": each had one more line before. */
    private fun flows(changed: List<String>, vararg classes: String): FlowMap {
        val all = files(classes)
        val before = changed.groupBy { "shop/${it.substringBefore('.')}.java" }.map { (path, names) ->
            val text = all.getValue(path)
            DemoShop.Changed(path, names.fold(text) { old, name -> old.indexOf("{", old.indexOf(" ${name.substringAfter('.')}(")).let { at -> old.substring(0, at + 1) + " int before = 0;" + old.substring(at + 1) } }, text)
        }
        return DemoShop.flowMap(myFixture, before, all - before.map { it.path }.toSet())
    }

    private fun lines(map: FlowMap) = FlowsTree.lines(FlowsTree.build(map)).joinToString("\n")

    private fun calls(map: FlowMap) = map.callsInTransactions.map(TransactionHints::words)

    private fun method(name: String): PsiMethod =
        JavaPsiFacade.getInstance(project).findClass("shop." + name.substringBefore('.'), GlobalSearchScope.projectScope(project))!!.methods.single { it.name == name.substringAfter('.') }

    fun testStartsWhereTheAnnotationIs() {
        assertEquals(
            """
            POST /orders · 1 changed
              Api.create
                [ ] 1. Service.place() · Modified · starts a transaction
                  Service.check
                  Stock.take
                    Shelf.move
                  Stock.look
                  Audit.write · in a transaction of its own
                  Report.send · outside the transaction
                  Pool.run · in another thread
                  Audit.late · in another thread, starts a read-only transaction
                  Mails.send · in another thread
            """.trimIndent(),
            lines(
                flows(
                    listOf("Service.place"), api,
                    """
                    public class Service {
                      Stock stock; Audit audit; Report report; Pool pool; Mails mails; ExecutorService threads;
                      @Transactional public void place() {
                        check(); stock.take(); stock.look(); audit.write(); report.send(); threads.submit(() -> pool.run()); threads.submit(() -> audit.late()); mails.send();
                      }
                      @Transactional(propagation = Propagation.REQUIRES_NEW) public void check() { int a = 1; }
                    }
                    """,
                    "public class Stock { Shelf shelf; @Transactional public void take() { shelf.move(); } @Transactional(propagation = Propagation.SUPPORTS) public void look() { int a = 1; } }",
                    "public class Shelf { public void move() { int a = 1; } }",
                    "public class Audit { @Transactional(propagation = Propagation.REQUIRES_NEW) public void write() { int a = 1; } @Transactional(readOnly = true) public void late() { int a = 1; } }",
                    "public class Report { @Transactional(propagation = Propagation.NOT_SUPPORTED) public void send() { int a = 1; } }",
                    "public class Pool { public void run() { int a = 1; } }",
                    "public class Mails { @Async public void send() { int a = 1; } }",
                ),
            ),
        )
    }

    /** What the reviewer sees at a step is why it is so. */
    fun testTheReasonForTheHover() {
        val map = flows(listOf("Service.place"), api, "@Transactional(timeout = 5) public class Service { public void place() { int a = 1; } }")
        assertEquals("@Transactional(timeout = 5) on the class Service", map.flows.single().root.children.single().boundary.why)
        assertEquals(mapOf("L_n1_n2_0" to "starts a transaction: @Transactional(timeout = 5) on the class Service"), MermaidGenerator.flowchart(map.flows.single()).tips)
    }

    /** Where nothing changes nothing is said, and no reason is given for it either. */
    fun testNothingToSay() {
        val map = flows(
            listOf("Service.place", "Service.other"), "@RestController public class Api { Service service; @PostMapping(\"/orders\") public void create() { service.other(); service.place(); } }",
            """
            public class Service {
              Stock stock; TransactionTemplate template;
              @Transactional public void place() { stock.take(); template.executeWithoutResult(status -> stock.move()); }
              public void other() { stock.alone(); }
            }
            """,
            "public class Stock { @Transactional public void take() { int a = 1; } public void move() { int a = 1; } @Transactional(propagation = Propagation.NOT_SUPPORTED) public void alone() { int a = 1; } }",
        )
        val steps = map.flows.single().root.children.flatMap { it.children }.associate { it.method.display to it.boundary }
        assertEquals(mapOf("Stock.alone" to ("" to ""), "Stock.take" to ("" to ""), "Stock.move" to ("" to "")), steps.mapValues { it.value.words to it.value.why })
        val opened = map.flows.single().root.children.single { it.method.display == "Service.place" }.boundary.inside
        assertSame("the same transaction", opened, steps.getValue("Stock.move").inside)
    }

    /** What the entry point's own method asks for; `@PostConstruct` runs before Spring stands around the object. */
    fun testAtTheEntryPoint() {
        val map = flows(
            listOf("Jobs.first", "Jobs.nightly", "Jobs.main"),
            """
            @Transactional public class Jobs {
              @jakarta.annotation.PostConstruct public void first() { int a = 1; }
              @Scheduled(cron = "0 0 1 * * *") public void nightly() { int a = 1; }
              public static void main(String[] args) { int a = 1; }
            }
            """,
        )
        assertEquals(
            """
            At start-up Jobs.first · 1 changed
              [ ] 1. Jobs.first() · Modified
            Scheduled cron 0 0 1 * * * · 1 changed
              [ ] 2. Jobs.nightly() · Modified · starts a transaction
            main Jobs · 1 changed
              [ ] 3. Jobs.main(String[]) · Modified
            """.trimIndent(),
            lines(map),
        )
    }

    /** Nobody known calls it, or a library does: one may be open. */
    fun testWhereNothingIsKnownOfTheCaller() {
        val map = flows(listOf("Lonely.go", "Guard.reconcile"), "public class Lonely { Other other; @Transactional public void go() { other.deep(); } }", "public class Other { @Transactional public void deep() { int a = 1; } }",
            "public class Guard implements io.kubernetes.client.extended.controller.reconciler.Reconciler { Other other; public io.kubernetes.client.extended.controller.reconciler.Result reconcile(io.kubernetes.client.extended.controller.reconciler.Request request) { other.deep(); return null; } }")
        val step = map.offFlow.getValue("shop.Lonely#go()")
        assertEquals("starts a transaction if none is open" to "", step.boundary.words to step.children.single().boundary.words)
        assertEquals("starts a transaction if none is open", map.flows.single().root.children.single().boundary.words)
    }

    /** The same method asks for the same, but the one finds a transaction open and the other doesn't: in the flowchart they are one arrow. */
    fun testTwoWaysToOneStep() {
        val map = flows(
            listOf("Service.place", "Shared.work"), api,
            "public class Service { Shared shared; Own own; public void place() { shared.work(); own.go(); } }",
            "public class Own { Shared shared; @Transactional public void go() { shared.work(); } }",
            "public class Shared { Deep deep; public void work() { deep.down(); } }",
            "public class Deep { @Transactional public void down() { int a = 1; } }",
        )
        assertEquals(
            """
            POST /orders · 2 changed
              Api.create
                [ ] 1. Service.place() · Modified
                  [ ] 2. Shared.work() · Modified
                    Deep.down · starts a transaction
                  Own.go · starts a transaction
                    [ ] 2. Shared.work() · Modified
                      Deep.down
            """.trimIndent(),
            lines(map),
        )
        val chart = MermaidGenerator.flowchart(map.flows.single()).source
        assertTrue(chart, Regex("""n3 -->\|"starts a transaction<br>if none is open"\| n4""").containsMatchIn(chart))
    }

    /** One of its calls is on its own object, the other isn't: nothing is said, and what is below isn't known. */
    fun testCalledInTwoWaysByOneMethod() {
        val map = flows(
            listOf("Service.place"), api,
            "public class Service { Service self; Deep deep; public void place() { save(); self.save(); } @Transactional public void save() { deep.down(); } }",
            "public class Deep { @Transactional public void down() { int a = 1; } }",
        )
        assertEquals(
            """
            POST /orders · 1 changed
              Api.create
                [ ] 1. Service.place() · Modified
                  Service.save
                    Deep.down · starts a transaction if none is open
            """.trimIndent(),
            lines(map),
        )
    }

    fun testMessagesAndEvents() {
        val map = flows(
            listOf("Service.place"), api,
            "public class Placed { }",
            """
            public class Service {
              ApplicationEventPublisher events; KafkaTemplate<String, String> kafka;
              @Transactional public void place() { events.publishEvent(new Placed()); kafka.send("orders", "x"); }
            }
            """,
            "public class Now { Deep deep; @EventListener public void on(Placed placed) { deep.down(); } }",
            "public class Before { Deep deep; @TransactionalEventListener(phase = TransactionPhase.BEFORE_COMMIT) public void on(Placed placed) { deep.down(); } }",
            "public class After { Deep deep; @TransactionalEventListener public void on(Placed placed) { deep.down(); } }",
            "public class Module { Deep deep; @org.springframework.modulith.events.ApplicationModuleListener void on(Placed placed) { deep.down(); } }",
            "public class Orders { Deep deep; @KafkaListener(topics = \"orders\") public void got(String s) { deep.down(); } }",
            "public class Deep { @Transactional public void down() { int a = 1; } }",
        )
        assertEquals(
            """
            POST /orders · 1 changed
              Api.create
                [ ] 1. Service.place() · Modified · starts a transaction
                  After.on · by event, Placed, after the commit
                    Deep.down · in the finished transaction
                  Before.on · by event, Placed, before the commit
                    Deep.down
                  Module.on · by event, Placed, after the commit, in another thread · starts a transaction
                    Deep.down
                  Now.on · by event, Placed
                    Deep.down
                  Orders.got · by message, Kafka orders
                    Deep.down · starts a transaction
            """.trimIndent(),
            lines(map),
        )
    }

    /** The old transaction isn't cleared away when it is over, so Spring joins it, and nothing commits what is saved then. Tried with Spring 5.3, 6.2 and 7.0. */
    fun testAfterTheCommit() {
        val map = flows(
            listOf("Service.place"), api,
            """
            public class Service {
              Deep deep; TransactionTemplate template; ExecutorService threads;
              @Transactional public void place() {
                TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                  public void afterCommit() { deep.joins(); deep.anew(); deep.outside(); deep.plain(); deep.late(); threads.submit(() -> deep.thread()); template.execute(status -> deep.template()); }
                });
              }
            }
            """,
            """
            public class Deep {
              Deeper deeper;
              @Transactional public void joins() { deeper.end(); }
              @Transactional(propagation = Propagation.REQUIRES_NEW) public void anew() { deeper.end(); }
              @Transactional(propagation = Propagation.NOT_SUPPORTED) public void outside() { deeper.end(); }
              public void plain() { deeper.end(); }
              @Async @Transactional public void late() { int a = 1; }
              @Transactional public void thread() { int a = 1; }
              public int template() { return 1; }
            }
            """,
            "public class Deeper { RestTemplate rest; @Transactional public void end() { rest.getForObject(\"http://x\", String.class); } }",
        )
        assertEquals(
            """
            POST /orders · 1 changed
              Api.create
                [ ] 1. Service.place() · Modified · starts a transaction
                  Deep.joins · after the transaction, in the finished transaction
                    Deeper.end · in the finished transaction
                  Deep.anew · after the transaction, starts a transaction
                    Deeper.end
                  Deep.outside · after the transaction
                    Deeper.end · starts a transaction
                  Deep.plain · after the transaction
                    Deeper.end · in the finished transaction
                  Deep.late · in another thread, starts a transaction
                  Deep.thread · in another thread, starts a transaction
                  Deep.template · after the transaction, in the finished transaction
            """.trimIndent(),
            lines(map),
        )
        val step = map.flows.single().root.children.single().children.first()
        assertEquals("@Transactional on the method. The old transaction isn't cleared away yet, so none is started, and what is saved here may be lost. REQUIRES_NEW starts one", step.boundary.why)
    }

    /** What is called when it is over holds nobody up inside it. */
    fun testNoneAfterTheCommit() = assertEquals(
        listOf("Deep.anew calls RestTemplate.getForObject inside the transaction it starts"),
        calls(
            flows(
                listOf("Deep.joins", "Deep.anew"), api, "public class Placed { }", "public class Service { ApplicationEventPublisher events; @Transactional public void place() { events.publishEvent(new Placed()); } }",
                "public class After { Deep deep; @TransactionalEventListener public void on(Placed placed) { deep.joins(); deep.anew(); } }",
                """
                public class Deep {
                  RestTemplate rest; @Transactional public void joins() { rest.getForObject("http://x", String.class); }
                  @Transactional(propagation = Propagation.REQUIRES_NEW) public void anew() { rest.getForObject("http://x", String.class); }
                }
                """,
            ),
        ),
    )

    private fun afterTheCommitOf(place: String): String = flows(
        listOf("Service.place"), api, "public class Placed { }", "public class Service { ApplicationEventPublisher events; $place { events.publishEvent(new Placed()); } }",
        "public class After { Deep deep; @TransactionalEventListener(fallbackExecution = true) public void on(Placed placed) { deep.down(); } }", "public class Deep { @Transactional public void down() { int a = 1; } }",
    ).flows.single().root.let { generateSequence(it) { step -> step.children.singleOrNull() }.last().boundary.words }

    /** Whether one was open when the event was published decides it: without one, this listener hears it at once. */
    fun testAnEventPublishedOutsideATransaction() = assertEquals("starts a transaction", afterTheCommitOf("public void place()"))

    fun testAnEventPublishedInATransaction() = assertEquals("in the finished transaction", afterTheCommitOf("@Transactional public void place()"))

    /** Spring leaves such a listener out then, and says nothing. Tried with 5.3, 6.2 and 7.0. */
    fun testAnEventNobodyHearsWithoutATransaction() {
        val map = flows(
            listOf("Service.place"), "@RestController public class Api { Service service; @PostMapping(\"/orders\") public void create() { service.place(); service.safe(); } }", "public class Placed { }",
            "public class Service { ApplicationEventPublisher events; public void place() { events.publishEvent(new Placed()); } @Transactional public void safe() { events.publishEvent(new Placed()); } }",
            "public class After { @TransactionalEventListener public void on(Placed placed) { int a = 1; } }",
            "public class Any { @TransactionalEventListener(fallbackExecution = true) public void on(Placed placed) { int a = 1; } }",
            "public class Before { @TransactionalEventListener(phase = TransactionPhase.BEFORE_COMMIT) public void on(Placed placed) { int a = 1; } }",
            "public class Module { @org.springframework.modulith.events.ApplicationModuleListener void on(Placed placed) { int a = 1; } }",
            "public class Now { @EventListener public void on(Placed placed) { int a = 1; } }",
        )
        assertEquals(
            """
            POST /orders · 1 changed
              Api.create
                [ ] 1. Service.place() · Modified
                  After.on · by event, Placed, after the commit · heard only in a transaction, and none is seen
                  Any.on · by event, Placed, after the commit
                  Before.on · by event, Placed, before the commit · heard only in a transaction, and none is seen
                  Module.on · by event, Placed, after the commit, in another thread · heard only in a transaction, and none is seen
                  Now.on · by event, Placed
            """.trimIndent(),
            lines(map),
        )
        val step = map.flows.single().root.children.single().children.first()
        assertEquals("Spring leaves the listener out when no transaction is open, unless it says fallbackExecution = true. Transactions set up in XML or by a pointcut aren't seen", step.boundary.why)
    }

    /** The same six listeners, and who of them hears it. All of this as tried with Spring 5.3, 6.2 and 7.0. */
    fun testAnEventPublishedAfterTheCommit() {
        val ends = mapOf("plain" to "@EventListener", "commit" to "@TransactionalEventListener", "completion" to "@TransactionalEventListener(phase = TransactionPhase.AFTER_COMPLETION)",
            "before" to "@TransactionalEventListener(phase = TransactionPhase.BEFORE_COMMIT)", "orAtOnce" to "@TransactionalEventListener(fallbackExecution = true)",
            "beforeOrAtOnce" to "@TransactionalEventListener(phase = TransactionPhase.BEFORE_COMMIT, fallbackExecution = true)")
        fun hook(name: String, method: String) =
            "public class $name { ApplicationEventPublisher events; @Transactional public void go() { TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() { @Override public void $method { events.publishEvent(new Second()); } }); } }"
        files(arrayOf(
            "@RestController public class Api { Start start; Hook hook; Last last; @PostMapping(\"/orders\") public void create() { start.go(); hook.go(); last.go(); } }", "public class First { }", "public class Second { }",
            "public class Start { ApplicationEventPublisher events; @Transactional public void go() { events.publishEvent(new First()); } }", hook("Hook", "afterCommit()"), hook("Last", "afterCompletion(int status)"),
            """
            public class Between {
              ApplicationEventPublisher events; Joins joins; TransactionTemplate template;
              @TransactionalEventListener public void after(First first) { events.publishEvent(new Second()); joins.again(); joins.anew(); template.execute(status -> { joins.inside(); return null; }); }
              @TransactionalEventListener(phase = TransactionPhase.BEFORE_COMMIT) public void before(First first) { events.publishEvent(new Second()); }
              @TransactionalEventListener @Transactional(propagation = Propagation.REQUIRES_NEW) public void own(First first) { events.publishEvent(new Second()); }
            }
            """,
            "public class Joins { ApplicationEventPublisher events; public void inside() { events.publishEvent(new Second()); } @Transactional public void again() { events.publishEvent(new Second()); } @Transactional(propagation = Propagation.REQUIRES_NEW) public void anew() { events.publishEvent(new Second()); } }",
            "public class Ends { ${ends.entries.joinToString(" ") { (name, on) -> "$on public void $name(Second second) { int a = 1; }" }} }",
        )).forEach { (path, text) -> myFixture.addFileToProject(path, text) }
        val heard = sortedMapOf<String, String>()
        fun read(by: MethodNode, events: List<SeqEvent>) {
            val calls = events.filterIsInstance<SeqCall>()
            val (not, those) = calls.filter { it.method.display.startsWith("Ends.") }.partition { it.boundary.words == "not heard, the transaction is over by then" }
            fun names(some: List<SeqCall>) = some.map { it.method.display.substringAfter('.') }.sorted().joinToString(" ")
            if (not.isNotEmpty() || those.isNotEmpty()) heard[by.display] = "${names(those)} | ${names(not)}"
            assertTrue(not.all { "without an error" in it.boundary.why && it.boundary.inside == Transaction.UNKNOWN })
            calls.forEach { read(it.method, it.inner) }
        }
        val all = CallSequenceBuilder(project, depth = 9).build(method("Api.create"))
        read(all.start, Boundaries.mark(all.events, Transaction.NONE, all.start))
        val each = "before beforeOrAtOnce commit completion orAtOnce plain | "
        assertEquals(
            mapOf(
                "Between.after" to "beforeOrAtOnce orAtOnce plain | before commit completion", "Between.before" to each, "Between.own" to each,
                "Hook.go" to "commit completion orAtOnce plain | before beforeOrAtOnce", "Last.go" to "beforeOrAtOnce orAtOnce plain | before commit completion",
                "Joins.again" to "before beforeOrAtOnce completion plain | commit orAtOnce", "Joins.inside" to "before beforeOrAtOnce completion plain | commit orAtOnce", "Joins.anew" to each,
            ).toSortedMap().entries.joinToString("\n"),
            heard.entries.joinToString("\n"),
        )
    }

    /** The flow begins at a listener: it runs after the commit, and so does what it publishes. */
    fun testWhatAListenerAtTheEntryPointPublishes() {
        val map = flows(
            listOf("End.on", "End.now"), "public class First { }", "public class Second { }", "public class After { ApplicationEventPublisher events; @TransactionalEventListener public void on(First first) { events.publishEvent(new Second()); } }",
            "public class End { @TransactionalEventListener public void on(Second second) { int a = 1; } @EventListener public void now(Second second) { int a = 1; } }",
        )
        assertEquals(mapOf("End.on" to "not heard, the transaction is over by then", "End.now" to ""), map.flows.single { it.root.method.display == "After.on" }.root.children.associate { it.method.display to it.boundary.words })
    }

    private val published = arrayOf(
        "@RestController public class Api { Service service; @PostMapping(\"/orders\") public void create() { service.place(); } }", "public class Placed { }", "public class Paid { }", "public class Shipped { }",
        """
        public class Service {
          ApplicationEventPublisher events; ExecutorService threads; TransactionTemplate template; Bus bus;
          public void place() { threads.submit(() -> events.publishEvent(new Placed())); template.executeWithoutResult(status -> events.publishEvent(new Paid())); bus.publish(new Shipped()); }
        }
        """,
        "public class Bus { ApplicationEventPublisher events; @Transactional public void publish(Object event) { events.publishEvent(event); } }",
        "public class Threads { @EventListener public void on(Placed placed) { int a = 1; } }", "public class Unheard { @TransactionalEventListener public void on(Placed placed) { int a = 1; } }",
        "public class Templates { Deep deep; @EventListener public void on(Paid paid) { deep.down(); } }", "public class Later { Deep deep; @TransactionalEventListener public void on(Paid paid) { deep.down(); } }",
        "public class Handed { @TransactionalEventListener public void on(Shipped shipped) { int a = 1; } }", "public class Deep { @Transactional public void down() { int a = 1; } }",
    )

    /** Where the event is published counts, as with a call. What a method of the project's own does that hands it on isn't looked at. */
    fun testAnEventPublishedInAnotherThreadOrByATemplate() = assertEquals(
        """
        POST /orders · 1 changed
          Api.create
            [ ] 1. Service.place() · Modified
              Threads.on · by event, Placed · in another thread
              Unheard.on · by event, Placed, after the commit · heard only in a transaction, and none is seen
              Later.on · by event, Paid, after the commit
                Deep.down · in the finished transaction
              Templates.on · by event, Paid · in a transaction
                Deep.down
              Bus.publish · starts a transaction
                publishes an event · the one its caller hands in
              Handed.on · by event, Shipped, after the commit
        """.trimIndent(),
        lines(flows(listOf("Service.place"), *published)),
    )

    fun testTheSameInFlowFromHere() {
        files(published).forEach { (path, text) -> myFixture.addFileToProject(path, text) }
        fun calls(name: String, way: Way) = FlowFromHere.diagram(CallSequenceBuilder(project).build(method(name)), way = way).diagram.source.lines().filter { "->>" in it || "-)" in it }.map { it.trim().substringAfter(": ") }
        val down = calls("Service.place", WayFinder(project).find(method("Service.place")).ways.single())
        assertTrue(down.toString(), down.any { it.endsWith("Placed · in another thread") } && down.any { it.endsWith("Placed, after the commit · heard only in a transaction, and none is seen") } && down.any { it.endsWith("Paid · in a transaction") } && down.any { it.endsWith("down · in the finished transaction") })
        val up = WayFinder(project).find(method("Deep.down")).ways.map { calls("Deep.down", it).last() }
        assertTrue(up.toString(), up.count { it.endsWith("· in the finished transaction") } == 2 && up.size == 4)
    }

    /** A flow that begins at the listener: it hears events of a finished transaction only, unless it says otherwise. */
    fun testAListenerIsTheEntryPoint() {
        val map = flows(
            listOf("Deep.down"), "public class Placed { }", "public class Deep { @Transactional public void down() { int a = 1; } }",
            "public class After { Deep deep; @TransactionalEventListener public void on(Placed placed) { deep.down(); } }",
            "public class Any { Deep deep; @TransactionalEventListener(fallbackExecution = true) public void on(Placed placed) { deep.down(); } }",
            "public class Before { Deep deep; @TransactionalEventListener(phase = TransactionPhase.BEFORE_COMMIT) public void on(Placed placed) { deep.down(); } }",
            "public class Late { Deep deep; @Async @TransactionalEventListener public void on(Placed placed) { deep.down(); } }",
            "public class Now { Deep deep; @EventListener public void on(Placed placed) { deep.down(); } }",
        )
        assertEquals(
            mapOf(
                "After.on" to ("after the transaction" to "in the finished transaction"), "Any.on" to ("" to "starts a transaction if none is open"), "Before.on" to ("" to "starts a transaction if none is open"),
                "Late.on" to ("in another thread" to "starts a transaction"), "Now.on" to ("" to "starts a transaction if none is open"),
            ),
            map.flows.associate { it.root.method.display to (it.root.boundary.words to it.root.children.single().boundary.words) }.toSortedMap(),
        )
    }

    /** It hears it only when there was a transaction, and then that one is over. */
    fun testAnEventPublishedByWhoIsNotKnown() {
        val map = flows(
            listOf("Service.place"), "public class Placed { }", "public class Service { ApplicationEventPublisher events; public void place() { events.publishEvent(new Placed()); } }",
            "public class After { Deep deep; @TransactionalEventListener public void on(Placed placed) { deep.down(); } }", "public class Deep { @Transactional public void down() { int a = 1; } }",
        )
        assertEquals("in the finished transaction", generateSequence(map.offFlow.getValue("shop.Service#place()")) { it.children.singleOrNull() }.last().boundary.words)
    }

    private val drawn = arrayOf(
        api,
        """
        public class Service {
          Stock stock; Audit audit; TransactionTemplate template; ExecutorService threads;
          public void place() { stock.take(); template.executeWithoutResult(status -> stock.take()); threads.submit(() -> hidden()); }
          private void hidden() { audit.write(); }
        }
        """,
        "public class Stock { @Transactional public void take() { int a = 1; } }",
        "public class Audit { @Async @Transactional(readOnly = true) public void write() { int a = 1; } }",
    )

    /** Two calls that differ: nothing is said of the one step they are here. */
    fun testTwoCallsThatDifferAreOneStep() =
        assertEquals("", flows(listOf("Stock.take"), *drawn).flows.single().root.children.single().children.first().boundary.words)

    fun testInTheBranchsDiagrams() {
        val own = flows(listOf("Audit.write"), *drawn).flows.single()
        val lines = MermaidGenerator.sequence(own).single().source.lines()
        assertTrue(lines.toString(), lines.any { it.endsWith(": hidden · in another thread") } && lines.any { it.endsWith(": write · Modified · in another thread, starts a read-only transaction") })
    }

    /** Each call is an arrow of its own there; and a private method that isn't drawn hands on what is so of its calls. */
    fun testInFlowFromHere() {
        files(drawn).forEach { (path, text) -> myFixture.addFileToProject(path, text) }
        fun drawn(kind: DiagramKind, options: FromHereOptions = FromHereOptions(), way: Way? = null) =
            FlowFromHere.diagram(CallSequenceBuilder(project).build(method("Service.place")), options, kind = kind, way = way)
        fun calls(source: String) = source.lines().filter { "->>" in it || "-->" in it }.map { it.trim() }
        val way = WayFinder(project).find(method("Service.place")).ways.single()
        assertEquals(
            listOf(
                "c->>p1: POST /orders → create", "p1->>p2: place · picked method", "p2->>p3: take · starts a transaction", "p2->>p3: take · in a transaction",
                "p2->>p2: hidden · in another thread", "p2->>p4: write · in another thread, starts a read-only transaction",
            ),
            calls(drawn(DiagramKind.SEQUENCE, FromHereOptions(privateMethods = true), way).diagram.source),
        )
        val short = calls(drawn(DiagramKind.SEQUENCE, FromHereOptions(privateMethods = false)).diagram.source)
        assertEquals(listOf("p1->>p2: take · starts a transaction if none is open", "p1->>p2: take · in a transaction", "p1->>p3: write · in another thread, starts a read-only transaction"), short)
        val chart = drawn(DiagramKind.FLOWCHART, way = way).diagram
        assertTrue(chart.source, "|\"starts a transaction\"|" in chart.source && "|\"in a transaction\"|" in chart.source)
        assertTrue(chart.tips.toString(), "starts a transaction: @Transactional on the method" in chart.tips.values)
    }

    /** With the call to the private method only: what runs below it in another thread says so when that one isn't drawn. */
    fun testAPrivateMethodThatIsNotDrawn() {
        val all = files(arrayOf("public class Service { Audit audit; ExecutorService threads; public void place() { threads.submit(() -> hidden()); } private void hidden() { if (audit != null) audit.write(); } }", "public class Audit { public void write() { int a = 1; } }"))
        all.forEach { (path, text) -> myFixture.addFileToProject(path, text) }
        val source = FlowFromHere.diagram(CallSequenceBuilder(project).build(method("Service.place")), FromHereOptions(privateMethods = false)).diagram.source
        assertTrue(source, "write · in another thread" in source)
    }

    /** The thread is around the template, not the other way round. */
    fun testAPrivateMethodThatIsNotDrawnWithATemplateInIt() {
        val all = files(arrayOf("public class Service { Audit audit; ExecutorService threads; TransactionTemplate template; public void place() { threads.submit(() -> hidden()); } private void hidden() { template.executeWithoutResult(status -> audit.write()); } }", "public class Audit { public void write() { int a = 1; } }"))
        all.forEach { (path, text) -> myFixture.addFileToProject(path, text) }
        val source = FlowFromHere.diagram(CallSequenceBuilder(project).build(method("Service.place")), FromHereOptions(privateMethods = false)).diagram.source
        assertTrue(source, "write · in another thread, in a transaction" in source)
    }

    fun testAsAWayTo() {
        files(drawn).forEach { (path, text) -> myFixture.addFileToProject(path, text) }
        val ways = WayFinder(project).find(method("Audit.write"))
        val drawn = FlowFromHere.diagram(CallSequenceBuilder(project).build(method("Audit.write")), way = ways.ways.single())
        assertTrue(drawn.diagram.source, "write · picked method · in another thread, starts a read-only transaction" in drawn.diagram.source)
        assertEquals("in another thread, starts a read-only transaction", drawn.root.boundary.words)
    }

    /** hertzbeat: `addMonitor` starts a transaction, and four calls further down a dashboard is made in Grafana over HTTP. */
    private val monitors = arrayOf(
        api,
        "public class Service { Dashboards dashboards; @Transactional public void place() { dashboards.create(); } }",
        "public class Dashboards { Grafana grafana; public void create() { grafana.post(\"x\"); } }",
        "public class Grafana { RestTemplate rest; public void post(String s) {\n rest.postForObject(\"http://x\", s, String.class); } }",
    )

    fun testACallInATransaction() {
        val words = "Grafana.post calls RestTemplate.postForObject inside a transaction started by Service.place"
        assertEquals(listOf(words), calls(flows(listOf("Dashboards.create"), *monitors)))
    }

    fun testAChangeAtEitherEndCounts() {
        val words = "Grafana.post calls RestTemplate.postForObject inside a transaction started by Service.place"
        val map = flows(listOf("Grafana.post"), *monitors)
        assertEquals(listOf(words), calls(map))
        assertEquals("shop/Grafana.java" to 14, map.callsInTransactions.single().let { it.caller.filePath!!.substringAfter("src/") to it.line })
    }

    fun testAtTheStart() = assertEquals(1, flows(listOf("Service.place"), *monitors).callsInTransactions.size)

    /** Above the start nothing of the branch has to do with it. */
    fun testOldCodeIsLeftAlone() = assertEquals(emptyList<String>(), calls(flows(listOf("Api.create"), *monitors)))

    fun testNoneWithoutATransaction() = assertEquals(
        emptyList<String>(),
        calls(flows(listOf("Dashboards.create"), *monitors.map { it.replace("@Transactional public void place", "public void place") }.toTypedArray())),
    )

    fun testNoneInAnotherThread() = assertEquals(
        emptyList<String>(),
        calls(flows(listOf("Dashboards.create"), *monitors.map { it.replace("Grafana grafana; public void create() { grafana.post(\"x\"); }", "Grafana grafana; ExecutorService pool; public void create() { pool.submit(() -> grafana.post(\"x\")); }") }.toTypedArray())),
    )

    fun testNoneWhereTheCallItselfIsInAnotherThread() = assertEquals(
        emptyList<String>(),
        calls(flows(listOf("Grafana.post"), *monitors.map { it.replace("rest.postForObject(\"http://x\", s, String.class);", "CompletableFuture.runAsync(() -> rest.postForObject(\"http://x\", s, String.class));") }.toTypedArray())),
    )

    fun testNoneOutsideIt() = assertEquals(
        emptyList<String>(),
        calls(flows(listOf("Dashboards.create"), *monitors.map { it.replace("public void create", "@Transactional(propagation = Propagation.NOT_SUPPORTED) public void create") }.toTypedArray())),
    )

    /** `@Transactional` on a method called on the own object starts none. */
    fun testNoneOnTheOwnObject() = assertEquals(
        emptyList<String>(),
        calls(flows(listOf("Dashboards.create"), *monitors.map { it.replace("@Transactional public void place() {", "public void place() { save(); } @Transactional public void save() {") }.toTypedArray())),
    )

    fun testOneMoreStartIsOne() {
        val starts = (1..2).joinToString(" ") { "@PostMapping(\"/s$it\") @Transactional public void s$it() { dashboards.create(); }" }
        assertEquals(
            listOf("Grafana.post calls RestTemplate.postForObject inside a transaction started by Service.place, More.s1 or 1 more method"),
            calls(flows(listOf("Grafana.post"), *monitors, "@RestController public class More { Dashboards dashboards; $starts }")),
        )
    }

    fun testManyStartsAreOneHint() {
        val starts = (1..4).joinToString(" ") { "@PostMapping(\"/s$it\") @Transactional public void s$it() { dashboards.create(); }" }
        assertEquals(
            listOf("Grafana.post calls RestTemplate.postForObject inside a transaction started by Service.place, More.s1 or 3 more methods"),
            calls(flows(listOf("Grafana.post"), *monitors, "@RestController public class More { Dashboards dashboards; $starts }")),
        )
    }

    private val inner = monitors.map { it.replace("public void create", "@Transactional(propagation = Propagation.REQUIRES_NEW) public void create") }.toTypedArray()

    /** An inner one started later: that is the one it is in. */
    fun testTheNearestStartCounts() =
        assertEquals(listOf("Grafana.post calls RestTemplate.postForObject inside a transaction started by Dashboards.create"), calls(flows(listOf("Dashboards.create"), *inner)))

    fun testAChangeAboveTheNearestStart() = assertEquals(emptyList<String>(), calls(flows(listOf("Service.place"), *inner)))

    fun testStartedByItsOwnMethodOrCode() {
        val map = flows(
            listOf("Service.place", "Other.go"), api,
            "public class Service { RestTemplate rest; Other other; @Transactional public void place() { rest.getForObject(\"x\", String.class); other.go(); } }",
            "public class Other { RestTemplate rest; TransactionTemplate template; @Transactional(propagation = Propagation.NEVER) public void go() { template.execute(status -> rest.getForObject(\"a\", String.class));\n rest.getForObject(\"b\", String.class); } }",
        )
        assertEquals(
            listOf("Other.go calls RestTemplate.getForObject inside the transaction it starts", "Service.place calls RestTemplate.getForObject inside the transaction it starts"),
            calls(map),
        )
    }

    /** Nobody known calls it: it may find one open. */
    fun testStartsOrJoins() = assertEquals(
        listOf("Lonely.go calls RestTemplate.getForObject inside the transaction it starts or joins"),
        calls(flows(listOf("Lonely.go"), "public class Lonely { RestTemplate rest; @Transactional public void go() { rest.getForObject(\"x\", String.class); } }")),
    )

    /** syncope: one of its two ways to its settings asks a server, the other one doesn't. */
    private fun implementations(others: Int) = arrayOf(
        api,
        "public class Service { Settings settings; @Transactional public void place() { settings.read(); } }",
        "public interface Settings { void read(); }",
        "public class Remote implements Settings { RestTemplate rest; public void read() { rest.getForObject(\"x\", String.class); } }",
    ) + (1..others).map { "public class Local$it implements Settings { public void read() { int a = $it; } }" }

    fun testOneOfTwoImplementations() = assertEquals(
        listOf("Remote.read calls RestTemplate.getForObject inside a transaction started by Service.place, if it is the one that runs (one of 2 classes)"),
        calls(flows(listOf("Service.place"), *implementations(1))),
    )

    fun testOneOfNineteenImplementations() {
        assertEquals(1, flows(listOf("Service.place"), *implementations(18)).callsInTransactions.size)
    }

    private fun remotes(count: Int) = arrayOf(
        api, "public class Service { Settings settings; @Transactional public void place() { settings.read(); } }", "public interface Settings { void read(); }",
    ) + (1..count).map { "public class Remote$it implements Settings { RestTemplate rest; public void read() { rest.getForObject(\"x\", String.class); } }" }

    fun testThreeAlikeAreNamed() = assertEquals(3, flows(listOf("Service.place"), *remotes(3)).callsInTransactions.size)

    /** One change above many of them is one hint; the one the branch changed itself stands apart. */
    fun testManyAlikeAreOneHint() = assertEquals(
        listOf(
            "Remote1.read calls RestTemplate.getForObject inside a transaction started by Service.place, if it is the one that runs (one of 6 classes) · and 4 more such calls in the other classes",
            "Remote3.read calls RestTemplate.getForObject inside a transaction started by Service.place, if it is the one that runs (one of 6 classes)",
        ),
        calls(flows(listOf("Service.place", "Remote3.read"), *remotes(6))),
    )

    /** Two methods of one name are named once. */
    fun testStartsOfOneName() = assertEquals(
        listOf("Grafana.post calls RestTemplate.postForObject inside a transaction started by itself or Service.place"),
        calls(
            flows(
                listOf("Grafana.post"), "@RestController public class Api { Service service; Grafana grafana; @PostMapping(\"/a\") public void a() { service.place(); } @PostMapping(\"/b\") public void b() { service.place(1); } @PostMapping(\"/c\") public void c() { grafana.post(\"x\"); } }",
                "public class Service { Dashboards dashboards; @Transactional public void place() { dashboards.create(); } @Transactional public void place(int i) { dashboards.create(); } }", monitors[2],
                monitors[3].replace("public void post", "@Transactional public void post"),
            ),
        ),
    )

    /** Seata takes back what the other services did, too. */
    fun testATransactionAcrossServices() = assertEquals(
        emptyList<String>(),
        calls(flows(listOf("Dashboards.create"), *monitors.map { it.replace("@Transactional public void place", "@org.apache.seata.spring.annotation.GlobalTransactional @Transactional public void place") }.toTypedArray())),
    )

    fun testOneOfTwentyImplementations() = assertEquals(emptyList<String>(), calls(flows(listOf("Service.place"), *implementations(19))))

    fun testWhatCountsAsAnotherService() {
        val map = flows(
            listOf("Service.place"), api,
            """
            public class Service {
              Payments payments; Local local; KafkaTemplate<String, String> kafka; ApplicationEventPublisher events; org.springframework.mail.MailSender mails; @org.apache.dubbo.config.annotation.DubboReference Rates rates;
              reactor.core.publisher.Mono<String> later; List<String> list;
              @Transactional public void place() {
                payments.pay();
                payments.later();
                local.work();
                kafka.send("orders", "x");
                events.publishEvent("x");
                mails.send("x");
                rates.today();
                list.forEach(s -> payments.pay());
                later.block();
              }
            }
            """,
            "@org.springframework.cloud.openfeign.FeignClient(\"pay\") public interface Payments { void pay(); reactor.core.publisher.Mono<String> later(); }",
            "public class Local { public void work() { int a = 1; } }",
            "public interface Rates { int today(); }",
        )
        assertEquals(
            listOf("calls Payments.pay", "sends to Kafka orders", "calls MailSender.send", "calls Rates.today", "calls Payments.pay"),
            map.callsInTransactions.map { it.what },
        )
    }

    /** The producer has transactions of its own: Spring holds the message back until the other one is through. */
    fun testAMessageThatGoesWithTheTransaction() {
        val service = "public class Service { KafkaTemplate<String, String> kafka; @Transactional public void place() { kafka.send(\"orders\", \"x\"); } }"
        myFixture.addFileToProject("resources/application.yaml", "spring:\n  kafka:\n    producer:\n      transaction-id-prefix: tx-\n")
        assertEquals(emptyList<String>(), calls(flows(listOf("Service.place"), api, service)))
    }

    fun testAMessageThatGoesWithTheTransactionByCode() {
        val service = "public class Service { KafkaTemplate<String, String> kafka; @Transactional public void place() { kafka.send(\"orders\", \"x\"); } }"
        val config = "public class Config { DefaultKafkaProducerFactory<String, String> factory() { DefaultKafkaProducerFactory<String, String> f = new DefaultKafkaProducerFactory<>(); f.setTransactionIdPrefix(\"tx-\"); return f; } }"
        assertEquals(emptyList<String>(), calls(flows(listOf("Service.place"), api, service, config)))
    }

    private val byJms = "public class Service { org.springframework.jms.core.JmsTemplate jms; @Transactional public void place() { jms.convertAndSend(\"orders\", \"x\"); } }"

    fun testASettingThatSaysNo() {
        myFixture.addFileToProject("resources/application.properties", "spring.jms.template.session.transacted=false\n")
        assertEquals(listOf("Service.place sends to JMS orders inside the transaction it starts"), calls(flows(listOf("Service.place"), api, byJms)))
    }

    fun testASettingThatSaysYes() {
        myFixture.addFileToProject("resources/application.properties", "spring.jms.template.session.transacted=true\n")
        assertEquals(emptyList<String>(), calls(flows(listOf("Service.place"), api, byJms)))
    }

    /** A reactive method only describes its work. */
    fun testReactive() {
        val map = flows(
            listOf("Service.place"), api,
            "public class Service { RestTemplate rest; Deep deep; @Transactional public reactor.core.publisher.Mono<String> place() { rest.getForObject(\"x\", String.class); deep.down(); return null; } }",
            "public class Deep { @Transactional public void down() { int a = 1; } }",
        )
        val step = map.flows.single().root.children.single()
        assertEquals("" to "starts a transaction if none is open", step.boundary.words to step.children.single().boundary.words)
        assertEquals(emptyList<String>(), calls(map))
    }

    /** The marks change no flow: without the annotations it has the same steps. */
    fun testFlowsAreTheSameWithoutMarks() {
        fun steps(step: FlowStep): String = step.method.key + step.children.joinToString(",", "(", ")", transform = ::steps)
        val with = flows(listOf("Dashboards.create"), *monitors)
        assertEquals("shop.Api#create()(shop.Service#place()(shop.Dashboards#create()(shop.Grafana#post(String)())))", steps(with.flows.single().root))
        assertEquals(1 + 1, with.flows.size + with.readingOrder.size)
    }
}
