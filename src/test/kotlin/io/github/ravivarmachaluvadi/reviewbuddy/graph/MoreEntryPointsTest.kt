package io.github.ravivarmachaluvadi.reviewbuddy.graph

import com.intellij.psi.PsiJavaFile
import com.intellij.psi.PsiMethod
import com.intellij.testFramework.fixtures.LightJavaCodeInsightFixtureTestCase
import io.github.ravivarmachaluvadi.reviewbuddy.graph.EntryPointKind.*
import io.github.ravivarmachaluvadi.reviewbuddy.psi.JavaMembers

/** Phase 8b: a team's own annotations on listeners and jobs, and the kinds that were missing. */
class MoreEntryPointsTest : LightJavaCodeInsightFixtureTestCase() {

    override fun getProjectDescriptor() = SpringStubs.projectDescriptor

    private fun add(code: String, folder: String = "shop"): PsiJavaFile {
        val name = Regex("(?:class|interface|enum) (\\w+)").find(code)!!.groupValues[1]
        return myFixture.addFileToProject("$folder/$name.java", "package shop;\n" + code.trimIndent()) as PsiJavaFile
    }

    /** "KIND label" of each entry point in [code], in the order written. */
    private fun found(code: String): List<String> =
        JavaMembers.classes(add(code)).flatMap(JavaMembers::methods).mapNotNull(EntryPointDetector::detect).map { "${it.kind} ${it.label}" }

    private fun check(code: String, vararg expected: String) = assertEquals(expected.toList(), found(code))

    private fun method(name: String): PsiMethod = myFixture.findClass("shop." + name.substringBefore('.')).findMethodsByName(name.substringAfter('.'), false).single()

    // ---- a team's own annotation ----

    fun testATeamsAnnotationThatCarriesAListener() {
        add("import org.springframework.kafka.annotation.*; @KafkaListener(topics = \"orders\") public @interface OnOrders { }")
        add("import org.springframework.jms.annotation.*; @JmsListener(destination = \"bills\") public @interface OnBills { }")
        add("import org.springframework.amqp.rabbit.annotation.*; @RabbitListener(queues = {\"a\", \"b\"}) public @interface OnQueue { }")
        add("import org.springframework.amqp.rabbit.annotation.*; @RabbitListeners({@RabbitListener(queues = \"c\"), @RabbitListener(bindings = @QueueBinding(value = @Queue(\"d\"), exchange = @Exchange(\"e\")))}) public @interface OnBoth { }")
        add("import org.springframework.scheduling.annotation.*; @Scheduled(cron = \"0 0 * * * *\") public @interface Hourly { }")
        add("@io.awspring.cloud.sqs.annotation.SqsListener(\"sqs\") public @interface OnSqs { }")
        add("import org.springframework.graphql.data.method.annotation.*; @QueryMapping public @interface Ask { }")
        add("import org.springframework.web.bind.annotation.*; @ExceptionHandler(IllegalStateException.class) public @interface Broken { }")
        add("import org.springframework.context.annotation.*; @Bean public @interface Made { }")
        check(
            """
            public class Uses {
                @OnOrders public void a(String s) { }
                @OnBills public void b(String s) { }
                @OnQueue public void c(String s) { }
                @OnBoth public void d(String s) { }
                @Hourly public void e() { }
                @OnSqs public void f(String s) { }
                @Ask public String books() { return ""; }
                @Broken public String h() { return ""; }
                @Made public String clock() { return ""; }
                @Deprecated public void none() { }
            }
            """,
            "$KAFKA Kafka orders", "$JMS JMS bills", "$RABBITMQ RabbitMQ a, b", "$RABBITMQ RabbitMQ c, d", "$SCHEDULED Scheduled cron 0 0 * * * *", "$SQS SQS sqs",
            "$GRAPHQL GraphQL query books", "$EXCEPTION_HANDLER Exception handler IllegalStateException", "$BEAN Bean clock",
        )
    }

