package io.github.ravivarmachaluvadi.reviewbuddy.graph

import com.intellij.psi.JavaPsiFacade
import com.intellij.psi.PsiMethod
import com.intellij.psi.search.GlobalSearchScope
import com.intellij.testFramework.fixtures.LightJavaCodeInsightFixtureTestCase

/**
 * "Flow from here", the walk: a method's calls in the order they run, with the calls that only sometimes run (if/else,
 * switch, loops, catch, one of several implementations) in blocks. Each test compares the whole walk as indented text, so
 * an extra call shows up as clearly as a missing one.
 */
class CallSequenceTest : LightJavaCodeInsightFixtureTestCase() {

    override fun getProjectDescriptor() = SpringStubs.projectDescriptor

    private fun add(path: String, code: String) {
        myFixture.addFileToProject(path, code.trimIndent())
    }

    /** "Class.method" in package `shop` (the only method with that name in the class). */
    private fun method(name: String): PsiMethod {
        val cls = JavaPsiFacade.getInstance(project).findClass("shop." + name.substringBefore('.'), GlobalSearchScope.projectScope(project))
        assertNotNull("no class for $name", cls)
        return cls!!.methods.single { it.name == name.substringAfter('.') }
    }

    private fun walk(name: String, depth: Int = CallSequenceBuilder.DEFAULT_DEPTH): CallSequence = CallSequenceBuilder(project, depth).build(method(name))

    /**
     * The walk as indented lines: a call's own calls under it, a block's branches between `alt`/`opt`/`loop` and `end`.
     * A setup step of a client chain says "(setup)", a call that crosses the network "(RPC)" (phase 4i-1).
     */
    private fun text(events: List<SeqEvent>, indent: String = ""): List<String> = events.flatMap { event ->
        when (event) {
            is SeqCall -> listOf(
                indent + event.method.display + (if (event.recursive) " (recursive)" else "") + (if (event.method.outsideProject) " [outside]" else "") +
                    (if (event.setup) " (setup)" else "") + (if (event.remote) " (RPC)" else ""),
            ) + text(event.inner, "$indent  ")
            is SeqSend -> listOf(indent + "sends to ${event.send.message.text}")
            is SeqBlock -> event.branches.flatMapIndexed { i, branch ->
                val head = if (i == 0) "${event.kind.name.lowercase()} ${branch.label}" else "else ${branch.label}"
                listOf(indent + head.trimEnd()) + text(branch.events, "$indent  ")
            } + (indent + "end")
        }
    }

    private fun lines(name: String, depth: Int = CallSequenceBuilder.DEFAULT_DEPTH) = text(walk(name, depth).events)

    /** What is held as `Listener<Master>` runs no `Listener<Worker>` (phase 7e): drawn as the one call it is. */
    fun testACallRunsOnlyTheImplementationsOfItsType() {
        add("shop/Master.java", "package shop; public class Master {}")
        add("shop/Worker.java", "package shop; public class Worker {}")
        add("shop/Listener.java", "package shop; public interface Listener<S> { void added(S s); }")
        add("shop/Masters.java", "package shop; public class Masters implements Listener<Master> { public void added(Master m) {} }")
        add("shop/Workers.java", "package shop; public class Workers implements Listener<Worker> { public void added(Worker w) {} }")
        add(
            "shop/Registry.java",
            """
            package shop;
            import java.util.List;
            public class Registry {
                private List<Listener<Master>> masters;
                private Listener<?> any;
                public void changed(Master m) { masters.forEach(it -> it.added(m)); }
                public void all() { any.added(null); }
            }
            """,
        )
        assertEquals(listOf("Masters.added"), lines("Registry.changed"))
        assertEquals(listOf("alt one of these runs: Masters", "  Masters.added", "else Workers", "  Workers.added", "end"), lines("Registry.all"))
    }

    /** Arguments run before the call that takes them, and a qualifier before both: `format(load(id).total(), header())`. */
    fun testCallsAreListedInTheOrderTheyRun() {
        add("shop/Entry.java", "package shop; public class Entry { private final long id; public Entry(long id) { this.id = id; } public long total() { return id * 2; } }")
        add("shop/Store.java", "package shop; public class Store { public Entry load(long id) { return new Entry(id); } }")
        add(
            "shop/Report.java",
            """
            package shop;
            public class Report {
                private final Store store;
                public Report(Store store) { this.store = store; }
                public String print(long id) {
                    return format(store.load(id).total(), header());
                }
                String format(long total, String header) { return header + total; }
                String header() { return "Report"; }
            }
            """,
        )
        assertEquals(listOf("Store.load", "  new Entry", "Entry.total", "Report.header", "Report.format"), lines("Report.print"))
    }

