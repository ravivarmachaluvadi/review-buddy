package io.github.ravivarmachaluvadi.reviewbuddy.graph

import com.intellij.pom.java.LanguageLevel
import com.intellij.psi.PsiJavaFile
import com.intellij.testFramework.IdeaTestUtil
import com.intellij.testFramework.fixtures.LightJavaCodeInsightFixtureTestCase
import io.github.ravivarmachaluvadi.reviewbuddy.psi.JavaMembers

/**
 * Each entry-point kind is checked on a method that matches and on one that doesn't. The Spring annotations come from
 * a library ([SpringStubs]), as in a real project; some tests deliberately use names that don't resolve.
 */
class EntryPointDetectorTest : LightJavaCodeInsightFixtureTestCase() {

    override fun getProjectDescriptor() = SpringStubs.projectDescriptor

    /** Adds [code] at [path] (relative to the source root) and returns the label of each named method: null if none. */
    private fun labels(path: String, code: String, vararg methods: String): List<String?> {
        val file = myFixture.addFileToProject(path, code.trimIndent()) as PsiJavaFile
        val all = JavaMembers.classes(file).flatMap(JavaMembers::methods)
        return methods.map { name -> EntryPointDetector.detect(all.single { it.name == name })?.label }
    }

    fun testHttpMappingJoinsTheClassPath() {
        val code = """
            package shop;
            import org.springframework.web.bind.annotation.*;

            @RestController
            @RequestMapping("/api")
            public class OrderController {
                @PostMapping("/orders") public void create() {}
                @GetMapping public void list() {}
                @DeleteMapping("orders/{id}") public void delete() {}
                public void helper() {}
            }
        """
        assertEquals(listOf("POST /api/orders", "GET /api", "DELETE /api/orders/{id}", null), labels("shop/OrderController.java", code, "create", "list", "delete", "helper"))
    }

    fun testRequestMappingWithAndWithoutAMethod() {
        val code = """
            package shop;
            import org.springframework.web.bind.annotation.*;

            @RestController
            public class OrderController {
                @RequestMapping(path = "/orders", method = RequestMethod.PUT) public void replace() {}
                @RequestMapping(value = "/orders/search", method = {RequestMethod.GET, RequestMethod.POST}) public void search() {}
                @RequestMapping("/ping") public void ping() {}
            }
        """
        assertEquals(listOf("PUT /orders", "GET, POST /orders/search", "ANY /ping"), labels("shop/OrderController.java", code, "replace", "search", "ping"))
    }

    fun testPathsFromConstantsAndSeveralPaths() {
        val code = """
            package shop;
            import org.springframework.web.bind.annotation.*;

            @RestController
            public class OrderController {
                static final String ORDERS = "/orders";
                @GetMapping(ORDERS + "/{id}") public void get() {}
                @GetMapping({"/a", "/b"}) public void both() {}
            }
        """
        assertEquals(listOf("GET /orders/{id}", "GET /a, /b"), labels("shop/OrderController.java", code, "get", "both"))
    }

    fun testAnAnnotationThatDoesNotResolveMatchesBySimpleName() {
        // No import, no such class in the project: as in a folder opened without its build, where nothing resolves
        val unresolved = """
            package shop;
            public class OrderController {
                @PostMapping("/orders") public void create() {}
            }
        """
        assertEquals(listOf("POST /orders"), labels("shop/OrderController.java", unresolved, "create"))

        // Imported from some other package that doesn't resolve either: the import says it's not Spring's
        val otherImport = """
            package shop;
            import com.acme.web.PostMapping;
            public class OtherController {
                @PostMapping("/orders") public void create() {}
            }
        """
        assertEquals(listOf(null), labels("shop/OtherController.java", otherImport, "create"))
    }

    /** The library isn't there, and its interface stands on a parent class in another file, which IntelliJ hasn't opened (phase 7q). */
    fun testALibrarysInterfaceOnAParentThatIsNotOpen() {
        for ((name, import) in listOf("Named" to "import org.springframework.kafka.listener.MessageListener;", "Whole" to "import org.springframework.kafka.listener.*;")) {
            myFixture.addFileToProject("shop/$name.java", "package shop;\n$import\npublic abstract class $name implements MessageListener<String, String> { }")
            val code = "package shop;\npublic class ${name}Orders extends $name {\n    public void onMessage(Object message) { }\n}"
            assertEquals(listOf("Kafka listener (${name}Orders)"), labels("shop/${name}Orders.java", code, "onMessage"))
        }
    }

