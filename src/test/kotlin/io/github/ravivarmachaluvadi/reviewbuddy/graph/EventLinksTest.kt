package io.github.ravivarmachaluvadi.reviewbuddy.graph

import com.intellij.psi.JavaPsiFacade
import com.intellij.psi.PsiMethod
import com.intellij.psi.search.GlobalSearchScope
import com.intellij.psi.util.PsiTreeUtil
import com.intellij.testFramework.fixtures.LightJavaCodeInsightFixtureTestCase

/** Phase 8a: which methods hear an event that code of the same application publishes, by its type. */
class EventLinksTest : LightJavaCodeInsightFixtureTestCase() {

    override fun getProjectDescriptor() = SpringStubs.projectDescriptor

    private val imports = """
        import org.springframework.context.*;
        import org.springframework.context.event.*;
        import org.springframework.core.ResolvableTypeProvider;
        import org.springframework.core.annotation.AliasFor;
        import org.springframework.modulith.events.*;
        import org.springframework.scheduling.annotation.Async;
        import org.springframework.transaction.event.*;
        import java.util.*;
    """.trimIndent()

    /** Each a class, an interface or an annotation of its own file in the package shop. */
    private fun add(vararg types: String, folder: String = "shop", imports: String = this.imports) = types.forEach { text ->
        val name = Regex("(?:class|interface|enum|record) (\\w+)").find(text)!!.groupValues[1]
        myFixture.addFileToProject("$folder/$name.java", "package shop;\n$imports\n$text")
    }

    /** What `Out.out` publishes with [code]; [more]: fields and methods beside it, [parameters]: what it is given. */
    private fun out(code: String, more: String = "", parameters: String = "") =
        add("public class Out { ApplicationEventPublisher publisher; $more public void out($parameters) { $code } }")

    private fun listener(name: String, method: String, before: String = "@EventListener", on: String = "public") = add("$on class $name { $before public void $method { int x = 1; } }")

    private fun method(name: String): PsiMethod =
        JavaPsiFacade.getInstance(project).findClass("shop." + name.substringBeforeLast('.'), GlobalSearchScope.projectScope(project))!!.methods.single { it.name == name.substringAfterLast('.') }

    private fun told(sent: Sent): String =
        sent.message.sends() + sent.listeners.joinToString("") { " → ${CallTargets.node(it).display}${sent.to(it).how}${sent.conditions[it]?.let { only -> " (${only.label})" }.orEmpty()}" } +
            sent.why?.let { " · $it" }.orEmpty()

    private fun sent(name: String = "Out.out"): List<String> = MessageLinks(project).sends(method(name)).map(::told)

    private val nobody = "no listener in this project"

    // ---- which listener ----

    fun testAPublishedEventReachesItsListener() {
        add("public class Paid { }", "public class Shipped { }")
        listener("Bills", "on(Paid paid)")
        listener("Mails", "on(Shipped shipped)")
        out("publisher.publishEvent(new Paid());")
        assertEquals(listOf("publishes event Paid → Bills.on"), sent())
    }

    fun testAnEventWithoutAListener() {
        add("public class Paid { }")
        out("publisher.publishEvent(new Paid()); publisher.publishEvent(new java.util.Date());")
        assertEquals(listOf("publishes event Paid · $nobody", "publishes event Date · $nobody, but a library may have one"), sent())
    }

    fun testAListenerOfTheParentTypeHearsIt() {
        add("public class Placed implements Known { }", "public interface Known { }", "public class Online extends Placed { }")
        listener("Every", "on(Known known)")
        listener("Some", "on(Placed placed)")
        out("publisher.publishEvent(new Online());")
        assertEquals(listOf("publishes event Online → Every.on → Some.on"), sent())
    }

    /** A variable of the parent's type can hold a child; `new` of the parent can't, nor what a variable got once with `new`. */
    fun testAListenerOfAChildHearsItOnlyWhenItIsOne() {
        add("public class Placed { }", "public class Online extends Placed { }", "public class Phoned extends Placed { }")
        listener("Net", "on(Online online)")
        add("public class Both { @EventListener({Online.class, Phoned.class}) public void on(Placed placed) { } }")
        add("public class Any { @EventListener({Online.class, Placed.class}) public void on(Placed placed) { } }")
        out("publisher.publishEvent(placed); publisher.publishEvent(new Placed()); final Placed made = new Placed(); publisher.publishEvent(made);", parameters = "Placed placed")
        assertEquals(
            listOf(
                "publishes event Placed → Any.on → Both.on (if the event is Online or Phoned) → Net.on (if the event is Online)",
                "publishes event Placed → Any.on",
                "publishes event Placed → Any.on",
            ),
            sent(),
        )
    }

