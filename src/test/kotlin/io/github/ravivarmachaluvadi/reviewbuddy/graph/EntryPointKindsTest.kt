package io.github.ravivarmachaluvadi.reviewbuddy.graph

import com.intellij.psi.PsiJavaFile
import com.intellij.psi.PsiMethod
import com.intellij.testFramework.fixtures.LightJavaCodeInsightFixtureTestCase
import io.github.ravivarmachaluvadi.reviewbuddy.graph.EntryPointKind.*
import io.github.ravivarmachaluvadi.reviewbuddy.psi.JavaMembers

/** The kinds phase 7h added. Each is checked on methods that match and on ones that only look like it. */
class EntryPointKindsTest : LightJavaCodeInsightFixtureTestCase() {

    override fun getProjectDescriptor() = SpringStubs.projectDescriptor

    private fun file(path: String, code: String) = myFixture.addFileToProject(path, code.trimIndent()) as PsiJavaFile

    private fun methods(file: PsiJavaFile): List<PsiMethod> = JavaMembers.classes(file).flatMap(JavaMembers::methods)

    /** "KIND label" of each entry point in [code], in the order written; methods that are none are left out. */
    private fun found(path: String, code: String): List<String> =
        methods(file(path, code)).mapNotNull(EntryPointDetector::detect).map { "${it.kind} ${it.label}" }

    fun testGraphQl() {
        assertEquals(
            listOf("$GRAPHQL GraphQL query books", "$GRAPHQL GraphQL query bookById", "$GRAPHQL GraphQL mutation addBook", "$GRAPHQL GraphQL subscription bookAdded", "$GRAPHQL GraphQL Book.author", "$GRAPHQL GraphQL field reviews"),
            found("shop/BookController.java", """
                package shop;
                import org.springframework.graphql.data.method.annotation.*;
                import org.springframework.stereotype.Controller;
                @Controller
                public class BookController {
                    @QueryMapping public String books() { return ""; }
                    @QueryMapping(name = "bookById") public String byId(String id) { return ""; }
                    @MutationMapping public String addBook(String title) { return ""; }
                    @SubscriptionMapping public String bookAdded() { return ""; }
                    @SchemaMapping(typeName = "Book", field = "author") public String writer(String book) { return ""; }
                    @BatchMapping public String reviews(String books) { return ""; }
                    public String helper() { return ""; }
                }
            """),
        )
    }

    fun testGraphQlTakesTheTypeFromItsClass() {
        assertEquals(listOf("$GRAPHQL GraphQL Book.author"), found("shop/BookFields.java", """
            package shop;
            import org.springframework.graphql.data.method.annotation.SchemaMapping;
            @SchemaMapping(typeName = "Book")
            public class BookFields { @SchemaMapping public String author() { return ""; } }
        """))
    }

    /** Also with the generated classes missing, as in a project nobody has built yet. */
    fun testGrpc() {
        val service = """
            package shop;
            import io.grpc.stub.StreamObserver;
            public class EventService extends EventServiceGrpc.EventServiceImplBase {
                @Override public void send(String request, StreamObserver<String> out) { }
                @Override public StreamObserver<String> stream(StreamObserver<String> out) { return out; }
                @Override public String toString() { return ""; }
                private void answer(String text, StreamObserver<String> out) { }
                public void help(String text, StreamObserver<String> out) { }
            }
        """
        val expected = listOf("$GRPC gRPC EventService.send", "$GRPC gRPC EventService.stream")
        assertEquals("nothing generated", expected, found("shop/EventService.java", service))
        file("shop/EventServiceGrpc.java", """
            package shop;
            import io.grpc.stub.StreamObserver;
            public class EventServiceGrpc {
                public static abstract class EventServiceImplBase {
                    public void send(String request, StreamObserver<String> out) { }
                    public StreamObserver<String> stream(StreamObserver<String> out) { return null; }
                }
            }
        """).let { generated -> assertEquals("the generated class itself isn't one", listOf(null, null), methods(generated).map(EntryPointDetector::detect)) }
        val written = myFixture.findFileInTempDir("shop/EventService.java").let { psiManager.findFile(it) as PsiJavaFile }
        assertEquals("generated", expected, methods(written).mapNotNull(EntryPointDetector::detect).map { "${it.kind} ${it.label}" })
    }

