import org.jetbrains.intellij.platform.gradle.IntelliJPlatformType
import org.jetbrains.intellij.platform.gradle.TestFrameworkType
import org.jetbrains.intellij.platform.gradle.tasks.RunIdeTask
import org.jetbrains.kotlin.gradle.dsl.JvmDefaultMode

plugins {
    id("org.jetbrains.kotlin.jvm")
    id("org.jetbrains.intellij.platform")
}

group = providers.gradleProperty("pluginGroup").get()
version = providers.gradleProperty("pluginVersion").get()

// OneDrive locks files while it syncs them (two builds failed on it), so the build output and the sandbox IDE
// live in %LOCALAPPDATA%\ReviewBuddy instead of this folder
val outsideOneDrive: File? = System.getenv("LOCALAPPDATA")?.let { file("$it/ReviewBuddy") }
outsideOneDrive?.let { layout.buildDirectory = it.resolve("build") }

kotlin {
    jvmToolchain(21)
    // Test helpers the add-on's tests (ai/) use too
    sourceSets.test { kotlin.srcDir("src/test/shared") }
    compilerOptions {
        // Don't copy the platform interfaces' default methods into our classes. Those copies "use" deprecated and
        // internal methods (ToolWindowFactory.getAnchor, isApplicable, ...) and made verifyPlugin fail
        jvmDefault.set(JvmDefaultMode.NO_COMPATIBILITY)
    }
}

dependencies {
    testImplementation("junit:junit:4.13.2")

    intellijPlatform {
        intellijIdeaCommunity(providers.gradleProperty("platformVersion"))
        // Java code insight (PSI for .java files) and git integration are both bundled with the IDE
        bundledPlugins("com.intellij.java", "Git4Idea", "org.jetbrains.idea.maven")
        testFramework(TestFrameworkType.Platform)
        testFramework(TestFrameworkType.Plugin.Java)
    }
}

intellijPlatform {
    pluginConfiguration {
        version = providers.gradleProperty("pluginVersion")
        ideaVersion {
            sinceBuild = providers.gradleProperty("pluginSinceBuild")
            untilBuild = provider { null }
        }
    }

    pluginVerification {
        ides {
            // The newest when 1.0.0 was made; JetBrains checks an upload against it too. The oldest we claim to support
            // (2025.2.6) and 2026.2.5 are checked in ai/build.gradle.kts, for both plugins at once: all in one process took
            // over ten minutes
            create(IntelliJPlatformType.IntellijIdea, "2026.3.2")
        }
    }

    // The sandbox IDE writes caches and indexes; keep that churn out of OneDrive too
    outsideOneDrive?.let { sandboxContainer = layout.projectDirectory.dir(it.resolve("sandbox").absolutePath) }
}

// Just enough of Spring for the flow tests (annotations, CrudRepository). Compiled here, not in the test, because the
// test runtime has no Java compiler; the tests add the compiled classes to their project as a library, like real Spring
val springStubs: SourceSet = sourceSets.create("springStubs") { java.setSrcDirs(listOf("src/test/spring-stubs")) }

tasks {
    // Our licence and those of Mermaid and what it bundles have to travel with the plugin
    processResources {
        from(layout.projectDirectory.files("LICENSE", "THIRD_PARTY_NOTICES.txt")) { into("META-INF") }
    }

    test {
        // A check on real pull requests: -PevalRepos="<folder>;<folder>" hands PublicPrReportTest the downloaded PRs
        providers.gradleProperty("evalRepos").orNull?.let { systemProperty("reviewbuddy.evalRepos", it) }
        dependsOn(springStubs.classesTaskName)
        systemProperty("reviewbuddy.springStubs", springStubs.java.destinationDirectory.get().asFile.absolutePath)
    }

    runIde { sandboxDefaults() }

    // Without this the verifier waits minutes on lookups that time out. All it loses is JetBrains' list of documented
    // API changes, whose problems it would otherwise ignore: offline is the stricter check
    verifyPlugin { offline = true }
}

// ./gradlew runIde2026: the same sandbox run on a current IntelliJ IDEA (the one verifyPlugin checks), with settings and
// caches of its own. -PwithoutJcef disables the JCEF plugin there, to see the diagram tabs' text instead
intellijPlatformTesting {
    runIde.register("runIde2026") {
        type = IntelliJPlatformType.IntellijIdea
        version = "2026.2.5"
        if (providers.gradleProperty("withoutJcef").isPresent) plugins { disablePlugin("com.intellij.modules.jcef") }
        task { sandboxDefaults() }
    }
}

fun RunIdeTask.sandboxDefaults() {
    // No live plugin reload. After a rebuild, restart the sandbox: it starts with the current jar. On Windows the running
    // sandbox keeps the plugin's jar open, so a rebuild can't replace it (phase 4j-4, 2025.2.6 and 2026.2.5), and on start
    // it took the jar built since its last session as a change, tried to swap the plugin, failed ("Failed to unload
    // modified plugins") and left Review Buddy's right-click action unregistered
    autoReload = false
    // ./gradlew runIde -PopenProject=<folder> opens that folder straight away (e.g. the demo repo)
    providers.gradleProperty("openProject").orNull?.let { args(it) }
    // Skip the first-run consent and "trust this project?" dialogs in the throwaway sandbox IDE
    jvmArgs(
        "-Djb.consents.confirmation.enabled=false",
        "-Djb.privacy.policy.text=<!--999.999-->",
        "-Didea.trust.all.projects=true",
    )
}
