package io.github.ravivarmachaluvadi.reviewbuddy.testing

import com.intellij.openapi.application.WriteAction
import com.intellij.openapi.module.JavaModuleType
import com.intellij.openapi.module.Module
import com.intellij.openapi.module.ModuleManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.project.RootsChangeRescanningInfo
import com.intellij.openapi.roots.DependencyScope
import com.intellij.openapi.roots.ModuleRootModificationUtil
import com.intellij.openapi.roots.OrderEnumerationHandler
import com.intellij.openapi.roots.ex.ProjectRootManagerEx
import com.intellij.openapi.util.Disposer
import com.intellij.psi.PsiJavaFile
import com.intellij.testFramework.ExtensionTestUtil
import com.intellij.testFramework.IdeaTestUtil
import com.intellij.testFramework.fixtures.DefaultLightProjectDescriptor
import com.intellij.testFramework.fixtures.LightJavaCodeInsightFixtureTestCase
import org.jetbrains.jps.model.java.JavaSourceRootType
import java.util.function.Supplier

/**
 * Tests in a project with several modules: a test runs with its own module's class path, so it can't run a class of a module that its own
 * one doesn't depend on, whatever interface it calls (Camunda #54108: 25 tests of the stream platform were listed for code of the engine).
 */
class TestFinderModulesTest : LightJavaCodeInsightFixtureTestCase() {

    override fun getProjectDescriptor() = MODULES

    override fun setUp() {
        super.setUp()
        add("base/main/Text.java", "public class Text { public static String clean(String s) { return s; } }")
        add("stream/main/Step.java", "public interface Step { void run(); }")
        add("stream/main/Runner.java", "public class Runner { Step step; public void all() { step.run(); } }")
        add("stream/test/RunnerTest.java", "class RunnerTest { @Test void runs() { new Runner().all(); } }")
    }

    private fun add(path: String, code: String) =
        myFixture.addFileToProject(path.replaceAfterLast('/', "shop/" + path.substringAfterLast('/')), "package shop; $code") as PsiJavaFile

    private fun correlate(module: String) = add("$module/main/Correlate.java", "public class Correlate implements Step { public void run() { Text.clean(\"\"); } }")

    private fun found(file: PsiJavaFile, name: String): String = TestFinder(project).find(file.classes.single().methods.single { it.name == name })
        .let { result -> if (result.found) "${result.steps}: ${result.tests.joinToString(", ") { it.display }}" else "none" }

    fun testATestThatDoesNotHaveTheClassCannotRunIt() {
        val run = correlate("engine")
        assertEquals("the stream's module doesn't have the engine", "none", found(run, "run"))
        // The engine's own test is a call farther away
        add("engine/main/Engine.java", "public class Engine { public void handle() { new Runner().all(); } }")
        add("engine/test/EngineTest.java", "class EngineTest { @Test void handles() { new Engine().handle(); } }")
        assertEquals("3: EngineTest.handles", found(run, "run"))
    }

    fun testNorWhatOnlyThatClassCalls() {
        val text = add("base/main/Words.java", "public class Words { public static void count() { } }")
        add("engine/main/Count.java", "public class Count implements Step { public void run() { Words.count(); } }")
        assertEquals("the stream has Words, but not what calls it", "none", found(text, "count"))
        add("stream/main/Direct.java", "public class Direct implements Step { public void run() { Words.count(); } }")
        assertEquals("3: RunnerTest.runs", found(text, "count"))
    }

    /** Maven's `<scope>runtime</scope>`, Gradle's `runtimeOnly`: the test's code can't name the class, but it is there when it runs. */
    fun testAClassThatIsThereOnlyWhenTheTestRuns() {
        val run = correlate("engine")
        add("app/test/AppTest.java", "class AppTest { @Test void starts() { new Runner().all(); } }")
        assertEquals("2: AppTest.starts", found(run, "run"))
    }

    fun testADependencyOfTheTestsAProvidedOneAndOneThroughAnotherModule() {
        val run = correlate("engine")
        for (module in listOf("check", "plug", "far")) {
            val name = module.replaceFirstChar(Char::uppercase) + "Test"
            val test = add("$module/test/$name.java", "class $name { @Test void starts() { new Runner().all(); } }")
            assertEquals("2: $name.starts", found(run, "run"))
            WriteAction.run<Throwable> { test.virtualFile.delete(this) }
        }
    }

