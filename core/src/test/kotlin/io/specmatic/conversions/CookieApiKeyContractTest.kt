package io.specmatic.conversions

import com.sun.net.httpserver.HttpServer
import io.specmatic.core.APIKeySecuritySchemeConfiguration
import io.specmatic.core.Feature
import io.specmatic.core.HttpRequest
import io.specmatic.core.HttpResponse
import io.specmatic.core.OpenAPISecurityConfiguration
import io.specmatic.core.Resolver
import io.specmatic.core.Result
import io.specmatic.core.SecurityConfiguration
import io.specmatic.core.SpecmaticConfig
import io.specmatic.core.parseContractFileToFeature
import io.specmatic.core.pattern.parsedJSONObject
import io.specmatic.core.substitution.SubstitutionImpl
import io.specmatic.core.utilities.ContractPathData
import io.specmatic.core.value.EmptyString
import io.specmatic.mock.ScenarioStub
import io.specmatic.stub.FeatureStubsResult
import io.specmatic.stub.HttpStub
import io.specmatic.stub.loadContractStubsFromFilesAsResults
import io.specmatic.test.ScenarioAsTest
import io.specmatic.test.TestExecutor
import io.specmatic.testPort
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import java.io.File
import java.net.InetSocketAddress
import java.net.URI

class CookieApiKeyContractTest {
    @TempDir
    lateinit var directory: File

    @Test
    fun `generates a cookie credential when no key is configured`() {
        val requests = runTests(feature(sessionKey = null))

        assertThat(requests.single().cookiePairs()).singleElement().asString().matches("session=[^;=]+")
    }

    @Test
    fun `uses the security scheme environment credential before generating a fallback`() {
        val schemeName = "ReplayTestSessionAuth"
        val previousValue = System.getProperty(schemeName)
        System.setProperty(schemeName, "environment-session")
        try {
            val environmentSpec = spec.replace("SessionAuth", schemeName)
            assertThat(runTests(feature(yaml = environmentSpec, sessionKey = null)).single().cookiePairs())
                .containsExactly("session=environment-session")
        } finally {
            if (previousValue == null) System.clearProperty(schemeName)
            else System.setProperty(schemeName, previousValue)
        }
    }

    @Test
    fun `programmatic stubs require both credentials in a combined requirement`() {
        val feature = feature(yaml = combinedSpec)
        val headerOnly = HttpRequest(method = "GET", path = "/data", headers = mapOf("X-Client-Key" to "client"))
        val complete = headerOnly.copy(headers = headerOnly.headers + ("Cookie" to "session=client-session"))

        assertThat(feature.stubResponse(headerOnly).first).isNull()
        assertThat(feature.lookupResponse(headerOnly).status).isEqualTo(400)
        assertThat(feature.stubResponse(complete).first?.scenario?.status).isEqualTo(200)
        assertThat(feature.lookupResponse(complete).status).isEqualTo(200)
    }

    @Test
    fun `non-lenient mock loading supports a cookie security scheme`() {
        val contract = directory.resolve("contract.yaml").apply { writeText(combinedSpec) }

        val result = loadContractStubsFromFilesAsResults(
            listOf(ContractPathData(directory.path, contract.path)),
            emptyList(),
            SpecmaticConfig(),
        ).single()

        assertThat(result).isInstanceOf(FeatureStubsResult.Success::class.java)
    }

    @ParameterizedTest
    @ValueSource(booleans = [false, true])
    fun `programmatic mocks select an example and preserve spec fallback and strict mode`(strictMode: Boolean) {
        val mockSpec = combinedSpec.replace(
            "        '400':\n          description: Bad request\n        '401':\n          description: Unauthorized",
            "        '201':\n          description: Matched example",
        )
        val exampleRequest = HttpRequest(method = "GET", path = "/data", headers = mapOf("X-Client-Key" to "example-client", "Cookie" to "session=example-session"))
        val fallbackRequest = exampleRequest.copy(headers = exampleRequest.headers + ("X-Client-Key" to "other-client"))
        val invalidRequest = exampleRequest.copy(headers = emptyMap())
        val example = ScenarioStub(request = exampleRequest, response = HttpResponse(status = 201, body = EmptyString))

        HttpStub(feature(yaml = mockSpec), listOf(example), port = testPort(), strictMode = strictMode).use { stub ->
            assertThat(stub.client.execute(exampleRequest).status).isEqualTo(201)
            assertThat(stub.client.execute(fallbackRequest).status).isEqualTo(if (strictMode) 400 else 200)
            assertThat(stub.client.execute(invalidRequest).status).isEqualTo(400)
        }
    }

