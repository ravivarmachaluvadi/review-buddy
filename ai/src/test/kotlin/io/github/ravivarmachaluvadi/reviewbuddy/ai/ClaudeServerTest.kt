package io.github.ravivarmachaluvadi.reviewbuddy.ai

import com.google.gson.JsonParser
import com.google.gson.JsonPrimitive
import com.sun.net.httpserver.HttpExchange
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.util.concurrent.CancellationException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/** The sender in Claude's words, against a stand-in. What both kinds of server share is in [ModelServerTest]. */
class ClaudeServerTest {

    private val key = "sk-ant-secret-0123456789"
    private val got = StringBuffer()

    private fun claude(server: StandInServer, key: String? = this.key) = ModelServer(server.claude, key, provider = Provider.CLAUDE)

    private fun ask(server: StandInServer, key: String? = this.key): Answer = claude(server, key).ask("claude-big", "What?") { got.append(it) }

    private fun problem(ask: () -> Any): ServerProblem {
        try {
            ask()
        } catch (e: ServerProblem) {
            assertFalse("the key is in: ${e.message}", key in e.message!!)
            return e
        }
        fail("no problem reported; got \"$got\"")
        error("")
    }

    private fun problemWhenServer(reply: HttpExchange.() -> Unit): String {
        got.setLength(0)
        return StandInServer(reply).use { server -> problem { ask(server) }.message!! }
    }

    private fun assertSays(message: String, vararg words: String) = words.forEach { assertTrue("\"$it\" is not in: $message", it in message) }

    // What is sent

    @Test
    fun sendsTheModelTheTextAndALengthLimitOnly() {
        val text = "Explain\tthis\n\n```diff\n-a \"b\" <c> & 'd' = \\n\n+é ₹ 😀 \u2028\n```\n"
        StandInServer { claudeStream("ok") }.use { server ->
            claude(server).ask("claude-big", text) { got.append(it) }
            val request = server.requests.single()
            assertEquals("POST /v1/messages", "${request.method} ${request.uri}")
            assertEquals(JsonParser.parseString("""{"model":"claude-big","max_tokens":64000,"messages":[{"role":"user","content":${JsonPrimitive(text)}}],"stream":true}"""), JsonParser.parseString(request.body))
            assertEquals(listOf("Bearer $key"), request.headers["Authorization"])
            assertEquals(listOf("2026-10-21"), request.headers["Anthropic-version"])
            assertEquals(
                "nothing about this computer or its user",
                setOf("Accept", "Anthropic-version", "Authorization", "Content-length", "Content-type", "Host", "User-agent"),
                request.headers.keys - "Connection",
            )
        }
    }

    /** Claude Code's address has no /v1, other tools' have it: both work, also behind a gateway's path. */
    @Test
    fun theAddressWorksWithAndWithoutItsVersion() {
        for ((typed, path) in listOf("" to "/v1/messages", "/" to "/v1/messages", "/v1" to "/v1/messages", "/v1/messages" to "/v1/messages", "/claude" to "/claude/v1/messages", "/claude/v1/" to "/claude/v1/messages")) {
            StandInServer { claudeStream("ok") }.use { server ->
                ModelServer(ServerAddress.of("http://127.0.0.1:${server.port}$typed")!!, key, provider = Provider.CLAUDE).ask("m", "?") {}
                assertEquals(typed, path, server.requests.single().uri)
            }
        }
    }

    @Test
    fun listsTheModels() {
        StandInServer { answer(200, """{"data":[{"type":"model","id":"claude-b","display_name":"B"},{"type":"model","id":"claude-a"}],"has_more":false}""") }.use { server ->
            assertEquals(listOf("claude-a", "claude-b"), claude(server).models())
            val request = server.requests.single()
            assertEquals("GET /v1/models?limit=1000", "${request.method} ${request.uri}")
            assertEquals(listOf("Bearer $key"), request.headers["Authorization"])
            assertEquals(listOf("2026-10-21"), request.headers["Anthropic-version"])
        }
    }

    // What comes back

    @Test
    fun theAnswerArrivesAsItIsWritten() {
        val firstRead = CountDownLatch(1)
        StandInServer {
            startStream()
            send(claudeStart() + claudePiece("One, "))
            if (firstRead.await(10, TimeUnit.SECONDS)) send(claudePiece("two é 😀")) else send(claudePiece("LATE"))
            send(claudeEnd())
        }.use { server ->
            val answer = claude(server).ask("m", "?") { got.append(it); firstRead.countDown() }
            assertEquals("One, two é 😀", got.toString())
            assertEquals("the model is the one that answered", Answer("claude-big", cutOff = false), answer)
        }
    }

