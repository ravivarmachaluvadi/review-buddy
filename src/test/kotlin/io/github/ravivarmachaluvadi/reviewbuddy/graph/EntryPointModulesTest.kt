package io.github.ravivarmachaluvadi.reviewbuddy.graph

import com.intellij.openapi.application.WriteAction
import com.intellij.openapi.module.JavaModuleType
import com.intellij.openapi.module.Module
import com.intellij.openapi.module.ModuleManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.roots.ModuleRootModificationUtil
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.psi.JavaPsiFacade
import com.intellij.psi.PsiJavaFile
import com.intellij.psi.search.GlobalSearchScope
import com.intellij.testFramework.IdeaTestUtil
import com.intellij.testFramework.fixtures.DefaultLightProjectDescriptor
import com.intellij.testFramework.fixtures.LightJavaCodeInsightFixtureTestCase
import io.github.ravivarmachaluvadi.reviewbuddy.psi.ChangeKind
import io.github.ravivarmachaluvadi.reviewbuddy.psi.ChangedMember
import io.github.ravivarmachaluvadi.reviewbuddy.psi.MemberLocator
import io.github.ravivarmachaluvadi.reviewbuddy.psi.MemberType
import org.jetbrains.jps.model.java.JavaSourceRootType
import java.util.function.Supplier

/** A project with several modules (phase 7h). A module counts once its source folder is there, so each test uses those it needs. */
class EntryPointModulesTest : LightJavaCodeInsightFixtureTestCase() {

    override fun getProjectDescriptor() = SEVERAL

    private fun app(folder: String, cls: String = "App"): VirtualFile =
        myFixture.addFileToProject("$folder/shop/$cls.java", "package shop; public class $cls { public static void main(String[] a) { } }").virtualFile

    fun testEachModulesOwnAndTheNameWithoutGradlesMain() {
        val orders = app("orders/src")
        val billing = app("billing/src")
        val list = ProjectEntryPoints(project).find()
        assertEquals("one class name in two modules is two places", listOf("billing" to billing.path, "shop.orders" to orders.path), list.found.map { it.module to it.method.filePath })
        assertEquals("these two and the tests' own", 3, list.modules)
        for ((entry, file) in list.found.zip(listOf(billing, orders)))
            assertEquals("the one of its own module", file, ProjectEntryPoints(project).locate(entry.method)?.containingFile?.virtualFile)
    }

    /** One full class name in two modules (phase 7k): which of the two runs depends on the build, so both are named, each with its module. */
    fun testOneClassInTwoModulesIsNamedWithTheModule() {
        for (folder in listOf("orders/src", "billing/src")) myFixture.addFileToProject("$folder/shop/Entity.java", "package shop; public class Entity implements Named { public String name() { return \"$folder\"; } }")
        myFixture.addFileToProject("billing/src/shop/Named.java", "package shop; public interface Named { String name(); }")
        myFixture.addFileToProject("billing/src/shop/Web.java", "package shop; public class Web { String run(Named named) { return named.name(); } }")
        val run = JavaPsiFacade.getInstance(project).findClass("shop.Web", GlobalSearchScope.projectScope(project))!!.methods.single()
        val graph = CallGraphBuilder(project)
        assertEquals(listOf("Entity.name"), graph.calleesDown(run).map { it.method.display })
        assertEquals(listOf("one of these runs: Entity in billing, Entity in shop.orders"), graph.conditions.values.flatten().flatten().map { it.full })
    }

    fun testAModuleOfTestsDoesNotCount() {
        app("billing/src")
        app("checks/src")
        val list = ProjectEntryPoints(project).find()
        assertEquals(listOf("billing"), list.found.map { it.module })
        assertEquals("billing and the tests' own", 2, list.modules)
    }

    /** Gradle's import makes `app/src/main` the module's folder, so a path inside the module no longer says `src/main`. */
    fun testAMainClassNamedLikeATestIsMainCodeAlsoAfterGradlesImport() {
        app("app/src/main/java", "LoadTest")
        assertEquals(listOf("main LoadTest" to "app"), ProjectEntryPoints(project).find().found.map { it.entryPoint.label to it.module })
    }

