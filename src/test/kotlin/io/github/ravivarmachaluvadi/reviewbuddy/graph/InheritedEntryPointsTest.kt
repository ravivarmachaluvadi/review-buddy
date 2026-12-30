package io.github.ravivarmachaluvadi.reviewbuddy.graph

import com.intellij.psi.JavaPsiFacade
import com.intellij.psi.PsiJavaFile
import com.intellij.psi.PsiMethod
import com.intellij.psi.search.GlobalSearchScope
import com.intellij.testFramework.fixtures.LightJavaCodeInsightFixtureTestCase
import io.github.ravivarmachaluvadi.reviewbuddy.ui.EntryPointsTree

/**
 * Phase 7o: a method written once in a parent class and served by each class below it. Its address starts with what stands on the class
 * the request comes in to, so `BaseController.get` answers `/users/{id}` and `/orders/{id}`, and never `/{id}`. So Apache Syncope
 * (JAX-RS), Broadleaf Commerce (Spring) and Kafka Connect write their controllers; until 7o the address shown was one that doesn't exist.
 */
class InheritedEntryPointsTest : LightJavaCodeInsightFixtureTestCase() {

    override fun getProjectDescriptor() = SpringStubs.projectDescriptor

    private val imports = "package shop;\nimport java.util.*;\nimport org.springframework.web.bind.annotation.*;\nimport org.springframework.stereotype.*;\n"

    /** Adds each class to a file of its own. */
    private fun add(vararg classes: String, imports: String = this.imports) = classes.forEach { text -> myFixture.addFileToProject("shop/${nameIn(text)}.java", imports + text) as PsiJavaFile }

    private fun nameIn(text: String) = Regex("(?:class|interface) (\\w+)").find(text)!!.groupValues[1]

    /** `Web.get`. */
    private fun method(name: String): PsiMethod =
        JavaPsiFacade.getInstance(project).findClass("shop." + name.substringBefore('.'), GlobalSearchScope.projectScope(project))!!.methods.single { it.name == name.substringAfter('.') && it.containingClass?.name == name.substringBefore('.') }

    private fun label(name: String) = EntryPointDetector.detect(method(name))?.label

    private val base = "public abstract class BaseController<T> { @GetMapping(\"/{id}\") public T get(Long id) { return load(id); } protected abstract T load(Long id); @DeleteMapping public void clear() { check(); } protected void check() { } }"
    private val users = "@RestController @RequestMapping(\"/users\") public class UserController extends BaseController<String> { protected String load(Long id) { return \"\"; } }"
    private val orders = "@RestController @RequestMapping(\"/orders\") public class OrderController extends BaseController<Long> { protected Long load(Long id) { return 1L; } }"

    fun testASpringControllersParentAnswersUnderEachControllersPath() {
        add(base, users, orders)
        assertEquals("GET /orders/{id}, /users/{id}", label("BaseController.get"))
        assertEquals("DELETE /orders, /users", label("BaseController.clear"))
    }

    /** Only a class that is created and a controller serves requests, and only with the method it has: UserController's own version is an endpoint of its own. */
    fun testOnlyTheClassesThatRunTheMethodCount() {
        add(
            base, users.replace("protected String load", "@Override public String get(Long id) { return \"\"; } protected String load"), orders,
            "public class Helper extends BaseController<String> { protected String load(Long id) { return \"\"; } }",
            "@RestController @RequestMapping(\"/middle\") public abstract class MiddleController extends BaseController<String> { }",
            "public class CarController extends MiddleController { protected String load(Long id) { return \"\"; } }",
        )
        assertEquals("the path above a class is the class's own", "GET /middle/{id}, /orders/{id}", label("BaseController.get"))
        assertEquals("the mapping comes from the method it overrides", "GET /users/{id}", label("UserController.get"))
    }

    /** Nobody can create an abstract controller: no request arrives under its own path, neither when each class below it has another one, nor when it has none. */
    fun testAnAbstractControllersPathIsNoAddress() {
        fun controller(path: String, text: String) = "@RestController @RequestMapping(\"$path\") public $text"
        add(
            controller("/shared", "abstract class SharedController { @GetMapping(\"/all\") public String all() { return \"\"; } }"), controller("/cats", "class CatController extends SharedController { }"),
            controller("/dogs", "class DogController extends SharedController { }"), controller("/birds", "abstract class BirdController extends SharedController { }"),
        )
        assertEquals("GET /cats/all, /dogs/all", label("SharedController.all"))
    }

