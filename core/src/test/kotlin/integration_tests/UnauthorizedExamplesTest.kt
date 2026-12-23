package integration_tests

import com.sun.net.httpserver.HttpServer
import io.specmatic.conversions.OpenApiSpecification
import io.specmatic.core.APIKeySecuritySchemeConfiguration
import io.specmatic.core.BearerSecuritySchemeConfiguration
import io.specmatic.core.HttpRequest
import io.specmatic.core.HttpResponse
import io.specmatic.core.OpenAPISecurityConfiguration
import io.specmatic.core.QueryParameters
import io.specmatic.core.SecurityConfiguration
import io.specmatic.core.pattern.parsedJSONObject
import io.specmatic.mock.ScenarioStub
import io.specmatic.stub.HttpStub
import io.specmatic.stub.SPECMATIC_RESPONSE_CODE_HEADER
import io.specmatic.testPort
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import java.io.File
import java.net.InetSocketAddress
import java.util.concurrent.LinkedBlockingQueue

class UnauthorizedExamplesTest {
    @TempDir
    lateinit var directory: File

    @Test
    fun `external examples execute over HTTP with existing credential generation`() {
        val examples = directory.resolve("products_examples").apply { mkdir() }
        examples.resolve("success.json").writeText(exampleJson("/products/key", 200, "ok"))
        examples.resolve("unauthorized.json").writeText(exampleJson("/products/composite", 401, "unauthorized"))
        examples.resolve("invalid.json").writeText(exampleJson("/products/key", 422, "invalid", "key=authored&page=invalid"))
        examples.resolve("bad-request.json").writeText(exampleJson("/products/key", 400, "bad request", "key=authored&page=bad"))

        val feature = feature().copy(strictMode = true).loadExternalisedExamples()
        feature.validateExamplesOrException()

        val outgoing = LinkedBlockingQueue<OutgoingRequest>()
        val responses = mapOf(
            200 to "ok",
            401 to "unauthorized",
            400 to "bad request",
            422 to "invalid",
        )

        val server = HttpServer.create(InetSocketAddress("localhost", 0), 0)
        server.createContext("/") { exchange ->
            val status = exchange.requestHeaders.getFirst(SPECMATIC_RESPONSE_CODE_HEADER).toInt()
            outgoing.add(OutgoingRequest(
                status,
                exchange.requestURI.path,
                exchange.requestURI.rawQuery.orEmpty().split("&").filter(String::isNotEmpty).toSet(),
                exchange.requestHeaders.getFirst("Authorization"),
            ))

            val body = """{"message":"${responses.getValue(status)}"}""".toByteArray()
            exchange.responseHeaders.set("Content-Type", "application/json")
            exchange.sendResponseHeaders(status, body.size.toLong())
            exchange.responseBody.use { it.write(body) }
        }

        server.start()
        try {
            val results = feature.generateContractTests(originalScenarios = feature.scenarios.filter { it.hasExamples() })
                .map { it.runTest("http://localhost:${server.address.port}", 5_000).result }
                .toList()

            assertThat(results.map { it.isSuccess() }).withFailMessage(results.joinToString("\n") { it.reportString() })
                .containsExactly(true, true, true, true)

            assertThat(outgoing).containsExactlyInAnyOrder(
                OutgoingRequest(200, "/products/key", setOf("key=configured-key"), null),
                OutgoingRequest(401, "/products/composite", setOf("key=configured-key"), "Bearer configured-token"),
                OutgoingRequest(400, "/products/key", setOf("key=authored", "page=bad"), null),
                OutgoingRequest(422, "/products/key", setOf("key=authored", "page=invalid"), null),
            )
        } finally {
            server.stop(0)
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = [false, true])
    fun `authored 401 examples load while live example matching and fallback keep their rules`(strictMode: Boolean) {
        val feature = feature()
        val response = HttpResponse(401, """{"message":"unauthorized"}""", mapOf("Content-Type" to "application/json"))
        val partialResponse = HttpResponse(401, """{"message":"partial unauthorized"}""", mapOf("Content-Type" to "application/json"))
        val malformed = HttpRequest(
            method = "GET",
            path = "/products/composite",
            headers = mapOf("Authorization" to "malformed-partial"),
            queryParametersMap = mapOf("key" to "authored", "page" to "1"),
        )

        val full = ScenarioStub(
            response = response,
            request = malformed.copy(headers = mapOf("Authorization" to "malformed-full")),
        )

        val partial = ScenarioStub(partial = ScenarioStub(
            response = partialResponse,
            request = malformed.copy(queryParams = QueryParameters(mapOf("key" to "authored"))),
        ))

        assertThat(feature.matchingStub(full).response.status).isEqualTo(401)
        assertThat(feature.matchingStub(partial).scenario?.status).isEqualTo(401)
        HttpStub(feature, scenarioStubs = listOf(full, partial), port = testPort(), strictMode = strictMode).use { stub ->
            val hit = stub.client.execute(malformed)
            val authoredCredentialMiss = stub.client.execute(malformed.copy(headers = mapOf("Authorization" to "malformed-other")))
            val validCredentialMiss = stub.client.execute(malformed.copy(headers = mapOf("Authorization" to "Bearer live-token")))
            val specificationInvalidMiss = stub.client.execute(malformed.copy(queryParams = QueryParameters(mapOf("key" to "authored", "page" to "wrong"))))

            assertThat(hit.status).isEqualTo(401)
            assertThat(hit.body).isEqualTo(parsedJSONObject("""{"message":"partial unauthorized"}"""))
            assertThat(authoredCredentialMiss.status).isEqualTo(400)
            assertThat(authoredCredentialMiss.body.toStringLiteral()).doesNotContain("partial unauthorized")
            assertThat(validCredentialMiss.status).isEqualTo(if (strictMode) 400 else 200)

            if (!strictMode) assertThat(validCredentialMiss.body).isEqualTo(parsedJSONObject("""{"message":"ok"}"""))
            assertThat(specificationInvalidMiss.status).isEqualTo(400)
            assertThat(specificationInvalidMiss.body.toStringLiteral()).doesNotContain("partial unauthorized")
        }
    }

    private fun feature() = OpenApiSpecification.fromYAML(
        yamlContent = specification,
        openApiFilePath = directory.resolve("products.yaml").path,
        securityConfiguration = SecurityConfiguration(OpenAPISecurityConfiguration(mapOf(
            "BearerAuth" to BearerSecuritySchemeConfiguration(token = "configured-token"),
            "ApiKey" to APIKeySecuritySchemeConfiguration(value = "configured-key"),
        ))),
    ).toFeature()

    private fun exampleJson(path: String, status: Int, message: String, query: String = ""): String {
        val requestPath = if (query.isEmpty()) path else "$path?$query"
        return """
        {
          "http-request": {"method":"GET","path":"$requestPath"},
          "http-response": {"status":$status,"headers":{"Content-Type":"application/json"},"body":{"message":"$message"}}
        }
        """.trimIndent()
    }

    private data class OutgoingRequest(val status: Int, val path: String, val query: Set<String>, val authorization: String?)
    private val specification = $$"""
    openapi: 3.0.3
    info: {title: Product authentication, version: '1'}
    paths:
      /products/composite:
        get:
          security:
            - BearerAuth: []
              ApiKey: []
          parameters:
            - name: page
              in: query
              schema: {type: integer}
          responses:
            '200':
              description: OK
              content:
                application/json:
                  schema:
                    type: object
                    required: [message]
                    properties:
                      message: {type: string, enum: [ok]}
            '401': {$ref: '#/components/responses/Message'}
      /products/key:
        get:
          security:
            - ApiKey: []
          parameters:
            - name: page
              in: query
              schema: {type: integer}
          responses:
            '200': {$ref: '#/components/responses/Message'}
            '400': {$ref: '#/components/responses/Message'}
            '422': {$ref: '#/components/responses/Message'}
    components:
      securitySchemes:
        BearerAuth: {type: http, scheme: bearer}
        ApiKey: {type: apiKey, in: query, name: key}
      responses:
        Message:
          description: Result message
          content:
            application/json:
              schema:
                type: object
                required: [message]
                properties:
                  message: {type: string}
    """.trimIndent()
}