    fun testAGrpcServiceBelowTheProjectsOwnBaseClass() {
        file("shop/BaseService.java", "package shop; public abstract class BaseService extends EventServiceGrpc.EventServiceImplBase { }")
        assertEquals(listOf("$GRPC gRPC EventService.send"), found("shop/RealService.java", """
            package shop;
            import io.grpc.stub.StreamObserver;
            public class RealService extends BaseService { @Override public void send(String request, StreamObserver<String> out) { } }
        """))
    }

    fun testSpringMessages() {
        assertEquals(listOf("$WEBSOCKET Message /chat/send", "$WEBSOCKET Subscribe /chat/rooms"), found("shop/ChatController.java", """
            package shop;
            import org.springframework.messaging.handler.annotation.MessageMapping;
            import org.springframework.messaging.simp.annotation.SubscribeMapping;
            @MessageMapping("/chat")
            public class ChatController {
                @MessageMapping("/send") public void send(String text) { }
                @SubscribeMapping("rooms") public void rooms() { }
            }
        """))
        assertEquals("RSocket's names have dots", listOf("$WEBSOCKET Message orders.find", "$WEBSOCKET Message ping"), found("shop/Sockets.java", """
            package shop;
            import org.springframework.messaging.handler.annotation.MessageMapping;
            public class Sockets {
                @MessageMapping("orders.find") public void find(String id) { }
                @MessageMapping public void ping() { }
            }
        """))
    }

    fun testWebSocketEndpointsAndHandlers() {
        assertEquals(
            listOf("$WEBSOCKET WebSocket open /ws/{id}", "$WEBSOCKET WebSocket message /ws/{id}", "$WEBSOCKET WebSocket close /ws/{id}", "$WEBSOCKET WebSocket error /ws/{id}"),
            found("shop/Endpoint.java", """
                package shop;
                import jakarta.websocket.*;
                import jakarta.websocket.server.ServerEndpoint;
                @ServerEndpoint("/ws/{id}")
                public class Endpoint {
                    @OnOpen public void open() { }
                    @OnMessage public void message(String text) { }
                    @OnClose public void close() { }
                    @OnError public void error(Throwable t) { }
                }
            """),
        )
        assertEquals("a client's", listOf("$WEBSOCKET WebSocket message (Client)"), found("shop/Client.java",
            "package shop; import jakarta.websocket.*; public class Client { @OnMessage public void message(String text) { } }"))
        assertEquals(listOf("$WEBSOCKET WebSocket message (EchoHandler)"), found("shop/EchoHandler.java", """
            package shop;
            import org.springframework.web.socket.*;
            import org.springframework.web.socket.handler.TextWebSocketHandler;
            public class EchoHandler extends TextWebSocketHandler {
                @Override protected void handleTextMessage(WebSocketSession session, TextMessage message) { }
                protected void handleTextMessage(String text) { }
            }
        """))
    }

    fun testSqsPulsarAndCloudStream() {
        assertEquals(
            listOf("$SQS SQS orders", "$SQS SQS a, b", "$PULSAR Pulsar orders", "$PULSAR Pulsar audit-.*", "$STREAM Stream orders-in"),
            found("shop/Listeners.java", """
                package shop;
                import io.awspring.cloud.sqs.annotation.SqsListener;
                import org.springframework.cloud.stream.annotation.StreamListener;
                import org.springframework.pulsar.annotation.PulsarListener;
                public class Listeners {
                    static final String QUEUE = "orders";
                    @SqsListener(QUEUE) public void one(String m) { }
                    @SqsListener(queueNames = {"a", "b"}) public void two(String m) { }
                    @PulsarListener(topics = "orders") public void three(String m) { }
                    @PulsarListener(topicPattern = "audit-.*") public void four(String m) { }
                    @StreamListener("orders-in") public void five(String m) { }
                }
            """),
        )
    }

