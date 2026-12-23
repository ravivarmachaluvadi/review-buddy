import org.jetbrains.intellij.platform.gradle.extensions.intellijPlatform

rootProject.name = "ReviewBuddy"

pluginManagement {
    plugins {
        id("org.jetbrains.kotlin.jvm") version "2.4.21"
    }
}

plugins {
    // Downloads JDK 21 for the build if it is missing (the PATH has JDK 25; IntelliJ 2025.2 runs on 21)
    id("org.gradle.toolchains.foojay-resolver-convention") version "1.0.0"
    id("org.jetbrains.intellij.platform.settings") version "2.20.1"
}

@Suppress("UnstableApiUsage")
dependencyResolutionManagement {
    repositories {
        mavenCentral()
        intellijPlatform {
            defaultRepositories()
        }
    }
}

// "Review Buddy AI": a second, optional plugin with a zip of its own
include("ai")
