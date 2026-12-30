package io.github.ravivarmachaluvadi.reviewbuddy.ai

import com.intellij.openapi.diagnostic.Logger
import com.intellij.testFramework.PlatformTestUtil
import com.intellij.testFramework.TestLoggerFactory
import java.nio.file.Files

/**
 * The tests' log with everything written until now. IntelliJ writes it in the background, line after line: a key that got into it a moment ago
 * may not be in the file yet, so a line of our own is written last and waited for.
 */
internal fun wholeLog(): String {
    val marker = "marker-${System.nanoTime()}"
    Logger.getInstance("wholeLog").info(marker)
    var log = ""
    PlatformTestUtil.waitWithEventsDispatching("the marker isn't in the log", { log = Files.readString(TestLoggerFactory.getTestLogDir().resolve("idea.log")); marker in log }, 20)
    return log
}