    /** A bean that is a function is a consumer only where Spring Cloud Stream is there to feed it. */
    fun testAFunctionBeanWithAndWithoutCloudStream() {
        val code = """
            package shop;
            import java.util.function.*;
            import org.springframework.context.annotation.Bean;
            public class %s {
                @Bean public Consumer<String> orders() { return s -> { }; }
                @Bean public Function<String, String> prices() { return s -> s; }
                @Bean public Supplier<String> clock() { return () -> ""; }
            }
        """
        assertEquals(listOf("$BEAN Bean orders", "$BEAN Bean prices", "$BEAN Bean clock"), found("shop/Without.java", code.replace("%s", "Without")))
        file("org/springframework/cloud/stream/function/StreamBridge.java", "package org.springframework.cloud.stream.function; public class StreamBridge { }")
        assertEquals(listOf("$STREAM Stream orders", "$STREAM Stream prices", "$BEAN Bean clock"), found("shop/With.java", code.replace("%s", "With")))
    }

    fun testQuartz() {
        assertEquals(listOf("$QUARTZ Quartz job Nightly", "$QUARTZ Quartz job Hourly"), found("shop/Nightly.java", """
            package shop;
            import org.quartz.*;
            import org.springframework.scheduling.quartz.QuartzJobBean;
            public class Nightly implements Job {
                public void execute(JobExecutionContext context) { }
                public void execute(JobExecutionContext context, int times) { }
                static class Hourly extends QuartzJobBean { protected void executeInternal(JobExecutionContext context) { } }
                static class Other { public void execute(JobExecutionContext context) { } }
            }
        """))
    }

    fun testBatch() {
        assertEquals(
            listOf("$BATCH Batch job importOrders", "$BATCH Batch job nightly", "$BATCH Batch tasklet Close", "$BATCH Batch reader Read", "$BATCH Batch processor Price", "$BATCH Batch writer Write"),
            found("shop/Jobs.java", """
                package shop;
                import org.springframework.batch.core.*;
                import org.springframework.batch.core.scope.context.ChunkContext;
                import org.springframework.batch.core.step.tasklet.Tasklet;
                import org.springframework.batch.item.*;
                import org.springframework.batch.repeat.RepeatStatus;
                import org.springframework.context.annotation.Bean;
                public class Jobs {
                    @Bean public Job importOrders() { return null; }
                    @Bean("nightly") public Job second() { return null; }
                    static class Close implements Tasklet { public RepeatStatus execute(StepContribution c, ChunkContext x) { return null; } }
                    static class Read implements ItemReader<String> { public String read() { return null; } }
                    static class Price implements ItemProcessor<String, String> { public String process(String s) { return s; } }
                    static class Write implements ItemWriter<String> { public void write(Chunk<? extends String> c) { } public void write(int n, int m) { } }
                }
            """),
        )
    }

    fun testStartUp() {
        assertEquals(
            listOf("Load.run", "Check.run", "Cache.warm", "Cache.afterPropertiesSet", "Ready.afterSingletonsInstantiated", "Server.start", "Config.seed").map { "$STARTUP At start-up $it" },
            found("shop/Load.java", """
                package shop;
                import jakarta.annotation.PostConstruct;
                import org.springframework.beans.factory.*;
                import org.springframework.boot.*;
                import org.springframework.context.SmartLifecycle;
                import org.springframework.context.annotation.Bean;
                public class Load implements CommandLineRunner {
                    public void run(String... args) { }
                    static class Check implements ApplicationRunner { public void run(ApplicationArguments args) { } }
                    static class Cache implements InitializingBean { @PostConstruct void warm() { } public void afterPropertiesSet() { } }
                    static class Ready implements SmartInitializingSingleton { public void afterSingletonsInstantiated() { } }
                    static class Server implements SmartLifecycle { public void start() { } public void stop() { } }
                    static class Config { @Bean CommandLineRunner seed() { return args -> { }; } }
                }
            """),
        )
    }