    fun testASameNamedAnnotationFromAnotherPackageIsNotAnEntryPoint() {
        myFixture.addFileToProject("com/acme/Scheduled.java", "package com.acme; public @interface Scheduled { String cron() default \"\"; }")
        myFixture.addFileToProject("com/acme/PostMapping.java", "package com.acme; public @interface PostMapping { String[] value() default {}; }")
        val code = """
            package shop;
            import com.acme.PostMapping;
            import com.acme.Scheduled;
            public class Jobs {
                @Scheduled(cron = "0 0 * * * *") public void nightly() {}
                @PostMapping("/orders") public void create() {}
            }
        """
        assertEquals(listOf(null, null), labels("shop/Jobs.java", code, "nightly", "create"))
    }

    fun testKafkaListener() {
        val code = """
            package shop;
            import org.springframework.kafka.annotation.KafkaListener;
            public class OrderListener {
                @KafkaListener(topics = "orders") public void onOrder(String message) {}
                @KafkaListener(topics = {"refunds", "returns"}, id = "money") public void onMoney(String message) {}
                @KafkaListener(topicPattern = "audit-.*") public void onAudit(String message) {}
                public void onSomethingElse(String message) {}
            }
        """
        assertEquals(
            listOf("Kafka orders", "Kafka refunds, returns", "Kafka audit-.*", null),
            labels("shop/OrderListener.java", code, "onOrder", "onMoney", "onAudit", "onSomethingElse"),
        )
    }

    fun testKafkaHandlerTakesTheTopicsFromItsClass() {
        val code = """
            package shop;
            import org.springframework.kafka.annotation.KafkaHandler;
            import org.springframework.kafka.annotation.KafkaListener;
            @KafkaListener(topics = "payments")
            public class PaymentListener {
                @KafkaHandler public void onPaid(String message) {}
                public void format(String message) {}
            }
        """
        assertEquals(listOf("Kafka payments", null), labels("shop/PaymentListener.java", code, "onPaid", "format"))
    }

    fun testJmsListener() {
        val code = """
            package shop;
            import org.springframework.jms.annotation.JmsListener;
            public class OrderQueue {
                @JmsListener(destination = "orders.queue") public void receive(String message) {}
                public void send(String message) {}
            }
        """
        assertEquals(listOf("JMS orders.queue", null), labels("shop/OrderQueue.java", code, "receive", "send"))
    }

    fun testScheduled() {
        val code = """
            package shop;
            import org.springframework.scheduling.annotation.Scheduled;
            public class Jobs {
                @Scheduled(cron = "0 0 * * * *") public void hourly() {}
                @Scheduled(fixedRate = 5000) public void poll() {}
                @Scheduled(fixedDelay = 100) public void drain() {}
                @Scheduled(fixedRateString = "${'$'}{poll.rate}") public void configured() {}
                public void manual() {}
            }
        """
        assertEquals(
            listOf("Scheduled cron 0 0 * * * *", "Scheduled every 5000 ms", "Scheduled 100 ms after each run", "Scheduled every \${poll.rate}", null),
            labels("shop/Jobs.java", code, "hourly", "poll", "drain", "configured", "manual"),
        )
    }

