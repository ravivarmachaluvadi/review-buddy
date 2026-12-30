package io.github.ravivarmachaluvadi.reviewbuddy.graph

import com.intellij.psi.PsiJavaFile
import com.intellij.testFramework.fixtures.LightJavaCodeInsightFixtureTestCase

/** Phase 8d: which calls leave the application and wait, or send something. */
class OutsideCallsTest : LightJavaCodeInsightFixtureTestCase() {

    override fun getProjectDescriptor() = SpringStubs.projectDescriptor

    /** What is found in the method [code] is the body of, "1 calls X.y", counted from its first line. */
    private fun calls(fields: String, code: String): List<String> {
        val file = myFixture.addFileToProject("shop/A.java", "package shop; public class A { $fields void run() {\n${code.trimIndent()}\n} }") as PsiJavaFile
        return OutsideCalls(MessageLinks(project)).of(file.classes.single().methods.single { it.name == "run" }).map { "${it.line} ${it.what}" + it.way.through.joinToString("") { runner -> " $runner" } }
    }

    private fun check(fields: String, code: String, vararg expected: String) = assertEquals(expected.toList(), calls(fields, code))

    fun testRestTemplate() {
        myFixture.addClass("package shop; public class Own extends org.springframework.web.client.RestTemplate { }")
        check(
            "org.springframework.web.client.RestTemplate rest; Own own;",
            """
            rest.postForObject("x", "y", String.class);
            own.getForObject("x", String.class);
            rest.toString();
            rest.getInterceptors();
            new Thread(() -> rest.getForObject("x", String.class)).start();
            """,
            "1 calls RestTemplate.postForObject", "2 calls RestTemplate.getForObject", "5 calls RestTemplate.getForObject THREAD",
        )
    }

    /** YunaiV/yudao-cloud sends its text messages this way. */
    fun testSpringCloudStream() {
        myFixture.addClass("package org.springframework.cloud.stream.function; public interface StreamOperations { boolean send(String to, Object what); }")
        myFixture.addClass("package org.springframework.cloud.stream.function; public final class StreamBridge implements StreamOperations { public boolean send(String to, Object what) { return true; } public boolean send(String to, String binder, Object what) { return true; } public void destroy() { } }")
        check(
            "org.springframework.cloud.stream.function.StreamBridge bridge; org.springframework.cloud.stream.function.StreamOperations any;",
            """
            bridge.send("sms", "hello");
            bridge.send("sms", "kafka", "hello");
            any.send("sms", "hello");
            bridge.destroy();
            """,
            "1 calls StreamBridge.send", "2 calls StreamBridge.send", "3 calls StreamOperations.send",
        )
    }

    /** The request goes out at `retrieve`; the calls before it only describe it. */
    fun testRestClient() {
        myFixture.addClass("package org.springframework.web.client; public interface RestClient { RequestHeadersSpec get(); interface RequestHeadersSpec { RequestHeadersSpec uri(String s); ResponseSpec retrieve(); } interface ResponseSpec { String body(Class<String> c); } }")
        check(
            "org.springframework.web.client.RestClient client;",
            """
            client.get().uri("x")
              .retrieve()
              .body(String.class);
            client.get().uri("y");
            """,
            "2 calls RestClient.retrieve",
        )
    }

    /** It waits for the answer only where it is told to. */
    fun testWebClient() {
        myFixture.addClass("package org.springframework.web.reactive.function.client; public interface WebClient { Spec get(); interface Spec { Answer retrieve(); } interface Answer { reactor.core.publisher.Mono<String> bodyToMono(Class<String> c); } }")
        check(
            "org.springframework.web.reactive.function.client.WebClient client; reactor.core.publisher.Mono<String> kept;",
            """
            client.get().retrieve().bodyToMono(String.class);
            client.get().retrieve().bodyToMono(String.class).block();
            kept.block();
            """,
            "2 calls Mono.block",
        )
    }

