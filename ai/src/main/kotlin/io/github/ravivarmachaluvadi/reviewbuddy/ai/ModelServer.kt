package io.github.ravivarmachaluvadi.reviewbuddy.ai

import com.intellij.util.net.JdkProxyProvider
import com.intellij.util.net.ssl.CertificateManager
import java.io.IOException
import java.net.ConnectException
import java.net.URI
import java.net.UnknownHostException
import java.net.http.HttpClient
import java.net.http.HttpConnectTimeoutException
import java.net.http.HttpRequest
import java.net.http.HttpResponse.BodySubscribers
import java.nio.channels.UnresolvedAddressException
import java.time.Duration
import java.util.concurrent.CancellationException
import java.util.concurrent.Flow
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLException

/** @param model the model the server says answered; [cutOff]: it stopped at its length limit, so the end is missing */
data class Answer(val model: String?, val cutOff: Boolean)

/**
 * Talks to a model server, in the words of its [provider]'s [ModelApi]. The only class here that uses the network. Its
 * functions wait for the server, so never call them on the UI thread; they throw [ServerProblem], or
 * [CancellationException] soon after `cancelled` says yes.
 *
 * @param patience how long nothing at all may come before the wait is ended. A model on one's own computer may need
 *   minutes to read a long question
 */
class ModelServer(
    private val address: ServerAddress,
    key: String?,
    private val patience: Duration = Duration.ofMinutes(5),
    private val connectWithin: Duration = Duration.ofSeconds(10),
    provider: Provider = Provider.OPENAI_COMPATIBLE,
) {

    private val key = key?.trim()?.takeIf(String::isNotEmpty)
    private val api = requireNotNull(provider.api) { "No server to talk to: $provider" }
    private val problems = ServerProblems(address, this.key, api.addressHint)

    /** The names of the server's models, sorted. */
    fun models(cancelled: () -> Boolean = { false }): List<String> {
        val body = StringBuilder()
        exchange(request(api.modelsPath(address)).GET(), null, cancelled) { body.appendLine(it); true }
        val json = ServerProblems.parse(body.toString())?.takeIf { it.isJsonObject }?.asJsonObject ?: throw problems.notAList()
        if (ServerProblems.errorIn(json) != null) throw problems.refusal(200, body.toString(), null)
        return (json.list("data") ?: throw problems.notAList()).mapNotNull { it.text("id") }.sorted()
    }

    /**
     * Sends [text] to [model], with nothing that isn't in [ModelApi.body]. [onText] gets the answer piece by piece as it is
     * written, [onThinking] each sign of a model that thinks before it writes.
     */
    fun ask(model: String, text: String, cancelled: () -> Boolean = { false }, onThinking: () -> Unit = {}, onText: (String) -> Unit): Answer {
        val reader = api.reader(Question(model, problems, onThinking, onText))
        val request = request(api.askPath(address)).header("Content-Type", "application/json").POST(HttpRequest.BodyPublishers.ofString(api.body(model, text)))
        exchange(request, model, cancelled, reader::line)
        return reader.answer()
    }

    private fun request(path: String): HttpRequest.Builder {
        // Checked here because the JDK's own message for such a header has the key in it
        if (key != null && key.any { it !in '!'..'~' }) throw problems.keyCannotBeSent()
        val request = HttpRequest.newBuilder(URI("${address.url}/$path")).header("Accept", "text/event-stream, application/json").header("User-Agent", "Review Buddy AI")
        api.headers.forEach { (name, value) -> request.header(name, value) }
        if (key != null) request.header("Authorization", "Bearer $key")
        return request
    }

    private sealed interface Event {
        class Head(val status: Int, val location: String?, val retryAfter: Long?) : Event
        class Line(val text: String) : Event
        class Failed(val error: Throwable) : Event
        data object End : Event
    }

    /**
     * One request. The JDK's threads put what comes into a queue, and this thread takes it out, so that it alone calls
     * [onLine] and can stop at any time. A connection cut in the body just ends the lines: the caller knows whether they
     * were enough.
     */
    private fun exchange(request: HttpRequest.Builder, model: String?, cancelled: () -> Boolean, onLine: (String) -> Boolean) {
        val events = LinkedBlockingQueue<Event>()
        val client = client()
        try {
            client.sendAsync(request.build()) { head ->
                events += Event.Head(head.statusCode(), head.headers().firstValue("Location").orElse(null), head.headers().firstValue("Retry-After").orElse(null)?.trim()?.toLongOrNull())
                BodySubscribers.fromLineSubscriber(Lines(events), {}, Charsets.UTF_8, null)
            }.whenComplete { _, error -> if (error != null) events += Event.Failed(error) }

            var status: Int? = null
            var retryAfter: Long? = null
            val refusal = StringBuilder()
            var lastSign = System.nanoTime()
            while (true) {
                if (cancelled()) throw CancellationException()
                val event = events.poll(50, TimeUnit.MILLISECONDS)
                if (event == null) {
                    if (System.nanoTime() - lastSign > patience.toNanos()) throw problems.quiet(patience.toSeconds())
                    continue
                }
                lastSign = System.nanoTime()
                when (event) {
                    is Event.Head -> {
                        status = event.status
                        retryAfter = event.retryAfter
                        if (status in 300..399) throw problems.redirect(status, event.location)
                    }
                    is Event.Line -> if (status == 200) {
                        if (!onLine(event.text)) return
                    } else if (refusal.length < MOST_REFUSAL) {
                        refusal.appendLine(event.text)
                    }
                    is Event.Failed -> if (status == null) throw noAnswer(event.error, model) else break
                    Event.End -> break
                }
            }
            if (status != 200) throw problems.refusal(status ?: 0, refusal.toString(), model, retryAfter)
        } finally {
            // Closes the connection too, which tells the server to stop working on the answer
            client.shutdownNow()
        }
    }

    private class Lines(private val events: LinkedBlockingQueue<Event>) : Flow.Subscriber<String> {
        override fun onSubscribe(subscription: Flow.Subscription) = subscription.request(Long.MAX_VALUE)
        override fun onNext(line: String) { events += Event.Line(line) }
        override fun onError(error: Throwable) { events += Event.Failed(error) }
        override fun onComplete() { events += Event.End }
    }

    private fun client(): HttpClient {
        val client = HttpClient.newBuilder()
            // Some model servers don't answer the JDK's offer to switch to HTTP/2
            .version(HttpClient.Version.HTTP_1_1)
            // Never to a server the preview didn't name
            .followRedirects(HttpClient.Redirect.NEVER)
            .connectTimeout(connectWithin)
        if (address.thisComputer) {
            client.proxy(HttpClient.Builder.NO_PROXY)
        } else {
            // The IDE's own proxy settings, and the certificates it was told to trust: company gateways need them
            client.proxy(JdkProxyProvider.getInstance().proxySelector).authenticator(JdkProxyProvider.getInstance().authenticator)
        }
        if (address.url.startsWith("https", ignoreCase = true)) client.sslContext(CertificateManager.getInstance().sslContext)
        return client.build()
    }

    private fun noAnswer(error: Throwable, model: String?): ServerProblem {
        val causes = generateSequence(error) { it.cause }.take(10).toList()
        val reason = causes.lastOrNull { !it.message.isNullOrBlank() }?.message
        // With an authenticator set, the JDK fails like this on a 401 that doesn't say which kind of sign-in it wants
        val refused = Regex("header missing for response code (\\d{3})").find(causes.mapNotNull { it.message }.joinToString("\n"))
        return when {
            refused != null -> problems.refusal(refused.groupValues[1].toInt(), "", model)
            causes.any { it is UnresolvedAddressException || it is UnknownHostException } -> problems.unknownHost()
            causes.any { it is HttpConnectTimeoutException } -> problems.noConnectionInTime(connectWithin.toSeconds())
            causes.any { it is ConnectException } -> problems.nobodyThere()
            causes.any { it is SSLException } -> problems.notSecure(reason)
            causes.any { it is IOException } -> problems.noConnection(reason)
            else -> problems.noConnection(error.javaClass.simpleName)
        }
    }

    private companion object {
        /** Enough of a refusal's body to find its message in. */
        const val MOST_REFUSAL = 20_000
    }
}