    /** Milliseconds only when nothing else is said: `timeUnit` is another one, and a text can bring its own ("PT5S", "1h") or stand for one that isn't known. */
    fun testTheUnitOfAScheduledTime() {
        val code = """
            package shop;
            import java.util.concurrent.TimeUnit;
            import static java.util.concurrent.TimeUnit.MINUTES;
            import org.springframework.scheduling.annotation.Scheduled;
            import org.other.Times;
            public class Jobs {
                static final long STEP = 2;
                @Scheduled(fixedDelay = 1, initialDelay = 5, timeUnit = TimeUnit.SECONDS) public void seconds() {}
                @Scheduled(fixedRate = STEP * 3, timeUnit = MINUTES) public void minutes() {}
                @Scheduled(fixedRate = 1, timeUnit = java.util.concurrent.TimeUnit.HOURS) public void hours() {}
                @Scheduled(fixedRate = 7, timeUnit = TimeUnit.MILLISECONDS) public void milliseconds() {}
                @Scheduled(fixedRate = Times.OFTEN) public void unread() {}
                @Scheduled(fixedRateString = "2000") public void number() {}
                @Scheduled(fixedRateString = "30", timeUnit = TimeUnit.SECONDS) public void numberInSeconds() {}
                @Scheduled(fixedRateString = "PT5S") public void iso() {}
                @Scheduled(fixedDelayString = "10m", timeUnit = TimeUnit.SECONDS) public void ownUnit() {}
                @Scheduled(fixedDelayString = "${'$'}{poll.delay:1h}") public void setting() {}
                @Scheduled(fixedDelayString = "${'$'}{poll.delay}", timeUnit = TimeUnit.DAYS) public void settingInDays() {}
                @Scheduled(cron = "0 0 * * * *", timeUnit = TimeUnit.DAYS) public void cron() {}
            }
        """
        assertEquals(
            listOf(
                "Scheduled 1 s after each run", "Scheduled every 6 min", "Scheduled every 1 h", "Scheduled every 7 ms", "Scheduled every Times.OFTEN ms", "Scheduled every 2000 ms", "Scheduled every 30 s",
                "Scheduled every PT5S", "Scheduled 10m after each run", "Scheduled \${poll.delay:1h} after each run", "Scheduled \${poll.delay} days after each run", "Scheduled cron 0 0 * * * *",
            ),
            labels("shop/Jobs.java", code, "seconds", "minutes", "hours", "milliseconds", "unread", "number", "numberInSeconds", "iso", "ownUnit", "setting", "settingInDays", "cron"),
        )
    }

    fun testEventListener() {
        myFixture.addFileToProject("shop/OrderPlaced.java", "package shop; public record OrderPlaced(long id) {}")
        val code = """
            package shop;
            import org.springframework.context.event.EventListener;
            import org.springframework.transaction.event.TransactionalEventListener;
            public class OrderEvents {
                @EventListener public void onPlaced(OrderPlaced event) {}
                @EventListener(OrderPlaced.class) public void afterPlaced() {}
                @TransactionalEventListener public void onCommitted(OrderPlaced event) {}
                public void publish(OrderPlaced event) {}
            }
        """
        assertEquals(
            listOf("Event OrderPlaced", "Event OrderPlaced", "Event OrderPlaced", null),
            labels("shop/OrderEvents.java", code, "onPlaced", "afterPlaced", "onCommitted", "publish"),
        )
    }

    fun testMainMethod() {
        val app = """
            package shop;
            public class ShopApplication {
                public static void main(String[] args) {}
            }
        """
        val varargs = """
            package shop;
            public class Tool {
                public static void main(String... args) {}
            }
        """
        val notMain = """
            package shop;
            public class NotMain {
                public static void main(String arg) {}
                static void main(String[] args, int extra) {}
            }
        """
        assertEquals(listOf("main ShopApplication"), labels("shop/ShopApplication.java", app, "main"))
        assertEquals(listOf("main Tool"), labels("shop/Tool.java", varargs, "main"))
        val file = myFixture.addFileToProject("shop/NotMain.java", notMain.trimIndent()) as PsiJavaFile
        JavaMembers.classes(file).flatMap(JavaMembers::methods).forEach { assertNull(it.parameterList.text, EntryPointDetector.detect(it)) }
    }

    // ---- Phase 4h-1 ----

