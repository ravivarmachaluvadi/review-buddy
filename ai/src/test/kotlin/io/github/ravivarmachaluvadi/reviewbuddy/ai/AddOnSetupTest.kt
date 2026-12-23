package io.github.ravivarmachaluvadi.reviewbuddy.ai

import com.intellij.ide.plugins.PluginManagerCore
import com.intellij.openapi.extensions.PluginId
import com.intellij.testFramework.fixtures.BasePlatformTestCase

class AddOnSetupTest : BasePlatformTestCase() {

    fun testBothPluginsAreLoaded() {
        for (id in listOf("io.github.ravivarmachaluvadi.reviewbuddy", "io.github.ravivarmachaluvadi.reviewbuddy.ai")) {
            val plugin = PluginManagerCore.getPlugin(PluginId.getId(id))
            assertNotNull("$id must be loaded in the test IDE", plugin)
            assertTrue("$id must be enabled", PluginManagerCore.isLoaded(PluginId.getId(id)))
        }
    }
}
