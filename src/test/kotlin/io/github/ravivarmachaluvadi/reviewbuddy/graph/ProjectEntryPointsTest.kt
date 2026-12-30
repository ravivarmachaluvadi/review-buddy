package io.github.ravivarmachaluvadi.reviewbuddy.graph

import com.intellij.openapi.progress.EmptyProgressIndicator
import com.intellij.openapi.progress.ProcessCanceledException
import com.intellij.openapi.progress.ProgressManager
import com.intellij.testFramework.fixtures.LightJavaCodeInsightFixtureTestCase

/** Finding every entry point of the project through the index (phase 7h). */
class ProjectEntryPointsTest : LightJavaCodeInsightFixtureTestCase() {

    override fun getProjectDescriptor() = SpringStubs.projectDescriptor

    private fun add(path: String, code: String) = myFixture.addFileToProject(path, code.trimIndent())

    private fun found() = ProjectEntryPoints(project).find().found

    private fun labels() = found().map { "${it.entryPoint.label} | ${it.method.display}" }.sorted()

    /** One of every way a file can be found: an annotation, a type above, a name, and a type above a project's own class. */
    fun testEveryKindIsFound() {
        add("shop/Web.java", """
            package shop;
            import org.springframework.context.annotation.Bean;
            import org.springframework.web.bind.annotation.*;
            @RestController @RequestMapping("/orders")
            public class Web {
                @GetMapping("/{id}") public void get() { }
                @PostMapping public void create() { }
                @ExceptionHandler(IllegalStateException.class) public void broken() { }
                @Bean public String clock() { return ""; }
                public void helper() { }
            }
        """)
        add("shop/Rest.java", "package shop; import jakarta.ws.rs.*; @Path(\"/r\") public class Rest { @GET public void read() { } }")
        add("shop/App.java", "package shop; public class App { public static void main(String[] a) { } public static void main(int n) { } }")
        add("shop/Base.java", "package shop; public abstract class Base implements org.quartz.Job { }")
        add("shop/Middle.java", "package shop; public abstract class Middle extends Base { }")
        add("shop/Deep.java", "package shop; public class Deep extends Middle { public void execute(org.quartz.JobExecutionContext c) { } }")
        add("shop/Bean.java", "package shop; public class Bean extends org.springframework.scheduling.quartz.QuartzJobBean { protected void executeInternal(org.quartz.JobExecutionContext c) { } }")
        add("shop/Listen.java", "package shop; public class Listen { @org.springframework.kafka.annotation.KafkaListener(topics = \"t\") public void on(String s) { } }")
        add("shop/Rpc.java", "package shop; public class Rpc extends XGrpc.XImplBase { @Override public void call(String q, io.grpc.stub.StreamObserver<String> o) { } }")
        assertEquals(
            listOf(
                "Bean clock | Web.clock", "Exception handler IllegalStateException | Web.broken", "GET /orders/{id} | Web.get", "GET /r | Rest.read",
                "Kafka t | Listen.on", "POST /orders | Web.create", "Quartz job Bean | Bean.executeInternal", "Quartz job Deep | Deep.execute",
                "gRPC X.call | Rpc.call", "main App | App.main",
            ),
            labels(),
        )
    }

    fun testATeamsOwnAnnotationsAreFollowed() {
        add("shop/ShopGet.java", """
            package shop;
            import org.springframework.core.annotation.AliasFor;
            import org.springframework.web.bind.annotation.*;
            @GetMapping public @interface ShopGet { @AliasFor(annotation = GetMapping.class, attribute = "path") String[] value() default {}; }
        """)
        add("shop/ShopRead.java", "package shop; @ShopGet(\"/deep\") public @interface ShopRead { }")
        add("shop/Purge.java", "package shop; import jakarta.ws.rs.HttpMethod; @HttpMethod(\"PURGE\") public @interface Purge { }")
        add("shop/A.java", "package shop; public class A { @ShopGet(\"/a\") public void a() { } }")
        add("shop/B.java", "package shop; public class B { @ShopRead public void b() { } }")
        add("shop/C.java", "package shop; public class C { @Purge public void c() { } }")
        assertEquals(listOf("GET /a | A.a", "GET /deep | B.b", "PURGE …/ | C.c"), labels())
    }