    @Test
    fun `reports a missing named auth cookie during contract request matching`() {
        val scenario = feature().scenarios.first { it.status == 200 }
        val request = HttpRequest(method = "GET", path = "/data", headers = mapOf("Cookie" to "theme=dark"))

        val failure = scenario.matches(request) as Result.Failure

        assertThat(failure.toFailureReport().toText()).contains("REQUEST.PARAMETERS.HEADER.Cookie.session", "Expected cookie \"session\" was missing")
    }

    @Test
    fun `reports the named auth cookie when checking for unexpected credentials`() {
        val scheme = APIKeyInCookieSecurityScheme("session", apiKey = null)
        val request = HttpRequest(headers = mapOf("Cookie" to "theme=dark; session=supplied"))

        val failure = scheme.failIfInRequest(request, Resolver()) as Result.Failure

        assertThat(failure.toFailureReport().toText()).contains("HEADER.Cookie.session", "Cookie \"session\" was unexpected")
    }

    @Test
    fun `keeps the inline auth cookie while retaining other cookies`() {
        val requests = runTests(feature(yaml = inlineCookieSpec), response = { HttpResponse.ok("ok") })

        assertThat(requests.single().cookiePairs()).containsExactlyInAnyOrder("theme=dark", "session=inline")
    }

    @Test
    fun `strict mocks match inline examples with the auth cookie and preserve other cookie expectations`() {
        HttpStub(feature(yaml = inlineCookieSpec), emptyList(), port = testPort(), strictMode = true).use { stub ->
            val request = HttpRequest(method = "GET", path = "/data", headers = mapOf("Cookie" to "theme=dark; session=caller-session"))
            val matching = stub.client.execute(request)
            assertThat(matching.status).isEqualTo(200)
            assertThat(matching.body.toStringLiteral()).isEqualTo("ok")

            val wrongTheme = request.copy(headers = mapOf("Cookie" to "theme=light; session=caller-session"))
            assertThat(stub.client.execute(wrongTheme).status).isEqualTo(400)
        }
    }

    @ParameterizedTest
    @ValueSource(ints = [200, 401])
    fun `keeps the auth cookie supplied by an external example`(status: Int) {
        val session = if (status == 401) "expired-session" else "example-session=="
        externalExample(status, """{"cookie":"session=$session; session=duplicate"}""")

        val requests = runTests(feature()) { request ->
            val responseStatus = if ("session=expired-session" in request.cookiePairs()) 401 else 200
            HttpResponse(status = responseStatus, body = EmptyString)
        }

        val exampleRequest = requests.single { it.expectedResponseCode() == status }
        assertThat(exampleRequest.cookiePairs()).containsExactlyInAnyOrder("session=$session")
    }

    @Test
    fun `adds the configured credential to an explicit 401 example that omits the auth cookie`() {
        externalExample(401, """{}""")

        val requests = runTests(feature())

        val exampleRequest = requests.single { it.expectedResponseCode() == 401 }
        assertThat(exampleRequest.cookiePairs()).containsExactly("session=configured-session")
    }

    @Test
    fun `keeps both credentials in a complete combined external requirement`() {
        externalExample(200, """{"Cookie":"session=example-session","X-Client-Key":"example-client"}""")

        val requests = runTests(feature(yaml = combinedSpec))

        val request = requests.single()
        assertThat(request.cookiePairs()).containsExactly("session=example-session")
        assertThat(request.getHeader("X-Client-Key")).isEqualTo("example-client")
    }

    @Test
    fun `keeps a partial cookie credential and preserves header API key precedence`() {
        val headerSpec = combinedSpec.replace("in: cookie\n      name: session", "in: header\n      name: X-Session-Key")
        externalExample(200, """{"X-Session-Key":"example-session"}""")
        val headerRequest = runTests(feature(yaml = headerSpec)).single()
        assertThat(headerRequest.getHeader("X-Session-Key")).isEqualTo("configured-session")
        assertThat(headerRequest.getHeader("X-Client-Key")).isEqualTo("configured-client")

        externalExample(200, """{"Cookie":"session=example-session"}""")
        val cookieRequest = runTests(feature(yaml = combinedSpec)).single()
        assertThat(cookieRequest.cookiePairs()).containsExactly("session=example-session")
        assertThat(cookieRequest.getHeader("X-Client-Key")).isEqualTo("configured-client")
    }