    /** The rate as a text, for a setting's name in it. */
    fun testARateWrittenAsAText() {
        add("import org.springframework.scheduling.annotation.*; @Scheduled(fixedDelayString = \"\${shop.delay}\") public @interface Often { }")
        check(
            """
            import java.util.concurrent.TimeUnit;
            import org.springframework.scheduling.annotation.Scheduled;
            public class Uses {
                @Often public void a() { }
                @Scheduled(fixedRateString = "PT5S") public void b() { }
                @Scheduled(fixedDelay = 1, timeUnit = TimeUnit.MINUTES) public void c() { }
                @Scheduled(fixedRateString = "${'$'}{shop.rate}", timeUnit = TimeUnit.SECONDS) public void d() { }
                @Scheduled(fixedRateString = "2000") public void e() { }
                @Scheduled(fixedDelay = 5 * 1000L) public void f() { }
            }
            """,
            "$SCHEDULED Scheduled \${shop.delay} after each run", "$SCHEDULED Scheduled every PT5S", "$SCHEDULED Scheduled 1 min after each run", "$SCHEDULED Scheduled every \${shop.rate} s",
            "$SCHEDULED Scheduled every 2000 ms", "$SCHEDULED Scheduled 5000 ms after each run",
        )
    }

    /** One on another, and two that carry each other. */
    fun testOneOnAnotherAndInACircle() {
        add("import org.springframework.kafka.annotation.*; @KafkaListener(topics = \"orders\") public @interface Inner { }")
        add("@Inner public @interface Outer { }")
        add("@Round public @interface Circle { }")
        add("@Circle public @interface Round { }")
        check("public class Uses { @Outer public void a(String s) { } @Round public void b(String s) { } }", "$KAFKA Kafka orders")
    }

    /** Spring hands a value on only where `@AliasFor` says so. */
    fun testAValueIsHandedOnWithAnAlias() {
        add("""
            import org.springframework.core.annotation.AliasFor;
            import org.springframework.kafka.annotation.*;
            @KafkaListener(topics = "standard") public @interface Topic { @AliasFor(annotation = KafkaListener.class, attribute = "topics") String[] name() default "other"; }
        """)
        add("import org.springframework.kafka.annotation.*; @KafkaListener(topics = \"standard\") public @interface Plain { String[] topics() default {}; }")
        check(
            "public class Uses { @Topic(name = {\"a\", \"b\"}) public void a(String s) { } @Topic public void b(String s) { } @Plain(topics = \"mine\") public void c(String s) { } }",
            "$KAFKA Kafka a, b", "$KAFKA Kafka other", "$KAFKA Kafka standard",
        )
    }

    /** The name is the queue's, not the tool's; and `value` stands for `name` in the same annotation, which stands for the tool's. */
    fun testAnAliasForAnotherAnnotation() {
        add("public @interface Queue { String name() default \"\"; }")
        add("""
            import org.springframework.core.annotation.AliasFor;
            import org.springframework.ai.tool.annotation.Tool;
            @Queue @Tool(name = "stop") public @interface Both { @AliasFor(annotation = Queue.class, attribute = "name") String queue() default ""; }
        """)
        add("""
            import org.springframework.core.annotation.AliasFor;
            import org.springframework.ai.tool.annotation.Tool;
            @Tool public @interface Short { @AliasFor("name") String value() default ""; @AliasFor(annotation = Tool.class, attribute = "name") String name() default ""; }
        """)
        check("public class Uses { @Both(queue = \"q\") public void a() { } @Short(\"b1\") public void b() { } @Short(name = \"c1\") public void c() { } }",
            "$AI_TOOL AI tool stop", "$AI_TOOL AI tool b1", "$AI_TOOL AI tool c1")
    }

