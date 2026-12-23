package io.github.ravivarmachaluvadi.reviewbuddy.ai

import com.google.gson.JsonParser
import com.sun.net.httpserver.HttpExchange
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.net.ServerSocket
import java.time.Duration
import java.util.concurrent.CancellationException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/** The sender against a server that behaves well, badly, or not at all. */
class ModelServerTest {

    private val key = "sk-secret-0123456789"
    private val got = StringBuffer()

    private fun ask(server: StandInServer, key: String? = this.key, patience: Duration = Duration.ofSeconds(20), model: String = "big-model", cancelled: () -> Boolean = { false }): Answer =
        ModelServer(server.address, key, patience).ask(model, "What?", cancelled) { got.append(it) }

    /** What the user reads when it goes wrong. */
    private fun problem(ask: () -> Any): String {
        try {
            ask()
        } catch (e: ServerProblem) {
            assertFalse("the key is in: ${e.message}", key in e.message!!)
            return e.message!!
        }
        fail("no problem reported; got \"$got\"")
        error("")
    }

    private fun problemWhenServer(reply: HttpExchange.() -> Unit): String = StandInServer(reply).use { server -> problem { ask(server) } }

    private fun assertSays(message: String, vararg words: String) = words.forEach { assertTrue("\"$it\" is not in: $message", it in message) }

    // What is sent

    @Test
    fun sendsTheModelTheTextAndNothingElse() {
        val text = "Explain\tthis\n\n```diff\n-a \"b\" <c> & 'd' = \\n\n+é ₹ 😀 \u2028\n```\n"
        StandInServer { stream("ok") }.use { server ->
            ModelServer(server.address, key).ask("big-model", text) { got.append(it) }
            val request = server.requests.single()
            assertEquals("POST /v1/chat/completions", "${request.method} ${request.uri}")
            assertEquals(JsonParser.parseString("""{"model":"big-model","messages":[{"role":"user","content":${com.google.gson.JsonPrimitive(text)}}],"stream":true}"""), JsonParser.parseString(request.body))
            assertEquals(listOf("Bearer $key"), request.headers["Authorization"])
            assertEquals("nothing about this computer or its user", setOf("Accept", "Authorization", "Content-length", "Content-type", "Host", "User-agent"), request.headers.keys - "Connection")
        }
    }

    @Test
    fun withoutAKeyNoneIsSent() {
        for (none in listOf(null, "", "  ")) {
            StandInServer { stream("ok") }.use { server ->
                ask(server, key = none)
                assertNull(server.requests.single().headers["Authorization"])
            }
        }
    }

    // What comes back

    @Test
    fun theAnswerArrivesAsItIsWritten() {
        val firstRead = CountDownLatch(1)
        StandInServer {
            startStream()
            send(piece("One, "))
            // Only goes on once the first piece was handed over
            if (firstRead.await(10, TimeUnit.SECONDS)) send(piece("two é 😀")) else send(piece("LATE"))
            send(end())
        }.use { server ->
            val answer = ModelServer(server.address, null).ask("m", "What?") { got.append(it); firstRead.countDown() }
            assertEquals("One, two é 😀", got.toString())
            assertEquals(Answer("big-model", cutOff = false), answer)
        }
    }

    @Test
    fun aModelThatThinksFirstSaysSo() {
        for (field in listOf("reasoning", "reasoning_content")) {
            var thinking = 0
            got.setLength(0)
            StandInServer {
                startStream()
                send(": still here\n\nevent: message\nid: 1\n")
                send("""data: {"choices":[{"delta":{"role":"assistant","content":"","$field":"Hmm"}}]}""" + "\n\n")
                send(piece("Yes.") + end())
            }.use { ModelServer(it.address, null).ask("m", "?", onThinking = { thinking++ }) { text -> got.append(text) } }
            assertEquals("the thoughts aren't the answer", "Yes.", got.toString())
            assertEquals(field, 1, thinking)
        }
    }

    @Test
    fun anAnswerCutOffByTheLengthLimitSaysSo() {
        StandInServer { stream("Half an", reason = "length") }.use { assertTrue(ask(it).cutOff) }
        assertEquals("Half an", got.toString())
    }