    /** `new Changed<Order>()` no longer knows its Order when it runs, so who waits for that hears nothing. Tried with Spring 5.3 to 7.0. */
    fun testAnObjectThatHasForgottenItsBrackets() {
        add("public class Order { }", "public class Client { }", "public class Changed<T> { }", "public class OrderChanged extends Changed<Order> { }")
        listener("Orders", "on(Changed<Order> changed)")
        listener("Clients", "on(Changed<Client> changed)")
        listener("All", "on(Changed<?> changed)")
        listener("Raw", "on(Changed changed)")
        listener("Named", "on(Changed<Client> changed)", "@EventListener(Changed.class)")
        out("publisher.publishEvent(new Changed<Order>()); publisher.publishEvent(new OrderChanged()); publisher.publishEvent(new Changed<Order>() { }); publisher.publishEvent(new Changed());")
        assertEquals(
            listOf(
                "publishes event Changed<Order> → All.on → Named.on → Raw.on · Orders.on won't hear it: Java forgets the <Order> of new Changed<Order>(…). A class that extends Changed<Order> keeps it",
                "publishes event OrderChanged → All.on → Named.on → Orders.on → Raw.on",
                "publishes event Changed<Order> → All.on → Named.on → Orders.on → Raw.on",
                "publishes event Changed → All.on → Named.on → Raw.on",
            ),
            sent(),
        )
    }

    fun testNobodyHearsAnObjectThatHasForgottenItsBrackets() {
        add("public class Order { }", "public class Changed<T> { }")
        listener("A", "on(Changed<Order> changed)")
        listener("B", "on(Changed<Order> changed)")
        out("publisher.publishEvent(new Changed<Order>());")
        assertEquals(listOf("publishes event Changed<Order> · $nobody; A.on, B.on won't hear it: Java forgets the <Order> of new Changed<Order>(…). A class that extends Changed<Order> keeps it"), sent())
    }

    /** What a variable holds may be of a class that knows it. */
    fun testAVariableWithBrackets() {
        add("public class Order { }", "public class Client { }", "public class Changed<T> { }")
        listener("Orders", "on(Changed<Order> changed)")
        listener("Clients", "on(Changed<Client> changed)")
        listener("All", "on(Changed<?> changed)")
        out("publisher.publishEvent(changed); publisher.publishEvent(any);", parameters = "Changed<Order> changed, Changed<?> any")
        assertEquals(
            listOf(
                "publishes event Changed<Order> → All.on → Orders.on (if the event's class extends Changed<Order>)",
                "publishes event Changed<?> → All.on → Clients.on (if the event's class extends Changed<Client>) → Orders.on (if the event's class extends Changed<Order>)",
            ),
            sent(),
        )
    }

    /** What is forgotten counts as its limit: all that is known of T then is that it extends Order. */
    fun testAForgottenBracketWithALimit() {
        add("public class Order { }", "public class BigOrder extends Order { }", "public class Changed<T extends Order> { }")
        listener("Orders", "on(Changed<Order> changed)")
        listener("Below", "on(Changed<? extends Order> changed)")
        listener("Big", "on(Changed<BigOrder> changed)")
        out("publisher.publishEvent(new Changed<Order>()); publisher.publishEvent(new Changed<BigOrder>());")
        assertEquals(
            listOf(
                "publishes event Changed<Order> → Below.on → Orders.on",
                "publishes event Changed<BigOrder> → Below.on → Orders.on · Big.on won't hear it: Java forgets the <BigOrder> of new Changed<BigOrder>(…). A class that extends Changed<BigOrder> keeps it",
            ),
            sent(),
        )
    }

    /** With Spring's own class above it, `@EventListener` goes by the class alone; an `ApplicationListener` doesn't. */
    fun testAForgottenBracketOfSpringsOwnKind() {
        add("public class Order { }", "public class Client { }", "public class Changed<T> extends ApplicationEvent { }", "public class OrderChanged extends Changed<Order> { }")
        listener("Orders", "on(Changed<Order> changed)")
        listener("Clients", "on(Changed<Client> changed)")
        add("public class Bills implements ApplicationListener<Changed<Order>> { public void onApplicationEvent(Changed<Order> changed) { } }")
        add("public class Every implements ApplicationListener<Changed<?>> { public void onApplicationEvent(Changed<?> changed) { } }")
        add("public class Both implements ApplicationListener<Changed<Order>> { @EventListener public void onApplicationEvent(Changed<Order> changed) { } }")
        out("publisher.publishEvent(new Changed<Order>()); publisher.publishEvent(new OrderChanged());")
        assertEquals(
            listOf(
                "publishes event Changed<Order> → Both.onApplicationEvent → Clients.on → Every.onApplicationEvent → Orders.on · Bills.onApplicationEvent won't hear it: Java forgets the <Order> of new Changed<Order>(…). A class that extends Changed<Order> keeps it",
                "publishes event OrderChanged → Bills.onApplicationEvent → Both.onApplicationEvent → Every.onApplicationEvent → Orders.on",
            ),
            sent(),
        )
    }