    /** Spring calls an `@ExceptionHandler` when a request fails with that exception (#18919's `ApiExceptionHandler`). */
    fun testExceptionHandler() {
        myFixture.addFileToProject("shop/OrderNotFound.java", "package shop; public class OrderNotFound extends RuntimeException {}")
        val code = """
            package shop;
            import org.springframework.web.bind.annotation.*;
            @RestControllerAdvice
            public class ShopErrors {
                @ExceptionHandler(OrderNotFound.class) public String notFound(OrderNotFound e) { return ""; }
                @ExceptionHandler({IllegalStateException.class, IllegalArgumentException.class}) public String bad(RuntimeException e) { return ""; }
                @ExceptionHandler public String fromParameter(String path, OrderNotFound e) { return ""; }
                @ExceptionHandler public String unresolved(String path, GoneException e) { return ""; }
                public String helper(Exception e) { return ""; }
            }
        """
        // GoneException doesn't resolve (a folder opened without its build): its name says it's an exception
        assertEquals(
            listOf(
                "Exception handler OrderNotFound",
                "Exception handler IllegalStateException, IllegalArgumentException",
                "Exception handler OrderNotFound",
                "Exception handler GoneException",
                null,
            ),
            labels("shop/ShopErrors.java", code, "notFound", "bad", "fromParameter", "unresolved", "helper"),
        )
    }

    /** Spring calls a `@Bean` method once, at start, to make the bean it returns (#18830's `new RegistryClient`). */
    fun testBeanMethod() {
        val code = """
            package shop;
            import org.springframework.context.annotation.*;
            @Configuration
            public class ShopConfig {
                @Bean public Object paymentClient() { return null; }
                @Bean("auditLog") public Object audit() { return null; }
                @Bean(name = {"clock", "systemClock"}) public Object clock() { return null; }
                public Object helper() { return null; }
            }
        """
        assertEquals(
            listOf("Bean paymentClient", "Bean auditLog", "Bean clock, systemClock", null),
            labels("shop/ShopConfig.java", code, "paymentClient", "audit", "clock", "helper"),
        )
    }

    /**
     * A team's own annotation that carries `@GetMapping` (or `@RequestMapping`) maps a request too, on a method or a class.
     * Its path comes from its own attribute only when that attribute is an `@AliasFor` of the mapping's path (Spring
     * ignores one that isn't, and `@ShopNamed`'s is the mapping's name), else from the annotation it carries; two levels
     * deep works.
     */
    fun testACustomAnnotationThatCarriesAMappingIsAnEntryPoint() {
        myFixture.addFileToProject(
            "shop/web/ShopApi.java",
            """
            package shop.web;
            import org.springframework.core.annotation.AliasFor;
            import org.springframework.web.bind.annotation.*;
            @RestController @RequestMapping
            public @interface ShopApi { @AliasFor(annotation = RequestMapping.class, attribute = "path") String[] value() default {}; }
            """.trimIndent(),
        )
        myFixture.addFileToProject(
            "shop/web/ShopGet.java",
            """
            package shop.web;
            import org.springframework.core.annotation.AliasFor;
            import org.springframework.web.bind.annotation.GetMapping;
            @GetMapping
            public @interface ShopGet { @AliasFor(annotation = GetMapping.class) String[] value() default {}; }
            """.trimIndent(),
        )
        myFixture.addFileToProject(
            "shop/web/ShopWrite.java",
            """
            package shop.web;
            import org.springframework.core.annotation.AliasFor;
            import org.springframework.web.bind.annotation.*;
            @RequestMapping(method = RequestMethod.POST)
            public @interface ShopWrite { @AliasFor(annotation = RequestMapping.class, attribute = "path") String[] path() default {}; }
            """.trimIndent(),
        )
        myFixture.addFileToProject("shop/web/ShopPost.java", "package shop.web; @ShopWrite(path = \"/orders\") public @interface ShopPost {}")
        myFixture.addFileToProject(
            "shop/web/ShopLegacy.java",
            """
            package shop.web;
            import org.springframework.web.bind.annotation.GetMapping;
            @GetMapping("/legacy")
            public @interface ShopLegacy { String value() default ""; }
            """.trimIndent(),
        )
        myFixture.addFileToProject(
            "shop/web/ShopNamed.java",
            """
            package shop.web;
            import org.springframework.core.annotation.AliasFor;
            import org.springframework.web.bind.annotation.GetMapping;
            @GetMapping("/named")
            public @interface ShopNamed { @AliasFor(annotation = GetMapping.class, attribute = "name") String value() default ""; }
            """.trimIndent(),
        )
        myFixture.addFileToProject("shop/web/Audited.java", "package shop.web; public @interface Audited {}")
        val code = """
            package shop;
            import shop.web.*;
            @ShopApi("/api")
            public class OrderController {
                @ShopGet("/orders/{id}") public void get() {}
                @ShopPost public void create() {}
                @ShopLegacy("/old") public void legacy() {}
                @ShopNamed("orderByName") public void named() {}
                @Audited public void audited() {}
            }
        """
        assertEquals(
            listOf("GET /api/orders/{id}", "POST /api/orders", "GET /api/legacy", "GET /api/named", null),
            labels("shop/OrderController.java", code, "get", "create", "legacy", "named", "audited"),
        )
    }

