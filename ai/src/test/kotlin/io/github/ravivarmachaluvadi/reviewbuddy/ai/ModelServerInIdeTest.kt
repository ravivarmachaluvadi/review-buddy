package io.github.ravivarmachaluvadi.reviewbuddy.ai

import com.intellij.testFramework.fixtures.BasePlatformTestCase
import com.intellij.util.net.ProxyConfiguration
import com.intellij.util.net.ProxySettings
import java.net.InetAddress
import java.net.ServerSocket
import java.time.Duration
import kotlin.concurrent.thread

/** What the sender takes from the IDE: its proxy, and the certificates it trusts. */
class ModelServerInIdeTest : BasePlatformTestCase() {

    private fun problem(server: ServerAddress, key: String? = "sk-1"): String = try {
        ModelServer(server, key, connectWithin = Duration.ofSeconds(1)).ask("m", "?") {}
        error("no problem reported")
    } catch (e: ServerProblem) {
        e.message!!
    }

    private fun withProxy(proxy: StandInServer, test: () -> Unit) {
        val settings = ProxySettings.getInstance()
        val before = settings.getProxyConfiguration()
        settings.setProxyConfiguration(ProxyConfiguration.proxy(ProxyConfiguration.ProxyProtocol.HTTP, "127.0.0.1", proxy.port, ""))
        try {
            test()
        } finally {
            settings.setProxyConfiguration(before)
        }
    }

    fun testAnotherMachineIsReachedThroughTheIdesProxy() {
        StandInServer { stream("through the proxy") }.use { proxy ->
            withProxy(proxy) {
                var got = ""
                ModelServer(ServerAddress.of("http://gateway.invalid/v1")!!, null).ask("m", "?") { got += it }
                assertEquals("through the proxy", got)
                assertEquals("http://gateway.invalid/v1/chat/completions", proxy.requests.single().uri)
            }
        }
    }

    /** Without a key, the JDK turns a plain 401 into an error about a missing header: it has the proxy's sign-in to offer. */
    fun testAWrongKeyBehindAProxyIsStillAWrongKey() {
        StandInServer { answer(401, "") }.use { proxy ->
            withProxy(proxy) {
                val message = problem(ServerAddress.of("http://gateway.invalid/v1")!!)
                assertTrue(message, "did not accept the API key" in message)
                val without = problem(ServerAddress.of("http://gateway.invalid/v1")!!, key = null)
                assertTrue(without, "needs an API key" in without)
            }
        }
    }

    /** The proxy must not see what is for this computer. */
    fun testThisComputerIsReachedWithoutTheProxy() {
        StandInServer { stream("wrong way") }.use { proxy ->
            StandInServer { stream("direct") }.use { server ->
                withProxy(proxy) {
                    var got = ""
                    ModelServer(server.address, null).ask("m", "?") { got += it }
                    assertEquals("direct", got)
                    assertEquals(0, proxy.requests.size)
                }
            }
        }
    }

    /** Such a server either answers in plain http or stays silent. */
    fun testHttpsToAServerThatOnlySpeaksHttp() {
        for (reply in listOf("HTTP/1.1 400 Bad Request\r\n\r\n", null)) {
            ServerSocket(0, 5, InetAddress.getLoopbackAddress()).use { server ->
                val answers = thread {
                    runCatching { server.accept().use { if (reply != null) it.getOutputStream().write(reply.toByteArray()); it.getInputStream().readAllBytes() } }
                }
                val message = problem(ServerAddress.of("https://127.0.0.1:${server.localPort}/v1")!!)
                assertTrue(message, (if (reply != null) "No secure connection" else "No connection") in message && "must start with http://" in message)
                server.close()
                answers.join(5_000)
            }
        }
    }

    fun testAServerThatDoesNotExist() {
        val message = problem(ServerAddress.of("http://no-such-server.invalid/v1")!!)
        assertTrue(message, "no server called \"no-such-server.invalid\"" in message)
    }
}