    /** The parent is a controller itself: its own address comes first. */
    fun testAParentThatServesRequestsItself() {
        add("@Controller @RequestMapping(\"/{section}\") public class AnyController { @GetMapping(\"/list\") public String list() { return \"\"; } }", "@Controller @RequestMapping(\"/category\") public class CategoryController extends AnyController { }")
        assertEquals("GET /{section}/list, /category/list", label("AnyController.list"))
    }

    /** Nothing in the project extends it, or no controller does: what is written there is all there is to say. */
    fun testAParentNothingServes() {
        add(base)
        assertEquals("GET /{id}", label("BaseController.get"))
        add("public class Helper extends BaseController<String> { protected String load(Long id) { return \"\"; } }")
        assertEquals("GET /{id}", label("BaseController.get"))
    }

    /** An OpenAPI generator's interface: the mapping and a body on the interface, the path on the controller. */
    fun testAnInterfacesMethodWithABody() {
        add("public interface PetApi { @GetMapping(\"/pet/{id}\") default String pet(Long id) { return \"\"; } }", "@Controller @RequestMapping(\"/v2\") public class PetApiController implements PetApi { }")
        assertEquals("GET /v2/pet/{id}", label("PetApi.pet"))
    }

    /** Syncope's way: the mapping on a shared interface, the path on an interface below it, the code in a shared class. */
    fun testJaxRs() {
        val rs = "package shop;\nimport jakarta.ws.rs.*;\n"
        add(
            "public interface AnyService<T> { @GET @Path(\"{key}\") T read(String key); @DELETE @Path(\"{key}\") void delete(String key); }",
            "@Path(\"users\") public interface UserService extends AnyService<String> { @GET @Path(\"{key}/tokens\") String tokens(String key); }", "@Path(\"groups\") public interface GroupService extends AnyService<Long> { }",
            "public abstract class AbstractAnyService<T> implements AnyService<T> { public T read(String key) { return null; } public void delete(String key) { } }",
            "public class UserServiceImpl extends AbstractAnyService<String> implements UserService { public String tokens(String key) { return key; } }", "public class GroupServiceImpl extends AbstractAnyService<Long> implements GroupService { public void delete(String key) { } }",
            imports = rs,
        )
        assertEquals("GET /groups/{key}, /users/{key}", label("AbstractAnyService.read"))
        assertEquals("DELETE /users/{key}", label("AbstractAnyService.delete"))
        assertEquals("DELETE /groups/{key}", label("GroupServiceImpl.delete"))
        assertEquals("GET /users/{key}/tokens", label("UserServiceImpl.tokens"))
    }

    /** Everything else that takes its address from the class. */
    fun testTheOtherKindsThatTakeTheirAddressFromTheClass() {
        val all = "package shop;\n" + listOf(
            "org.springframework.messaging.handler.annotation.MessageMapping", "jakarta.websocket.OnMessage", "jakarta.websocket.server.ServerEndpoint", "jakarta.servlet.annotation.WebServlet", "jakarta.servlet.http.*",
            "org.springframework.kafka.annotation.*", "org.springframework.amqp.rabbit.annotation.*", "org.springframework.graphql.data.method.annotation.SchemaMapping",
        ).joinToString("") { "import $it;\n" }
        add(
            "public abstract class Chat { @MessageMapping(\"/send\") public void send(String text) { } }", "@MessageMapping(\"/chat\") public class TeamChat extends Chat { }", "@MessageMapping(\"/help\") public class HelpChat extends Chat { }",
            "public abstract class Socket { @OnMessage public void hear(String text) { } }", "@ServerEndpoint(\"/ws/news\") public class News extends Socket { }",
            "public abstract class Download extends HttpServlet { protected void doGet(HttpServletRequest q, HttpServletResponse a) { } }", "@WebServlet(\"/export\") public class Export extends Download { }",
            "public abstract class Queue { @KafkaHandler public void on(String text) { } }", "@KafkaListener(topics = \"paid\") public class Paid extends Queue { }", "@KafkaListener(topics = \"sent\") public class Sent extends Queue { }",
            "public abstract class Rabbits { @RabbitHandler public void on(String text) { } }", "@RabbitListener(queues = \"carrots\") public class Carrots extends Rabbits { }",
            "public abstract class Fields { @SchemaMapping public String author() { return \"\"; } }", "@SchemaMapping(typeName = \"Book\") public class BookFields extends Fields { }",
            imports = all,
        )
        assertEquals("Message /chat/send, /help/send", label("Chat.send"))
        assertEquals("WebSocket message /ws/news", label("Socket.hear"))
        assertEquals("GET /export", label("Download.doGet"))
        assertEquals("Kafka paid, sent", label("Queue.on"))
        assertEquals("RabbitMQ carrots", label("Rabbits.on"))
        assertEquals("GraphQL Book.author", label("Fields.author"))
    }