    @Test
    fun `generates separate requests for alternative cookie and header requirements`() {
        val alternativeSpec = spec.replace("- SessionAuth: []", "- SessionAuth: []\n  - ClientAuth: []")

        val requests = runTests(feature(yaml = alternativeSpec))

        assertThat(requests).hasSize(2)
        val cookieRequest = requests.single { it.cookiePairs().isNotEmpty() }
        assertThat(cookieRequest.cookiePairs()).containsExactly("session=configured-session")
        assertThat(cookieRequest.getHeader("X-Client-Key")).isNull()
        val headerRequest = requests.single { it.getHeader("X-Client-Key") != null }
        assertThat(headerRequest.getHeader("X-Client-Key")).isEqualTo("configured-client")
        assertThat(headerRequest.cookiePairs()).isEmpty()
    }

    @Test
    fun `skips cookie credential injection on a public operation`() {
        val publicSpec = spec.replace("    get:", "    get:\n      security: []")

        assertThat(runTests(feature(yaml = publicSpec)).single().cookiePairs()).isEmpty()
    }

    @Test
    fun `sends cookie authentication with generated negative tests for a query parameter`() {
        val negativeSpec = spec.replace(
            "    get:",
            """
                |    get:
                |      parameters:
                |        - name: limit
                |          in: query
                |          required: true
                |          schema: {type: integer}
            """.trimMargin().trimEnd()
        )
        val feature = feature(yaml = negativeSpec).enableGenerativeTesting()
        val requests = runTests(feature) { request ->
            val status = if (hasValidLimit(request)) 200 else 400
            HttpResponse(status = status, body = EmptyString)
        }

        assertThat(requests.filterNot(::hasValidLimit)).isNotEmpty()
        assertThat(requests).allSatisfy { request ->
            assertThat(request.cookiePairs()).containsExactly("session=configured-session")
        }
    }

    @Test
    fun `preserves negative mutations of a declared raw Cookie header`() {
        val cookieSpec = inlineCookieSpec.replace(
            "schema: {type: string}\n          examples:",
            "required: true\n          schema: {type: string, pattern: '^theme=dark$'}\n          examples:",
        ).replace("session=inline; theme=dark; session=duplicate", "theme=dark")
        val requests = runTests(feature(yaml = cookieSpec).enableGenerativeTesting()) { request ->
            if (request.cookiePairs().contains("theme=dark")) HttpResponse.ok("ok")
            else HttpResponse(status = 400, body = EmptyString)
        }

        val negativeRequests = requests.filter { it.expectedResponseCode() == 400 }
        assertThat(negativeRequests.any { it.getHeader("Cookie") == null }).isTrue()
        assertThat(negativeRequests.filter { it.getHeader("Cookie") != null }).isNotEmpty().allSatisfy { request ->
            assertThat(request.cookiePairs()).contains("session=configured-session").doesNotContain("theme=dark")
        }
    }

    @Test
    fun `replays response cookies by name and isolates generated batches`() {
        externalExample(401, """{"Cookie":"session=expired-session"}""")
        val feature = feature(yaml = specWithLogin())
        val requests = runTests(feature) { request ->
            when (request.path) {
                "/login" -> HttpResponse(
                    status = 200,
                    headers = mapOf("Set-Cookie" to "session=issued; Path=/~~theme=dark; Path=/"),
                    body = EmptyString,
                )
                else -> HttpResponse(status = request.expectedResponseCode()!!, body = EmptyString)
            }
        }

        assertThat(requests.first().path).isEqualTo("/login")
        assertThat(requests.single { it.path == "/data" && it.expectedResponseCode() == 200 }.cookiePairs())
            .containsExactlyInAnyOrder("session=issued", "theme=dark")
        assertThat(requests.single { it.expectedResponseCode() == 401 }.cookiePairs())
            .containsExactlyInAnyOrder("session=expired-session", "theme=dark")
        assertThat(runTests(feature).single { it.path == "/data" && it.expectedResponseCode() == 200 }.cookiePairs())
            .containsExactly("session=configured-session")
    }

