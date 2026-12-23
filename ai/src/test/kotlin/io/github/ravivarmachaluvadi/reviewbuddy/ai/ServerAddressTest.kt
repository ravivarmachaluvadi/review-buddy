package io.github.ravivarmachaluvadi.reviewbuddy.ai

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ServerAddressTest {

    @Test
    fun tidiesWhatIsPasted() {
        for (text in listOf("http://localhost:1234/v1", " http://localhost:1234/v1/ ", "http://localhost:1234/v1/chat/completions", "http://localhost:1234/v1//")) {
            assertEquals("http://localhost:1234/v1", ServerAddress.of(text)?.url)
        }
        assertEquals("https://gateway.example.com", ServerAddress.of("https://gateway.example.com/")?.url)
        // The full address of a question to Claude, whose own address has no /v1
        assertEquals("https://api.anthropic.com", ServerAddress.of("https://api.anthropic.com/v1/messages")?.url)
    }

    @Test
    fun saysWhatIsWrong() {
        fun wrong(text: String, words: String) {
            val problem = ServerAddress.problem(text)
            assertTrue("$text: $problem", problem != null && words in problem)
            assertNull(text, ServerAddress.of(text))
        }
        wrong("", "Enter")
        wrong("localhost:1234/v1", "http://")
        wrong("ftp://server/v1", "http://")
        wrong("http:///v1", "server's name")
        wrong("http://my server/v1", "can't be read")
        // These would put a key into the settings file
        wrong("https://me:secret@server/v1", "API key")
        wrong("https://server/v1?key=secret", "?")
        assertNull(ServerAddress.problem("https://server/v1"))
    }

    @Test
    fun knowsThisComputer() {
        for (host in listOf("localhost", "LOCALHOST", "127.0.0.1", "127.1.2.3", "[::1]")) assertTrue(host, ServerAddress.of("http://$host:1234/v1")!!.thisComputer)
        for (host in listOf("localhost.example.com", "127.0.0.1.example.com", "192.168.1.5", "server")) assertTrue(host, !ServerAddress.of("http://$host:1234/v1")!!.thisComputer)
    }

    @Test
    fun onlyPlainHttpToAnotherMachineIsUnencrypted() {
        assertEquals(
            listOf(true, false, false, false),
            listOf("http://server/v1", "https://server/v1", "http://localhost/v1", "https://localhost/v1").map { ServerAddress.of(it)!!.unencrypted },
        )
    }

    /** A key is kept by origin: the same server whatever the path or the spelling, another one for another scheme or port. */
    @Test
    fun theOriginIsSchemeHostAndPort() {
        fun origin(text: String) = ServerAddress.of(text)!!.origin
        assertEquals("https://server:443", origin("https://Server/v1"))
        assertEquals(origin("https://server/v1"), origin("HTTPS://server:443/other"))
        assertEquals("http://server:80", origin("http://server/v1"))
        assertEquals("http://localhost:1234", origin("http://localhost:1234/v1"))
        assertEquals("localhost:1234", ServerAddress.of("http://localhost:1234/v1")!!.shortName)
        assertEquals("server", ServerAddress.of("https://server/v1")!!.shortName)
    }
}
