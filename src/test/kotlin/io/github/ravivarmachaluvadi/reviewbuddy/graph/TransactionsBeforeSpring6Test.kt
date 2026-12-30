package io.github.ravivarmachaluvadi.reviewbuddy.graph

import com.intellij.testFramework.fixtures.LightJavaCodeInsightFixtureTestCase

/** Phase 8d: before Spring 6 only public methods get a transaction; `@Async` never asked for that. */
class TransactionsBeforeSpring6Test : LightJavaCodeInsightFixtureTestCase() {

    fun testOnlyPublicMethods() {
        myFixture.addClass("package org.springframework.transaction.annotation; public @interface Transactional { }")
        myFixture.addClass("package org.springframework.scheduling.annotation; public @interface Async { }")
        val cls = myFixture.addClass(
            """
            package shop;
            @org.springframework.transaction.annotation.Transactional public class A {
              public void open() { }
              protected void kept() { }
              void near() { }
              @org.springframework.scheduling.annotation.Async void later() { }
            }
            """.trimIndent(),
        )
        assertEquals(
            listOf("open ONE false", "kept nothing", "near nothing", "later NOTHING true"),
            cls.methods.map { method -> "${method.name} ${Transactions.around(method)?.let { "${it.asks} ${it.async}" } ?: "nothing"}" },
        )
    }
}