    fun testIfElseChainIsOneAltBlockALoneIfIsAnOpt() {
        add(
            "shop/Router.java",
            """
            package shop;
            public class Router {
                public void route(int code) {
                    if (isServerError(code)) { alarm(); } else if (code > 400) { warn(); } else { log(); }
                    if (code == 0) reset();
                    if (code < 0) { int ignored = 1; }
                    done();
                }
                boolean isServerError(int code) { return code >= 500; }
                void alarm() {}
                void warn() {}
                void log() {}
                void reset() {}
                void done() {}
            }
            """,
        )
        assertEquals(
            listOf(
                "Router.isServerError",
                "alt if isServerError(code)",
                "  Router.alarm",
                "else if code > 400",
                "  Router.warn",
                "else",
                "  Router.log",
                "end",
                "opt if code == 0",
                "  Router.reset",
                "end",
                "Router.done",
            ),
            lines("Router.route"),
        )
    }

    fun testSwitchIsAnAltBlockWithACaseEach() {
        add(
            "shop/Handler.java",
            """
            package shop;
            public class Handler {
                public void handle(String kind, int size) {
                    switch (kind) {
                        case "a", "b" -> first();
                        case "c" -> { second(); third(); }
                        default -> other();
                    }
                    switch (size) {
                        case 1:
                        case 2:
                            small();
                            break;
                        default:
                            big();
                    }
                }
                void first() {}
                void second() {}
                void third() {}
                void other() {}
                void small() {}
                void big() {}
            }
            """,
        )
        assertEquals(
            listOf(
                "alt case \"a\", \"b\"",
                "  Handler.first",
                "else case \"c\"",
                "  Handler.second",
                "  Handler.third",
                "else default",
                "  Handler.other",
                "end",
                "alt case 1, 2",
                "  Handler.small",
                "else default",
                "  Handler.big",
                "end",
            ),
            lines("Handler.handle"),
        )
    }

    /** A for-each reads its collection once, before the loop; a `for` runs its start once and its condition every time. */
    fun testLoopsAreLoopBlocks() {
        add("shop/Store.java", "package shop; public class Store { public java.util.List<Long> ids() { return null; } }")
        add(
            "shop/Batch.java",
            """
            package shop;
            public class Batch {
                private final Store store;
                public Batch(Store store) { this.store = store; }
                public void run() {
                    for (Long id : store.ids()) { process(id); }
                    for (int i = start(); i < limit(); i++) { tick(i); }
                    while (more()) { pull(); }
                    do { push(); } while (again());
                }
                void process(Long id) {}
                int start() { return 0; }
                int limit() { return 3; }
                void tick(int i) {}
                boolean more() { return false; }
                void pull() {}
                void push() {}
                boolean again() { return false; }
            }
            """,
        )
        assertEquals(
            listOf(
                "Store.ids",
                "loop for each id in store.ids()",
                "  Batch.process",
                "end",
                "Batch.start",
                "loop for i < limit()",
                "  Batch.limit",
                "  Batch.tick",
                "end",
                "loop while more()",
                "  Batch.more",
                "  Batch.pull",
                "end",
                "loop do … while again()",
                "  Batch.push",
                "  Batch.again",
                "end",
            ),
            lines("Batch.run"),
        )
    }

    /** A catch runs only on an error: one catch is an `opt`, several are one `alt` (at most one of them runs). */
    fun testCatchBlocksOnlySometimesRun() {
        add(
            "shop/Saver.java",
            """
            package shop;
            public class Saver {
                public void save(String order) {
                    try { write(order); } catch (IllegalStateException e) { retry(order); } catch (RuntimeException e) { report(e); } finally { close(); }
                    try { write(order); } catch (IllegalStateException e) { retry(order); }
                }
                void write(String order) {}
                void retry(String order) {}
                void report(RuntimeException e) {}
                void close() {}
            }
            """,
        )
        assertEquals(
            listOf(
                "Saver.write",
                "alt on IllegalStateException",
                "  Saver.retry",
                "else on RuntimeException",
                "  Saver.report",
                "end",
                "Saver.close",
                "Saver.write",
                "opt on IllegalStateException",
                "  Saver.retry",
                "end",
            ),
            lines("Saver.save"),
        )
    }

