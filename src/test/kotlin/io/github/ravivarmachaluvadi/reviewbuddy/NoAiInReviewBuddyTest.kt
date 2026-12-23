package io.github.ravivarmachaluvadi.reviewbuddy

import com.intellij.util.io.HttpRequests
import io.github.ravivarmachaluvadi.reviewbuddy.ui.DiagramPanel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest

/** Review Buddy itself has no AI and no network code (phase 5a): anyone who may not use AI installs only Review Buddy. */
class NoAiInReviewBuddyTest {

    private val classes = ClassUses.classes(DiagramPanel::class.java, "io/github/ravivarmachaluvadi/reviewbuddy/")

    @Test
    fun noClassUsesTheNetwork() {
        assertTrue("only ${classes.size} classes found", classes.size > 300)
        assertEquals(emptyMap<String, Any>(), classes.mapValues { ClassUses.network(it.value) }.filterValues { it.isNotEmpty() })
    }

    @Test
    fun noClassNamesAnAiServiceOrTheAddOn() {
        assertEquals(emptyMap<String, Any>(), classes.mapValues { ClassUses.ai(it.value) }.filterValues { it.isNotEmpty() })
    }

    /** The two tests above pass on nothing found, so this one shows the search finds what is there. */
    @Test
    fun theSearchFindsAClassThatDoesBoth() {
        val bytes = Caller::class.java.getResourceAsStream("NoAiInReviewBuddyTest\$Caller.class")!!.readBytes()
        assertEquals(
            listOf("com/intellij/util/io/HttpRequests", "java/net/http/HttpClient", "java/net/http/HttpRequest", "java/net/http/HttpRequest\$Builder"),
            ClassUses.network(bytes).filter { "BodyHandler" !in it && "RequestBuilder" !in it },
        )
        assertEquals(listOf("https://api.openai.com/v1/chat/completions"), ClassUses.ai(bytes))
    }

    @Suppress("unused")
    private class Caller {
        fun ask(): Any = HttpClient.newHttpClient() to HttpRequest.newBuilder(URI.create("https://api.openai.com/v1/chat/completions")).build()
        fun askIntelliJ(): Any = HttpRequests.request("x")
    }
}