    /** The mapping stands on the interface: the class that serves it is listed, once; a client's interface isn't. */
    fun testAMappingOnAnInterfaceIsListedAtItsImplementation() {
        add("shop/StockApi.java", "package shop; import jakarta.ws.rs.*; @Path(\"/stock\") public interface StockApi { @GET void stock(); }")
        add("shop/StockResource.java", "package shop; public class StockResource implements StockApi { public void stock() { } }")
        add("shop/PriceApi.java", "package shop; import org.springframework.web.bind.annotation.*; public interface PriceApi { @GetMapping(\"/price\") void price(); }")
        add("shop/PriceController.java", "package shop; import org.springframework.web.bind.annotation.*; @RestController public class PriceController implements PriceApi { public void price() { } }")
        add("shop/PriceClient.java", "package shop; import org.springframework.web.bind.annotation.*; public interface PriceClient { @GetMapping(\"/other\") void price(); }")
        assertEquals(listOf("GET /price | PriceController.price", "GET /stock | StockResource.stock"), labels())
    }

    fun testTestCodeIsLeftOut() {
        add("src/test/java/shop/FakeController.java", "package shop; import org.springframework.web.bind.annotation.*; public class FakeController { @GetMapping(\"/x\") public void x() { } }")
        add("shop/Real.java", "package shop; public class Real { public static void main(String[] a) { } }")
        assertEquals(listOf("main Real | Real.main"), labels())
    }

    fun testNothingToFind() {
        add("shop/Plain.java", "package shop; public class Plain { void a() { } }")
        assertEquals(emptyList<String>(), labels())
    }

    /** A library's class between the project's and the type the library calls: found through the jar, as far down as it goes. */
    fun testBelowALibrarysOwnBaseClass() {
        add("shop/Orders.java", "package shop; public class Orders extends org.springframework.orm.jpa.JpaTransactionManager { @Override public void afterPropertiesSet() { } }")
        add("shop/Later.java", "package shop; public class Later extends Orders { @Override public void afterPropertiesSet() { } }")
        add("shop/Other.java", "package shop; public class Other extends JpaTransactionManager { public void afterPropertiesSet() { } } class JpaTransactionManager { }")
        assertEquals(listOf("At start-up Later.afterPropertiesSet | Later.afterPropertiesSet", "At start-up Orders.afterPropertiesSet | Orders.afterPropertiesSet"), labels())
    }

    /** Where each one is, for the double-click; and found again by its signature after the code moved. */
    fun testWhereItIsAndFindingItAgain() {
        val file = add("shop/Web.java", """
            package shop;
            import org.springframework.web.bind.annotation.*;
            public class Web {
                @GetMapping("/a") public void a(String s) { }
                public void a(int n) { }
            }
        """)
        val entry = found().single()
        assertEquals("shop.Web#a(String)", entry.method.key)
        assertEquals(3, entry.method.line)
        assertEquals(file.virtualFile.path, entry.method.filePath)
        myFixture.openFileInEditor(file.virtualFile)
        myFixture.editor.caretModel.moveToOffset(file.text.indexOf("    @GetMapping"))
        myFixture.type("\n\n")
        com.intellij.psi.PsiDocumentManager.getInstance(project).commitAllDocuments()
        assertEquals(5, ProjectEntryPoints(project).locate(entry.method)?.let { CallTargets.node(it).line })
        assertNull("another method", ProjectEntryPoints(project).locate(entry.method.copy(key = "shop.Web#b()")))
    }

    fun testItSaysHowFarItIsAndCanBeStopped() {
        repeat(5) { add("shop/M$it.java", "package shop; public class M$it { public static void main(String[] a) { } }") }
        val steps = ArrayList<Double>()
        ProjectEntryPoints(project).find { steps += it }
        assertEquals("it only goes up", steps.sorted(), steps)
        assertEquals(1.0, steps.last())
        val indicator = EmptyProgressIndicator()
        var seen = 0
        assertThrows(ProcessCanceledException::class.java) {
            ProgressManager.getInstance().runProcess({ ProjectEntryPoints(project).find { if (++seen == 2) indicator.cancel() } }, indicator)
        }
        assertEquals("stopped at once", 2, seen)
    }
}