    fun testATernaryIsAnAlt() {
        add(
            "shop/Pick.java",
            """
            package shop;
            public class Pick {
                public long choose(boolean vip) { return vip ? premium() : basic(); }
                long premium() { return 2; }
                long basic() { return 1; }
            }
            """,
        )
        assertEquals(listOf("alt if vip", "  Pick.premium", "else", "  Pick.basic", "end"), lines("Pick.choose"))
    }

    /** Two implementations: either may be the one injected. One implementation: it is simply the one called. */
    fun testAnInterfaceWithTwoImplementationsIsAnAlt() {
        add("shop/Payment.java", "package shop; public interface Payment { void pay(long amount); }")
        add("shop/CardPayment.java", "package shop; public class CardPayment implements Payment { public void pay(long amount) { charge(amount); } void charge(long a) {} }")
        add("shop/BankPayment.java", "package shop; public class BankPayment implements Payment { public void pay(long amount) {} }")
        add("shop/Notifier.java", "package shop; public interface Notifier { void tell(String text); }")
        add("shop/MailNotifier.java", "package shop; public class MailNotifier implements Notifier { public void tell(String text) {} }")
        add(
            "shop/Checkout.java",
            """
            package shop;
            public class Checkout {
                private final Payment payment;
                private final Notifier notifier;
                public Checkout(Payment payment, Notifier notifier) { this.payment = payment; this.notifier = notifier; }
                public void finish(long amount) {
                    payment.pay(amount);
                    notifier.tell("paid");
                }
            }
            """,
        )
        assertEquals(
            listOf(
                "alt one of these runs: BankPayment",
                "  BankPayment.pay",
                "else CardPayment",
                "  CardPayment.pay",
                "    CardPayment.charge",
                "end",
                "MailNotifier.tell",
            ),
            lines("Checkout.finish"),
        )
    }

    fun testDepthLimitsHowFarDownTheWalkGoes() {
        add(
            "shop/Chain.java",
            """
            package shop;
            public class Chain {
                public void a() { b(); }
                void b() { c(); }
                void c() { d(); }
                void d() {}
            }
            """,
        )
        assertEquals(listOf("Chain.b"), lines("Chain.a", depth = 1))
        assertEquals(listOf("Chain.b", "  Chain.c"), lines("Chain.a", depth = 2))
        assertEquals(listOf("Chain.b", "  Chain.c", "    Chain.d"), lines("Chain.a"))
    }

    fun testARecursiveCallIsDrawnOnceNotExpanded() {
        add(
            "shop/Echo.java",
            """
            package shop;
            public class Echo {
                public void ping(int n) { pong(n); }
                void pong(int n) { ping(n - 1); }
                public void count(int n) { visit(n); if (n > 0) count(n - 1); }
                void visit(int n) {}
            }
            """,
        )
        assertEquals(listOf("Echo.pong", "  Echo.ping (recursive)"), lines("Echo.ping"))
        assertEquals(listOf("Echo.visit", "opt if n > 0", "  Echo.count (recursive)", "end"), lines("Echo.count"))
    }

    /** A lambda or method reference handed to a call runs when that call runs it, so its calls come after that call. */
    fun testCallsInALambdaComeAfterTheCallThatTakesIt() {
        add("shop/Action.java", "package shop; public interface Action { void apply(long id); }")
        add(
            "shop/Jobs.java",
            """
            package shop;
            public class Jobs {
                public void each(Action action) { action.apply(1); }
                public void runAll() {
                    each(id -> process(id));
                    each(this::process);
                    prepare();
                }
                void process(long id) {}
                void prepare() {}
            }
            """,
        )
        assertEquals(
            listOf("Jobs.each", "  Action.apply", "Jobs.process", "Jobs.each", "  Action.apply", "Jobs.process", "Jobs.prepare"),
            lines("Jobs.runAll"),
        )
    }

