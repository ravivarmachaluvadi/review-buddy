package io.github.ravivarmachaluvadi.reviewbuddy.graph

import com.intellij.lang.java.JavaLanguage
import com.intellij.openapi.application.ReadAction
import com.intellij.openapi.application.runWriteAction
import com.intellij.pom.java.LanguageLevel
import com.intellij.psi.PsiClass
import com.intellij.psi.PsiClassInitializer
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiField
import com.intellij.psi.PsiJavaFile
import com.intellij.psi.PsiMember
import com.intellij.psi.PsiMethod
import com.intellij.psi.PsiModifier
import com.intellij.psi.PsiTypes
import com.intellij.psi.augment.PsiAugmentProvider
import com.intellij.psi.impl.light.LightMethodBuilder
import com.intellij.psi.util.PsiTreeUtil
import com.intellij.testFramework.IdeaTestUtil
import com.intellij.testFramework.fixtures.LightJavaCodeInsightFixtureTestCase

/**
 * Phase 7q: calls IntelliJ can't follow, because a library isn't loaded, a build hasn't run, or its plugin for Lombok is off, were missing
 * and nothing on the screen said so. Each case names what is missing, and none may be named that is there.
 */
class UnknownCallsTest : LightJavaCodeInsightFixtureTestCase() {

    override fun getProjectDescriptor() = SpringStubs.projectDescriptor

    private fun code(text: String, imports: String = ""): PsiJavaFile {
        val name = Regex("(?:class|interface|enum|record) (\\w+)").find(text)!!.groupValues[1]
        return myFixture.addFileToProject("shop/$name.java", "package shop;\nimport java.util.*;\nimport java.util.function.*;\n$imports\n${text.trimIndent()}") as PsiJavaFile
    }

    private fun node(member: PsiMember) = if (member is PsiMethod) CallTargets.node(member) else CallTargets.initializer(member, member.containingClass!!)

    /** What is said when the flows show all methods, fields and initializers of [files]. */
    private fun said(vararg files: PsiJavaFile): List<String> =
        said(files.flatMap { file -> PsiTreeUtil.findChildrenOfAnyType(file, PsiMethod::class.java, PsiField::class.java, PsiClassInitializer::class.java) }.map(::node))

    private fun said(methods: List<MethodNode>) = UnknownCalls(project).lines(methods.map { FlowStep(it, null, emptyList()) })

    private fun needs(what: String, calls: Int, of: Int) =
        listOf("$calls of $of calls ${if (calls == 1) "needs" else "need"} $what, which IntelliJ doesn't know: what ${if (calls == 1) "it runs" else "they run"} isn't shown. Is a library or a language plugin missing, or a build needed?")

    private fun cantTell(calls: Int, of: Int, at: String) =
        listOf("$calls of $of calls: IntelliJ can't tell what ${if (calls == 1) "it runs" else "they run"}, so that isn't shown. ${if (calls == 1) "It" else "The first"} is in $at")

    private fun lombok(calls: Int, of: Int) =
        listOf("$calls of $of calls ${if (calls == 1) "needs" else "need"} what Lombok writes, which IntelliJ doesn't see: what ${if (calls == 1) "it runs" else "they run"} isn't shown. Is its Lombok plugin off?")

    /** What Java writes itself, or needs no code: nothing is missing. */
    fun testNothingIsSaidWhereEverythingIsKnown() {
        IdeaTestUtil.withLevel(module, LanguageLevel.HIGHEST) {
            val file = code(
                """
                public class Known {
                    static class Up { }
                    static class Down extends Up { int n; Down() { super(); } Down(int n) { this(); this.n = n; } }
                    record Size(int width) { Size { Objects.requireNonNull(width); } }
                    record Pair(int a, int b) { }
                    enum Kind { A(1), B(2) { int go() { return super.go(); } }; Kind(int n) { } int go() { return ordinal(); } }
                    interface Task { void run(); }
                    int[] numbers = new int[] { new Size(1).width(), new Pair(1, 2).a() };
                    Supplier<Up> make = Up::new;
                    Function<Integer, String[]> many = String[]::new;
                    { numbers.clone(); }
                    int go(List<String> names, Map<String, List<Down>> all) {
                        new Up(); new Task() { public void run() { hashCode(); } }.run(); new Down(3) { }.getClass().getName();
                        for (var e : all.entrySet()) e.getValue().forEach(down -> down.toString());
                        Kind.valueOf("A").go(); Kind.values();
                        return names.stream().map(String::length).mapToInt(Integer::intValue).sum() + (new ArrayList<>(names)).size();
                    }
                }
                """,
            )
            assertEquals(emptyList<String>(), said(file))
        }
    }