    /** Exactly the same, unless a `?` stands there; also in the brackets inside the brackets. */
    fun testBracketsInBrackets() {
        add("public class Order { }", "public class BigOrder extends Order { }", "public class Client { }", "public class Changed<T> { }")
        add("public class ListChanged extends Changed<List<Order>> { }", "public class BigChanged extends Changed<BigOrder> { }", "public class ArrayChanged extends Changed<Order[]> { }", "public class RawChanged extends Changed<List> { }")
        add("public class WildChanged extends Changed<List<?>> { }", "public class BelowChanged extends Changed<List<? extends BigOrder>> { }", "public class Plain extends Changed { }")
        listOf(
            "Lists" to "List<Order>", "Clients" to "List<Client>", "AnyList" to "List<?>", "RawList" to "List", "Collections" to "Collection<Order>", "Below" to "? extends Collection<Order>", "BelowClients" to "? extends Collection<Client>",
            "ListsBelow" to "List<? extends Order>", "Objects" to "Object", "Orders" to "Order", "BelowOrder" to "? extends Order", "Arrays" to "Order[]", "Bigs" to "BigOrder[]",
        ).forEach { (name, inside) -> listener(name, "on(Changed<$inside> changed)") }
        add("public class Bound { @EventListener public <T extends Order> void on(Changed<T> changed) { } }", "public abstract class Open<T> { @EventListener public void on(Changed<T> changed) { } }")
        out("publisher.publishEvent(new ListChanged()); publisher.publishEvent(new BigChanged()); publisher.publishEvent(new ArrayChanged()); publisher.publishEvent(new RawChanged()); publisher.publishEvent(new WildChanged()); publisher.publishEvent(new BelowChanged()); publisher.publishEvent(new Plain());")
        assertEquals(
            listOf(
                "publishes event ListChanged → AnyList.on → Below.on → Lists.on → ListsBelow.on → Open.on → RawList.on",
                "publishes event BigChanged → BelowOrder.on → Bound.on → Open.on",
                "publishes event ArrayChanged → Arrays.on → Open.on",
                "publishes event RawChanged → AnyList.on → Open.on → RawList.on",
                "publishes event WildChanged → AnyList.on → Open.on → RawList.on",
                "publishes event BelowChanged → AnyList.on → ListsBelow.on → Open.on → RawList.on",
                "publishes event Plain → Objects.on → Open.on",
            ),
            sent(),
        )
    }

    /** `T extends Comparable<T>` names itself. */
    fun testALimitThatGoesRound() {
        add("public class Changed<T> { }", "public class TextChanged extends Changed<String> { }", "public class ObjectChanged extends Changed<Object> { }", "public class Kept<T extends Comparable<T>> extends Changed<T> { }")
        add("public class Sorted { @EventListener public <T extends Comparable<T>> void on(Changed<T> changed) { } }")
        out("publisher.publishEvent(new TextChanged()); publisher.publishEvent(new ObjectChanged()); publisher.publishEvent(new Kept<String>());")
        assertEquals(listOf("publishes event TextChanged → Sorted.on", "publishes event ObjectChanged · $nobody", "publishes event Kept<String> → Sorted.on"), sent())
    }

    /** `ResolvableTypeProvider`: the object says what is in its brackets, and that can be less than the code's. */
    fun testBracketsCountForAnObjectThatTellsThem() {
        add("public class Entity { }", "public class Order extends Entity { }", "public class Client extends Entity { }")
        add("public class Changed<T> implements ResolvableTypeProvider { }")
        listener("Orders", "on(Changed<Order> changed)")
        listener("Clients", "on(Changed<Client> changed)")
        listener("Below", "on(Changed<? extends Entity> changed)")
        out("publisher.publishEvent(new Changed<Order>()); publisher.publishEvent(any);", parameters = "Changed<Entity> any")
        assertEquals(
            listOf(
                "publishes event Changed<Order> → Below.on → Orders.on",
                "publishes event Changed<Entity> → Below.on → Clients.on (if the event is Changed<Client>) → Orders.on (if the event is Changed<Order>)",
            ),
            sent(),
        )
    }

    /** All of the brackets have to fit, `? super` the other way round; what the class says of them isn't only the least. */
    fun testEachOfTheBracketsCounts() {
        add("public class Entity { }", "public class Order extends Entity { }", "public class Client extends Entity { }", "public class BigOrder extends Order { }")
        add("public class Moved<A, B> { }", "public class OrderMoved extends Moved<Order, Client> { }")
        listener("Both", "on(Moved<Order, Client> moved)")
        listener("First", "on(Moved<Order, Order> moved)")
        listener("Above", "on(Moved<? super BigOrder, ?> moved)")
        listener("Below", "on(Moved<BigOrder, Client> moved)")
        listener("Under", "on(Moved<? super Entity, ?> moved)")
        out("publisher.publishEvent(new OrderMoved());")
        assertEquals(listOf("publishes event OrderMoved → Above.on → Both.on"), sent())
    }

    fun testTheClassesOfTheAnnotationWin() {
        add("public class Paid { }", "public class Shipped { }", "public class Other { }")
        listener("Named", "on(Object event)", "@EventListener({Paid.class, Shipped.class})")
        listener("Told", "on()", "@EventListener(classes = Paid.class)")
        out("publisher.publishEvent(new Paid()); publisher.publishEvent(new Shipped()); publisher.publishEvent(new Other());")
        assertEquals(listOf("publishes event Paid → Named.on → Told.on", "publishes event Shipped → Named.on", "publishes event Other · $nobody"), sent())
    }