    /** Annotations may carry each other in a circle; the search stops instead of running forever. */
    fun testAnnotationsCarryingEachOtherInACircleAreNotAnEntryPoint() {
        myFixture.addFileToProject("shop/Ping.java", "package shop; @Pong public @interface Ping {}")
        myFixture.addFileToProject("shop/Pong.java", "package shop; @Ping public @interface Pong {}")
        val code = """
            package shop;
            public class Loops {
                @Ping public void ping() {}
            }
        """
        assertEquals(listOf(null), labels("shop/Loops.java", code, "ping"))
    }

    /**
     * Java 25 runs `void main()` with no `static`, `public` or `String[]` (JEP 512), in a class it can create; Java 21
     * doesn't. When a class has both forms, Java runs `main(String[])`, so only that one is the entry point.
     */
    fun testJava25InstanceMain() {
        myFixture.addFileToProject("shop/tools/Reindex.java", "package shop.tools; public class Reindex { void main() {} }")
        myFixture.addFileToProject("shop/tools/Both.java", "package shop.tools; public class Both { public static void main(String[] args) {} void main() {} }")
        myFixture.addFileToProject("shop/tools/NoDefault.java", "package shop.tools; public class NoDefault { NoDefault(int size) {} void main() {} }")
        // Looked up each time: changing the language level parses the files again
        fun mains(name: String) = myFixture.findClass("shop.tools.$name").methods.filter { it.name == "main" }

        assertNull("Java 21 has no instance main", EntryPointDetector.detect(mains("Reindex").single()))

        // withLevel puts Java 21 back before the test's files go: the test classes share one project
        IdeaTestUtil.withLevel(module, LanguageLevel.JDK_25) {
            assertEquals("main Reindex", EntryPointDetector.detect(mains("Reindex").single())?.label)
            assertEquals(
                listOf("(String[] args)" to "main Both", "()" to null),
                mains("Both").map { it.parameterList.text to EntryPointDetector.detect(it)?.label },
            )
            assertNull("Java can't create NoDefault to run it", EntryPointDetector.detect(mains("NoDefault").single()))
        }
    }

    fun testMethodsInTestSourcesAreNeverEntryPoints() {
        val code = """
            package shop;
            import org.springframework.scheduling.annotation.Scheduled;
            public class Jobs {
                @Scheduled(fixedRate = 5000) public void poll() {}
                public static void main(String[] args) {}
            }
        """
        assertEquals(listOf("Scheduled every 5000 ms", "main Jobs"), labels("shop/Jobs.java", code, "poll", "main"))
        assertEquals(listOf(null, null), labels("src/test/java/shop/JobsCopy.java", code.replace("class Jobs", "class JobsCopy"), "poll", "main"))
    }

    // ---- Phase 6b ----