    /**
     * Found on apache/dolphinscheduler: its BaseDao calls a field of type `MYBATIS_MAPPER extends BaseMapper<ENTITY>`, and
     * the step read "MYBATIS_MAPPER.selectById", as if the type parameter were a class. It is named by the class the type
     * parameter stands for: the bound that has the method.
     */
    fun testACallOnATypeParameterIsNamedByItsBound() {
        add("shop/Item.java", "package shop; public class Item { }")
        add("shop/Named.java", "package shop; public interface Named { String name(); }")
        add("shop/ItemRepository.java", "package shop; public interface ItemRepository extends org.springframework.data.repository.CrudRepository<Item, Long> { }")
        add(
            "shop/BaseDao.java",
            """
            package shop;
            import org.springframework.data.repository.CrudRepository;
            public class BaseDao<E, LIBRARY extends CrudRepository<E, Long>, BOTH extends Named & CrudRepository<E, Long>, OURS extends ItemRepository, SAME extends OURS> {
                LIBRARY library;
                BOTH both;
                OURS ours;
                SAME same;
                public void run(E e, Item item) {
                    library.save(e);
                    both.save(e);
                    ours.save(item);
                    same.save(item);
                }
            }
            """,
        )
        assertEquals(
            listOf("CrudRepository.save [outside]", "CrudRepository.save [outside]", "ItemRepository.save [outside]", "ItemRepository.save [outside]"),
            lines("BaseDao.run"),
        )
    }

    /** A library method called on one of the project's types is the last step; the JDK's own methods aren't drawn. */
    fun testLibraryCallsOnProjectTypesAreKeptJdkCallsAreNot() {
        add("shop/Order.java", "package shop; public class Order { }")
        add("shop/OrderRepository.java", "package shop; public interface OrderRepository extends org.springframework.data.jpa.repository.JpaRepository<Order, Long> {}")
        add(
            "shop/OrderService.java",
            """
            package shop;
            public class OrderService {
                private final OrderRepository repository;
                public OrderService(OrderRepository repository) { this.repository = repository; }
                public Order place(Order order, String code) {
                    long max = Math.max(code.length(), 3);
                    return repository.save(order);
                }
            }
            """,
        )
        assertEquals(listOf("OrderRepository.save [outside]"), lines("OrderService.place"))
    }

    /** Each call knows where it is written, by whom, and whether it calls a private method. */
    fun testEachCallKnowsWhereItIsWritten() {
        add(
            "shop/Lines.java",
            """
            package shop;
            public class Lines {
                public void top() {
                    first();
                    second();
                }
                private void first() {}
                void second() {}
            }
            """,
        )
        val calls = walk("Lines.top").events.map { it as SeqCall }
        assertEquals(listOf(3, 4), calls.map { it.site.line })
        assertTrue(calls.all { it.site.filePath!!.endsWith("shop/Lines.java") })
        assertEquals(listOf(true, false), calls.map { it.isPrivate })
        assertEquals(listOf("shop.Lines", "shop.Lines"), calls.map { it.callerClass })
        assertEquals("shop.Lines#top()", walk("Lines.top").start.key)
    }

    /**
     * Two calls on one line each keep the column of the called method's name (phase 4i-2): with the line alone, a walk in
     * "Flow from here" took every call on a line to the line's start (3b-2, apache/dolphinscheduler #18830). A method
     * reference's column is its name's, after `::`.
     */
    fun testTwoCallsOnOneLineKeepTheirColumns() {
        add("shop/Stock.java", "package shop; public class Stock { public java.util.Optional<String> find(long id) { return java.util.Optional.empty(); } }")
        add(
            "shop/Columns.java",
            """
            package shop;
            public class Columns {
                Stock stock;
                public int top(long id) {
                    return stock.find(id).map(this::size).orElse(0) + new Columns().size("x");
                }
                int size(String s) { return 1; }
            }
            """,
        )
        val code = "        return stock.find(id).map(this::size).orElse(0) + new Columns().size(\"x\");"
        val calls = walk("Columns.top").events.map { it as SeqCall }
        assertEquals(
            listOf("Stock.find" to code.indexOf("find("), "Columns.size" to code.indexOf("size)"), "Columns.size" to code.indexOf("size(\"")),
            calls.map { it.method.display to it.site.column },
        )
        assertEquals(listOf(4, 4, 4), calls.map { it.site.line })
    }

