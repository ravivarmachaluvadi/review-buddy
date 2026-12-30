package io.github.ravivarmachaluvadi.reviewbuddy.graph

import com.intellij.psi.JavaPsiFacade
import com.intellij.psi.search.GlobalSearchScope
import com.intellij.testFramework.fixtures.LightJavaCodeInsightFixtureTestCase

/** Phase 8a in a project whose libraries aren't there, as before its first build: the imports have to say what is Spring's. */
class EventLinksWithoutSpringTest : LightJavaCodeInsightFixtureTestCase() {

    fun testImportsSayWhatIsSprings() {
        myFixture.addFileToProject("shop/Paid.java", "package shop; public class Paid { }")
        myFixture.addFileToProject("shop/Mails.java", "package shop;\nimport org.springframework.modulith.events.ApplicationModuleListener;\npublic class Mails { @ApplicationModuleListener void on(Paid paid) { int x = 1; } }")
        myFixture.addFileToProject("shop/Bills.java", "package shop;\nimport org.springframework.context.event.EventListener;\npublic class Bills { @EventListener void on(Paid paid) { int x = 1; } }")
        myFixture.addFileToProject("shop/Posts.java", "package shop;\nimport org.springframework.context.ApplicationListener;\nimport org.springframework.scheduling.annotation.Async;\npublic class Posts implements ApplicationListener<Paid> { @Async public void onApplicationEvent(Paid paid) { int x = 1; } }")
        myFixture.addFileToProject("shop/Guava.java", "package shop;\nimport com.acme.EventListener;\npublic class Guava { @EventListener void on(Paid paid) { int x = 1; } }")
        myFixture.addFileToProject(
            "shop/Out.java",
            "package shop;\nimport org.springframework.context.ApplicationEventPublisher;\nimport com.acme.Bus;\npublic class Out { ApplicationEventPublisher publisher; Bus bus; public void out() { publisher.publishEvent(new Paid()); bus.publishEvent(new Paid()); } }",
        )
        val out = JavaPsiFacade.getInstance(project).findClass("shop.Out", GlobalSearchScope.projectScope(project))!!.methods.single()
        val sent = MessageLinks(project).sends(out).single()
        assertEquals("publishes event Paid", sent.message.sends())
        assertEquals(listOf("Bills.on", "Mails.on, after the commit, in another thread", "Posts.onApplicationEvent, in another thread"), sent.listeners.map { CallTargets.node(it).display + sent.to(it).how })
    }

    /** Whether Spring's `@TransactionalEventListener` carries an `@EventListener` isn't known here, so what is handed on to one counts. */
    fun testWhatATeamsAnnotationHandsOn() {
        myFixture.addFileToProject("shop/Paid.java", "package shop; public class Paid { }")
        myFixture.addFileToProject("shop/Hears.java", """
            package shop;
            import org.springframework.context.event.EventListener;
            import org.springframework.core.annotation.AliasFor;
            import org.springframework.transaction.event.TransactionalEventListener;
            @TransactionalEventListener public @interface Hears { @AliasFor(annotation = EventListener.class, attribute = "classes") Class<?>[] only(); }
        """.trimIndent())
        myFixture.addFileToProject("shop/Bills.java", "package shop; public class Bills { @Hears(only = Paid.class) void on(Object paid) { int x = 1; } }")
        myFixture.addFileToProject("shop/Out.java", "package shop;\nimport org.springframework.context.ApplicationEventPublisher;\npublic class Out { ApplicationEventPublisher publisher; public void out() { publisher.publishEvent(new Paid()); } }")
        val sent = MessageLinks(project).sends(JavaPsiFacade.getInstance(project).findClass("shop.Out", GlobalSearchScope.projectScope(project))!!.methods.single()).single()
        assertEquals(listOf("Bills.on"), sent.listeners.map { CallTargets.node(it).display })
    }
}