    fun testRabbitListener() {
        val code = """
            package shop;
            import org.springframework.amqp.rabbit.annotation.*;
            public class OrderQueues {
                static final String AUDIT = "audit";
                @RabbitListener(queues = "orders") public void one(String message) {}
                @RabbitListener(queues = {"refunds", AUDIT}, id = "money") public void several(String message) {}
                @RabbitListener(queuesToDeclare = @Queue("invoices")) public void declared(String message) {}
                @RabbitListener(queuesToDeclare = {@Queue(name = "a"), @Queue("b")}) public void declaredTwo(String message) {}
                @RabbitListener(bindings = @QueueBinding(value = @Queue("shipped"), exchange = @Exchange("events"), key = "order.*")) public void bound(String message) {}
                @RabbitListener(bindings = @QueueBinding(value = @Queue, exchange = @Exchange(name = "logs"))) public void anonymous(String message) {}
                @RabbitListener(queues = "#{autoDelete.name}") public void computed(String message) {}
                @RabbitListener public void nothingWritten(String message) {}
                @RabbitListeners({@RabbitListener(queues = "x"), @RabbitListener(queues = "y")}) public void both(String message) {}
                public void onSomethingElse(String message) {}
            }
        """
        assertEquals(
            listOf(
                "RabbitMQ orders", "RabbitMQ refunds, audit", "RabbitMQ invoices", "RabbitMQ a, b", "RabbitMQ shipped",
                "RabbitMQ exchange logs", "RabbitMQ #{autoDelete.name}", "RabbitMQ listener", "RabbitMQ x, y", null,
            ),
            labels(
                "shop/OrderQueues.java", code,
                "one", "several", "declared", "declaredTwo", "bound", "anonymous", "computed", "nothingWritten", "both", "onSomethingElse",
            ),
        )
    }

    fun testRabbitHandlerTakesTheQueuesFromItsClass() {
        val code = """
            package shop;
            import org.springframework.amqp.rabbit.annotation.*;
            @RabbitListener(queues = "payments")
            public class PaymentQueue {
                @RabbitHandler public void onPaid(String message) {}
                public void format(String message) {}
            }
        """
        assertEquals(listOf("RabbitMQ payments", null), labels("shop/PaymentQueue.java", code, "onPaid", "format"))
        // A handler outside a listener class is never called
        val alone = "package shop; import org.springframework.amqp.rabbit.annotation.*; public class Alone { @RabbitHandler public void onPaid(String message) {} }"
        assertEquals(listOf(null), labels("shop/Alone.java", alone, "onPaid"))
    }

    fun testJaxRsJoinsTheClassPath() {
        val code = """
            package shop;
            import jakarta.ws.rs.*;
            @Path("/v1/loans")
            public class LoanResource {
                static final String BY_ID = "{id}";
                @GET public void list() {}
                @GET @Path(BY_ID) public void get() {}
                @POST @Path("/{id}/payments") public void pay() {}
                @PUT @Path("{id : \\d+}") public void replace() {}
                @DELETE @Path("{id}") public void delete() {}
                @PATCH @Path("{id}") public void change() {}
                @Path("{id}/notes") public Object notes() { return null; }
                public void helper() {}
            }
        """
        assertEquals(
            listOf(
                "GET /v1/loans", "GET /v1/loans/{id}", "POST /v1/loans/{id}/payments", "PUT /v1/loans/{id : \\d+}",
                "DELETE /v1/loans/{id}", "PATCH /v1/loans/{id}", "ANY /v1/loans/{id}/notes", null,
            ),
            labels("shop/LoanResource.java", code, "list", "get", "pay", "replace", "delete", "change", "notes", "helper"),
        )
    }

    /** The older `javax` names, and a class with no `@Path` of its own (a sub-resource another method returns). */
    fun testJaxRsWithItsOlderNamesAndWithoutAClassPath() {
        val old = "package shop; @javax.ws.rs.Path(\"old\") public class OldResource { @javax.ws.rs.GET public void list() {} }"
        assertEquals(listOf("GET /old"), labels("shop/OldResource.java", old, "list"))
        val sub = "package shop; import jakarta.ws.rs.*; public class Notes { @GET @Path(\"{noteId}\") public void note() {} }"
        assertEquals(listOf("GET …/{noteId}"), labels("shop/Notes.java", sub, "note"))
    }

    /**
     * Keycloak's way: `@Path("token") Object token()` hands out a TokenEndpoint, which has no `@Path`. JAX-RS never asks such a class at the
     * root, so "POST /" was an address that doesn't exist; 815 of its 866 endpoints are written like that.
     */
    fun testAJaxRsClassWithoutAPathSaysThatItsAddressBeginsElsewhere() {
        val code = """
            package shop;
            import jakarta.ws.rs.*;
            public class TokenEndpoint {
                @POST public Object grant() { return null; }
                @POST @Path("/introspect") public Object introspect() { return null; }
                @Path("keys") public Object keys() { return null; }
            }
        """
        assertEquals(listOf("POST …/", "POST …/introspect", "ANY …/keys"), labels("shop/TokenEndpoint.java", code, "grant", "introspect", "keys"))
        val root = "package shop; import jakarta.ws.rs.*; @Path(\"/\") public class Root { @GET public Object welcome() { return null; } }"
        assertEquals(listOf("GET /"), labels("shop/Root.java", root, "welcome"))
    }