    /** A title stays readable and says what it leaves out; the "Entry points" tab lists every address, and its filter finds each. */
    fun testManyAddresses() {
        add(base)
        for (name in listOf("Ant", "Bee", "Cat", "Dog", "Eel")) add("@RestController @RequestMapping(\"/${name.lowercase()}\") public class $name extends BaseController<String> { protected String load(Long id) { return \"\"; } }")
        assertEquals("GET /ant/{id}, /bee/{id}, /cat/{id} and 2 more", label("BaseController.get"))
        val list = ProjectEntryPoints(project).find()
        assertEquals(listOf("DELETE /ant, /bee, /cat, /dog, /eel", "GET /ant/{id}, /bee/{id}, /cat/{id}, /dog/{id}, /eel/{id}"), EntryPointsTree.build(list).single().children.map { it.label })
        assertEquals("GET /ant/{id}, /bee/{id}, /cat/{id}, /dog/{id}, /eel/{id}", EntryPointsTree.build(list, filter = "/eel/").single().children.single().label)
    }

    private fun changed(text: String, old: String, new: String) = DemoShop.Changed("src/main/java/shop/${nameIn(text)}.java", imports + text, imports + text.replace(old, new))

    private fun titles(changes: List<DemoShop.Changed>, vararg unchanged: String) =
        DemoShop.flowMap(myFixture, changes, unchanged.associate { "src/main/java/shop/${nameIn(it)}.java" to imports + it }).flows.map { it.entryPoint.label }

    /** What only a UserController runs, only a request to `/users` reaches. */
    fun testAFlowNamesOnlyTheAddressesThatLeadToItsChanges() {
        assertEquals(listOf("GET /users/{id}"), titles(listOf(changed(users, "\"\"", "\"u\"")), base, orders))
        val ways = WayFinder(project).find(method("UserController.load"))
        assertEquals("GET /users/{id}", ways.ways.single().entryPoint?.label)
        assertEquals(listOf("GET /users/{id}"), ways.entryLabels)
    }

    fun testAFlowThatEachControllerHasAPartIn() {
        assertEquals(listOf("GET /orders/{id}, /users/{id}"), titles(listOf(changed(users, "\"\"", "\"u\""), changed(orders, "1L", "2L")), base))
    }

    fun testAFlowOfWhatEveryControllerRuns() {
        assertEquals(listOf("DELETE /orders, /users"), titles(listOf(changed(base, "check() { }", "check() { int a = 1; }")), users, orders))
    }

    /** One changed method that two of three controllers call, each on its own way through the shared one. */
    fun testAMethodThatSomeOfTheControllersCall() {
        val audit = "public class Audit { public static String note(String text) { return text; } }"
        val cars = "@RestController @RequestMapping(\"/cars\") public class CarController extends BaseController<String> { protected String load(Long id) { return \"\"; } }"
        val calling = users.replace("return \"\"", "return Audit.note(\"\")")
        val too = orders.replace("return 1L", "Audit.note(\"\"); return 1L")
        assertEquals(listOf("GET /orders/{id}, /users/{id}"), titles(listOf(changed(audit, "return text", "return text + 1")), base, calling, too, cars))
        assertEquals(listOf("GET /orders/{id}", "GET /users/{id}"), WayFinder(project).find(method("Audit.note")).entryLabels.sorted())
    }

    /** The class that listens gets its handlers from its parent: who sends to its topic reaches them. */
    fun testAMessageReachesAHandlerOfTheParentClass() {
        val all = "package shop;\nimport org.springframework.kafka.annotation.*;\nimport org.springframework.kafka.core.*;\nimport org.springframework.web.bind.annotation.*;\n"
        add(
            "public abstract class Queue { @KafkaHandler public void on(String text) { } }", "@KafkaListener(topics = \"paid\") public class Paid extends Queue { }",
            "@RestController public class Till { private KafkaTemplate<String, String> template; @PostMapping(\"/pay\") public void pay() { template.send(\"paid\", \"x\"); } }",
            imports = all,
        )
        assertEquals(listOf("Kafka paid", "POST /pay"), CallGraphBuilder(project).callersUp(method("Queue.on")).entryPaths.map { it.entryPoint.label }.sorted())
    }
}
