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
        myFixture.addFileToProject("shop/Guava.java", "package shop;\nimport com.acme.EventListener;\npublic class Guava { @EventListener void on(Paid paid) { int x = 1; } }")
        myFixture.addFileToProject(
            "shop/Out.java",
            "package shop;\nimport org.springframework.context.ApplicationEventPublisher;\nimport com.acme.Bus;\npublic class Out { ApplicationEventPublisher publisher; Bus bus; public void out() { publisher.publishEvent(new Paid()); bus.publishEvent(new Paid()); } }",
        )
        val out = JavaPsiFacade.getInstance(project).findClass("shop.Out", GlobalSearchScope.projectScope(project))!!.methods.single()
        val sent = MessageLinks(project).sends(out).single()
        assertEquals("publishes event Paid", sent.message.sends())
        assertEquals(listOf("Bills.on", "Mails.on, after the commit, in another thread"), sent.listeners.map { CallTargets.node(it).display + sent.to(it).how })
    }
}