    @Test
    fun `allows live extra cookies and rejects undeclared example cookies`() {
        externalExample(401, """{"Cookie":"theme=dark"}""")
        val feature = feature()
        val publicScenario = feature(yaml = spec.replace("    get:", "    get:\n      security: []")).scenarios.first()
        val request = HttpRequest(method = "GET", path = "/data", headers = mapOf("Cookie" to "theme=dark"))

        assertThat(publicScenario.matches(request)).isInstanceOf(Result.Success::class.java)
        val validation = feature.validateAndFilterExamples().second
        assertThat(validation).isInstanceOf(Result.Failure::class.java)
        assertThat(validation.reportString()).contains(
            "REQUEST.PARAMETERS.HEADER.Cookie",
            "theme",
            "cookie security scheme",
            "declare a Cookie header parameter",
        )
    }

    @Test
    fun `resolves a cookie pair from external example data`() {
        val lookup = "\$(lookup.sessions[user].credential)"
        externalExample(200, """{"Cookie":"session=$lookup"}""", """"lookup":{"sessions":{"*":{"credential":"resolved"}}},""")

        assertThat(runTests(feature()).single().cookiePairs()).containsExactly("session=resolved")
    }

    @Test
    fun `rejects undeclared cookies introduced by an example lookup`() {
        val lookup = "\$(lookup.sessions[user].credential)"
        externalExample(
            200,
            """{"Cookie":"session=$lookup"}""",
            """"lookup":{"sessions":{"*":{"credential":"resolved; theme=dark"}}},""",
        )
        val test = feature().generateContractTests().single()
        val requests = mutableListOf<HttpRequest>()

        val result = test.runTest(object : TestExecutor {
            override fun execute(request: HttpRequest): HttpResponse {
                requests.add(request)
                return HttpResponse(status = 200, body = EmptyString)
            }
        })

        assertThat(result.result).isInstanceOf(Result.Failure::class.java)
        assertThat(result.result.reportString()).contains("REQUEST.PARAMETERS.HEADER.Cookie", "theme", "cookie security scheme")
        assertThat(requests).isEmpty()
    }

    @Test
    fun `resolves inline cookie pairs through header substitution`() {
        val lookup = "\$(lookup.sessions[user].credential)"
        val inlineSpec = inlineCookieSpec.replace("session=inline", "session=$lookup")
        val inlineTest = feature(yaml = inlineSpec).generateContractTests().single() as ScenarioAsTest
        val data = parsedJSONObject("""{"lookup":{"sessions":{"*":{"credential":"resolved"}}}}""")
        val test = inlineTest.copy(substitution = SubstitutionImpl.empty(data))

        val result = test.runTest(object : TestExecutor {
            override fun execute(request: HttpRequest): HttpResponse = HttpResponse.ok("ok")
        })

        assertThat(result.result.isSuccess()).isTrue()
        assertThat(result.request?.cookiePairs()).containsExactlyInAnyOrder("session=resolved", "theme=dark")
    }

    @Test
    fun `validates the authored raw header independently of named security`() {
        val rawCookieSpec = inlineCookieSpec.replace(
            "schema: {type: string}\n          examples:",
            "schema: {type: string, enum: ['theme=dark']}\n          examples:",
        ).replace("session=inline; theme=dark; session=duplicate", "theme=dark")
        val validFeature = feature(yaml = rawCookieSpec)
        val invalidFeature = feature(yaml = rawCookieSpec.replace("value: \"theme=dark\"", "value: \"theme=light\""))

        assertThat(validFeature.validateAndFilterExamples().second).isInstanceOf(Result.Success::class.java)
        assertThat(invalidFeature.validateAndFilterExamples().second).isInstanceOf(Result.Failure::class.java)
        assertThat(runTests(validFeature) { HttpResponse.ok("ok") }.single().cookiePairs())
            .containsExactlyInAnyOrder("theme=dark", "session=configured-session")
    }