    /** By default the thoughts come without their text; kinds of events added later must not break anything. */
    @Test
    fun thinkingShowsAndUnknownEventsAreSkipped() {
        var thinking = 0
        StandInServer {
            startStream()
            send(claudeStart().substringBefore("event: content_block_start"))
            send(claudeEvent("content_block_start", """, "index": 0, "content_block": {"type": "thinking", "thinking": "", "signature": ""}"""))
            send(claudeEvent("content_block_delta", """, "index": 0, "delta": {"type": "thinking_delta", "thinking": "Hmm"}"""))
            send(claudeEvent("content_block_delta", """, "index": 0, "delta": {"type": "signature_delta", "signature": "abc"}"""))
            send(claudeEvent("content_block_stop", """, "index": 0"""))
            send(claudeEvent("something_new", """, "delta": {"type": "text_delta", "text": "not this"}"""))
            send(claudeEvent("content_block_delta", """, "index": 1, "delta": {"type": "newer_delta", "text": "nor this"}"""))
            send(claudeEvent("content_block_start", """, "index": 1, "content_block": {"type": "text", "text": "Yes"}"""))
            send(claudePiece(".") + claudeEnd())
        }.use { claude(it).ask("m", "?", onThinking = { thinking++ }) { text -> got.append(text) } }
        assertEquals("the thoughts aren't the answer", "Yes.", got.toString())
        assertTrue("thinking was noticed", thinking > 0)
    }

    @Test
    fun anAnswerCutOffByALengthLimitSaysSo() {
        for (reason in listOf("max_tokens", "model_context_window_exceeded")) {
            got.setLength(0)
            StandInServer { claudeStream("Half an", reason = reason) }.use { assertTrue(reason, ask(it).cutOff) }
            assertEquals("Half an", got.toString())
        }
        // Everything went into thinking
        StandInServer { claudeStream(reason = "max_tokens") }.use { assertTrue(ask(it).cutOff) }
    }

    @Test
    fun aGatewayThatDoesNotStreamIsUnderstood() {
        StandInServer { answer(200, "{\n \"type\": \"message\", \"model\": \"claude-2\",\n \"content\": [{\"type\": \"thinking\", \"thinking\": \"Hmm\"}, {\"type\": \"text\", \"text\": \"All \"}, {\"type\": \"text\", \"text\": \"at once\"}],\n \"stop_reason\": \"end_turn\"\n}") }.use {
            assertEquals(Answer("claude-2", cutOff = false), ask(it))
        }
        assertEquals("All at once", got.toString())
    }

    // What goes wrong

    @Test
    fun aWrongKey() {
        assertSays(problemWhenServer { answer(401, claudeError("authentication_error", "invalid x-api-key $key")) }, "did not accept the API key", "status 401", "invalid x-api-key (key)")
        assertSays(StandInServer { answer(401, claudeError("authentication_error", "header is required")) }.use { problem { ask(it, key = null) }.message!! }, "needs an API key")
        val notAllowed = problemWhenServer { answer(403, claudeError("permission_error", "Your key can't use this")) }
        assertSays(notAllowed, "does not allow this", "status 403", "Your key can't use this")
        assertFalse(notAllowed, "did not accept" in notAllowed)
    }

    @Test
    fun noCredit() {
        assertSays(problemWhenServer { answer(402, claudeError("billing_error", "Check your payment details")) }, "billing", "402", "Check your payment details")
        assertSays(problemWhenServer { answer(400, claudeError("invalid_request_error", "Your credit balance is too low")) }, "The server says: Your credit balance is too low")
    }

    @Test
    fun anUnknownModel() {
        assertSays(problemWhenServer { answer(404, claudeError("not_found_error", "model: claude-big")) }, "does not have the model \"claude-big\"")
        val address = problemWhenServer { answer(404, claudeError("not_found_error", "Not found")) }
        assertSays(address, "nothing at this address", "https://api.anthropic.com")
        assertFalse("an address of OpenAI's kind is no help here: $address", "ends in /v1" in address)
        assertSays(problemWhenServer { answer(200, "<html>Sign in</html>", "text/html") }, "not a model's answer", "https://api.anthropic.com")
    }

