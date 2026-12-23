import org.jetbrains.intellij.platform.gradle.IntelliJPlatformType
import org.jetbrains.intellij.platform.gradle.TestFrameworkType
import org.jetbrains.intellij.platform.gradle.tasks.VerifyPluginTask
import org.jetbrains.kotlin.gradle.dsl.JvmDefaultMode
import org.jetbrains.kotlin.gradle.dsl.KotlinVersion

// "Review Buddy AI", the optional add-on. It needs Review Buddy; Review Buddy knows nothing about it
plugins {
    id("org.jetbrains.kotlin.jvm")
    id("org.jetbrains.intellij.platform")
}

group = providers.gradleProperty("pluginGroup").get()
version = providers.gradleProperty("pluginVersion").get()

// Outside OneDrive, like Review Buddy's own output (see the main build file)
val outsideOneDrive: File? = System.getenv("LOCALAPPDATA")?.let { file("$it/ReviewBuddy") }
outsideOneDrive?.let { layout.buildDirectory = it.resolve("build-ai") }

kotlin {
    jvmToolchain(21)
    compilerOptions {
        jvmDefault.set(JvmDefaultMode.NO_COMPATIBILITY)
        // What IntelliJ 2025.2 has. Suspend functions compiled for Kotlin 2.4 carry debug data its library refuses ("Debug
        // metadata version mismatch"): with IntelliJ's coroutine debugging on, a tool that has to wait never answers
        languageVersion.set(KotlinVersion.KOTLIN_2_2)
        apiVersion.set(KotlinVersion.KOTLIN_2_2)
    }
    sourceSets.test { kotlin.srcDir("../src/test/shared") }
}

dependencies {
    testImplementation("junit:junit:4.13.2")

    intellijPlatform {
        intellijIdeaCommunity(providers.gradleProperty("platformVersion"))
        // The MCP server is optional for the add-on (plugin.xml): only FlowToolset uses it
        bundledPlugins("com.intellij.java", "Git4Idea", "com.intellij.mcpServer")
        localPlugin(project(":"))
        testFramework(TestFrameworkType.Platform)
        testFramework(TestFrameworkType.Plugin.Java)
    }
}

intellijPlatform {
    projectName = "ReviewBuddyAI"
    pluginConfiguration {
        version = providers.gradleProperty("pluginVersion")
        ideaVersion {
            sinceBuild = providers.gradleProperty("pluginSinceBuild")
            untilBuild = provider { null }
        }
    }
    pluginVerification {
        ides {
            create(IntelliJPlatformType.IntellijIdeaCommunity, "2025.2.6")
            create(IntelliJPlatformType.IntellijIdea, "2026.2.5")
        }
    }
    outsideOneDrive?.let { sandboxContainer = layout.projectDirectory.dir(it.resolve("sandbox-ai").absolutePath) }
}

tasks {
    test {
        dependsOn(":springStubsClasses")
        systemProperty("reviewbuddy.springStubs", rootProject.layout.buildDirectory.dir("classes/java/springStubs").get().asFile.absolutePath)
    }

    // `./gradlew runIde` means Review Buddy alone; without this it would open a second sandbox for the add-on
    runIde { enabled = false }
}

// ./gradlew runIdeWithAi: a sandbox with both plugins, with settings of its own; takes -PopenProject=<folder> too
intellijPlatformTesting {
    runIde.register("runIdeWithAi") {
        task {
            autoReload = false // see sandboxDefaults() in the main build file
            providers.gradleProperty("openProject").orNull?.let { args(it) }
            jvmArgs(
                "-Djb.consents.confirmation.enabled=false",
                "-Djb.privacy.policy.text=<!--999.999-->",
                "-Didea.trust.all.projects=true",
            )
        }
    }
}

// The verifier can't look up Review Buddy, which isn't published: on the add-on alone it says "1 missing mandatory
// dependency", checks none of the calls into Review Buddy, and the build still passes. So it gets both zips, one process
// per IDE side by side (each needs a home folder of its own), and anything but "Compatible" fails the build.
val verifyPlugin = tasks.named<VerifyPluginTask>("verifyPlugin")
val pluginZips = files(tasks.named("buildPlugin"), project(":").tasks.named("buildPlugin"))
val verifyWithReviewBuddy = listOf("2025.2.6", "2026.2.5").mapIndexed { index, ide ->
    val folder = layout.buildDirectory.dir("verify-with-review-buddy/$ide")
    val ideFolders = files(provider { verifyPlugin.get().ides }) // not verifyPlugin.map: that would wait for the task itself
    tasks.register<JavaExec>("verifyOn$ide") {
        description = "Checks the add-on together with Review Buddy on IntelliJ IDEA $ide"
        group = "verification"
        javaLauncher = javaToolchains.launcherFor { languageVersion = JavaLanguageVersion.of(21) }
        classpath = configurations["intellijPluginVerifier"]
        mainClass = "com.jetbrains.pluginverifier.PluginVerifierMain"
        maxHeapSize = "2g"
        inputs.files(pluginZips, ideFolders)
        outputs.dir(folder)
        val zips = pluginZips
        val out = folder.get().asFile
        systemProperty("plugin.verifier.home.dir", out.resolve("home").absolutePath)
        argumentProviders.add(CommandLineArgumentProvider {
            listOf("check-plugin", "@${out.resolve("plugins.txt")}", ideFolders.files.elementAt(index).absolutePath, "-offline", "-verification-reports-dir", out.resolve("reports").absolutePath)
        })
        doFirst {
            out.deleteRecursively()
            out.mkdirs()
            out.resolve("plugins.txt").writeText(zips.files.joinToString("\n") { it.absolutePath })
        }
        doLast {
            val verdicts = out.resolve("reports").walk().filter { it.name == "verification-verdict.txt" }.associate { it.parentFile.parentFile.name to it.readText().trim() }
            verdicts.forEach { (plugin, verdict) -> println("$plugin on $ide: $verdict") }
            if (verdicts.size != 2 || verdicts.values.any { it != "Compatible" }) throw GradleException("Expected 2 plugins Compatible with $ide, got $verdicts")
        }
    }
}
verifyPlugin {
    dependsOn(verifyWithReviewBuddy)
    onlyIf("the add-on is verified together with Review Buddy instead") { false }
}