    /**
     * A call written over several lines is recorded where its method's name is (3b-1 said so without a test; phase 4j-1):
     * a chain broken before each `.`, and a call whose arguments are on the lines below it. A walk step then lands on the
     * name, not on the line where the expression starts (the qualifier's).
     */
    fun testACallWrittenOverSeveralLinesIsWhereItsNameIs() {
        add("shop/Stock.java", "package shop; public class Stock { public Stock reserve(long id) { return this; } public int count() { return 1; } }")
        add(
            "shop/Chained.java",
            """
            package shop;
            public class Chained {
                Stock stock;
                public int top(long id) {
                    return stock
                        .reserve(id)
                        .count() + total(
                            size("a"),
                            size("b"));
                }
                int size(String s) { return 1; }
                int total(int a, int b) { return a + b; }
            }
            """,
        )
        val source = myFixture.findFileInTempDir("shop/Chained.java")!!.let { String(it.contentsToByteArray()) }.lines()
        fun at(code: String, name: String, nth: Int = 0): Pair<Int, Int> {
            val line = source.indexOfFirst { code in it }
            var column = source[line].indexOf("$name(")
            repeat(nth) { column = source[line].indexOf("$name(", column + 1) }
            return line to column
        }
        val calls = walk("Chained.top").events.map { it as SeqCall }
        assertEquals(
            listOf(
                "Stock.reserve" to at(".reserve(id)", "reserve"),
                "Stock.count" to at(".count()", "count"),
                "Chained.size" to at("size(\"a\")", "size"),
                "Chained.size" to at("size(\"b\")", "size"),
                "Chained.total" to at("total(", "total"),
            ),
            calls.map { it.method.display to (it.site.line!! to it.site.column!!) },
        )
    }

    /** Started from a test, the test's own helpers are drawn; walks from main code never go into test code. */
    fun testATestMethodShowsItsHelpers() {
        add("shop/Pricer.java", "package shop; public class Pricer { public long price() { return 1; } }")
        add(
            "shop/PricingTest.java",
            """
            package shop;
            class PricingTest {
                void addsUp() { setUp(); new Pricer().price(); }
                void setUp() {}
            }
            """,
        )
        assertEquals(listOf("PricingTest.setUp", "Pricer.price"), lines("PricingTest.addsUp"))
    }

    // ---- phase 4i-1: client chains, calls across the network, short-circuits ----

    /**
     * dolphinscheduler's chain: `withService` returns a builder nested in `Clients`, `withHost` is a step on that builder,
     * and only `getServerMetadata` is the call the chain is for. It is declared `@RpcMethod` on an `@RpcService`
     * interface, so it crosses the network; its implementation is still walked into (it runs on the other server).
     */
    fun testAClientChainMarksItsSetupStepsAndTheRemoteCall() {
        RpcShop.add(myFixture)
        assertEquals(
            listOf(
                "Clients.withService (setup)",
                "  new ProxyBuilder",
                "ProxyBuilder.withHost (setup)",
                "  Proxies.make",
                "MetadataServiceImpl.getServerMetadata (RPC)",
                "  MetadataServiceImpl.beat",
            ),
            lines("Monitor.fetch"),
        )
    }

    /** A step that returns `this` in the middle of a chain configures what the last call runs on. */
    fun testStepsThatReturnThisAreSetupSteps() {
        add(
            "shop/Query.java",
            """
            package shop;
            public class Query {
                private String where;
                private int limit;
                public Query where(String w) { this.where = w; return this; }
                public Query limit(int n) { if (n < 0) { throw new IllegalArgumentException(); } this.limit = n; return this; }
                public java.util.List<String> run() { return null; }
            }
            """,
        )
        add(
            "shop/Search.java",
            "package shop; public class Search { public void find() { new Query().where(\"a\").limit(5).run(); new Query().where(\"b\").run().isEmpty(); } }",
        )
        // In the second chain `run()` is in the middle too, but it is the call the chain is for: returning `this` makes a
        // step a setup step by itself, it doesn't turn the class into a builder whose every step is setup
        assertEquals(listOf("Query.where (setup)", "Query.limit (setup)", "Query.run", "Query.where (setup)", "Query.run"), lines("Search.find"))
    }