    fun testAClassThatIsAnApplicationListener() {
        add("public class Paid extends ApplicationEvent { }", "public class Shipped extends ApplicationEvent { }")
        add("public class Bills implements ApplicationListener<Paid> { public void onApplicationEvent(Paid paid) { } }")
        add("public abstract class Base<E extends ApplicationEvent> implements ApplicationListener<E> { public void onApplicationEvent(E event) { take(event); } abstract void take(E event); }")
        add("public class Boxes extends Base<Shipped> { void take(Shipped shipped) { } }", "public class Again extends Bills { }")
        out("publisher.publishEvent(new Paid()); publisher.publishEvent(new Shipped());")
        assertEquals(listOf("publishes event Paid → Bills.onApplicationEvent", "publishes event Shipped → Base.onApplicationEvent"), sent())
    }

    /** Spring wraps an object that isn't one of its own events. In the brackets stands its class, and no other fits, as with any brackets. */
    fun testTheWrappedEvent() {
        add("public class Paid { }", "public class PaidTwice extends Paid { }", "public class Shipped extends ApplicationEvent { }", "public class Closed { }")
        listener("Wrapped", "on(PayloadApplicationEvent<Paid> paid)")
        listener("Below", "on(PayloadApplicationEvent<? extends Paid> paid)")
        listener("AnyWrapped", "on(PayloadApplicationEvent paid)")
        listener("Unknown", "on(PayloadApplicationEvent<?> paid)")
        listener("Objects", "on(PayloadApplicationEvent<Object> paid)")
        add("public class Bills implements ApplicationListener<PayloadApplicationEvent<Paid>> { public void onApplicationEvent(PayloadApplicationEvent<Paid> paid) { } }")
        out("publisher.publishEvent(new Paid()); publisher.publishEvent(new PaidTwice()); publisher.publishEvent(new Shipped()); publisher.publishEvent(new Closed()); publisher.publishEvent(paid);", parameters = "Paid paid")
        assertEquals(
            listOf(
                "publishes event Paid → AnyWrapped.on → Below.on → Bills.onApplicationEvent → Unknown.on → Wrapped.on",
                "publishes event PaidTwice → AnyWrapped.on → Below.on → Unknown.on",
                "publishes event Shipped · $nobody",
                "publishes event Closed → AnyWrapped.on → Unknown.on",
                "publishes event Paid → AnyWrapped.on → Below.on → Bills.onApplicationEvent → Unknown.on → Wrapped.on",
            ),
            sent(),
        )
    }

    fun testAnEventWrappedByHand() {
        add("public class Paid { }", "public class Closed { }", "public class Own<T> extends PayloadApplicationEvent<T> { }")
        listener("Plain", "on(Paid paid)")
        listener("Wrapped", "on(PayloadApplicationEvent<Paid> paid)")
        listener("AnyWrapped", "on(PayloadApplicationEvent paid)")
        listener("Owns", "on(Own<Paid> own)")
        listener("Other", "on(Closed closed)")
        add("public class PaidLate extends Paid { }")
        listener("Late", "on(PaidLate late)")
        out("publisher.publishEvent(new PayloadApplicationEvent<Paid>()); publisher.publishEvent(new Own<Paid>());")
        assertEquals(listOf("publishes event Paid → AnyWrapped.on → Late.on (if the event is PaidLate) → Plain.on → Wrapped.on", "publishes event Own<Paid> → AnyWrapped.on → Late.on (if the event is PaidLate) → Owns.on → Plain.on → Wrapped.on"), sent())
    }

    fun testTheWrappedEventOfATypeAbove() {
        add("public interface Known { }", "public class Paid implements Known { }")
        listener("Wrapped", "on(PayloadApplicationEvent<Known> known)")
        listener("Bills", "on(PayloadApplicationEvent<Paid> paid)")
        out("publisher.publishEvent(known);", parameters = "Known known")
        assertEquals("nothing is a Known and nothing else", listOf("publishes event Known → Bills.on (if the event is Paid)"), sent())
    }

    fun testAnAnnotationOfTheTeamsOwn() {
        add("public class Paid { }", "public class Shipped { }")
        add("@TransactionalEventListener(phase = TransactionPhase.BEFORE_COMMIT) public @interface Hears { @AliasFor(annotation = EventListener.class, attribute = \"classes\") Class<?>[] types() default {}; }")
        add("@Hears public @interface HearsPaid { @AliasFor(annotation = Hears.class, attribute = \"types\") Class<?>[] only() default {}; }")
        listener("Bills", "on(Paid paid)", "@Hears")
        listener("Named", "on(Object event)", "@Hears(types = Paid.class)")
        listener("Twice", "on(Object event)", "@HearsPaid(only = Shipped.class)")
        out("publisher.publishEvent(new Paid()); publisher.publishEvent(new Shipped());")
        assertEquals(
            listOf("publishes event Paid → Bills.on, before the commit → Named.on, before the commit", "publishes event Shipped → Twice.on, before the commit"),
            sent(),
        )
    }