    @Test
    fun tooManyRequests() {
        val soon = problemWhenServer { responseHeaders.add("Retry-After", "20"); answer(429, claudeError("rate_limit_error", "This would exceed your limit")) }
        assertSays(soon, "too many requests", "429", "Try again in 20 s", "This would exceed your limit")
        val unknown = problemWhenServer { answer(429, claudeError("rate_limit_error", "Slow down")) }
        assertSays(unknown, "too many requests", "Try again later")
        // Waiting a few seconds doesn't help here
        val spent = problemWhenServer { answer(429, claudeError("rate_limit_error", "You have reached your API usage limits", "enforced_spend_limit_reached")) }
        assertSays(spent, "spending limit", "You have reached your API usage limits")
        assertFalse(spent, "too many requests" in spent || "Try again" in spent)
        // Not a number of seconds
        assertSays(problemWhenServer { responseHeaders.add("Retry-After", "Wed, 21 Oct 2026 07:28:00 GMT"); answer(429, "") }, "too many requests")
    }

    @Test
    fun anOverloadedServer() {
        val before = problemWhenServer { answer(529, claudeError("overloaded_error", "Overloaded")) }
        assertSays(before, "overloaded", "529", "Try again later")
        val during = problemWhenServer { startStream(); send(claudeStart() + claudePiece("So far") + "event: error\ndata: ${claudeError("overloaded_error", "Overloaded")}\n\n") }
        assertSays(during, "overloaded", "Try again later")
        assertFalse("the status was fine: $during", "status" in during)
        assertEquals("what came is kept", "So far", got.toString())
        for (type in listOf("api_error", "timeout_error")) {
            assertSays(problemWhenServer { startStream(); send(claudeStart() + "event: error\ndata: ${claudeError(type, "Internal")}\n\n") }, "problem of its own")
        }
        assertSays(problemWhenServer { answer(500, claudeError("api_error", "Internal server error")) }, "problem of its own", "500")
    }

    /** One press of Send is one request: a second one costs again, so it is the user's to make. */
    @Test
    fun nothingIsSentTwice() {
        for (status in listOf(429, 500, 529)) {
            StandInServer { responseHeaders.add("Retry-After", "0"); responseHeaders.add("x-should-retry", "true"); answer(status, "") }.use { server ->
                problem { ask(server) }
                assertEquals(1, server.requests.size)
            }
        }
    }

    @Test
    fun aRefusal() {
        val details = """{"type": "refusal", "category": "cyber", "explanation": "This request was declined because it could enable cyber harm."}"""
        val before = StandInServer { claudeStream(reason = "refusal", details = details) }.use { problem { ask(it) } }
        assertSays(before.message!!, "claude-big declined to answer", "cyber", "This request was declined because it could enable cyber harm.", "another model")
        assertTrue(before.declined)
        val during = StandInServer { claudeStream("The first", reason = "refusal", details = details) }.use { problem { ask(it) } }
        assertSays(during.message!!, "declined to answer")
        assertTrue(during.declined)
        // Both can be missing
        for (none in listOf("null", """{"type": "refusal", "category": null, "explanation": null}""")) {
            val message = problemWhenServer { claudeStream(reason = "refusal", details = none) }
            assertSays(message, "claude-big declined to answer")
            assertFalse(message, "null" in message)
        }
        assertSays(problemWhenServer { answer(200, """{"type":"message","model":"m","content":[],"stop_reason":"refusal","stop_details":$details}""") }, "declined to answer")
        assertFalse(StandInServer { answer(500, "") }.use { problem { ask(it) } }.declined)
    }

    @Test
    fun aServerThatStopsHalfWay() {
        assertSays(problemWhenServer { startStream(); send(claudeStart() + claudePiece("The first half")) }, "stopped before the answer was finished")
        assertEquals("The first half", got.toString())
        // A part without a reason for the end is no end
        assertSays(problemWhenServer { startStream(); send(claudeStart() + claudePiece("x") + claudeEvent("message_delta", """, "delta": {"stop_reason": null}""")) }, "stopped before the answer was finished")
        assertSays(problemWhenServer { claudeStream() }, "without writing an answer")
    }

    @Test(timeout = 15_000)
    fun cancelStopsTheServerToo() {
        val cancelled = AtomicBoolean()
        val serverNoticed = CountDownLatch(1)
        StandInServer {
            startStream()
            send(claudeStart())
            try {
                while (true) { send(claudePiece("more ")); Thread.sleep(20) }
            } catch (_: java.io.IOException) {
                serverNoticed.countDown()
            }
        }.use { server ->
            try {
                claude(server).ask("m", "?", { cancelled.get() }) { got.append(it); cancelled.set(true) }
                fail("not cancelled")
            } catch (_: CancellationException) {
            }
            assertTrue("the connection is closed, so the model stops working", serverNoticed.await(5, TimeUnit.SECONDS))
        }
    }
}
