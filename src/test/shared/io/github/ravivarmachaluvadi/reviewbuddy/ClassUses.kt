package io.github.ravivarmachaluvadi.reviewbuddy

import com.intellij.openapi.application.PathManager
import org.jetbrains.org.objectweb.asm.ClassReader
import java.nio.file.Files
import java.util.jar.JarFile
import kotlin.io.path.invariantSeparatorsPathString
import kotlin.io.path.isDirectory
import kotlin.io.path.readBytes
import kotlin.io.path.relativeTo

/**
 * What compiled classes use, read from the classes themselves: the hint rules name `HttpClient` in strings because they
 * look for it in the code under review, so a search of the source for words would not tell the two apart.
 */
object ClassUses {

    /** Ways out to the network: the JDK's, IntelliJ's and the usual libraries'. */
    private val network = Regex(
        "java/net/(http/|Http|URLConnection|Socket|ServerSocket|DatagramSocket|URL$)|javax/net/|java/nio/channels/(Asynchronous)?(Server)?Socket" +
            "|com/intellij/util/(io/HttpRequests|net/)|okhttp|org/apache/(http|hc)/|io/ktor/|io/netty/|org/jsoup/|java/rmi/",
    )

    /** Names an AI feature could hardly do without, in a class name or a string. */
    private val ai = Regex("openai|anthropic|claude|chatgpt|\\bgpt|ollama|lm ?studio|\\bllm|chat/completions|api[-_]?key|reviewbuddy[/.]ai\\b", RegexOption.IGNORE_CASE)

    /** Every class in the folder or jar [home] came from whose name starts with [prefix], by name with slashes. */
    fun classes(home: Class<*>, prefix: String): Map<String, ByteArray> {
        val place = PathManager.getJarForClass(home)!!
        fun wanted(name: String) = name.endsWith(".class") && name.startsWith(prefix)
        return if (place.isDirectory()) {
            Files.walk(place).use { all -> all.filter { wanted(it.relativeTo(place).invariantSeparatorsPathString) }.toList() }
                .associate { it.relativeTo(place).invariantSeparatorsPathString.removeSuffix(".class") to it.readBytes() }
        } else {
            JarFile(place.toFile()).use { jar ->
                jar.entries().toList().filter { wanted(it.name) }.associate { it.name.removeSuffix(".class") to jar.getInputStream(it).readBytes() }
            }
        }
    }

    /** The network classes [bytes] uses. */
    fun network(bytes: ByteArray): List<String> = constants(bytes).filter { (kind, _) -> kind == CLASS }.map { it.second }.filter(network::containsMatchIn).distinct().sorted()

    /** The AI words in [bytes]: in the names it uses and in its strings. */
    fun ai(bytes: ByteArray): List<String> = constants(bytes).map { it.second }.filter(ai::containsMatchIn).distinct().sorted()

    private const val UTF8 = 1
    private const val CLASS = 7

    private fun constants(bytes: ByteArray): List<Pair<Int, String>> {
        val reader = ClassReader(bytes)
        val buffer = CharArray(reader.maxStringLength)
        return (1 until reader.itemCount).mapNotNull { index ->
            val offset = reader.getItem(index).takeIf { it > 0 } ?: return@mapNotNull null
            when (val tag = bytes[offset - 1].toInt()) {
                CLASS -> tag to reader.readUTF8(offset, buffer)!!
                UTF8 -> tag to utf8(bytes, offset)
                else -> null
            }
        }
    }

    private fun utf8(bytes: ByteArray, offset: Int): String {
        val length = (bytes[offset].toInt() and 0xFF shl 8) or (bytes[offset + 1].toInt() and 0xFF)
        return String(bytes, offset + 2, length, Charsets.UTF_8)
    }
}