    @Test
    fun `replays multiple Set-Cookie fields from the HTTP transport`() {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/login") { exchange ->
            exchange.responseHeaders.add("Set-Cookie", "session=issued; Path=/")
            exchange.responseHeaders.add("Set-Cookie", "theme=dark; Path=/")
            exchange.sendResponseHeaders(200, -1)
            exchange.close()
        }
        server.createContext("/data") { exchange ->
            val cookies = exchange.requestHeaders.getFirst("Cookie").orEmpty().split(';').map(String::trim)
            val status = if (cookies.toSet() == setOf("session=issued", "theme=dark")) 200 else 400
            exchange.sendResponseHeaders(status, -1)
            exchange.close()
        }
        server.start()

        try {
            val batch = feature(yaml = specWithLogin()).generateContractTests()
            val baseUrl = "http://127.0.0.1:${server.address.port}"
            val results = batch.map { it.runTest(baseUrl, 5000).result }.toList()
            assertThat(results).hasSize(2).allSatisfy { result ->
                assertThat(result.isSuccess()).withFailMessage(result.toString()).isTrue()
            }
        } finally {
            server.stop(0)
        }
    }

    private fun specWithLogin(): String = spec.replace(
            "paths:\n",
            """paths:
              |  /login:
              |    post:
              |      security: []
              |      responses:
              |        '200':
              |          description: Signed in
              |
            """.trimMargin()
        )

    private fun hasValidLimit(request: HttpRequest): Boolean =
        request.queryParams.paramPairs.any { (name, value) -> name == "limit" && value.toIntOrNull() != null }

    private fun feature(yaml: String = spec, sessionKey: String? = "configured-session"): Feature {
        val contract = directory.resolve("contract.yaml").apply { writeText(yaml) }
        val schemes = buildMap {
            put("ClientAuth", APIKeySecuritySchemeConfiguration("apiKey", "configured-client"))
            if (sessionKey != null) put("SessionAuth", APIKeySecuritySchemeConfiguration("apiKey", sessionKey))
        }
        return parseContractFileToFeature(
            contract.path,
            securityConfiguration = SecurityConfiguration(OpenAPI = OpenAPISecurityConfiguration(securitySchemes = schemes)),
            exampleDirPaths = listOf(directory.resolve("examples").path)
        ).loadExternalisedExamples()
    }

    private fun externalExample(status: Int, headers: String, additionalFields: String = "") {
        val examples = directory.resolve("examples").apply { mkdirs() }
        examples.resolve("session.json").writeText(
            """
            {
              $additionalFields
              "http-request": {"method":"GET", "path":"/data", "headers":$headers},
              "http-response": {"status":$status}
            }
            """.trimIndent()
        )
    }

    private fun runTests(
        feature: Feature,
        response: (HttpRequest) -> HttpResponse = { HttpResponse(status = it.expectedResponseCode()!!, body = EmptyString) }
    ): List<HttpRequest> {
        val requests = mutableListOf<HttpRequest>()
        val results = feature.executeTests(object : TestExecutor {
            override fun requestUri(request: HttpRequest): URI = URI(request.getURL("https://api.example.org"))

            override fun execute(request: HttpRequest): HttpResponse {
                requests.add(request)
                return response(request)
            }
        })
        assertThat(results.failureCount).withFailMessage(results.report()).isZero()
        assertThat(results.successCount).isEqualTo(requests.size).isPositive()
        return requests
    }

    private val spec = """
        openapi: 3.0.3
        info:
          title: Cookie authentication
          version: 1.0.0
        paths:
          /data:
            get:
              responses:
                '200':
                  description: OK
                '400':
                  description: Bad request
                '401':
                  description: Unauthorized
        components:
          securitySchemes:
            SessionAuth:
              type: apiKey
              in: cookie
              name: session
            ClientAuth:
              type: apiKey
              in: header
              name: X-Client-Key
        security:
          - SessionAuth: []
    """.trimIndent()

    private val combinedSpec = spec.replace("- SessionAuth: []", "- SessionAuth: []\n    ClientAuth: []")

    private val inlineCookieSpec = spec.replace(
        "    get:\n      responses:\n        '200':\n          description: OK",
        """
            |    get:
            |      parameters:
            |        - in: header
            |          name: Cookie
            |          schema: {type: string}
            |          examples:
            |            signed-in:
            |              value: "session=inline; theme=dark; session=duplicate"
            |      responses:
            |        '200':
            |          description: OK
            |          content:
            |            text/plain:
            |              schema: {type: string}
            |              examples:
            |                signed-in:
            |                  value: ok
        """.trimMargin().trimEnd()
    )
}
