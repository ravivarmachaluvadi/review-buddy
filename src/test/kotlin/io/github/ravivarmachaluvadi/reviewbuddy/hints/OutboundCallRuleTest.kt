package io.github.ravivarmachaluvadi.reviewbuddy.hints

/** New calls to other services: HTTP clients called from changed methods, and changed Feign or HTTP-interface clients. */
class OutboundCallRuleTest : HintTestCase() {

    private val path = "src/main/java/shop/PriceClient.java"

    private val base = """
        package shop;
        import org.springframework.web.client.RestTemplate;
        public class PriceClient {
            private final RestTemplate restTemplate;
            private final Cache cache;
            public PriceClient(RestTemplate restTemplate, Cache cache) {
                this.restTemplate = restTemplate;
                this.cache = cache;
            }
            public long price(String sku) {
                return restTemplate.getForObject("/prices/" + sku, Long.class);
            }
            public long cached(String sku) {
                return cache.get(sku);
            }
        }
    """

    private fun run(branch: String, base: String = this.base, path: String = this.path) = hintsWithLines(HintKind.OUTBOUND_CALL, changed(path, base, branch))

    fun testNewCallOnAFieldOfAClientType() {
        val branch = base.edit(
            "                return cache.get(sku);",
            "                Long fresh = restTemplate.getForObject(\"/prices/{sku}\", Long.class, sku);\n                return fresh != null ? fresh : cache.get(sku);",
        )
        assertEquals(
            listOf("14: PriceClient.cached(String) calls RestTemplate: restTemplate.getForObject(\"/prices/{sku}\", Long.class, sku)"),
            run(branch),
        )
    }

    /**
     * Setting a client up sends nothing. Found on hertzbeat #4195 (phase 4j-1): `restTemplate.setInterceptors(..)` in a
     * `@Bean` method was a "new outbound call".
     */
    fun testSettingAClientUpIsNotACall() {
        val branch = """
            package shop;
            public class Clients {
                public RestTemplate restTemplate(Factory factory) {
                    RestTemplate restTemplate = new RestTemplate(factory);
                    restTemplate.setInterceptors(List.of(new Header()));
                    restTemplate.getMessageConverters().add(new Text());
                    new RestTemplate().setErrorHandler(new Quiet());
                    return restTemplate;
                }
                public WebClient prices(WebClient webClient) {
                    return webClient.mutate().baseUrl("http://prices").build();
                }
                public OkHttpClient patient(OkHttpClient client) {
                    return client.newBuilder().callTimeout(MINUTE).build();
                }
                public void stop(CloseableHttpClient httpClient) {
                    httpClient.close();
                }
            }
        """
        assertEquals(emptyList<String>(), hints(HintKind.OUTBOUND_CALL, changed("src/main/java/shop/Clients.java", null, branch)))
    }

    /** What does send stays a call: `getForObject` is no getter, and a client set up on the way still calls. */
    fun testACallThatLooksLikeSettingUpIsStillACall() {
        val branch = """
            package shop;
            public class Prices {
                public Object all(RestTemplate restTemplate, WebClient webClient, RestClient restClient) {
                    restTemplate.getForEntity("/prices", String.class);
                    webClient.mutate().baseUrl("http://prices").build().get().uri("/all").retrieve();
                    return restClient.get().uri("/all").retrieve();
                }
            }
        """
        assertEquals(
            listOf("RestTemplate: restTemplate.getForEntity(", "WebClient: webClient.mutate()", "RestClient: restClient.get()"),
            hints(HintKind.OUTBOUND_CALL, changed("src/main/java/shop/Prices.java", null, branch)).map { hint ->
                listOf("RestTemplate: restTemplate.getForEntity(", "WebClient: webClient.mutate()", "RestClient: restClient.get()").single { it in hint }
            },
        )
    }

    /** A call chain counts once, under the variable it starts from; making the client (`WebClient.create`) isn't a call. */
    fun testNewMethodWithAChainedCallOnALocalVariable() {
        val branch = base.edit(
            "        public long cached(String sku) {",
            """        public Long live(String sku) {
                        WebClient client = WebClient.create("http://prices");
                        return client.get()
                            .uri("/{sku}", sku)
                            .retrieve().bodyToMono(Long.class).block();
                    }
                    public long cached(String sku) {""",
        )
        assertEquals(
            listOf("15: PriceClient.live(String) calls WebClient: client.get().uri(\"/{sku}\", sku).retrieve().bodyToMono(Long.class).block()"),
            run(branch),
        )
    }