    /** Spring Boot's own JobLauncherApplicationRunner has both: only the interface's method is what Spring calls. */
    fun testAnOverloadOfWhatTheLibraryCallsIsNone() {
        val runner = file("shop/Runner.java", """
            package shop;
            import org.springframework.boot.*;
            public class Runner implements ApplicationRunner {
                public void run(ApplicationArguments args) { run(new String[0]); }
                public void run(String... names) { }
            }
        """)
        assertEquals(listOf("At start-up Runner.run", null), methods(runner).map { EntryPointDetector.detect(it)?.label })
    }

    fun testListenersByTheirInterface() {
        assertEquals(listOf("$EVENT Event Paid", "$JMS JMS listener (Queue)"), found("shop/OnPaid.java", """
            package shop;
            import org.springframework.context.*;
            public class OnPaid implements ApplicationListener<OnPaid.Paid> {
                static class Paid extends ApplicationEvent { }
                public void onApplicationEvent(Paid event) { }
                static class Queue implements jakarta.jms.MessageListener { public void onMessage(jakarta.jms.Message m) { } }
            }
        """))
    }

    /** Kafka's and JMS's listeners that also get the acknowledgment, the consumer or the session (flowable, phase 7m). */
    fun testListenersThatGetMoreThanTheMessage() {
        assertEquals(listOf("$KAFKA Kafka listener (Adapter)", "$KAFKA Kafka listener (Batch)", "$KAFKA Kafka listener (Many)", "$JMS JMS listener (Session)"), found("shop/Adapters.java", """
            package shop;
            import org.springframework.kafka.listener.*;
            import org.springframework.jms.listener.SessionAwareMessageListener;
            public class Adapters {
                static class Adapter implements AcknowledgingConsumerAwareMessageListener<String, String> {
                    public void onMessage(Object data, Object acknowledgment, Object consumer) { }
                    public void onMessage(Object data) { }
                }
                static class Batch implements BatchAcknowledgingMessageListener<String, String> { public void onMessage(java.util.List<Object> data, Object acknowledgment) { } }
                static class Many implements BatchMessageListener<String, String> { public void onMessage(java.util.List<Object> data) { } }
                static class Session implements SessionAwareMessageListener<Object> { public void onMessage(Object message, Object session) { } }
            }
        """))
    }

    fun testServlets() {
        assertEquals(listOf("$HTTP GET /export", "$HTTP POST (servlet Plain)"), found("shop/Export.java", """
            package shop;
            import jakarta.servlet.annotation.WebServlet;
            import jakarta.servlet.http.*;
            @WebServlet("/export")
            public class Export extends HttpServlet {
                protected void doGet(HttpServletRequest q, HttpServletResponse r) { }
                static class Plain extends HttpServlet { protected void doPost(HttpServletRequest q, HttpServletResponse r) { } }
                static class NoServlet { protected void doPost(HttpServletRequest q, HttpServletResponse r) { } }
            }
        """))
    }

    /** Without the libraries an import has to name the type; a type of the same name from elsewhere, or none, isn't it. */
    fun testTypesThatDoNotResolve() {
        assertEquals(listOf("$BATCH Batch tasklet Known"), found("shop/Unresolved.java", """
            package shop;
            import org.springframework.batch.core.step.tasklet.StoppableTasklet;
            import com.acme.Job;
            public class Unresolved {
                static class Known implements StoppableTasklet { public Object execute(Object c, Object x) { return null; } }
                static class Acme implements Job { public void execute(Object context) { } }
                static class Nobody implements ItemReader { public Object read() { return null; } }
                static class Own implements StoppableTasklet { private Object execute(Object c, Object x) { return null; } public void execute(Object c) { } }
            }
        """))
        assertEquals("a package imported whole", listOf("$BATCH Batch tasklet Star"), found("shop/Star.java", """
            package shop;
            import org.springframework.batch.core.step.tasklet.*;
            public class Star implements SystemTasklet, StoppableTasklet { public Object execute(Object c, Object x) { return null; } }
        """))
    }