    fun testAClassWithATeamsAnnotationAndItsHandlers() {
        add("import org.springframework.kafka.annotation.*; @KafkaListener(topics = \"orders\") public @interface OnOrders { }")
        add("import org.springframework.kafka.annotation.*; @KafkaHandler public @interface Takes { }")
        check("@OnOrders public class Uses { @Takes public void a(String s) { } @org.springframework.kafka.annotation.KafkaHandler public void b(Long l) { } }", "$KAFKA Kafka orders", "$KAFKA Kafka orders")
        // Spring's `@KafkaHandler` carries `@MessageMapping`, which is no message over a WebSocket
        check("public class Alone { @org.springframework.kafka.annotation.KafkaHandler public void a(String s) { } @Takes public void b(String s) { } }")
    }

    fun testATeamsAnnotationForMessages() {
        add("import org.springframework.messaging.handler.annotation.*; @MessageMapping(\"/chat\") public @interface Chat { }")
        check("import org.springframework.messaging.handler.annotation.*; @Chat public class Uses { @MessageMapping(\"/send\") public void send(String s) { } @Chat public void all(String s) { } }",
            "$WEBSOCKET Message /chat/send", "$WEBSOCKET Message /chat/chat")
    }

    // ---- tools an AI calls ----

    fun testAiTools() {
        check(
            """
            import org.springframework.ai.tool.annotation.Tool;
            import org.springframework.ai.mcp.annotation.*;
            public class Uses {
                @Tool(name = "add_monitor", description = "x") public String add(String s) { return s; }
                @Tool(description = "x") public String list() { return ""; }
                @dev.langchain4j.agent.tool.Tool("Adds two numbers") public int sum(int a, int b) { return 0; }
                @McpTool(name = "find") public String a() { return ""; }
                @McpResource(uri = "x://y") public String b() { return ""; }
                @McpPrompt(name = "greet") public String c() { return ""; }
            }
            """,
            "$AI_TOOL AI tool add_monitor", "$AI_TOOL AI tool list", "$AI_TOOL AI tool sum", "$AI_TOOL AI tool find", "$AI_TOOL AI resource b", "$AI_TOOL AI prompt greet",
        )
    }

    /** nacos has a `@McpTool` of its own, shenyu a `@Tool`; and a library that isn't there says nothing unless an import does. */
    fun testAnotherOnesTool() {
        add("public @interface Tool { }")
        add("public @interface Around { }")
        check("public class Uses { @Tool public void a() { } @Around public void b() { } @McpTool public void c() { } @Before public void d() { } @Subscribe public void e(String s) { } }")
        check("import org.springaicommunity.mcp.annotation.McpTool; public class Import { @McpTool public void a() { } }", "$AI_TOOL AI tool a")
        check("import org.springaicommunity.mcp.annotation.*; public class Star { @McpTool public void a() { } }", "$AI_TOOL AI tool a")
        check("import org.junit.Before; public class Junit { @Before public void a() { } }")
    }

    fun testATeamsAnnotationThatCarriesATool() {
        add("""
            import org.springframework.core.annotation.AliasFor;
            import org.springframework.ai.tool.annotation.*;
            @Tool public @interface ForAgents { @AliasFor(annotation = Tool.class, attribute = "name") String value() default ""; }
        """)
        check("public class Uses { @ForAgents(\"stop\") public void a() { } @ForAgents public void b() { } }", "$AI_TOOL AI tool stop", "$AI_TOOL AI tool b")
    }

    // ---- the actuator ----