    /** An attribute of the same name needs none in `@AliasFor`; what the team's annotation says by itself counts too. */
    fun testWhatATeamsAnnotationSaysByItself() {
        add("public class Paid { }", "public class Shipped { }")
        add("@TransactionalEventListener public @interface Hears { @AliasFor(annotation = EventListener.class) Class<?>[] classes() default {}; @AliasFor(annotation = TransactionalEventListener.class, attribute = \"phase\") TransactionPhase when() default TransactionPhase.AFTER_ROLLBACK; }")
        listener("Named", "on(Object event)", "@Hears(classes = Paid.class)")
        listener("Early", "on(Shipped shipped)", "@Hears(when = TransactionPhase.BEFORE_COMMIT)")
        out("publisher.publishEvent(new Paid()); publisher.publishEvent(new Shipped());")
        assertEquals(listOf("publishes event Paid → Named.on, after a rollback", "publishes event Shipped → Early.on, before the commit"), sent())
    }

    /** Spring finds the annotation on the interface too; what runs is the method that replaces it. */
    fun testAnAnnotationOnTheInterface() {
        add("public class Paid { }", "public interface Hearer { @EventListener void on(Paid paid); }", "public class Bills implements Hearer { public void on(Paid paid) { int x = 1; } }")
        add("public class Slow implements Hearer { @Async public void on(Paid paid) { int x = 1; } }", "public interface Later { @EventListener @Async void on(Paid paid); }", "public class Mails implements Later { public void on(Paid paid) { int x = 1; } }")
        add("public abstract class Waits { @EventListener public abstract void later(Paid paid); }")
        out("publisher.publishEvent(new Paid());")
        assertEquals(listOf("publishes event Paid → Bills.on → Mails.on, in another thread → Slow.on, in another thread → Waits.later"), sent())
    }

    fun testListenersInTestCodeArentAsked() {
        add("public class Paid { }")
        com.intellij.testFramework.PsiTestUtil.addSourceRoot(module, myFixture.tempDirFixture.findOrCreateDir("checks"), true)
        try {
            add("public class Probe { @EventListener public void on(Paid paid) { } }", folder = "checks/shop")
            out("publisher.publishEvent(new Paid());")
            assertEquals(listOf("publishes event Paid · $nobody"), sent())
        } finally {
            com.intellij.testFramework.PsiTestUtil.removeSourceRoot(module, myFixture.tempDirFixture.findOrCreateDir("checks"))
        }
    }

    // ---- when and how ----

    fun testThePhaseIsSaid() {
        add("public class Paid { }")
        listOf("A" to "", "B" to "(phase = TransactionPhase.BEFORE_COMMIT)", "C" to "(phase = TransactionPhase.AFTER_ROLLBACK)", "D" to "(phase = TransactionPhase.AFTER_COMPLETION)", "E" to "(phase = TransactionPhase.AFTER_COMMIT)")
            .forEach { (name, how) -> listener(name, "on(Paid paid)", "@TransactionalEventListener$how") }
        out("publisher.publishEvent(new Paid());")
        assertEquals(
            listOf("publishes event Paid → A.on, after the commit → B.on, before the commit → C.on, after a rollback → D.on, after the transaction → E.on, after the commit"),
            sent(),
        )
    }

    fun testAnotherThreadIsSaid() {
        add("public class Paid { }", "@Async public @interface Later { }")
        listener("A", "on(Paid paid)", "@EventListener @Async")
        listener("B", "on(Paid paid)", on = "@Async public")
        listener("C", "on(Paid paid)", "@TransactionalEventListener @Later")
        listener("D", "on(Paid paid)", "@ApplicationModuleListener")
        listener("E", "on(Paid paid)")
        add("public class F implements ApplicationListener<PayloadApplicationEvent<Paid>> { @Async public void onApplicationEvent(PayloadApplicationEvent<Paid> paid) { } }")
        out("publisher.publishEvent(new Paid());")
        assertEquals(
            listOf("publishes event Paid → A.on, in another thread → B.on, in another thread → C.on, after the commit, in another thread → D.on, after the commit, in another thread → E.on → F.onApplicationEvent, in another thread"),
            sent(),
        )
    }

    fun testTheAnnotationsCondition() {
        add("public class Placed { }", "public class Online extends Placed { }")
        listener("Big", "on(Placed placed)", "@EventListener(condition = \"#placed.total > 100\")")
        listener("Net", "on(Online online)", "@TransactionalEventListener(condition = \"#online.paid\")")
        out("publisher.publishEvent(placed);", parameters = "Placed placed")
        assertEquals(listOf("publishes event Placed → Big.on (if #placed.total > 100) → Net.on, after the commit (if the event is Online and #online.paid)"), sent())
    }

    // ---- what can't be followed is said ----