    fun testATypeOfTheProjectWithTheSameName() {
        file("shop/Tasklet.java", "package shop; public interface Tasklet { Object execute(Object a, Object b); }")
        assertEquals(emptyList<String>(), found("shop/Mine.java", "package shop; public class Mine implements Tasklet { public Object execute(Object a, Object b) { return null; } }"))
    }

    fun testBelowABaseClassOfTheProject() {
        file("shop/BaseJob.java", "package shop; public abstract class BaseJob implements org.quartz.Job { }")
        assertEquals(listOf("$QUARTZ Quartz job Real"), found("shop/Real.java",
            "package shop; public class Real extends BaseJob { public void execute(org.quartz.JobExecutionContext c) { } }"))
    }

    fun testStaticPrivateAndAbstractMethodsAreNone() {
        assertEquals(emptyList<String>(), found("shop/Odd.java", """
            package shop;
            import org.quartz.*;
            public abstract class Odd implements Job {
                public abstract void execute(JobExecutionContext context);
                static abstract class A implements Job { static void execute(Object o) { } }
                static abstract class B implements Job { private void execute(Object o) { } }
            }
        """))
    }

    fun testNoneInTestCode() {
        assertEquals(emptyList<String>(), found("src/test/java/shop/Fake.java",
            "package shop; public class Fake implements org.quartz.Job { public void execute(org.quartz.JobExecutionContext c) { } }"))
    }

    // ---- in the flows ----

    private fun walk(cls: String, method: String): List<String> {
        val target = myFixture.findClass(cls).findMethodsByName(method, false).single()
        return CallGraphBuilder(project).callersUp(target).entryPaths.map { path -> path.entryPoint.label + ": " + path.methods.joinToString(" → ") { it.display } }
    }

    /** A new kind counts in Flows; and a request that calls the same method isn't lost behind it. */
    fun testAStartUpMethodThatARequestCallsTooHasBothFlows() {
        file("shop/Prices.java", """
            package shop;
            import jakarta.annotation.PostConstruct;
            public class Prices {
                @PostConstruct public void reload() { read(); }
                void read() { }
            }
        """)
        assertEquals(listOf("At start-up Prices.reload: Prices.reload → Prices.read"), walk("shop.Prices", "read"))
        file("shop/PriceController.java", """
            package shop;
            import org.springframework.web.bind.annotation.*;
            @RestController
            public class PriceController {
                Prices prices;
                @PostMapping("/prices/reload") public void reload() { prices.reload(); }
            }
        """)
        assertEquals(
            listOf("At start-up Prices.reload: Prices.reload → Prices.read", "POST /prices/reload: PriceController.reload → Prices.reload → Prices.read"),
            walk("shop.Prices", "read"),
        )
        val start = CallGraphBuilder(project).callersUp(myFixture.findClass("shop.PriceController").findMethodsByName("reload", false).single())
        assertEquals("a request's method still ends the way", 1, start.entryPaths.size)
    }

    /** Nothing calls it: it is an entry point, not "may be called dynamically". */
    fun testAnEntryPointNothingCallsIsNoOpenEnd() {
        file("shop/Nightly.java", "package shop; public class Nightly implements org.quartz.Job { public void execute(org.quartz.JobExecutionContext c) { work(); } void work() { } }")
        val walk = CallGraphBuilder(project).callersUp(myFixture.findClass("shop.Nightly").findMethodsByName("work", false).single())
        assertEquals(listOf("Quartz job Nightly"), walk.entryPaths.map { it.entryPoint.label })
        assertEquals(emptyList<MethodNode>(), walk.dynamicTops)
    }

    /** The same for a start-up method, whose callers are looked for too (phase 7l). */
    fun testAStartUpMethodNothingCallsIsNoOpenEnd() {
        file("shop/Prices.java", "package shop; public class Prices { @jakarta.annotation.PostConstruct public void reload() { read(); } void read() { } }")
        val walk = CallGraphBuilder(project).callersUp(myFixture.findClass("shop.Prices").findMethodsByName("read", false).single())
        assertEquals(listOf("At start-up Prices.reload"), walk.entryPaths.map { it.entryPoint.label })
        assertEquals(emptyList<MethodNode>(), walk.dynamicTops)
    }
}