    /** The same class twice in one module, as a folder opened without its build has it. */
    fun testTheSameClassTwiceInOneModule() {
        val both = listOf(app("one"), app("two"))
        assertEquals(both.map { it.path }, ProjectEntryPoints(project).find().found.map { it.method.filePath })
    }

    /** One flow over two modules (phase 7j): the entry point is in one, the changed method in the other. */
    fun testAFlowGoesFromOneModuleIntoAnother() {
        myFixture.addFileToProject("billing/src/shop/Invoice.java", "package shop; public class Invoice { public int total() { return tax(); } int tax() { return 1; } }")
        myFixture.addFileToProject("orders/src/shop/App.java", "package shop; public class App { public static void main(String[] a) { new Invoice().total(); } }")
        val invoice = JavaPsiFacade.getInstance(project).findClass("shop.Invoice", GlobalSearchScope.projectScope(project))!!
        val paths = CallGraphBuilder(project).callersUp(invoice.methods.single { it.name == "tax" }).entryPaths
        assertEquals(listOf("main App: App.main → Invoice.total → Invoice.tax"), paths.map { path -> "${path.entryPoint.label}: ${path.methods.joinToString(" → ") { it.display }}" })
        val main = JavaPsiFacade.getInstance(project).findClass("shop.App", GlobalSearchScope.projectScope(project))!!.methods.single()
        assertTrue(CallGraphBuilder(project).calleesDown(main).any { it.method.display == "Invoice.total" })
    }

    /** Of two classes with one full name always the same one, in whatever order IntelliJ indexed them (hawkbit #2833). */
    fun testWhichOfTwoClassesOfOneNameIsFollowedDoesNotDependOnTheIndex() {
        fun entity(folder: String) = myFixture.addFileToProject("$folder/shop/Entity.java", "package shop; public class Entity implements Named { public String name() { return \"$folder\"; } }").virtualFile.path
        myFixture.addFileToProject("shop/Named.java", "package shop; public interface Named { String name(); }")
        myFixture.addFileToProject("shop/Web.java", "package shop; public class Web { String run(Named named) { return named.name(); } }")
        val paths = listOf("m", "z", "c", "y", "a", "k").map(::entity)
        val key = "shop.Entity#name()"
        val member = ChangedMember(MemberType.METHOD, "shop.Entity", "name", "name()", key, ChangeKind.MODIFIED, 0, 0)
        assertEquals(paths.min(), MemberLocator.findInProject(project, member)?.containingFile?.virtualFile?.path)
        val run = JavaPsiFacade.getInstance(project).findClass("shop.Web", GlobalSearchScope.projectScope(project))!!.methods.single()
        assertEquals(listOf(paths.min()), CallGraphBuilder(project).calleesDown(run).filter { it.method.key == key }.map { it.method.filePath })
    }