    /** An arrow to them from each event would say nothing: it is said once with the event, by name. */
    fun testAListenerOfEveryEventIsNamedNotFollowed() {
        add("public class Paid { }", "public class Shipped { }")
        listener("Log", "all(Object event)")
        listener("Bills", "on(Paid paid)")
        add("public class Spring implements ApplicationListener<ApplicationEvent> { public void onApplicationEvent(ApplicationEvent event) { } }")
        add("public class Picky implements SmartApplicationListener { public boolean supportsEventType(Class<? extends ApplicationEvent> type) { return false; } public void onApplicationEvent(ApplicationEvent event) { } }")
        out("publisher.publishEvent(new Paid()); publisher.publishEvent(new Shipped());")
        val every = "Log.all, Spring.onApplicationEvent hear every event; Picky.onApplicationEvent decides in its own code which events to hear"
        assertEquals(listOf("publishes event Paid → Bills.on · $every", "publishes event Shipped · $nobody; $every"), sent())
        listener("Audit", "all(Object event)")
        listener("Copy", "all(Object event)")
        assertEquals("publishes event Shipped · $nobody; Audit.all, Copy.all, Log.all and 1 more hear every event; Picky.onApplicationEvent decides in its own code which events to hear", sent().last())
        assertEquals(emptyList<Sent>(), MessageLinks(project).sendersOf(method("Log.all")))
    }

    /** ls1intum/Artemis: its `new DefaultSimpUserRegistry() { … }` waits for Spring's own events, and every event of the project named it. */
    fun testAListenerWithTheFilterOfItsLibrary() {
        add("public class Paid { }")
        add("public class Seats extends org.springframework.web.socket.messaging.DefaultSimpUserRegistry { @Override public void onApplicationEvent(ApplicationEvent event) { super.onApplicationEvent(event); } }")
        out("publisher.publishEvent(new Paid()); publisher.publishEvent(spring);", parameters = "org.springframework.web.socket.messaging.SessionConnectEvent spring")
        assertEquals(
            listOf("publishes event Paid · $nobody", "publishes event SessionConnectEvent · $nobody, but a library may have one; Seats.onApplicationEvent decides in its own code which events to hear"), sent(),
        )
    }

    fun testATypeThatIsntKnownIsSaid() {
        add("public class Paid { }")
        listener("Bills", "on(Paid paid)")
        out("publisher.publishEvent(event); publisher.publishEvent(made()); publisher.publishEvent(spring);", "Object made() { return null; }", "Object event, ApplicationEvent spring")
        assertEquals(listOf("publishes an event · the one its caller hands in", "publishes an event · its type isn't known here", "publishes an event · the one its caller hands in"), sent())
    }

    fun testATypeParameterWithALimit() {
        add("public class Placed { }", "public class Online extends Placed { }")
        listener("All", "on(Placed placed)")
        listener("Net", "on(Online online)")
        add("public class Bus { ApplicationEventPublisher publisher; public <T extends Placed> void send(T event) { publisher.publishEvent(event); } public <T> void any(T event) { publisher.publishEvent(event); } }")
        assertEquals(listOf("publishes event Placed → All.on → Net.on (if the event is Online)"), sent("Bus.send"))
        assertEquals(listOf("publishes an event · the one its caller hands in"), sent("Bus.any"))
    }

    fun testAnEventThatGoesOutOfTheApplication() {
        add("@Externalized(\"orders::#{#this.id}\") public class Paid { }", "@Externalized(target = \"boxes\") public class Shipped { }", "@Externalized public class Closed { }", "public class PaidTwice extends Paid { }")
        listener("Boxes", "on(Shipped shipped)")
        out("publisher.publishEvent(new Paid()); publisher.publishEvent(new Shipped()); publisher.publishEvent(new Closed()); publisher.publishEvent(new PaidTwice());")
        assertEquals(
            listOf(
                "publishes event Paid · goes out of the application to orders (@Externalized)",
                "publishes event Shipped → Boxes.on · goes out of the application to boxes (@Externalized)",
                "publishes event Closed · goes out of the application (@Externalized)",
                "publishes event PaidTwice · goes out of the application to orders (@Externalized)",
            ),
            sent(),
        )
    }

    // ---- the side that publishes ----

    fun testOnlySpringsPublishEvent() {
        add("public class Paid { }", "public class Bus { public void publishEvent(Object event) { } }")
        listener("Bills", "on(Paid paid)")
        add("public class Out { Bus bus; public void out() { bus.publishEvent(new Paid()); publishEvent(new Paid()); } void publishEvent(Object event) { } }")
        assertEquals(emptyList<String>(), sent())
    }

    // ---- through a method of the project's own ----

    /** Fineract's: it waits for the commit, in a class without a name, and a second method calls Spring. Who calls it knows what is published. */
    /** The search goes through the whole project: once for all pictures, not for each "Flow from here" again. After an edit it starts anew. */
    fun testWhoHandsOnIsLookedUpOnce() {
        add("public class Bound { ApplicationEventPublisher publisher; public void publish(Object event) { publisher.publishEvent(event); } }", "public class Out { void out(Bound bound) { bound.publish(1); } }")
        fun handing() = EventLinks(project, MessageNames(project)).handing
        val first = handing()
        assertEquals(listOf("publish"), first.keys.map { it.name })
        assertSame(first, handing())
        add("public class Other { ApplicationEventPublisher publisher; public void tell(Object event) { publisher.publishEvent(event); } void out() { tell(1); } }")
        assertEquals(listOf("publish", "tell"), handing().keys.map { it.name })
    }