    fun testFeignClientMethodAdded() {
        val base = """
            package shop;
            import org.springframework.cloud.openfeign.FeignClient;
            import org.springframework.web.bind.annotation.GetMapping;
            @FeignClient(name = "pricing")
            public interface PricingApi {
                @GetMapping("/prices/{sku}")
                long price(String sku);
            }
        """
        val branch = base.edit("    long price(String sku);", "    long price(String sku);\n                @GetMapping(\"/stock/{sku}\")\n                int stock(String sku);")
        assertEquals(listOf("9: PricingApi.stock(String) added in a @FeignClient interface"), run(branch, base, "src/main/java/shop/PricingApi.java"))
    }

    /** The method changed, but its call to the other service is the same as before. */
    fun testExistingCallIsQuiet() {
        val branch = base.edit(
            "                return restTemplate.getForObject(\"/prices/\" + sku, Long.class);",
            "                if (sku.isBlank()) return 0;\n                return restTemplate.getForObject(\"/prices/\" + sku, Long.class);",
        )
        assertEquals(emptyList<String>(), run(branch))
    }

    private val chained = """
        package shop;
        public class Prices {
            private final WebClient client;
            public Mono<Long> price(String sku, Headers from) {
                return client.get().uri("/prices/" + sku).headers(headers -> {
                    headers.addAll(from);
                    headers.remove("Host");
                }).retrieve().bodyToMono(Long.class);
            }
        }
    """

    /**
     * Phase 6a: only a line inside a block given to the call changed, so the call isn't new. Seen on apache/shenyu #9237:
     * `WebClientPlugin.doRequest` sets the headers in such a block.
     */
    fun testALineChangedInABlockGivenToTheCallIsQuiet() {
        val added = chained.edit("                    headers.remove(\"Host\");", "                    headers.remove(\"Host\");\n                    headers.add(\"X-Shop\", \"1\");")
        assertEquals("a line added in the lambda's block", emptyList<String>(), run(added, chained))

        val listener = """
            package shop;
            public class Prices {
                private final OkHttpClient client;
                public void price(Request request) {
                    client.newCall(request).enqueue(new Callback() {
                        public void onResponse(Response response) { log(response); }
                    });
                }
            }
        """
        assertEquals("an anonymous class's method", emptyList<String>(), run(listener.edit("{ log(response); }", "{ log(response); done(); }"), listener))
    }

    /** What must still be a hint: another address or method, also when the address is written in a lambda. */
    fun testAnotherAddressOrMethodIsStillANewCall() {
        fun calls(from: String, to: String, base: String = chained) = run(base.edit(from, to), base).size
        assertEquals("another address", 1, calls("uri(\"/prices/\" + sku)", "uri(\"/v2/prices/\" + sku)"))
        assertEquals("another method", 1, calls("client.get()", "client.delete()"))

        val built = chained.edit("uri(\"/prices/\" + sku)", "uri(b -> b.path(\"/prices\").build(sku))")
        assertEquals("in a short lambda", 1, calls("b.path(\"/prices\")", "b.path(\"/v2/prices\")", built))
        val block = chained.edit("uri(\"/prices/\" + sku)", "uri(b -> { return b.path(\"/prices\").build(sku); })")
        assertEquals("in a lambda with a block", 1, calls("b.path(\"/prices\")", "b.path(\"/v2/prices\")", block))
        // The hint shows the first 140 characters; what comes after them counts too
        val long = chained.edit("uri(\"/prices/\" + sku)", "uri(\"/${"prices/".repeat(30)}\" + sku)")
        assertEquals("at the end of a long address", 1, calls("prices/\" + sku)", "prices/v2/\" + sku)", long))
    }

    /** A second call like the first, and a call made inside the block, are both new. */
    fun testANewCallBesideOrInsideTheBlockIsStillFound() {
        val twice = chained.edit(
            "                return client.get()",
            "                client.get().uri(\"/prices/\" + sku).headers(headers -> { headers.clear(); }).retrieve().bodyToMono(Long.class);\n                return client.get()",
        )
        assertEquals("the same call twice", 1, run(twice, chained).size)
        val inside = chained.edit("                    headers.remove(\"Host\");", "                    headers.add(\"T\", client.post().uri(\"/token\").retrieve().block());")
        assertEquals(listOf("7: Prices.price(String, Headers) calls WebClient: client.post().uri(\"/token\").retrieve().block()"), run(inside, chained))
    }

    fun testCallOnSomethingElseIsQuiet() {
        val branch = base.edit("                return cache.get(sku);", "                cache.touch(sku);\n                return cache.get(sku);")
        assertEquals(emptyList<String>(), run(branch))
    }
}