    fun testOtherHttpClients() {
        myFixture.addClass("package okhttp3; public interface Call { String execute(); void enqueue(Object o); }")
        myFixture.addClass("package retrofit2; public interface Call<T> { T execute(); }")
        myFixture.addClass("package org.apache.http.client; public interface HttpClient { String execute(String s); }")
        myFixture.addClass("package org.apache.http.impl.client; public abstract class CloseableHttpClient implements org.apache.http.client.HttpClient { public String execute(String s) { return s; } }")
        // The test JDK is an older one
        if (myFixture.javaFacade.findClass("java.net.http.HttpClient") == null) myFixture.addClass("package java.net.http; public abstract class HttpClient { public abstract String send(Object a, Object b); public abstract Object sendAsync(Object a, Object b); }")
        myFixture.addClass("package cn.hutool.http; public class HttpUtil { public static String get(String s) { return s; } public static String toParams(String s) { return s; } }")
        myFixture.addClass("package jakarta.ws.rs.client; public interface SyncInvoker { String get(); }")
        myFixture.addClass("package jakarta.ws.rs.client; public interface Invocation { String invoke(); interface Builder extends SyncInvoker { Builder header(String a, String b); } }")
        check(
            """
            okhttp3.Call ok; retrofit2.Call<String> fit; org.apache.http.impl.client.CloseableHttpClient apache; jakarta.ws.rs.client.Invocation.Builder rs; jakarta.ws.rs.client.Invocation one;
            java.util.concurrent.Callable<String> other; java.util.Map<String, String> map; java.net.http.HttpClient java;
            """.trimIndent().replace("\n", " "),
            """
            ok.execute();
            ok.enqueue(null);
            fit.execute();
            apache.execute("x");
            cn.hutool.http.HttpUtil.get("x");
            cn.hutool.http.HttpUtil.toParams("x");
            rs.header("a", "b").get();
            one.invoke();
            other.call();
            map.get("x");
            java.send(null, null);
            java.sendAsync(null, null);
            """,
            "1 calls Call.execute", "3 calls Call.execute", "4 calls CloseableHttpClient.execute", "5 calls HttpUtil.get", "7 calls SyncInvoker.get", "8 calls Invocation.invoke", "11 calls HttpClient.send",
        )
    }

    /** One request over a plain connection takes several calls: the first is enough. One to a file is none. */
    fun testAPlainConnection() = check(
        "java.net.HttpURLConnection http; java.net.URLConnection any;",
        """
        any.getInputStream();
        http.setRequestMethod("POST");
        http.getOutputStream().write(1);
        if (http.getResponseCode() == 200) http.getInputStream();
        """,
        "3 calls HttpURLConnection.getOutputStream",
    )

    fun testGrpc() {
        myFixture.addClass("package io.grpc.stub; public abstract class AbstractStub<S> { public S withDeadline(String s) { return null; } }")
        myFixture.addClass("package shop; public class Rates { public static class RatesBlockingStub extends io.grpc.stub.AbstractStub<RatesBlockingStub> { public String today(String s) { return s; } } public static class RatesFutureStub extends io.grpc.stub.AbstractStub<RatesFutureStub> { public String today(String s) { return s; } } }")
        check(
            "Rates.RatesBlockingStub waits; Rates.RatesFutureStub later;",
            """
            waits.today("x");
            waits.withDeadline("1").today("x");
            later.today("x");
            """,
            "1 calls Rates.today", "2 calls Rates.today",
        )
    }

    fun testMail() {
        myFixture.addClass("package org.springframework.mail.javamail; public class JavaMailSenderImpl implements org.springframework.mail.MailSender { public void send(String... messages) { } public void testConnection() { } public void setHost(String s) { } }")
        check(
            "org.springframework.mail.javamail.JavaMailSenderImpl mails; org.springframework.mail.MailSender sender;",
            """
            mails.send("x");
            mails.testConnection();
            mails.setHost("x");
            sender.send("x");
            """,
            "1 calls JavaMailSenderImpl.send", "2 calls JavaMailSenderImpl.testConnection", "4 calls MailSender.send",
        )
    }

    /** Dubbo's mark is on the field; its own classes and the plain ones beside it are none. */
    fun testDubbo() {
        myFixture.addClass("package shop; public interface Pay { void go(); }")
        check(
            "@org.apache.dubbo.config.annotation.DubboReference Pay there; Pay here;",
            """
            there.go();
            here.go();
            (there).go();
            there.toString();
            """,
            "1 calls Pay.go", "3 calls Pay.go",
        )
    }

    fun testWhatDoesNotCount() = check(
        "java.util.List<String> list; java.util.concurrent.Executor pool; org.springframework.jdbc.core.JdbcTemplate jdbc; org.springframework.context.ApplicationEventPublisher events;",
        """
        pool.execute(() -> { });
        list.get(0);
        jdbc.query("x", row -> "y");
        events.publishEvent("x");
        run();
        missing.send();
        """,
    )

    fun testNoCode() {
        val file = myFixture.addFileToProject("shop/B.java", "package shop; public interface B { void run(); }") as PsiJavaFile
        assertEquals(emptyList<OutsideCall>(), OutsideCalls(MessageLinks(project)).of(file.classes.single().methods.single()))
    }
}
