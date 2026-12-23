package io.github.ravivarmachaluvadi.reviewbuddy.ai

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import java.net.InetAddress
import java.net.InetSocketAddress
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/** A model server for the tests, on this computer. It keeps every request it gets, and answers with [reply]. */
class StandInServer(private val reply: HttpExchange.() -> Unit) : AutoCloseable {

    class Request(val method: String, val uri: String, val headers: Map<String, List<String>>, val body: String)

    val requests = CopyOnWriteArrayList<Request>()
    private val threads = Executors.newCachedThreadPool()
    private val server = HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0)
    val port: Int get() = server.address.port
    val address: ServerAddress get() = ServerAddress.of("http://127.0.0.1:$port/v1")!!

    init {
        server.executor = threads
        server.createContext("/") { exchange ->
            requests += Request(exchange.requestMethod, exchange.requestURI.toString(), exchange.requestHeaders.toMap(), exchange.requestBody.readAllBytes().decodeToString())
            // Closing without the end of the body cuts the connection, as a server that crashes does
            exchange.use { it.reply() }
        }
        server.start()
    }

    override fun close() {
        server.stop(0)
        threads.shutdownNow()
        threads.awaitTermination(5, TimeUnit.SECONDS)
    }
}

fun HttpExchange.answer(status: Int, body: String, type: String = "application/json") {
    val bytes = body.toByteArray()
    responseHeaders.add("Content-Type", type)
    sendResponseHeaders(status, if (bytes.isEmpty()) -1 else bytes.size.toLong())
    responseBody.write(bytes)
    responseBody.close()
}

fun HttpExchange.startStream() {
    responseHeaders.add("Content-Type", "text/event-stream")
    sendResponseHeaders(200, 0)
}

fun HttpExchange.send(text: String) {
    responseBody.write(text.toByteArray())
    responseBody.flush()
}

fun piece(text: String): String = """data: {"model":"big-model","choices":[{"index":0,"delta":{"content":${com.google.gson.JsonPrimitive(text)}},"finish_reason":null}]}""" + "\n\n"

fun end(reason: String = "stop"): String = """data: {"model":"big-model","choices":[{"index":0,"delta":{},"finish_reason":"$reason"}]}""" + "\n\n" + "data: [DONE]\n\n"

/** Streams [pieces] and ends as a server should. */
fun HttpExchange.stream(vararg pieces: String, reason: String = "stop") {
    startStream()
    pieces.forEach { send(piece(it)) }
    send(end(reason))
    responseBody.close()
}

// As Claude's API does it

/** The same server, addressed as Claude's is: without /v1. */
val StandInServer.claude: ServerAddress get() = ServerAddress.of("http://127.0.0.1:$port")!!

fun claudeEvent(type: String, rest: String = ""): String = "event: $type\ndata: {\"type\": \"$type\"$rest}\n\n"

fun claudeStart(): String =
    claudeEvent("message_start", """, "message": {"id": "msg_1", "type": "message", "role": "assistant", "content": [], "model": "claude-big", "stop_reason": null, "usage": {"input_tokens": 25, "output_tokens": 1}}""") +
        claudeEvent("content_block_start", """, "index": 0, "content_block": {"type": "text", "text": ""}""") + claudeEvent("ping")

fun claudePiece(text: String): String = claudeEvent("content_block_delta", """, "index": 0, "delta": {"type": "text_delta", "text": ${com.google.gson.JsonPrimitive(text)}}""")

fun claudeEnd(reason: String = "end_turn", details: String = "null"): String =
    claudeEvent("content_block_stop", """, "index": 0""") +
        claudeEvent("message_delta", """, "delta": {"stop_reason": "$reason", "stop_sequence": null, "stop_details": $details}, "usage": {"output_tokens": 15}""") + claudeEvent("message_stop")

fun HttpExchange.claudeStream(vararg pieces: String, reason: String = "end_turn", details: String = "null") {
    startStream()
    send(claudeStart())
    pieces.forEach { send(claudePiece(it)) }
    send(claudeEnd(reason, details))
    responseBody.close()
}

/** An error as Claude's API words it. */
fun claudeError(type: String, message: String, code: String? = null): String =
    """{"type": "error", "error": {"type": "$type", "message": ${com.google.gson.JsonPrimitive(message)}${code?.let { """, "details": {"error_code": "$it"}""" } ?: ""}}, "request_id": "req_1"}"""