    fun testNothingIsSaidWhereNothingIsShown() {
        code("public class Other { void go(Engine engine) { engine.start(); } }", "import com.acme.Engine;")
        assertEquals(emptyList<String>(), said(emptyList()))
        assertEquals("a library's method has no code here", emptyList<String>(), said(listOf(MethodNode("java.util.List#add(Object)", "List.add", null, null, outsideProject = true))))
    }

    /** Only the methods that are shown count, each once, however many flows it is on. */
    fun testOnlyWhatIsShownCounts() {
        val file = code("public class Orders { void a(Engine engine) { engine.start(); b(engine); } void b(Engine engine) { engine.stop(); engine.stop(); } }", "import com.acme.Engine;")
        val (a, b) = PsiTreeUtil.findChildrenOfType(file, PsiMethod::class.java).map(CallTargets::node)
        assertEquals(needs("the class Engine", 1, 2), said(listOf(a)))
        assertEquals(needs("the class Engine", 2, 2), said(listOf(b, b)))
        val flow = FlowStep(a, null, listOf(FlowStep(b, null, emptyList())))
        assertEquals(needs("the class Engine", 3, 4), UnknownCalls(project).lines(listOf(flow, flow)))
    }

    /** One call each, and what its cause is, however it is written. */
    fun testTheMissingClassIsNamed() {
        fun check(expected: String, code: String, imports: String = "import com.acme.Engine;", others: String = "", of: Int = 1, calls: Int = 1) {
            val file = code("public class Orders { $others void go(List<String> names) { $code } }", imports)
            val go = PsiTreeUtil.findChildrenOfType(file, PsiMethod::class.java).first { it.name == "go" && it.containingClass?.name == "Orders" }
            assertEquals(code, needs(expected, calls, of), said(listOf(CallTargets.node(go))))
            runWriteAction { file.virtualFile.delete(this) }
        }
        check("the class Engine", "Engine.run();")
        check("the class Engine", "new Engine();")
        check("the class Engine", "new Engine(1) { };")
        check("the class Engine", "com.acme.Engine.run();", imports = "")
        check("the class Engine", "Engine.Part.run();")
        check("the class Engine", "new Engine.Part();")
        check("the class Engine", "Supplier<Object> s = Engine::make;")
        check("the class Engine", "engine.start();", others = "Engine engine;")
        check("the class Engine", "this.engine.start();", others = "Engine engine;")
        check("the class Engine", "((Engine) null).start();")
        check("the class Engine", "engines[0].start();", others = "Engine[] engines;")
        check("the class Engine", "engines.get(0).start();", others = "List<Engine> engines;", of = 2)
        check("the class Engine", "for (var engine : engines) engine.start();", others = "List<Engine> engines;")
        check("the class Engine", "engines.forEach(engine -> engine.start());", others = "List<Engine> engines;", of = 2)
        check("the class Engine", "var engine = make(); engine.start();", others = "Engine make() { return null; }", of = 2)
        check("the class Engine", "make().start();", others = "Engine make() { return null; }", of = 2)
        check("the class Engine", "one(Engine.KEY);", others = "void one(int a) { } void one(String a) { }")
        check("the class Engine", "one(Engine.make());", others = "void one(int a) { } void one(String a) { }", of = 2, calls = 2)
        check("the class Engine", "start();", imports = "import static com.acme.Engine.start;")
        check("the class Engine", "start();", imports = "import static com.acme.Engine.*;")
        check("the class Engine", "try { names.size(); } catch (Engine.Failed e) { e.code(); }", of = 2)
        check("the class Engine", "engine.tags().stream().collect(java.util.stream.Collectors.toMap(a -> a.key(), a -> a.value()));", others = "Engine engine;", of = 6, calls = 5) // Kafka's
        // Which of two methods is meant depends on what isn't there
        val two = "void two() { } void two(int n) { }"
        check("the class Engine", "Engine.each(this::two);", others = two, of = 2, calls = 2)
        check("the class Engine", "Engine.Each each = (this::two);", others = two)
        check("the class Engine", "new Engine() { void on() { turn(); } };", of = 2, calls = 2)
        check("the class Engine", "class Part extends Engine { Part() { super(1); this.turn(); } }", of = 2, calls = 2)
        check("the class Engine", "all.get(0).start();", others = "List<? extends Engine> all;", of = 2)
        // Fast is known, but not that it is an Engine
        check("the class Engine", "put(new Fast(), 1);", others = "static class Fast extends Engine { } void put(Engine e, int n) { } void put(String s, int n) { }", of = 2)
        check("the class Engine", "on(x -> { });", others = "void on(Engine.Starts what) { } void on(Engine.Stops what) { }")
        check("the class JSON", "JSON.parse();", imports = "import com.acme.JSON;")
        check("the classes Engine and Wheel", "Engine.run(); new Wheel();", of = 2, calls = 2)
        check("3 classes, such as Engine and Wheel", "Engine.run(); new Wheel(); Wheel.turn(); Engine.run(); Gear.up(); names.size();", of = 6, calls = 5)
    }