    /**
     * Chains that do real work at every step stay whole: a static factory or a method returning a new value of its own
     * class (`Money.of(1).plus(a)`), a generic method (`JsonUtil.parse(json, Order.class)`), a generic class's method not
     * reached through a builder (`box.open()`), and a builder step that ends the chain (its result is kept, not called on).
     */
    fun testChainsThatDoRealWorkHaveNoSetupSteps() {
        RpcShop.add(myFixture)
        add(
            "shop/Money.java",
            """
            package shop;
            public class Money {
                private final long cents;
                private Money(long cents) { this.cents = cents; }
                public static Money of(long cents) { return new Money(cents); }
                public Money plus(Money other) { return new Money(cents + other.cents); }
                public Money times(long n) { return new Money(cents * n); }
            }
            """,
        )
        add("shop/JsonUtil.java", "package shop; public class JsonUtil { public static <T> T parse(String text, Class<T> type) { return null; } }")
        add("shop/Box.java", "package shop; public class Box<T> { private T value; public T open() { return value; } }")
        add("shop/Order.java", "package shop; public class Order { public long total() { return 1; } }")
        add(
            "shop/Till.java",
            """
            package shop;
            public class Till {
                public long ring(Money a, Box<Order> box, String json) {
                    Money sum = Money.of(1).plus(a).times(2);
                    long t = JsonUtil.parse(json, Order.class).total();
                    long u = box.open().total();
                    Clients.ProxyBuilder<Order> kept = Clients.withService(Order.class);
                    return t + u;
                }
            }
            """,
        )
        assertEquals(
            listOf(
                "Money.of",
                "  new Money",
                "Money.plus",
                "  new Money",
                "Money.times",
                "  new Money",
                "JsonUtil.parse",
                "Order.total",
                "Box.open",
                "Order.total",
                "Clients.withService",
                "  new ProxyBuilder",
            ),
            lines("Till.ring"),
        )
    }

    /**
     * A chain is on a builder only while each step returns the builder: `build()` returns the finished `Mail`, so the
     * `send()` after it is ordinary work, though it is in the middle of the chain too.
     */
    fun testAChainThatLeavesTheBuilderIsOrdinaryWorkAgain() {
        add(
            "shop/Mail.java",
            """
            package shop;
            public class Mail {
                private final String to;
                private Mail(String to) { this.to = to; }
                public static Builder create() { return new Builder(); }
                public Receipt send() { return new Receipt(); }
                public static class Builder {
                    private String to;
                    public Builder to(String t) { this.to = t; return this; }
                    public Builder cc(String c) { return new Builder(); }
                    public Mail build() { return new Mail(to); }
                }
            }
            """,
        )
        add("shop/Receipt.java", "package shop; public class Receipt { public String id() { return \"r\"; } }")
        add("shop/Outbox.java", "package shop; public class Outbox { public String post() { return Mail.create().to(\"a\").cc(\"b\").build().send().id(); } }")
        assertEquals(
            listOf("Mail.create (setup)", "Builder.to (setup)", "Builder.cc (setup)", "Builder.build (setup)", "  new Mail", "Mail.send", "Receipt.id"),
            lines("Outbox.post"),
        )
    }