    /** JAX-RS finds a team's own verb by the `@HttpMethod` its annotation carries. */
    fun testAJaxRsVerbOfATeamsOwn() {
        myFixture.addFileToProject("shop/PURGE.java", "package shop; @jakarta.ws.rs.HttpMethod(\"PURGE\") public @interface PURGE {}")
        val code = "package shop; import jakarta.ws.rs.Path; @Path(\"/cache\") public class CacheResource { @PURGE public void purge() {} }"
        assertEquals(listOf("PURGE /cache"), labels("shop/CacheResource.java", code, "purge"))
    }

    /** Syncope's `@Path("{key}") void setKey(String key)` of a plain class: without a verb it has to return what answers, and it returns nothing (phase 7o). */
    fun testAPathWithoutAVerbOnAMethodThatReturnsNothing() {
        val code = "package shop; import jakarta.ws.rs.*; public class RoleTO { @Path(\"{key}\") public void setKey(String key) {} @DELETE @Path(\"{key}\") public void delete() {} @Path(\"notes\") public RoleTO notes() { return this; } }"
        assertEquals(listOf(null, "DELETE …/{key}", "ANY …/notes"), labels("shop/RoleTO.java", code, "setKey", "delete", "notes"))
    }

    /** Such a verb would be drawn as HTML in the Diagram tab's list of flows; no HTTP verb has these signs. */
    fun testAJaxRsVerbThatIsNoVerbIsLeftOut() {
        myFixture.addFileToProject("shop/ODD.java", "package shop; @jakarta.ws.rs.HttpMethod(\"<html><img src='http://evil.example/x'>\") public @interface ODD {}")
        val code = "package shop; import jakarta.ws.rs.Path; @Path(\"/cache\") public class CacheResource { @ODD public Object purge() { return null; } }"
        assertEquals(listOf("ANY /cache"), labels("shop/CacheResource.java", code.replace("@ODD", "@ODD @Path(\"\")"), "purge"))
    }

    /** `OPTIONS` isn't among the stand-ins, so it doesn't resolve: as in a folder opened without its build. */
    fun testAJaxRsAnnotationThatDoesNotResolveMatchesByItsImport() {
        val code = """
            package shop;
            import jakarta.ws.rs.OPTIONS;
            import jakarta.ws.rs.Path;
            @Path("/orders")
            public class OrderResource { @OPTIONS public void options() {} }
        """
        assertEquals(listOf("OPTIONS /orders"), labels("shop/OrderResource.java", code, "options"))
        // Retrofit has a @GET too: it describes a call this project makes
        val retrofit = "package shop; import retrofit2.http.GET; public class Remote { @GET(\"/orders\") public void orders() {} }"
        assertEquals(listOf(null), labels("shop/Remote.java", retrofit, "orders"))
    }

    /** With no body and nothing that implements it, it is a client: the request goes out, it doesn't come in. */
    fun testAJaxRsInterfaceIsNotWhereARequestEnters() {
        val code = "package shop; import jakarta.ws.rs.*; @Path(\"/prices\") public interface PriceClient { @GET @Path(\"{id}\") String price(); }"
        assertEquals(listOf(null), labels("shop/PriceClient.java", code, "price"))
    }