    fun testActuatorOperations() {
        check(
            """
            import org.springframework.boot.actuate.endpoint.annotation.*;
            @Endpoint(id = "cache")
            public class Cache {
                @ReadOperation public String all() { return ""; }
                @ReadOperation public String one(@Selector String name, String filter) { return ""; }
                @WriteOperation public void set(@Selector String name, @Selector(match = Selector.Match.ALL_REMAINING) String[] rest) { }
                @DeleteOperation public void clear() { }
                public void other() { }
            }
            """,
            "$HTTP GET /actuator/cache", "$HTTP GET /actuator/cache/{name}", "$HTTP POST /actuator/cache/{name}/{*rest}", "$HTTP DELETE /actuator/cache",
        )
        val web = "import org.springframework.boot.actuate.endpoint.annotation.*; import org.springframework.boot.actuate.endpoint.web.annotation.*; import org.springframework.boot.actuate.endpoint.jmx.annotation.*;"
        check("$web @WebEndpoint(id = \"restart\") public class Restart { @WriteOperation public void restart() { } }", "$HTTP POST /actuator/restart")
        check("$web @EndpointWebExtension(endpoint = Cache.class) public class More { @DeleteOperation public void clear() { } }", "$HTTP DELETE /actuator/cache")
        check("$web @JmxEndpoint(id = \"x\") public class Jmx { @ReadOperation public String a() { return \"\"; } }")
    }

    fun testActuatorOperationsOfAParentClass() {
        add("import org.springframework.boot.actuate.endpoint.annotation.*; public abstract class Base { @ReadOperation public String all() { return \"\"; } }")
        add("import org.springframework.boot.actuate.endpoint.annotation.*; @Endpoint(id = \"users\") public class Users extends Base { }")
        add("import org.springframework.boot.actuate.endpoint.annotation.*; @Endpoint(id = \"roles\") public class Roles extends Base { }")
        assertEquals("GET /actuator/roles, /actuator/users", EntryPointDetector.detect(method("Base.all"))?.label)
    }

    // ---- jobs and messages ----

    fun testXxlJobs() {
        check(
            """
            import com.xxl.job.core.handler.annotation.XxlJob;
            public class Jobs {
                @XxlJob(value = "clean-up", init = "open", destroy = "close") public void clean() { }
                public void open() { }
                public void close() { }
                public void open(int n) { }
                public void other() { }
            }
            """,
            "$SCHEDULED XXL-Job clean-up", "$SCHEDULED XXL-Job clean-up, init", "$SCHEDULED XXL-Job clean-up, destroy",
        )
        check("public class Old extends com.xxl.job.core.handler.IJobHandler { public void execute() { } public void run() { } }", "$SCHEDULED XXL-Job Old")
        check("import com.xxl.job.core.handler.IJobHandler2; public class NotThere extends com.xxl.job.core.handler2.IJobHandler { public Object execute(String s) { return null; } }")
    }

    fun testRocketMq() {
        val names = "import org.apache.rocketmq.spring.annotation.*; import org.apache.rocketmq.spring.core.*;"
        check("$names @RocketMQMessageListener(topic = \"orders\", consumerGroup = \"g\") public class Orders implements RocketMQListener<String> { public void onMessage(String s) { } public void onMessage(Long l) { } void help() { } }", "$ROCKETMQ RocketMQ orders")
        check("$names @RocketMQMessageListener(topic = \"\${shop.topic}\", consumerGroup = \"g\") public class Answers implements RocketMQReplyListener<String, String> { public String onMessage(String s) { return s; } }", "$ROCKETMQ RocketMQ \${shop.topic}")
        check("@org.apache.rocketmq.client.annotation.RocketMQMessageListener(topic = \"five\") public class Five implements org.apache.rocketmq.client.core.RocketMQListener { public String consume(String s) { return s; } }", "$ROCKETMQ RocketMQ five")
        check("$names public class ByHand implements RocketMQListener<String> { public void onMessage(String s) { } }", "$ROCKETMQ RocketMQ listener (ByHand)")
    }

    /** The code is in the parent class, the topic on the class below it. */
    fun testRocketMqBelowAClassOfTheProject() {
        add("public abstract class BaseListener<T> implements org.apache.rocketmq.spring.core.RocketMQListener<T> { public void onMessage(T t) { handle(t); } abstract void handle(T t); }")
        add("@org.apache.rocketmq.spring.annotation.RocketMQMessageListener(topic = \"paid\", consumerGroup = \"g\") public class Paid extends BaseListener<String> { void handle(String s) { } }")
        assertEquals("RocketMQ paid", EntryPointDetector.detect(method("BaseListener.onMessage"))?.label)
        assertEquals(listOf("RocketMQ paid: BaseListener.onMessage → Paid.handle"), walk("Paid.handle"))
    }