    /**
     * A child's parent that two modules have (hawkbit: the class above all entities, once for EclipseLink and once for Hibernate). IntelliJ takes one of
     * them for the parent, on Linux another one than on Windows; what calls the child's method calls it in both.
     */
    fun testWhatCallsAParentThatTwoModulesHaveIsFoundForBoth() {
        fun code(path: String, text: String) = myFixture.addFileToProject(path, "package shop; $text") as PsiJavaFile
        val parents = listOf("orders/src", "billing/src").map {
            code("$it/shop/Base.java", "public abstract class Base { public void save() { step(); } public void step() { int a = 1; } }")
        }
        code("orders/src/shop/Child.java", "public class Child extends Base { }")
        code("orders/src/shop/Late.java", "public class Late extends Base { public void save() { super.save(); } }")
        code("orders/src/shop/Other.java", "public class Other extends Base { public void step() { int a = 2; } }")
        code("orders/src/shop/Last.java", "public class Last extends Base { public void save() { super.save(); } public void step() { int a = 3; } }")
        code("orders/src/shop/Calls.java", """public class Calls {
            Child child; Base any;
            void made() { new Child().save(); } void kept() { Child it = new Child(); it.save(); } void held() { child.save(); } void wide() { any.save(); }
        }""")
        code("orders/src/shop/App.java", "public class App { public static void main(String[] a) { new Child().save(); } }")
        code("orders/src/shop/Night.java", "public class Night { public static void main(String[] a) { new Late().save(); } }")
        for (parent in parents) {
            fun method(name: String) = parent.classes.single().methods.single { it.name == name }
            val graph = CallGraphBuilder(project)
            val save = graph.callers(CallGraphBuilder.MethodCode(method("save"))).map { it.code.node.display }.sorted()
            assertEquals(parent.virtualFile.path, listOf("App.main", "Calls.held", "Calls.kept", "Calls.made", "Calls.wide", "Last.save", "Late.save"), save)
            val found = CallGraphBuilder(project).callersUp(method("step")).entryPaths
            val ways = found.map { path -> path.methods.joinToString(" → ") { it.display } }.sorted()
            assertEquals(parent.virtualFile.path, listOf("App.main → Base.save → Base.step", "Night.main → Late.save → Base.save → Base.step"), ways)
            // Which object it is stays known, whichever of the two the way goes through
            assertEquals(parent.virtualFile.path, listOf(listOf("", "shop.Child", "shop.Child"), listOf("", "shop.Late", "shop.Late", "shop.Late")), found.map { it.objects }.sortedBy { it.size })
        }
        // `save()` is written twice, so there are two calls of `step()`; each runs on a child that keeps `save()`, and on one that hands over to it
        for (child in listOf("Other", "Last")) {
            val step = JavaPsiFacade.getInstance(project).findClass("shop.$child", GlobalSearchScope.projectScope(project))!!.methods.single { it.name == "step" }
            val callers = CallGraphBuilder(project).callers(CallGraphBuilder.MethodCode(step))
            assertEquals(child, listOf("Base.save: 2"), callers.map { "${it.code.node.display}: ${it.references.size}" })
        }
    }

    /** The same for the controllers behind an interface that has the address: two of one name come in the same order every time. */
    fun testControllersOfOneNameComeInOneOrder() {
        for (name in listOf("GetMapping", "RestController"))
            myFixture.addFileToProject("org/springframework/web/bind/annotation/$name.java", "package org.springframework.web.bind.annotation; public @interface $name { String[] value() default {}; }")
        val import = "package shop; import org.springframework.web.bind.annotation.*;"
        myFixture.addFileToProject("shop/Api.java", "$import public interface Api { @GetMapping(\"/name\") String name(); }")
        val paths = listOf("m", "z", "c", "y", "a", "k").map { folder ->
            myFixture.addFileToProject("$folder/shop/Web.java", "$import @RestController public class Web implements Api { public String name() { return \"$folder\"; } }").virtualFile.path
        }
        val name = JavaPsiFacade.getInstance(project).findClass("shop.Api", GlobalSearchScope.projectScope(project))!!.methods.single()
        assertEquals(paths.sorted(), EntryPointDetector.servedBy(name).map { it.second.containingFile.virtualFile.path })
    }

    private companion object {
        /** Modules can't be added while such a test runs, so they come with the project, inside its own source folder. */
        val SEVERAL = object : DefaultLightProjectDescriptor(Supplier { IdeaTestUtil.getMockJdk21() }) {
            override fun setUpProject(project: Project, handler: SetupHandler) {
                super.setUpProject(project, handler)
                add(project, "shop.orders.main", "orders", "orders/src")
                add(project, "billing", "billing", "billing/src")
                add(project, "checks", "checks", "checks/src", JavaSourceRootType.TEST_SOURCE)
                add(project, "app.main", "app/src/main", "app/src/main/java")
                val modules = ModuleManager.getInstance(project)
                ModuleRootModificationUtil.addDependency(modules.findModuleByName("shop.orders.main")!!, modules.findModuleByName("billing")!!)
            }

            private fun add(project: Project, name: String, content: String, sources: String, type: JavaSourceRootType = JavaSourceRootType.SOURCE) {
                val module = WriteAction.compute<Module, Throwable> { ModuleManager.getInstance(project).newNonPersistentModule(name, JavaModuleType.getModuleType().id) }
                ModuleRootModificationUtil.updateModel(module) { model ->
                    model.sdk = sdk
                    model.addContentEntry("temp:///src/$content").addSourceFolder("temp:///src/$sources", type)
                }
            }
        }
    }
}