    fun testAMethodThatHandsTheEventOn() {
        add("public class Paid { }", "public class Shipped { }")
        add("public class Bound { ApplicationEventPublisher publisher; public void publish(String why, Object event) { if (why != null) { new Thread(new Runnable() { public void run() { hand(event); } }); return; } hand(event); } private void hand(Object given) { publisher.publishEvent(given); } }")
        listener("Bills", "on(Paid paid)")
        listener("Mails", "on(Shipped shipped)")
        add("public class Out { Bound bound; List<Shipped> all; public void out() { bound.publish(\"x\", new Paid()); } public void every() { all.forEach(one -> bound.publish(null, one)); } public void other(Paid paid) { bound.toString(); } }")
        assertEquals(listOf("publishes event Paid → Bills.on"), sent())
        assertEquals(listOf("publishes event Shipped → Mails.on"), sent("Out.every"))
        assertEquals(emptyList<String>(), sent("Out.other"))
        assertEquals("nothing twice", emptyList<String>(), sent("Bound.publish"))
        assertEquals(listOf("publishes an event · the one its caller hands in"), sent("Bound.hand"))
        assertEquals(listOf("out"), MessageLinks(project).sendersOf(method("Bills.on")).map { PsiTreeUtil.getParentOfType(it.call, PsiMethod::class.java)!!.name })
    }

    /** By its type alone every listener could be meant: the way up from Bills.on would go through whoever publishes a Shipped. */
    fun testATypeOfItsOwnIsNoReasonToGuess() {
        add("public interface Known { }", "public class Paid implements Known { }", "public class Shipped implements Known { }")
        add("public interface Events { void publish(Known event); }")
        add("public class SpringEvents implements Events { ApplicationEventPublisher publisher; public void publish(Known event) { publisher.publishEvent(event); } }")
        listener("Bills", "on(Paid paid)")
        listener("Mails", "on(Shipped shipped)")
        add("public class Out { Events events; List<Shipped> shipped; public void out() { events.publish(new Paid()); } public void every() { shipped.forEach(events::publish); } public void any(Known known) { Known copy = known; events.publish(copy); } }")
        assertEquals(listOf("publishes event Paid → Bills.on"), sent())
        assertEquals(listOf("publishes event Shipped → Mails.on"), sent("Out.every"))
        assertEquals(listOf("publishes event Known · the one its caller hands in"), sent("SpringEvents.publish"))
        assertEquals("nobody calls it, so its type is all there is", listOf("publishes event Known → Bills.on (if the event is Paid) → Mails.on (if the event is Shipped)"), sent("Out.any"))
    }

    /** `place(Placed placed)` says itself what it publishes, and when: the way goes through it, whatever its caller's variable is. */
    fun testAnEventOfACertainClassStaysWhereItIsPublished() {
        add("public class Placed { }", "public class Online extends Placed { }", "public abstract class Changed { }", "public class Moved extends Changed { }")
        listener("Bills", "on(Placed placed)")
        listener("Trucks", "on(Moved moved)")
        add("public class Service { ApplicationEventPublisher publisher; public void place(Placed placed) { publisher.publishEvent(placed); } public <T extends Changed> void change(T changed) { publisher.publishEvent(changed); } }")
        add("public class Out { Service service; public void out() { service.place(new Online()); service.change(new Moved()); } }")
        assertEquals(listOf("publishes event Moved → Trucks.on"), sent())
        assertEquals(listOf("publishes event Placed → Bills.on"), sent("Service.place"))
        assertEquals(listOf("publishes event Changed · the one its caller hands in"), sent("Service.change"))
    }

    fun testNoOneCallsTheMethodThatHandsItOn() {
        add("public interface Known { }", "public class Paid implements Known { }")
        listener("Bills", "on(Paid paid)")
        out("publisher.publishEvent(event);", parameters = "Known event")
        myFixture.addFileToProject("src/test/java/shop/OutTest.java", "package shop; public class OutTest { void test() { new Out().out(new Paid()); } }")
        assertEquals(listOf("publishes event Known → Bills.on (if the event is Paid)"), sent())
    }

    /** Only itself: nobody else says what it publishes, so its type does. */
    fun testOnlyTheMethodItselfCallsIt() {
        add("public interface Known { }", "public class Paid implements Known { }")
        listener("Bills", "on(Paid paid)")
        out("if (n > 0) out(event, n - 1); else publisher.publishEvent(event);", parameters = "Known event, int n")
        assertEquals(listOf("publishes event Known → Bills.on (if the event is Paid)"), sent())
    }

