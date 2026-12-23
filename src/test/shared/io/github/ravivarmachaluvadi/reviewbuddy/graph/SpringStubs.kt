package io.github.ravivarmachaluvadi.reviewbuddy.graph

import com.intellij.openapi.module.Module
import com.intellij.openapi.roots.ContentEntry
import com.intellij.openapi.roots.LanguageLevelModuleExtension
import com.intellij.openapi.roots.ModifiableRootModel
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.openapi.vfs.VfsUtil
import com.intellij.pom.java.LanguageLevel
import com.intellij.testFramework.IdeaTestUtil
import com.intellij.testFramework.LightProjectDescriptor
import com.intellij.testFramework.PsiTestUtil
import com.intellij.testFramework.fixtures.DefaultLightProjectDescriptor
import java.io.File
import java.util.function.Supplier

/**
 * Just enough of Spring for the flow tests: the annotations entry points are found by, and `CrudRepository` /
 * `JpaRepository`; and, since phase 6b, RabbitMQ's and JAX-RS's annotations and a few library types that call the
 * project's code (sources in `src/test/spring-stubs`). Gradle compiles them before the tests run and passes the folder
 * in; here they're added to the test project as a library, the way the real Spring jars are, so annotations resolve
 * to their full names and `repository.save(...)` really is outside the project.
 */
object SpringStubs {

    private val classesDir: String by lazy {
        val dir = System.getProperty("reviewbuddy.springStubs")
        check(dir != null && File(dir, "org/springframework/data/repository/CrudRepository.class").isFile) {
            "the Spring stand-ins aren't compiled (reviewbuddy.springStubs = $dir); run the tests through Gradle"
        }
        dir.replace('\\', '/')
    }

    /** Java 21 with the mock JDK, plus the stand-ins as a library. One shared instance, so test classes reuse the project. */
    val projectDescriptor: LightProjectDescriptor = object : DefaultLightProjectDescriptor(Supplier { IdeaTestUtil.getMockJdk21() }) {
        override fun configureModule(module: Module, model: ModifiableRootModel, contentEntry: ContentEntry) {
            super.configureModule(module, model, contentEntry)
            // The test IDE remembers the folder from its last run, so a stand-in added since then would not be seen
            LocalFileSystem.getInstance().refreshAndFindFileByPath(classesDir)?.let { dir ->
                VfsUtil.collectChildrenRecursively(dir) // loads the folders it remembers; the refresh skips the others
                VfsUtil.markDirtyAndRefresh(false, true, true, dir)
            }
            model.getModuleExtension(LanguageLevelModuleExtension::class.java).languageLevel = LanguageLevel.JDK_21
            PsiTestUtil.addProjectLibrary(model, "spring-stand-ins", listOf(classesDir))
        }
    }
}