    /** `orders.findById(1)`: the class is there, but not the library's one above it. */
    fun testAParentClassThatIsMissing() {
        code("public interface OrderStore extends Repository<Orders> { }", "import com.acme.Repository;")
        code("public interface RareOrders extends OrderStore { int rare(); }")
        code("public class Screen extends Window { }", "import com.acme.Window;")
        val orders = code("public class Orders { void go(OrderStore store, RareOrders rare) { store.findById(1).get(); rare.count(); rare.rare(); } }")
        assertEquals(needs("the class Repository", 3, 4), said(orders))
        val main = code("public class MainScreen extends Screen { void go() { open(); this.close(); super.close(); size.grow(); new Object() { void in() { paint(); } }; } }")
        assertEquals(needs("the class Window", 5, 6), said(main))
    }

    private val order = """
        @Data @Builder @AllArgsConstructor
        public class Order {
            private int id; private boolean isPaid; private boolean open; private Buyer buyer;
            int next() { return getId() + 1; }
        }
    """
    private val imports = "import lombok.*;\nimport lombok.extern.slf4j.Slf4j;"

    /** IntelliJ's plugin for Lombok is off, as in this test: what `@Data` writes isn't there, with the library loaded or not. */
    fun testWhatLombokWrites() {
        for (loaded in listOf(false, true)) {
            if (loaded) for (name in listOf("Data", "Builder", "AllArgsConstructor", "Getter", "extern.slf4j.Slf4j")) {
                val at = "lombok.$name"
                myFixture.addFileToProject("${at.replace('.', '/')}.java", "package ${at.substringBeforeLast('.')};\npublic @interface ${at.substringAfterLast('.')} { }")
            } else {
                code("public class Buyer { @lombok.Getter private String name; void pay() { } }")
                code(order, imports)
            }
            val file = code(
                """
                @Slf4j public class Orders$loaded {
                    void go(Order order, List<Order> all) {
                        order.setOpen(order.isOpen()); order.isPaid(); order.next();
                        log.info("a"); order.getBuyer().pay(); order.getBuyer().getName();
                        Order.builder().id(1).build().next(); new Order(1, true, true, null);
                        all.stream().map(Order::getId).toList(); all.forEach(o -> o.getId());
                    }
                }
                """, imports,
            )
            // Known: next, stream, map, toList, forEach
            assertEquals("the library ${if (loaded) "is" else "isn't"} there", lombok(15, 20), said(file))
        }
        assertEquals("in the class itself", lombok(1, 1), said(PsiTreeUtil.findChildrenOfType(myFixture.findClass("shop.Order"), PsiMethod::class.java).map(CallTargets::node)))
    }

    /** However Lombok's annotation is written, on the class or on a field, in files that nobody opened. */
    fun testLombokIsKnownByItsImport() {
        fun known(name: String, annotation: String, imports: String, use: String) {
            code("$annotation public class $name { private int id; private boolean isPaid; public $name(int one, int two) { } }", imports)
            assertEquals("$annotation with $imports: $use", lombok(1, 1), said(code("public class Use$name { void go($name it) { $use } }")))
        }
        known("Whole", "@Data", "import lombok.*;", "it.getId();")
        known("Single", "@Data", "import lombok.Data;", "it.isPaid();")
        known("Full", "@lombok.Data", "", "it.setPaid(true);")
        known("Noted", "@Slf4j", "import lombok.extern.slf4j.*;", "it.log.info();")
        known("Built", "@Builder", "import lombok.Builder;", "Built.BuiltBuilder b = null; b.id(1);")
        code("@NoArgsConstructor public class Empty { public Empty(int one) { } public Empty(int one, int two) { } }", "import lombok.*;")
        assertEquals("a constructor", lombok(1, 1), said(code("public class UseEmpty { void go() { new Empty(); } }")))
        code("public class Buyer { @lombok.Getter private String name; }")
        assertEquals("on a field", lombok(1, 1), said(code("public class UseBuyer { void go(Buyer it) { it.getName(); } }")))
        assertEquals("super()", lombok(1, 1), said(code("public class Less extends Empty { Less() { super(); } }")))
    }

    /** An annotation called `Data` that is somebody else's. */
    fun testAnotherAnnotationOfThatName() {
        code("@Data public class Order { @Getter private int id; }", "import com.acme.Data;\nimport com.acme.Getter;\nimport lombok.Builder;")
        assertEquals(cantTell(1, 1, "Orders.go"), said(code("public class Orders { void go(Order it) { it.getId(); } }")))
    }

    fun testAConstructorThatLombokWritesForTheParent() {
        code(order, imports)
        val file = code("public class Rush extends Order { Rush(Buyer buyer) { super(1, true, true, buyer); } Rush() { this(null); } }")
        assertEquals(lombok(1, 2), said(file))
    }

    fun testATypeParameterOfAClassThatIsMissing() {
        val file = code("public class Orders<T extends Engine> { T one; void go() { one.start(); } <R extends Runnable> void run(R r) { r.run(); } }", "import com.acme.Engine;")
        assertEquals(needs("the class Engine", 1, 2), said(file))
    }

    /** With the plugin on, a call that is wrong for another reason isn't Lombok's. */
    fun testLombokIsNotNamedForWhatItDoesNotWrite() {
        code(order, imports)
        code("@Data public class Card extends Base { private int id; }", "import lombok.Data;\nimport com.acme.Base;")
        val file = code("public class Orders { void go(Order order, Card card) { order.cancel(); card.load(); } }")
        assertEquals(
            needs("the class Base", 1, 2) + "1 of 2 calls: IntelliJ can't tell what it runs, so that isn't shown. It is in Orders.go",
            said(file),
        )
    }

    /** What the plugin writes, it knows. */
    fun testLombokWithItsPluginOn() {
        val lombok = object : PsiAugmentProvider() {
            override fun <T : PsiElement> getAugments(element: PsiElement, type: Class<T>, nameHint: String?): List<T> {
                if (type != PsiMethod::class.java || (element as? PsiClass)?.name != "Order") return emptyList()
                return listOf(type.cast(LightMethodBuilder(element.manager, JavaLanguage.INSTANCE, "getId").setMethodReturnType(PsiTypes.intType()).addModifier(PsiModifier.PUBLIC).setContainingClass(element)))
            }
        }
        PsiAugmentProvider.EP_NAME.point.registerExtension(lombok, testRootDisposable)
        code(order, imports)
        assertEquals(emptyList<String>(), said(code("public class Orders { int go(Order order) { return order.getId() + order.next(); } }")))
    }

    /** Nothing in the code says why: then no cause is made up. `a(2)` is a step: there is only one `a`. */
    fun testACallThatIsWrong() {
        val file = code("public class Orders { void a() { gone(); } void b(Orders o) { o.lost(1); a(2); a(); } }")
        assertEquals(cantTell(2, 4, "Orders.a"), said(file))
    }

    /** A name in small letters is no class, one in capitals only if it is imported, and an import that is there isn't to blame. */
    fun testNoClassIsMadeUp() {
        val file = code("public class Orders { void go() { gone.start(); LOG.info(); missing(); Math.gone(); } }", "import static java.lang.Math.*;\nimport static java.util.Map.entry;")
        assertEquals(cantTell(4, 4, "Orders.go"), said(file))
    }

    /** Two files of one name, and each has its own calls. */
    fun testFilesOfOneName() {
        val here = code("public class Orders { void a() { Engine.a(); } }", "import com.acme.Engine;")
        val there = myFixture.addFileToProject("workshop/Orders.java", "package workshop;\npublic class Orders { void b() { com.acme.Wheel.b(); com.acme.Wheel.b(); } }") as PsiJavaFile
        assertEquals(needs("the classes Wheel and Engine", 3, 3), said(here, there))
        val steps = PsiTreeUtil.findChildrenOfType(there, PsiMethod::class.java).map { FlowStep(CallTargets.node(it), null, emptyList()) }
        assertEquals("only the file that has a line of its own is left out", needs("the class Wheel", 2, 2), UnknownCalls(project).lines(steps, saidElsewhere = setOf("shop/Orders.java")))
    }

    /** The row says of a changed file with syntax errors that it can't be trusted: that isn't said twice. */
    fun testAFileWithSyntaxErrorsIsSaidElsewhere() {
        val broken = code("public class Orders { void a() { gone(); } void b( { a() } }")
        val steps = PsiTreeUtil.findChildrenOfType(broken, PsiMethod::class.java).map { FlowStep(CallTargets.node(it), null, emptyList()) }
        assertEquals(emptyList<String>(), UnknownCalls(project).lines(steps, saidElsewhere = setOf("shop/Orders.java")))
        assertTrue(UnknownCalls(project).lines(steps).single().endsWith("The first is in Orders.a") || UnknownCalls(project).lines(steps).single().endsWith("It is in Orders.a"))
    }

    fun testFieldsAndInitializers() {
        val file = code("public class Orders { int size = Engine.size(); static { Engine.start(); } { Engine.stop(); } int none; }", "import com.acme.Engine;")
        assertEquals(needs("the class Engine", 3, 3), said(file))
        val size = PsiTreeUtil.findChildrenOfType(file, PsiField::class.java).first()
        assertEquals(needs("the class Engine", 1, 1), said(listOf(node(size))))
    }

    /** `47,077`, not `47077`, whatever the computer's language is. */
    fun testLargeNumbers() {
        val file = code("public class Orders { void go(List<String> names) { Engine.run(); ${"names.size(); ".repeat(1_233)} } }", "import com.acme.Engine;")
        val before = java.util.Locale.getDefault()
        try {
            java.util.Locale.setDefault(java.util.Locale.GERMANY)
            assertEquals("1 of 1,234 calls needs the class Engine", ReadAction.compute<List<String>, Throwable> { said(file) }.single().substringBefore(", which"))
        } finally {
            java.util.Locale.setDefault(before)
        }
    }
}
