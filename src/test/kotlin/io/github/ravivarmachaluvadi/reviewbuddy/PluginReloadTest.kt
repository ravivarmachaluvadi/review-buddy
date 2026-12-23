package io.github.ravivarmachaluvadi.reviewbuddy

import com.intellij.ide.plugins.DynamicPlugins
import com.intellij.ide.plugins.IdeaPluginDescriptorImpl
import com.intellij.ide.plugins.PluginManagerCore
import com.intellij.openapi.application.PathManager
import com.intellij.openapi.extensions.PluginId
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import io.github.ravivarmachaluvadi.reviewbuddy.ui.DiagramPanel
import java.nio.file.Files
import java.util.jar.JarFile
import kotlin.io.path.invariantSeparatorsPathString
import kotlin.io.path.isDirectory
import kotlin.io.path.relativeTo

/**
 * Installing, updating and running without JCEF (phase 4j-4), as far as a headless IDE can tell. Whether an open Review
 * Buddy really lets go of its classes when it is updated is checked in `runIde`.
 */
class PluginReloadTest : BasePlatformTestCase() {

    /** An extension point IntelliJ can't add to while running would make every install and update ask for a restart. */
    fun testIntelliJCanLoadAndUnloadThePluginWithoutARestart() {
        val plugin = PluginManagerCore.getPlugin(PluginId.getId("io.github.ravivarmachaluvadi.reviewbuddy")) as? IdeaPluginDescriptorImpl
        assertNotNull("the plugin must be loaded in the test IDE", plugin)
        assertNull(DynamicPlugins.checkCanUnloadWithoutRestart(plugin!!))
    }

    /**
     * From 2026.2 JCEF is a plugin that can be disabled, and then its classes are not there at all. Only the browser host
     * may need them: a class of ours that can't be loaded would take the whole tool window with it, not only the diagram.
     */
    fun testEverythingButTheBrowserHostLoadsWithoutJcef() {
        val names = pluginClasses()
        assertTrue("only ${names.size} classes found", names.size > 300)
        val loader = WithoutJcef(names.toSet())
        val failures = names.filterNot { BROWSER_HOST in it }.mapNotNull { name ->
            try {
                Class.forName(name, true, loader)
                null
            } catch (e: LinkageError) {
                "$name: $e"
            }
        }
        assertEquals("", failures.joinToString("\n"))
    }

    fun testWithoutJcefTheTabsAreToldToShowTheText() {
        val pages = Class.forName("$PACKAGE.ui.DiagramPages", true, WithoutJcef(pluginClasses().toSet()))
        val answer = pages.getMethod("jcefAvailable").apply { isAccessible = true }.invoke(pages.getField("INSTANCE").apply { isAccessible = true }.get(null))
        assertEquals(false, answer)
    }

    /** Loads the plugin's classes itself, and says JCEF's don't exist; everything else comes from the test IDE. */
    private class WithoutJcef(private val ours: Set<String>) : ClassLoader(PluginReloadTest::class.java.classLoader) {
        override fun loadClass(name: String, resolve: Boolean): Class<*> = synchronized(getClassLoadingLock(name)) {
            if (name.startsWith("com.intellij.ui.jcef.") || name.startsWith("org.cef.")) throw ClassNotFoundException(name)
            if (name !in ours) return super.loadClass(name, resolve)
            findLoadedClass(name) ?: parent.getResourceAsStream(name.replace('.', '/') + ".class")!!.use { it.readBytes() }
                .let { defineClass(name, it, 0, it.size) }
        }
    }

    /** Every class of the plugin (not the tests'), by name: from the folder or the jar [DiagramPanel] came from. */
    private fun pluginClasses(): List<String> {
        val home = PathManager.getJarForClass(DiagramPanel::class.java)!!
        val files = if (home.isDirectory()) {
            Files.walk(home).use { all -> all.map { it.relativeTo(home).invariantSeparatorsPathString }.toList() }
        } else {
            JarFile(home.toFile()).use { jar -> jar.entries().asSequence().map { it.name }.toList() }
        }
        return files.filter { it.endsWith(".class") && it.startsWith(PACKAGE.replace('.', '/')) }.map { it.removeSuffix(".class").replace('/', '.') }.sorted()
    }

    private companion object {
        const val PACKAGE = "io.github.ravivarmachaluvadi.reviewbuddy"
        const val BROWSER_HOST = "ui.FlowLensBrowser"
    }
}
