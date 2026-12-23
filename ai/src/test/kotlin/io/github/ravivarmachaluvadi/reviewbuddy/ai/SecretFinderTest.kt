package io.github.ravivarmachaluvadi.reviewbuddy.ai

import junit.framework.TestCase

/** Phase 6d: what looks like a secret in a question. Every secret here is made up, and put together so that no scanner takes it for one. */
class SecretFinderTest : TestCase() {

    private fun kinds(text: String) = SecretFinder.find(text).map { it.kind }

    private fun found(kind: String, vararg lines: String) = lines.forEach { assertEquals(it, listOf(kind), kinds(it)) }

    private fun quiet(vararg lines: String) = lines.forEach { assertEquals(it, emptyList<String>(), kinds(it)) }

    fun testPrivateKeys() {
        val dashes = "-".repeat(5)
        for (type in listOf("", "RSA ", "EC ", "OPENSSH ", "ENCRYPTED ")) found("a private key", "+    \"${dashes}BEGIN ${type}PRIVATE KEY$dashes\\n\" +")
        quiet("${dashes}BEGIN PUBLIC KEY$dashes", "${dashes}BEGIN CERTIFICATE$dashes", "// load the private key from the store")
    }

    fun testTokensOfKnownServices() {
        val filler = "Ab3dEf6hIj9kLm2nOp5qRs8tUv1wXy4zAb7d"
        found(
            "a token",
            " client(\"" + "gh" + "p_" + filler + "\");",
            " client(\"" + "github" + "_pat_" + filler + "\");",
            " client(\"" + "gl" + "pat-" + filler.take(20) + "\");",
            " client(\"" + "AK" + "IA" + "Q3EXAMPLE7KEY2ZX" + "\", region);",
            " client(\"" + "xo" + "xb-123456789012-" + filler + "\");",
            " client(\"" + "s" + "k-ant-api03-" + filler + "\");",
            " client(\"" + "s" + "k-proj-" + filler + "\");",
            " client(\"" + "AI" + "za" + filler.take(35) + "\");",
            " header(\"Authorization\", \"Bearer " + filler + "\");",
            " // eyJhbGciOiJIUzI1NiJ9" + ".eyJzdWIiOiIxMjM0NTY3ODkwIn0." + filler,
        )
        quiet(
            " header(\"Authorization\", \"Bearer \" + token);",
            " header(\"Authorization\", \"Bearer {token}\");",
            " // sk-learn, task-management-service-with-a-long-name-in-it",
            " return \"AKIA\";",
            " UUID.fromString(\"123e4567-e89b-12d3-a456-426614174000\");",
        )
    }

    fun testAPasswordWrittenAsAValue() {
        found(
            "a password",
            "+    private static final String DB_PASSWORD = \"Winter2026!\";",
            "-    String pwd=\"tr0ub4dor\";",
            "     dataSource.setPassword(\"Winter2026!\");",
            "     .password(\"Winter2026!\")",
            "     properties.put(\"spring.datasource.password\", \"Winter2026!\");",
            "     create user app identified by 'Winter2026!'",
            " @Value(\"\${db.password:Winter2026!}\")",
            " spring.datasource.password=Winter2026!",
            " String password = \"root\";",
        )
        found(
            "a key or token",
            " private String apiKey = \"9f8e7d6c5b4a39281706\";",
            " String clientSecret = \"9f8e7d6c5b4a39281706\";",
            " map.put(\"access_token\", \"9f8e7d6c5b4a39281706\");",
        )
    }

    /** Names, messages and places to put a password are no password. */
    fun testNamesOfSecretsAreNone() {
        quiet(
            " String password = request.getPassword();",
            " String PASSWORD = \"password\";",
            " String PASSWORD_KEY = \"spring.datasource.password\";",
            " String TOKEN_HEADER = \"X-Access-Token\";",
            " @RequestParam(\"password\") String password, @RequestParam(\"token\") String token",
            " String passwordError = \"The password is wrong\";",
            " String password = \"\";",
            " String password = \"\${DB_PASSWORD}\";",
            " @Value(\"\${db.password}\") String password;",
            " @Value(\"\${db.password:}\") String password;",
            " String password = \"******\";",
            " log.info(\"token={}\", mask(token));",
            " log.info(\"password=%s\", x);",
            " if (password == null || password.equals(\"\")) {",
            " where password = #{password}",
            " set token = ?, updated = now()",
            " KEY_PASSWORD_INVALID(\"KEY_PASSWORD_INVALID\", 400),",
            " String tokenType = \"bearer\";",
            " int maxTokens = 64000; String tokenizer = \"standard-tokenizer\";",
            " boolean passwordless = true;",
            " spring.datasource.password=",
            " String secretName = \"tls-cert-of-the-gateway\";",
            " String accessToken = \"customer-service-account\";",
            " String secretKey = \"ec2-instance-metadata\";",
            " assertThat(user.getPassword()).isEqualTo(expected);",
            // Found in public pull requests: translations, and files that hold a key
            " \"mail.password\": \"邮箱密码\",",
            " \"need-change-password\": \"请及时更新初始默认密码!\",",
            " getSsl(null, \"password\", \"classpath:test.jks\")",
            " setPrivateKey(\"classpath:ssl/ed25519-key-2026.pem\")",
            " setPrivateKey(\"file:/etc/ssl/ed25519-key-2026.pem\")",
        )
    }

    fun testConnectionStringsWithAPassword() {
        found(
            "a connection string with a password",
            " connect(\"postgres://app:Winter2026@db.example.com:5432/shop\");",
            " connect(\"mongodb+srv://app:Winter2026@cluster.example.com/shop\");",
            " connect(\"jdbc:mysql://db.example.com/shop?user=app&password=Winter2026\");",
            " connect(\"jdbc:sqlserver://db.example.com;user=app;password=Winter2026;encrypt=true\");",
            " connect(\"Server=db;Database=shop;User Id=app;Password=Winter2026;\");",
        )
        quiet(
            " connect(\"postgres://db.example.com:5432/shop\");",
            " connect(\"postgres://app:\${PASSWORD}@db.example.com/shop\");",
            " connect(\"postgres://\" + user + \":\" + password + \"@db.example.com/shop\");",
            " connect(\"jdbc:mysql://db.example.com/shop?user=app&password=\" + password);",
            " connect(\"jdbc:mysql://{host}/shop?password={password}\");",
            " // http://localhost:8080/a@b",
            " // see https://example.com:443/@scope/package",
        )
    }

    /** Where, by line; one line is named once, by the first thing wrong with it. The secret itself isn't in the result. */
    fun testSaysWhereAndNeverWhat() {
        val text = "Explain\n\n+ String password = \"Winter2026!\";\nfine\n+ connect(\"postgres://app:Winter2026@db/x\", \"password=Winter2026\");\n"
        val places = SecretFinder.find(text)
        assertEquals(listOf(2, 4), places.map { it.line })
        assertFalse(places.toString(), "Winter" in places.toString())
        assertEquals(places, SecretFinder.find(text.replace("\n", "\r\n")))
        assertEquals(emptyList<SecretPlace>(), SecretFinder.find(""))
    }

    /** A line of a megabyte, as minified code has, must not hang the preview. */
    fun testALongLineIsReadQuickly() {
        val start = System.nanoTime()
        SecretFinder.find("password".repeat(60_000) + "\n" + "a:".repeat(200_000) + "\n" + "x://".repeat(100_000) + "\n" + "password=\"" + " ".repeat(300_000))
        assertTrue("${(System.nanoTime() - start) / 1_000_000} ms", System.nanoTime() - start < 5_000_000_000)
    }
}