    /**
     * Each kind of remote marker: an annotation whose name has `Rpc` or `Remote` (on the method or on its interface),
     * `@FeignClient`, `@HttpExchange` and its siblings. Two implementations of a remote method are both remote. Look-alikes
     * stay local: an annotation named `@Exchange`, and an interface merely named `RpcHelper`.
     */
    fun testEachRemoteMarkerMakesAnRpcCallLookAlikesDoNot() {
        add("shop/RemoteService.java", "package shop; public @interface RemoteService {}")
        add("shop/RpcService.java", "package shop; public @interface RpcService {}")
        add("shop/FeignClient.java", "package shop; public @interface FeignClient { String value() default \"\"; }")
        add("shop/GetExchange.java", "package shop; public @interface GetExchange { String value() default \"\"; }")
        add("shop/HttpExchange.java", "package shop; public @interface HttpExchange { String value() default \"\"; }")
        add("shop/Exchange.java", "package shop; public @interface Exchange {}")
        add("shop/Ledger.java", "package shop; @RemoteService public interface Ledger { long balance(); }")
        add("shop/LedgerImpl.java", "package shop; public class LedgerImpl implements Ledger { public long balance() { return 0; } }")
        add("shop/Users.java", "package shop; @FeignClient(\"users\") public interface Users { String name(long id); }")
        add("shop/Prices.java", "package shop; public interface Prices { @GetExchange(\"/p\") long price(String sku); }")
        add("shop/Stock.java", "package shop; @HttpExchange(\"/stock\") public interface Stock { long count(String sku); }")
        add("shop/Rates.java", "package shop; public interface Rates { @Exchange long rate(); }")
        add("shop/RpcHelper.java", "package shop; public interface RpcHelper { @Deprecated long help(); }")
        add("shop/Pay.java", "package shop; @RpcService public interface Pay { void pay(); }")
        add("shop/CardPay.java", "package shop; public class CardPay implements Pay { public void pay() {} }")
        add("shop/BankPay.java", "package shop; public class BankPay implements Pay { public void pay() {} }")
        add(
            "shop/Teller.java",
            """
            package shop;
            public class Teller {
                Ledger ledger; Users users; Prices prices; Stock stock; Rates rates; RpcHelper helper; Pay pay; LedgerImpl direct;
                public void work() {
                    ledger.balance(); users.name(1); prices.price("x"); stock.count("x"); rates.rate(); helper.help(); pay.pay();
                    direct.balance();
                }
            }
            """,
        )
        assertEquals(
            listOf(
                "LedgerImpl.balance (RPC)",
                "Users.name (RPC)",
                "Prices.price (RPC)",
                "Stock.count (RPC)",
                "Rates.rate",
                "RpcHelper.help",
                "alt one of these runs: BankPay",
                "  BankPay.pay (RPC)",
                "else CardPay",
                "  CardPay.pay (RPC)",
                "end",
                // Called on the implementation itself: no proxy, a local call
                "LedgerImpl.balance",
            ),
            lines("Teller.work"),
        )
    }

    /**
     * `a || b()` runs `b()` only when `a` is false, `a && b()` only when `a` is true: an `opt` block says when. The left
     * side is negated for `||` (`!x` → `x`, `==` ↔ `!=`, else `not (…)`); operands with no calls join the next label;
     * a later operand runs only when the earlier one ran, so its block sits inside.
     */
    fun testShortCircuitsRunTheRightSideOnlySometimes() {
        add(
            "shop/Guard.java",
            """
            package shop;
            public class Guard {
                public void check(boolean strict, String path, int n) {
                    if (!strict || exists(path)) { done(); }
                    boolean ok = n == 0 && valid(path);
                    boolean x = n != 1 || ready();
                    boolean y = isOn() || n > 2 || exists(path);
                    boolean z = strict && n > 1 && valid(path) && exists(path);
                    boolean quiet = strict || n > 3;
                    String twice = name() + name();
                }
                String name() { return ""; }
                boolean exists(String p) { return true; }
                boolean valid(String p) { return true; }
                boolean ready() { return true; }
                boolean isOn() { return true; }
                void done() {}
            }
            """,
        )
        assertEquals(
            listOf(
                "opt only when strict",
                "  Guard.exists",
                "end",
                "opt if !strict || exists(path)",
                "  Guard.done",
                "end",
                "opt only when n == 0",
                "  Guard.valid",
                "end",
                "opt only when n == 1",
                "  Guard.ready",
                "end",
                "Guard.isOn",
                "opt only when not (isOn()) and not (n > 2)",
                "  Guard.exists",
                "end",
                "opt only when strict and n > 1",
                "  Guard.valid",
                "  opt only when valid(path)",
                "    Guard.exists",
                "  end",
                "end",
                // `+` is not a short-circuit: both run
                "Guard.name",
                "Guard.name",
            ),
            lines("Guard.check"),
        )
    }

    /** A method whose calls fan out stops at [CallSequenceBuilder.MAX_CALLS] calls, and says so. */
    fun testAWalkStopsAtTheCallLimit() {
        val names = (0 until 8)
        val body = StringBuilder("package shop;\npublic class Fan {\n")
        body.append("    public void top() { ${names.joinToString(" ") { "a$it();" }} }\n")
        names.forEach { body.append("    void a$it() { ${names.joinToString(" ") { j -> "b$j();" }} }\n") }
        names.forEach { body.append("    void b$it() { ${names.joinToString(" ") { j -> "c$j();" }} }\n") }
        names.forEach { body.append("    void c$it() {}\n") }
        body.append("}\n")
        add("shop/Fan.java", body.toString())
        val sequence = walk("Fan.top")
        assertTrue(sequence.truncated)
        assertEquals(CallSequenceBuilder.MAX_CALLS, text(sequence.events).size)
    }
}