    /** Some gateways ignore "stream" and send the whole answer as one piece of JSON. */
    @Test
    fun aServerThatDoesNotStreamIsUnderstood() {
        StandInServer { answer(200, "{\n \"model\": \"m2\",\n \"choices\": [{\"message\": {\"content\": \"All at once\"}, \"finish_reason\": \"length\"}]\n}") }.use {
            assertEquals(Answer("m2", cutOff = true), ask(it))
        }
        assertEquals("All at once", got.toString())
    }

    /** The finish is enough: neither [DONE] nor a closed connection is waited for. */
    @Test(timeout = 15_000)
    fun theFinishEndsTheAnswerEvenIfTheServerSaysNoMore() {
        val done = CountDownLatch(1)
        StandInServer {
            startStream()
            send(piece("x") + end().substringBefore("data: [DONE]"))
            done.await(10, TimeUnit.SECONDS)
        }.use { server ->
            val start = System.nanoTime()
            assertFalse(ask(server).cutOff)
            assertTrue("it waited for the server to close", System.nanoTime() - start < 5_000_000_000)
            done.countDown()
        }
    }

    @Test
    fun listsTheModels() {
        StandInServer { answer(200, """{"object":"list","data":[{"id":"b"},{"id":"a"},{"object":"model"}]}""") }.use { server ->
            assertEquals(listOf("a", "b"), ModelServer(server.address, key).models())
            val request = server.requests.single()
            assertEquals("GET /v1/models", "${request.method} ${request.uri}")
            assertEquals(listOf("Bearer $key"), request.headers["Authorization"])
        }
        assertSays(StandInServer { answer(200, "<html>Sign in</html>", "text/html") }.use { problem { ModelServer(it.address, key).models() } }, "list of models")
    }

    // What goes wrong

    @Test
    fun aWrongAddress() {
        val free = ServerSocket(0).use { it.localPort }
        val nobody = problem { ModelServer(ServerAddress.of("http://127.0.0.1:$free/v1")!!, key).ask("m", "?") {} }
        assertSays(nobody, "http://127.0.0.1:$free/v1", "running")
        assertSays(problemWhenServer { answer(404, "Not Found", "text/plain") }, "404", "/v1")
        assertSays(problemWhenServer { answer(200, "<html><body>Sign in</body></html>", "text/html") }, "not a model's answer", "/v1")
        // LM Studio answers 200 to an address it doesn't have
        assertSays(problemWhenServer { answer(200, """{"error":"Unexpected endpoint or method. (POST /chat/completions)"}""") }, "Unexpected endpoint", "/v1")
    }

    @Test
    fun aWrongKey() {
        val message = problemWhenServer { answer(401, """{"error":{"message":"Incorrect API key provided: $key.","code":"invalid_api_key"}}""") }
        assertSays(message, "did not accept the API key", "Incorrect API key provided: (key).")
        assertSays(problemWhenServer { answer(403, "") }, "did not accept the API key")
        assertSays(StandInServer { answer(401, "") }.use { problem { ask(it, key = null) } }, "needs an API key")
    }

    /** The JDK's own message for such a key has the key in it. */
    @Test
    fun aKeyThatCannotBeSent() {
        StandInServer { stream("ok") }.use { server ->
            for (bad in listOf("$key\nX: y", "$key é")) assertSays(problem { ask(server, key = bad) }, "API key has a character")
            assertEquals(0, server.requests.size)
            ask(server, key = " $key\n") // pasted with a line end: trimmed
            assertEquals(listOf("Bearer $key"), server.requests.single().headers["Authorization"])
        }
    }

    @Test
    fun anUnknownModel() {
        val openAi = """{"error":{"message":"The model `big-model` does not exist","code":"model_not_found"}}"""
        val ollama = """{"error":{"message":"model \"big-model\" not found, try pulling it first","type":"api_error"}}"""
        for (body in listOf(openAi, ollama)) assertSays(problemWhenServer { answer(404, body) }, "does not have the model \"big-model\"", "The server says:")
        assertSays(problemWhenServer { answer(400, openAi) }, "does not have the model \"big-model\"")
    }