    /** `Map.forEach` hands over two, and the event is the second; `Bound::publish` gets a Bound before them. */
    fun testAMethodReferenceToTheMethodThatHandsItOn() {
        add("public class Paid { }", "public class Shipped { }")
        add("public class Bound { ApplicationEventPublisher publisher; public void publish(Object why, Object event) { publisher.publishEvent(event); } public void one(Object event) { publisher.publishEvent(event); } }")
        listener("Bills", "on(Paid paid)")
        listener("Mails", "on(Shipped shipped)")
        add("public class Out { Bound bound; Map<Shipped, Paid> all; Map<Bound, Paid> each; public void out() { all.forEach(bound::publish); } public void every() { each.forEach(Bound::one); } }")
        assertEquals(listOf("publishes event Paid → Bills.on"), sent())
        assertEquals(listOf("publishes event Paid → Bills.on"), sent("Out.every"))
    }

    /** One that calls itself, and two that call each other. */
    fun testMethodsThatHandItOnInACircle() {
        add("public class Paid { }")
        add("public class Bound { ApplicationEventPublisher publisher; public void a(Object event, int n) { if (n > 0) b(event, n - 1); else publisher.publishEvent(event); } public void b(Object event, int n) { a(event, n); b(event, n); } }")
        listener("Bills", "on(Paid paid)")
        add("public class Out { public void out() { new Bound().b(new Paid(), 3); } }")
        assertEquals(listOf("publishes event Paid → Bills.on"), sent())
        assertEquals(listOf("publishes an event · the one its caller hands in"), sent("Bound.a"))
    }

    /** What the method makes of its parameter, or several of them, isn't the parameter. */
    fun testMethodsThatPublishSomethingElse() {
        add("public class Paid { }", "public class Wrapped { public Wrapped(Object of) { } }")
        add("public class Bound { ApplicationEventPublisher publisher; public void wrapped(Object event) { publisher.publishEvent(new Wrapped(event)); } public void several(Object... events) { publisher.publishEvent(events); } }")
        listener("Bills", "on(Paid paid)")
        add("public class Out { Bound bound; public void out() { bound.wrapped(new Paid()); bound.several(new Paid()); } }")
        assertEquals(emptyList<String>(), sent())
        assertEquals(listOf("publishes event Wrapped · $nobody"), sent("Bound.wrapped"))
    }

    fun testTheContextPublishesToo() {
        add("public class Paid { }")
        listener("Bills", "on(Paid paid)")
        out("context.publishEvent(new Paid()); this.publisher.publishEvent(new Paid());", "ApplicationContext context;")
        assertEquals(listOf("publishes event Paid → Bills.on", "publishes event Paid → Bills.on"), sent())
    }

    fun testAMethodReferencePublishes() {
        add("public class Placed { }", "public class Online extends Placed { }")
        listener("All", "on(Placed placed)")
        listener("Net", "on(Online online)")
        out("all.forEach(publisher::publishEvent); one.ifPresent(publisher::publishEvent); any.forEach(publisher::publishEvent);", parameters = "List<Placed> all, Optional<Online> one, List<?> any")
        assertEquals(
            listOf("publishes event Placed → All.on → Net.on (if the event is Online)", "publishes event Online → All.on → Net.on", "publishes an event · its type isn't known here"),
            sent(),
        )
    }

    /** `Consumer<? super Online>` takes an Online; what comes out of a `List<? super Online>` can be anything. */
    fun testWildcards() {
        add("public class Placed { }", "public class Online extends Placed { }")
        listener("All", "on(Placed placed)")
        listener("Net", "on(Online online)")
        out(
            "java.util.function.Consumer<? super Online> to = publisher::publishEvent; publisher.publishEvent(some.get(0)); publisher.publishEvent(above.get(0));",
            parameters = "List<? extends Placed> some, List<? super Online> above",
        )
        assertEquals(
            listOf("publishes event Online → All.on → Net.on", "publishes event Placed → All.on → Net.on (if the event is Online)", "publishes an event · its type isn't known here"),
            sent(),
        )
    }

    fun testWhoPublishesWhatAListenerHears() {
        add("public class Placed { }", "public class Online extends Placed { }")
        listener("Net", "on(Online online)")
        out("publisher.publishEvent(new Online()); if (placed != null) publisher.publishEvent(placed);", parameters = "Placed placed")
        val links = MessageLinks(project)
        assertEquals(2, links.sendersOf(method("Net.on")).size)
        assertEquals(listOf("Out.out"), links.sendersOf(method("Net.on")).map { CallGraphBuilder(project).enclosingCode(it.call)?.node?.display }.distinct())
    }

    /** The project's libraries aren't loaded, or not yet: names from the imports have to do. */
    fun testWithoutTheClassOfTheEvent() {
        add("public class Bills { @EventListener public void on(com.acme.Paid paid) { } @EventListener public void other(com.acme.Gone gone) { } }", imports = "import org.springframework.context.event.*;")
        add("public class Mails { @EventListener public void on(Paid paid) { } }", imports = "import com.acme.Paid;\nimport org.springframework.context.event.*;")
        add("public class Out { org.springframework.context.ApplicationEventPublisher publisher; public void out(Paid paid) { publisher.publishEvent(paid); } }", imports = "import com.acme.Paid;")
        assertEquals(listOf("publishes event Paid → Mails.on"), sent())
    }
}