    fun testGuavasEventBus() {
        check("import com.google.common.eventbus.Subscribe; public class Hears { @Subscribe public void on(Integer number) { } public void other(Integer number) { } }", "$EVENT Event Integer")
        check("import org.greenrobot.eventbus.Subscribe; public class Phone { @Subscribe public void on(Integer number) { } }")
    }

    // ---- aspects ----

    fun testAspects() {
        add("public @interface AutoLog { }", "org/shop/log")
        check(
            """
            import org.aspectj.lang.annotation.*;
            @Aspect
            public class Around1 {
                public void logged(String other) { }
                @Pointcut("@annotation(org.shop.log.AutoLog)") public void logged() { }
                @Pointcut("logged()") public void again() { }
                @Pointcut("execution(public * org.springframework.data.repository.Repository+.*(..))") public void anyRepository() { }
                @Around("logged()") public Object a() { return null; }
                @Before("again()") public void b() { }
                @After("@annotation(log)") public void c(AutoLog log) { }
                @After("@within(log) || @annotation( log )") public void c2(AutoLog log) { }
                @AfterReturning(value = "logged()", returning = "x") public void d(Object x) { }
                @AfterThrowing(pointcut = "anyRepository()", throwing = "x") public void e(Exception x) { }
                @Around("bean(orders) && args(x)") public Object f(Object x) { return null; }
                @Around("Others.all()") public Object g() { return null; }
                @Around("within(com.shop..*)   ||\n execution(* com.shop.a.very.long.name.of.packages..*.*Service.save*(java.lang.String, ..))") public Object h() { return null; }
                public void none() { }
            }
            """,
            "$ASPECT Around @AutoLog", "$ASPECT Before @AutoLog", "$ASPECT After @AutoLog", "$ASPECT After @within(AutoLog) || @AutoLog", "$ASPECT After returning from @AutoLog",
            "$ASPECT After a failure in execution(public * Repository+.*(..))", "$ASPECT Around bean(orders) && args(x)", "$ASPECT Around Others.all()",
            "$ASPECT Around within(com.shop..*) || execution(* com.shop.a.very.long.name.of.packag…",
        )
    }

    // ---- in the flows, the list and the links ----

    private fun walk(name: String): List<String> =
        CallGraphBuilder(project).callersUp(method(name)).entryPaths.map { path -> path.entryPoint.label + ": " + path.methods.joinToString(" → ") { it.display } }

    /** The project's own code may call a tool as well: neither way may hide the other. */
    fun testAToolThatARequestCallsTooHasBothFlows() {
        add("public class Tools { @org.springframework.ai.tool.annotation.Tool(name = \"add\") public String add(String s) { return save(s); } String save(String s) { return s; } }")
        add("import org.springframework.web.bind.annotation.*; @RestController public class Api { Tools tools; @PostMapping(\"/add\") public void add() { tools.add(\"x\"); } }")
        assertEquals(listOf("AI tool add: Tools.add → Tools.save", "POST /add: Api.add → Tools.add → Tools.save"), walk("Tools.save"))
    }

    /** What the project's own annotation means only the code that looks for it knows: it is named, and no more. */
    fun testADeadEndNamesTheProjectsOwnAnnotation() {
        add("public @interface OnMessage2 { String topic(); }")
        add("public @interface Checked { }")
        add("public interface Remote { @Checked void remote(); }")
        add("public class Vm implements Remote { @OnMessage2(topic = \"vm\") @Deprecated public void state(String s) { work(); } void work() { } public void remote() { } public void plain() { } }")
        fun why(name: String) = NoEntryPoint.why(listOf(CallGraphBuilder(project).callersUp(method(name))), 8)
        assertEquals("may be called dynamically (nothing in the code calls Vm.state); Vm.state has @OnMessage2, the project's own", why("Vm.work"))
        assertEquals("may be called dynamically (nothing in the code calls Vm.remote); Vm.remote has @Checked, the project's own", why("Vm.remote"))
        assertEquals("may be called dynamically (nothing in the code calls Vm.plain)", why("Vm.plain"))
        val ways = WayFinder(project).find(method("Vm.work")).toString()
        assertTrue(ways, "Vm.state has @OnMessage2, the project's own" in ways)
    }

