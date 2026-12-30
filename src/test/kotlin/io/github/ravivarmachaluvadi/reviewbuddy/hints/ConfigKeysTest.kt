package io.github.ravivarmachaluvadi.reviewbuddy.hints

import junit.framework.TestCase

/** Reading the keys of Spring config files without a YAML library: only keys and their lines matter, not values. */
class ConfigKeysTest : TestCase() {

    /** "key@line", 1-based, in line order. */
    private fun Map<String, Int>.describe(): List<String> = entries.sortedBy { it.value }.map { "${it.key}@${it.value + 1}" }

    /** Phase 7c: the names of topics and queues are read from here. A list or a block of text is no single value. */
    fun testValues() {
        val yaml = """
            topics: &names
              orders: "shop # orders" # the main one
              plain: shop.plain # another
              url: ${'$'}{HOST:http://x:80}
              list: [a, b]
              block: |
                text
              empty:
            flow: {a: one, b: 'it''s'}
            copy:
              <<: *names
            ---
            topics:
              plain: other
        """.trimIndent()
        val found = ConfigKeys.yamlValues(yaml)
        assertEquals(setOf("shop # orders"), found["topics.orders"])
        assertEquals(setOf("shop.plain", "other"), found["topics.plain"])
        assertEquals(setOf("\${HOST:http://x:80}"), found["topics.url"])
        assertEquals(setOf("one"), found["flow.a"])
        assertEquals(setOf("it's"), found["flow.b"])
        assertEquals(setOf("shop.plain"), found["copy.plain"])
        for (key in listOf("topics.list", "topics.block", "topics.empty")) assertEquals(key, setOf(null), found[key])
        assertFalse("topics" in found)
        assertEquals(mapOf("a.b" to setOf("one two", "three"), "c" to setOf("x=y")), ConfigKeys.propertyValues("a.b = one \\\n  two\n# no\na.b=three\nc:x=y"))
    }

    fun testNestedYamlKeysWithCommentsListsAndBlockText() {
        val text = """
            # the shop
            server:
              port: 8080   # default
            spring:
              profiles:
                include:
                  - metrics
                  - audit
              datasource:
                url: "jdbc:postgresql://localhost:5432/shop"
            banner: |
              Shop
                version: 1
            "quoted.key": yes
            empty-map: {}
            list-of-maps:
              - name: a
                size: 1
        """.trimIndent()
        assertEquals(
            listOf(
                "server.port@3",
                "spring.profiles.include@6",
                "spring.datasource.url@10",
                "banner@11",
                "quoted.key@14",
                "empty-map@15",
                "list-of-maps@16",
            ),
            ConfigKeys.yaml(text).describe(),
        )
    }

    /** Several documents in one file (one per profile): every key from any of them, at its first line. */
    fun testYamlDocuments() {
        val text = """
            server:
              port: 8080
            ---
            spring:
              config:
                activate:
                  on-profile: prod
            server:
              port: 80
            discount:
              max-percent: 20
        """.trimIndent()
        assertEquals(
            listOf("server.port@2", "spring.config.activate.on-profile@7", "discount.max-percent@11"),
            ConfigKeys.yaml(text).describe(),
        )
    }

    /**
     * Phase 4h-3: anchors, aliases and merge keys, as Spring (SnakeYAML) reads them. A merged key shows under every map
     * that merges it, at the `<<` line; a key written in that map itself keeps its own line, wherever the `<<` is.
     */
    fun testYamlAnchorsAliasesAndMergeKeys() {
        val text = """
            defaults: &defaults
              timeout: 5s
              retry:
                max: 3
            orders:
              <<: *defaults
              timeout: 10s
            payments: *defaults
            name: &name shop
            title: *name
            a: &a {x: 1}
            b: &b
              x: 2
              y: 2
            c:
              <<: [*a, *b]
            d: {<<: *a, z: 3}
        """.trimIndent()
        assertEquals(
            listOf(
                "defaults.timeout@2",
                "defaults.retry.max@4",
                "orders.retry.max@6",
                "orders.timeout@7",
                "payments.timeout@8",
                "payments.retry.max@8",
                "name@9",
                "title@10",
                "a.x@11",
                "b.x@13",
                "b.y@14",
                "c.x@16",
                "c.y@16",
                "d.x@17",
                "d.z@17",
            ),
            ConfigKeys.yaml(text).describe(),
        )
    }

    /**
     * Phase 4h-3: a flow map gives its keys as Spring reads them (`retry: {max: 3}` is `retry.max`), on one line or spread
     * over several, each at the line it is on; `{}` and lists stay one key, and the lines inside a list spread over
     * several lines are not read as keys.
     */
    fun testYamlFlowMapsAndLists() {
        val text = """
            retry: {max: 3, delay: 1s}
            empty: {}
            hosts: [a, b]
            client: {
              url: "http://x:80/{id}",   # a comment
              pool: {size: 4, 'idle-timeout': 30s},
              tags: [one,
                     two]
            }
            ports: [
              8080,
              key: 1
            ]
            after: yes
        """.trimIndent()
        assertEquals(
            listOf(
                "retry.max@1",
                "retry.delay@1",
                "empty@2",
                "hosts@3",
                "client.url@5",
                "client.pool.size@6",
                "client.pool.idle-timeout@6",
                "client.tags@7",
                "ports@10",
                "after@14",
            ),
            ConfigKeys.yaml(text).describe(),
        )
    }

    fun testProperties() {
        val text = """
            # comment
            ! also a comment
            server.port=8080
            spring.datasource.url = jdbc:postgresql://localhost/shop
            order.timeout: 30s
            order.message=first line \
              second line
            feature.flag
              spaced.key   value
        """.trimIndent()
        assertEquals(
            listOf("server.port@3", "spring.datasource.url@4", "order.timeout@5", "order.message@6", "feature.flag@8", "spaced.key@9"),
            ConfigKeys.properties(text).describe(),
        )
    }
}
