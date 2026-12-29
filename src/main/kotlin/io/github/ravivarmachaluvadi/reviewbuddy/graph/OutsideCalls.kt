package io.github.ravivarmachaluvadi.reviewbuddy.graph

import com.intellij.psi.JavaRecursiveElementWalkingVisitor
import com.intellij.psi.PsiClass
import com.intellij.psi.PsiField
import com.intellij.psi.PsiMethod
import com.intellij.psi.PsiMethodCallExpression
import com.intellij.psi.PsiReferenceExpression
import com.intellij.psi.util.InheritanceUtil
import com.intellij.psi.util.PsiUtil

/**
 * A call in a method's code that leaves the application (phase 8d).
 *
 * @param what "calls RestTemplate.postForEntity", "sends to Kafka orders"
 * @param line where it is written, 0-based
 */
internal data class OutsideCall(val what: String, val line: Int, val way: CallWay)

/**
 * Finds the calls of a method's own code that go to another service and wait for it, or send it something: HTTP clients, clients written as an
 * interface ([ClientChains]), Dubbo, gRPC, mail, and messages to Kafka, RabbitMQ and JMS ([MessageLinks]).
 *
 * Inside a read action, in smart mode.
 */
internal class OutsideCalls(private val messages: MessageLinks) {

    fun of(method: PsiMethod): List<OutsideCall> {
        val found = ArrayList<OutsideCall>()
        method.body?.accept(object : JavaRecursiveElementWalkingVisitor() {
            override fun visitMethodCallExpression(expression: PsiMethodCallExpression) {
                super.visitMethodCallExpression(expression)
                val what = what(expression) ?: return
                val line = Lines.at(expression.containingFile, (expression.methodExpression.referenceNameElement ?: expression).textOffset) ?: return
                found += OutsideCall(what, line, CallWay.of(expression))
            }
        })
        return found.distinctBy { it.line to it.what }
    }

    private fun what(call: PsiMethodCallExpression): String? {
        val name = call.methodExpression.referenceName ?: return null
        messages.sent(call)?.let { sent -> return if (sent.message.event || messages.sendsWithTheTransaction(call)) null else sent.message.sends() }
        val target = call.resolveMethod() ?: return null
        val cls = target.containingClass ?: return null
        return if (isOutside(name, target, cls, call)) "calls ${outermost(cls)}.$name" else null
    }

    private fun isOutside(name: String, target: PsiMethod, cls: PsiClass, call: PsiMethodCallExpression): Boolean = when {
        WAITING[name].orEmpty().any { InheritanceUtil.isInheritor(cls, it) } -> true
        name in BLOCKING && Transactions.isReactive(call.methodExpression.qualifierExpression?.type) -> chain(call).any { it.resolveMethod()?.containingClass?.qualifiedName?.startsWith(WEB_CLIENT) == true }
        // Returns before anything is sent
        Transactions.isReactive(target.returnType) -> false
        ClientChains.isRemote(target) -> true
        cls.name?.endsWith("BlockingStub") == true && InheritanceUtil.isInheritor(cls, "io.grpc.stub.AbstractStub") -> name != "build"
        else -> isDubbo(call)
    }

    /** `@DubboReference private PaymentApi payments`: the annotation is on the field, not on what is called. */
    private fun isDubbo(call: PsiMethodCallExpression): Boolean =
        ((PsiUtil.skipParenthesizedExprDown(call.methodExpression.qualifierExpression) as? PsiReferenceExpression)?.resolve() as? PsiField)?.let { EntryPointDetector.way(it, *DUBBO) } != null

    /** [call] and those it is made on: `client.get().uri(…).retrieve().bodyToMono(…).block()`. */
    private fun chain(call: PsiMethodCallExpression): Sequence<PsiMethodCallExpression> =
        generateSequence(call) { PsiUtil.skipParenthesizedExprDown(it.methodExpression.qualifierExpression) as? PsiMethodCallExpression }

    /** `RestClient` for its `RestClient.RequestHeadersSpec`. */
    private fun outermost(cls: PsiClass): String = generateSequence(cls) { it.containingClass }.last().name.orEmpty()

    private companion object {
        private const val WEB_CLIENT = "org.springframework.web.reactive.function.client.WebClient"
        private val BLOCKING = setOf("block", "blockFirst", "blockLast", "blockOptional")
        private val DUBBO = arrayOf("org.apache.dubbo.config.annotation.DubboReference", "org.apache.dubbo.config.annotation.Reference", "com.alibaba.dubbo.config.annotation.Reference")

        /** The methods that send a request and wait for the answer, by name, with the classes that have them. */
        private val WAITING: Map<String, List<String>> = listOf(
            listOf("org.springframework.web.client.RestOperations", "org.springframework.web.client.RestTemplate") to
                listOf("getForObject", "getForEntity", "headForHeaders", "postForLocation", "postForObject", "postForEntity", "put", "patchForObject", "delete", "optionsForAllow", "exchange", "execute"),
            listOf("org.springframework.web.client.RestClient.RequestHeadersSpec") to listOf("retrieve", "exchange", "exchangeForRequiredValue"),
            listOf("java.net.http.HttpClient") to listOf("send"),
            listOf("org.apache.http.client.HttpClient", "org.apache.hc.client5.http.classic.HttpClient", "okhttp3.Call", "retrofit2.Call", "cn.hutool.http.HttpRequest") to listOf("execute"),
            listOf("cn.hutool.http.HttpUtil") to listOf("get", "post", "downloadFile", "downloadString", "downloadBytes"),
            listOf("org.springframework.mail.MailSender", "jakarta.mail.Transport", "javax.mail.Transport") to listOf("send"),
        ).flatMap { (types, names) -> names.map { it to types } }.groupBy({ it.first }, { it.second }).mapValues { it.value.flatten() }
    }
}