    /**
     * JAX-RS takes a method's annotations from the method it overrides when it has none of its own (its specification,
     * "Annotation Inheritance"); with any of its own, those of the overridden method don't count. The parent class comes
     * before an interface.
     */
    fun testJaxRsAnnotationsWrittenOnAnInterface() {
        myFixture.addFileToProject(
            "shop/PetApi.java",
            "package shop; import jakarta.ws.rs.*; @Path(\"/pets\") public interface PetApi { @GET @Path(\"{id}\") String get(); @GET String list(); @GET String count(); }",
        )
        myFixture.addFileToProject("shop/PetBase.java", "package shop; import jakarta.ws.rs.*; public abstract class PetBase { @GET @Path(\"size\") public abstract String count(); }")
        val code = """
            package shop;
            import jakarta.ws.rs.*;
            public class PetResource extends PetBase implements PetApi {
                public String get() { return ""; }
                @POST public String list() { return ""; }
                public String count() { return ""; }
                public String helper() { return ""; }
            }
        """
        assertEquals(listOf("GET /pets/{id}", "POST /pets", "GET /pets/size", null), labels("shop/PetResource.java", code, "get", "list", "count", "helper"))
    }

    /**
     * Spring reads a controller's mappings from the interface it implements too, the class's path included: how OpenAPI
     * generators and API jars are used. A mapping on the method itself wins.
     */
    fun testSpringMappingsWrittenOnAnInterface() {
        myFixture.addFileToProject(
            "shop/OrderApi.java",
            """
            package shop;
            import org.springframework.web.bind.annotation.*;
            @RequestMapping("/orders")
            public interface OrderApi {
                @GetMapping("/{id}") String get();
                @GetMapping String list();
                String helper();
            }
            """.trimIndent(),
        )
        val code = """
            package shop;
            import org.springframework.web.bind.annotation.*;
            @RestController
            public class OrderController implements OrderApi {
                @Override public String get() { return ""; }
                @PostMapping("/search") @Override public String list() { return ""; }
                @Override public String helper() { return ""; }
            }
        """
        assertEquals(listOf("GET /orders/{id}", "POST /orders/search", null), labels("shop/OrderController.java", code, "get", "list", "helper"))

        // Its own @RequestMapping on the class wins over the interface's
        val versioned = code.replace("@RestController", "@RestController @RequestMapping(\"/v2\")").replace("class OrderController", "class OrderV2Controller")
        assertEquals(listOf("GET /v2/{id}"), labels("shop/OrderV2Controller.java", versioned, "get"))

        // From a jar another team publishes, below a parent class of this project's
        myFixture.addFileToProject("shop/BaseStock.java", "package shop; public abstract class BaseStock implements com.acme.contract.StockApi {}")
        val fromJar = "package shop; @org.springframework.stereotype.Controller public class StockController extends BaseStock { public String stock(String id) { return id; } }"
        assertEquals(listOf("GET /stock/{id}"), labels("shop/StockController.java", fromJar, "stock"))
    }

    /** Spring only maps requests to a `@Controller`: a client's fallback implements the same interface and gets none. */
    fun testAnInheritedMappingNeedsAController() {
        myFixture.addFileToProject("shop/PriceApi.java", "package shop; import org.springframework.web.bind.annotation.*; public interface PriceApi { @GetMapping(\"/prices\") String prices(); }")
        val fallback = "package shop; @org.springframework.stereotype.Component public class PriceFallback implements PriceApi { public String prices() { return \"\"; } }"
        assertEquals(listOf(null), labels("shop/PriceFallback.java", fallback, "prices"))

        // A team's own annotation that carries @RestController makes one; so does an annotated parent class
        myFixture.addFileToProject("shop/ShopRest.java", "package shop; import org.springframework.web.bind.annotation.*; @RestController public @interface ShopRest {}")
        val custom = "package shop; @ShopRest public class PriceController implements PriceApi { public String prices() { return \"\"; } }"
        assertEquals(listOf("GET /prices"), labels("shop/PriceController.java", custom, "prices"))
        val child = "package shop; public class ChildController extends PriceController { public String prices() { return \"\"; } }"
        assertEquals(listOf("GET /prices"), labels("shop/ChildController.java", child, "prices"))
    }

    fun testTheNewKindsAreNeverInTestSources() {
        val code = """
            package shop;
            import jakarta.ws.rs.*;
            import org.springframework.amqp.rabbit.annotation.RabbitListener;
            @Path("/fake")
            public class FakeResource {
                @GET public void get() {}
                @RabbitListener(queues = "fake") public void listen(String message) {}
            }
        """
        assertEquals(listOf(null, null), labels("src/test/java/shop/FakeResource.java", code, "get", "listen"))
    }
}