    /** Gradle's import makes a module of each source set: the tests' depends on the main code's. */
    fun testGradlesSourceSets() {
        val run = add("shop.main/main/Late.java", "public class Late implements Step { public void run() { } }")
        add("shop.test/test/LateTest.java", "class LateTest { @Test void runs() { new Runner().all(); } }")
        assertEquals("2: LateTest.runs", found(run, "run"))
    }

    /** As Maven's import has it: each module lists all it needs itself, and another module's test code only when that is asked for (a test-jar). */
    fun testAHelperInAnotherModulesTests() {
        val likeMaven = Disposer.newDisposable()
        try {
            ExtensionTestUtil.maskExtensions(OrderEnumerationHandler.EP_NAME, listOf(LikeMaven), likeMaven)
            rootsChanged()
            val run = correlate("engine")
            add("engine/test/Helper.java", "public class Helper { public static void start() { new Runner().all(); } }")
            add("jar/test/JarTest.java", "class JarTest { @Test void starts() { Helper.start(); } }")
            assertEquals("3: JarTest.starts", found(run, "run"))
            // The same with a module that is there only at run time
            add("app/test/AppTest.java", "class AppTest { @Test void starts() { new Runner().all(); } }")
            assertEquals("2: AppTest.starts", found(run, "run"))
        } finally {
            Disposer.dispose(likeMaven)
            rootsChanged()
        }
    }

    /** What a build's import does at its end. Not inside the test: JUnit takes a hidden method named after a test for one. */
    private fun rootsChanged() = WriteAction.run<Throwable> { ProjectRootManagerEx.getInstanceEx(project).makeRootsChange({ }, RootsChangeRescanningInfo.TOTAL_RESCAN) }

    /** Two modules with a class of one name (hawkbit): the changed one is found by its name, so the tests of either count. */
    fun testAClassThatTwoModulesHave() {
        val one = correlate("engine")
        correlate("cloud")
        add("cloud/test/CloudTest.java", "class CloudTest { @Test void runs() { new Runner().all(); } }")
        assertEquals("2: CloudTest.runs", found(one, "run"))
    }

    private object LikeMaven : OrderEnumerationHandler.Factory() {
        override fun isApplicable(module: Module) = true
        override fun createHandler(module: Module) = object : OrderEnumerationHandler() {
            override fun shouldAddRuntimeDependenciesToTestCompilationClasspath() = true
            override fun shouldIncludeTestsFromDependentModulesToTestClasspath() = false
            override fun shouldProcessDependenciesRecursively() = false
        }
    }

    private companion object {
        /** Modules can't be added while such a test runs, so they come with the project, inside its own source folder. */
        val MODULES = object : DefaultLightProjectDescriptor(Supplier { IdeaTestUtil.getMockJdk21() }) {
            override fun setUpProject(project: Project, handler: SetupHandler) {
                super.setUpProject(project, handler)
                val base = module(project, "base")
                val stream = module(project, "stream", base)
                val engine = module(project, "engine", base, stream)
                module(project, "cloud", base, stream)
                val app = module(project, "app", base, stream)
                ModuleRootModificationUtil.addDependency(app, engine, DependencyScope.RUNTIME, false)
                module(project, "far", base, stream, app)
                ModuleRootModificationUtil.addDependency(module(project, "check", base, stream), engine, DependencyScope.TEST, false)
                ModuleRootModificationUtil.addDependency(module(project, "plug", base, stream), engine, DependencyScope.PROVIDED, false)
                module(project, "shop.test", base, stream, module(project, "shop.main", base, stream))
                val jar = module(project, "jar", base, stream, engine)
                ModuleRootModificationUtil.addDependency(jar, engine, DependencyScope.TEST, false, true)
            }

            private fun module(project: Project, name: String, vararg uses: Module): Module {
                val module = WriteAction.compute<Module, Throwable> { ModuleManager.getInstance(project).newNonPersistentModule(name, JavaModuleType.getModuleType().id) }
                ModuleRootModificationUtil.updateModel(module) { model ->
                    model.sdk = sdk
                    model.addContentEntry("temp:///src/$name").apply {
                        addSourceFolder("temp:///src/$name/main", JavaSourceRootType.SOURCE)
                        addSourceFolder("temp:///src/$name/test", JavaSourceRootType.TEST_SOURCE)
                    }
                    uses.forEach(model::addModuleOrderEntry)
                }
                return module
            }
        }
    }
}