    @Test
    fun aServerThatStopsHalfWay() {
        val message = problemWhenServer { startStream(); send(piece("The first half")) }
        assertSays(message, "stopped before the answer was finished")
        assertEquals("what came is kept", "The first half", got.toString())
        assertSays(problemWhenServer { startStream(); responseBody.close() }, "stopped before the answer was finished")
    }

    @Test
    fun anErrorInTheMiddleOfTheAnswer() {
        val message = problemWhenServer { startStream(); send(piece("So") + "event: error\ndata: {\"error\":{\"message\":\"Out of memory\"}}\n\n") }
        assertSays(message, "The server says: Out of memory")
        assertEquals("So", got.toString())
    }

    @Test
    fun otherRefusalsHaveTheServersWords() {
        assertSays(problemWhenServer { answer(400, """{"error":"The number of tokens to keep is greater than the context length"}""") }, "400", "The server says: The number of tokens")
        assertSays(problemWhenServer { answer(429, "") }, "too many requests", "429")
        assertSays(problemWhenServer { answer(503, "<html>x</html>", "text/html") }, "problem of its own", "503")
        assertFalse("<html" in problemWhenServer { answer(503, "<html>x</html>", "text/html") })
        assertTrue(problemWhenServer { answer(500, "w".repeat(5_000), "text/plain") }.length < 600)
        assertSays(problemWhenServer { stream(reason = "content_filter") }, "filter")
        assertSays(problemWhenServer { stream() }, "without writing an answer")
    }

    /** The preview named one server, so the code goes to no other. */
    @Test
    fun aRedirectIsNotFollowed() {
        StandInServer { stream("from elsewhere") }.use { other ->
            for (status in listOf(302, 307, 308)) {
                val message = problemWhenServer { responseHeaders.add("Location", "http://127.0.0.1:${other.port}/v1/chat/completions"); answer(status, "") }
                assertSays(message, "http://127.0.0.1:${other.port}", "not sent there")
            }
            assertEquals(0, other.requests.size)
        }
    }

    @Test(timeout = 15_000)
    fun aLongWait() {
        val message = problem { StandInServer { Thread.sleep(8_000) }.use { ask(it, patience = Duration.ofMillis(600)) } }
        assertSays(message, "Nothing came from")
        // A server that goes quiet in the middle
        val quiet = problem { StandInServer { startStream(); send(piece("a")); Thread.sleep(8_000) }.use { ask(it, patience = Duration.ofMillis(600)) } }
        assertSays(quiet, "Nothing came from")
        assertEquals("a", got.toString())
    }

    /** Slow isn't quiet: as long as something comes, however little, it goes on. */
    @Test
    fun aSlowAnswerIsNotALongWait() {
        StandInServer { startStream(); repeat(8) { Thread.sleep(250); send(if (it % 2 == 0) ": ping\n\n" else piece("$it")) }; send(end()) }
            .use { ask(it, patience = Duration.ofMillis(1_200)) }
        assertEquals("1357", got.toString())
    }

    @Test(timeout = 15_000)
    fun cancelStopsTheServerToo() {
        val cancelled = AtomicBoolean()
        val serverNoticed = CountDownLatch(1)
        StandInServer {
            startStream()
            try {
                while (true) { send(piece("more ")); Thread.sleep(20) }
            } catch (_: java.io.IOException) {
                serverNoticed.countDown()
            }
        }.use { server ->
            try {
                ModelServer(server.address, key).ask("m", "?", { cancelled.get() }) { got.append(it); cancelled.set(true) }
                fail("not cancelled")
            } catch (_: CancellationException) {
            }
            assertTrue("the connection is closed, so the model stops working", serverNoticed.await(5, TimeUnit.SECONDS))
        }
    }

    @Test(timeout = 15_000)
    fun cancelWorksBeforeTheServerAnswers() {
        StandInServer { Thread.sleep(10_000) }.use { server ->
            val start = System.nanoTime()
            try {
                ask(server, cancelled = { server.requests.isNotEmpty() })
                fail("not cancelled")
            } catch (_: CancellationException) {
            }
            assertTrue(System.nanoTime() - start < 5_000_000_000)
        }
    }
}