    /** By the index of annotations: each file is found by its own annotation alone. */
    fun testTheListOfTheWholeProjectHasThem() {
        add("import org.springframework.kafka.annotation.*; @KafkaListener(topics = \"orders\") public @interface OnOrders { }")
        add("import org.springframework.context.annotation.*; @Bean public @interface Made { }")
        add("public class A { @OnOrders public void a(String s) { } }")
        add("public class A2 { @com.acme.messaging.CompanyListener(\"company\") public void a(String s) { } }")
        add("public class B { @Made public String b() { return \"\"; } }")
        add("public class C { @org.springframework.ai.tool.annotation.Tool public String c() { return \"\"; } }")
        add("@org.springframework.boot.actuate.endpoint.annotation.Endpoint(id = \"d\") public class D { @org.springframework.boot.actuate.endpoint.annotation.WriteOperation public void d() { } }")
        add("public class E { @com.xxl.job.core.handler.annotation.XxlJob(\"e\") public void e() { } }")
        add("public class F implements org.apache.rocketmq.spring.core.RocketMQListener<String> { public void onMessage(String s) { } }")
        add("public class G { @com.google.common.eventbus.Subscribe public void g(String s) { } }")
        add("public class H { @org.aspectj.lang.annotation.Before(\"bean(x)\") public void h() { } }")
        add("public class I extends com.xxl.job.core.handler.IJobHandler { public void execute() { } }")
        assertEquals(
            listOf("AI tool c", "Bean b", "Before bean(x)", "Event String", "Kafka company", "Kafka orders", "POST /actuator/d", "RocketMQ listener (F)", "XXL-Job I", "XXL-Job e"),
            ProjectEntryPoints(project).find().found.map { it.entryPoint.label }.sorted(),
        )
    }

    /** From who sends to who listens, by what the team's annotation carries or is told. */
    fun testMessagesReachAListenerWithATeamsAnnotation() {
        add("""
            import org.springframework.core.annotation.AliasFor;
            import org.springframework.kafka.annotation.*;
            @KafkaListener public @interface Topic { @AliasFor(annotation = KafkaListener.class, attribute = "topics") String[] value(); }
        """)
        add("import org.springframework.amqp.rabbit.annotation.*; @RabbitListener(queues = \"bills\") public @interface OnBills { }")
        add("import org.springframework.kafka.annotation.*; @KafkaHandler public @interface Takes { }")
        add("@Topic(\"many\") public class Many { @Takes public void many(String s) { } }")
        add("public class Company { @com.acme.messaging.CompanyListener(\"company\") public void company(String s) { } }")
        add("public class Hears { @Topic(\"orders\") public void orders(String s) { } @Topic(\"others\") public void others(String s) { } @OnBills public void bills(String s) { } }")
        add("""
            public class Out {
                org.springframework.kafka.core.KafkaTemplate<String, String> kafka;
                org.springframework.amqp.rabbit.core.RabbitTemplate rabbit;
                public void out() { kafka.send("orders", "x"); kafka.send("company", "x"); kafka.send("many", "x"); rabbit.convertAndSend("bills", "x"); }
            }
        """)
        assertEquals(listOf("Kafka orders → Hears.orders", "Kafka company → Company.company", "Kafka many → Many.many", "RabbitMQ bills → Hears.bills"), MessageLinks(project).sends(method("Out.out")).map { sent -> sent.message.text + " → " + sent.listeners.joinToString { CallTargets.node(it).display } })
    }
}
