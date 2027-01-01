package io.specmatic.stub

import io.specmatic.testPort
import io.mockk.every
import io.mockk.mockk
import io.specmatic.conversions.OpenApiSpecification
import io.specmatic.core.*
import io.specmatic.core.config.v2.SpecExecutionConfig
import io.specmatic.core.log.*
import io.specmatic.core.pattern.*
import io.specmatic.core.utilities.*
import io.specmatic.core.utilities.ContractPathData.Companion.specToBaseUrlMap
import io.specmatic.core.utilities.Flags.Companion.EXTENSIBLE_SCHEMA
import io.specmatic.core.value.BooleanValue
import io.specmatic.core.value.JSONObjectValue
import io.specmatic.core.value.NumberValue
import io.specmatic.core.value.StringValue
import io.specmatic.license.core.SpecmaticProtocol
import io.specmatic.mock.DELAY_IN_SECONDS
import io.specmatic.mock.ScenarioStub
import io.specmatic.osAgnosticPath
import io.specmatic.shouldMatch
import io.specmatic.test.LegacyHttpClient
import io.specmatic.stub.listener.MockEvent
import io.specmatic.stub.listener.MockEventListener
import io.specmatic.toViolationReportString
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.*
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.condition.DisabledOnOs
import org.junit.jupiter.api.condition.OS
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import org.springframework.http.HttpHeaders
import org.springframework.http.MediaType
import org.springframework.http.client.SimpleClientHttpRequestFactory
import org.springframework.web.client.HttpClientErrorException
import org.springframework.web.client.RestClient
import java.io.File
import java.net.ConnectException
import java.net.ServerSocket
import java.net.URI
import java.net.Socket
import java.net.SocketException
import java.net.HttpURLConnection
import java.net.URL
import java.io.BufferedReader
import java.io.InputStreamReader
import java.nio.file.Files
import java.nio.file.Paths
import java.util.*
import kotlin.io.path.absolutePathString
import kotlin.time.DurationUnit
import kotlin.time.ExperimentalTime
import kotlin.time.measureTime

private const val STUB_SHUTDOWN_TIMEOUT = 0L

internal class HttpStubTest {
    @Test
    fun `should serve a WSDL on its configured port when the contract source path is relative`() {
        val contractPath = "./src/test/resources/wsdl/hello.wsdl"
        val feature = parseContractFileToFeature(contractPath, specmaticConfig = SpecmaticConfig())
        val configuredPort = testPort()
        val fallbackPort = testPort(1)
        val configuredUrl = "http://localhost:$configuredPort"
        val contracts = listOf(ContractPathData(".", contractPath, baseUrl = configuredUrl))

        HttpStub(
            features = listOf(feature),
            port = fallbackPort,
            specToStubBaseUrlMap = contracts.specToBaseUrlMap()
        ).use { stub ->
            assertThat(stub.specToBaseUrlMap).containsEntry(feature.path, configuredUrl)
            val request = feature.scenarios.first().let { scenario ->
                scenario.httpRequestPattern.generate(Resolver(newPatterns = scenario.patterns))
            }

            assertThat(LegacyHttpClient(configuredUrl).execute(request).status).isEqualTo(200)
        }
    }

    @Test
    fun `should route root and nested synthetic features on the same port`() {
        val rootFeature = OpenApiSpecification.fromYAML(
            """
            openapi: 3.0.3
            info:
              title: Root service
              version: 1.0.0
            paths:
              /root-resource:
                get:
                  responses:
                    "200":
                      description: Root resource
            """.trimIndent(), "root.yaml"
        ).toFeature()
        val nestedFeature = OpenApiSpecification.fromYAML(
            """
            openapi: 3.0.3
            info:
              title: Nested service
              version: 1.0.0
            paths:
              /accounts:
                get:
                  responses:
                    "200":
                      description: Account
            """.trimIndent(), "nested.yaml"
        ).toFeature()
        val port = ServerSocket(0).use { it.localPort }
        val config = SpecmaticConfigV1V2Common(
            sources = listOf(
                Source(
                    stub = listOf(
                        SpecExecutionConfig.ObjectValue.FullUrl(baseUrl = "http://localhost:$port", specs = listOf("root.yaml")),
                        SpecExecutionConfig.ObjectValue.FullUrl(baseUrl = "http://localhost:$port/services/nested", specs = listOf("nested.yaml"))
                    )
                )
            )
        )

        HttpStub(
            features = listOf(rootFeature, nestedFeature),
            port = port,
            specmaticConfigSource = SpecmaticConfigSource.fromConfigObject(config),
            specToStubBaseUrlMap = mapOf(
                rootFeature.path to "http://localhost:$port",
                nestedFeature.path to "http://localhost:$port/services/nested"
            )
        ).use { stub ->
            val client = LegacyHttpClient(stub.endPoint)

            assertThat(client.execute(HttpRequest(method = "GET", path = "/root-resource")).status).isEqualTo(200)
            assertThat(client.execute(HttpRequest(method = "GET", path = "/services/nested/accounts")).status).isEqualTo(200)
        }
    }

    @Test
    fun `randomly generated HTTP response includes an HTTP header indicating that it was randomly generated`() {
        val gherkin = """
            Feature: API
            Scenario: API
                When GET /
                Then status 200
        """.trimIndent()

        val request = HttpRequest(method = "GET", path = "/")

        HttpStub(gherkin, port = testPort()).use { stub ->
            val response = LegacyHttpClient(stub.endPoint).execute(request)
            assertThat(response.headers[SPECMATIC_TYPE_HEADER]).isEqualTo("random")
        }
    }

    @Test
    fun `should use provided specmatic config instance`() {
        val gherkin = """
            Feature: Greeting
              Scenario: Say hello
                When GET /hello
                Then status 200
        """.trimIndent()

        val feature = parseGherkinStringToFeature(gherkin)
        val specmaticConfig = SpecmaticConfigV1V2Common(stub = StubConfiguration(delayInMilliseconds = 123))

        HttpStub(
            features = listOf(feature),
            specmaticConfigSource = SpecmaticConfigSource.fromConfigObject(specmaticConfig),
        port = testPort()).use { stub ->
            val specmaticConfigField = HttpStub::class.java.getDeclaredField("specmaticConfigInstance")
            specmaticConfigField.isAccessible = true
            val resolvedSpecmaticConfig = specmaticConfigField.get(stub)

            assertThat(resolvedSpecmaticConfig).isSameAs(specmaticConfig)
        }
    }

    @Test
    fun `should return yaml from first mocked openapi specification for yaml endpoint`() {
        val tempDir = Files.createTempDirectory("specmatic-swagger-spec-response").toFile()
        val openApiSpec = createOpenApiSpecWithImplicitOverlay(tempDir)
        val feature = parseContractFileToFeature(openApiSpec.canonicalPath)

        try {
            HttpStub(features = listOf(feature), port = testPort()).use { stub ->
                val response = RestClient.builder()
                    .requestFactory(SimpleClientHttpRequestFactory())
                    .build()
                    .get()
                    .uri(stub.endPoint + "/swagger/v1/swagger.yaml")
                    .retrieve()
                    .toEntity(String::class.java)

                assertThat(response.statusCode.value()).isEqualTo(200)
                assertThat(response.headers.contentType?.toString()).contains("application/yaml")
                assertThat(response.body).contains("openapi: 3.0.0")
                assertThat(response.body).contains("title: Title from overlay")
            }
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun `should return json from first mocked openapi specification for json endpoint`() {
        val tempDir = Files.createTempDirectory("specmatic-swagger-spec-json-response").toFile()
        val openApiSpec = createOpenApiSpecWithImplicitOverlay(tempDir)
        val feature = parseContractFileToFeature(openApiSpec.canonicalPath)

        try {
            HttpStub(features = listOf(feature), port = testPort()).use { stub ->
                val response = RestClient.builder()
                    .requestFactory(SimpleClientHttpRequestFactory())
                    .build()
                    .get()
                    .uri(stub.endPoint + "/swagger/v1/swagger.json")
                    .retrieve()
                    .toEntity(String::class.java)

                assertThat(response.statusCode.value()).isEqualTo(200)
                assertThat(response.headers.contentType?.toString()).contains("application/json")
                assertThat(response.body).contains("\"openapi\"")
                assertThat(response.body).contains("\"title\": \"Title from overlay\"")
                assertThat(response.body).doesNotContain(": null")
            }
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun `createStub should return 204 instead of later 400 when request Accept header is wildcard`() {
        val tempDir = Files.createTempDirectory("specmatic-create-stub-accept-negotiation").toFile()
        val openApiSpec = tempDir.resolve("api.yaml")
        val specmaticConfig = tempDir.resolve("specmatic.yaml")
        val port = ServerSocket(0).use { it.localPort }

        openApiSpec.writeText(
            """
            openapi: 3.0.3
            info:
              title: Terms conditions
              version: 1.0.0
            paths:
              /v1/clients/{id}/terms-conditions:
                post:
                  parameters:
                    - in: path
                      name: id
                      required: true
                      schema:
                        type: string
                  requestBody:
                    required: true
                    content:
                      application/json:
                        schema:
                          type: object
                          required:
                            - clientId
                            - termsCode
                            - businessContext
                            - version
                            - status
                          properties:
                            clientId:
                              type: string
                            termsCode:
                              type: string
                            businessContext:
                              type: string
                            version:
                              type: string
                            status:
                              type: string
                  responses:
                    '204':
                      description: No Content
                    '400':
                      description: Bad Request
                      content:
                        application/problem+json:
                          schema:
                            type: object
                            required:
                              - title
                              - status
                            properties:
                              title:
                                type: string
                              status:
                                type: integer
            """.trimIndent()
        )

        specmaticConfig.writeText(
            """
            version: 2
            contracts:
              - consumes:
                  - ${openApiSpec.canonicalPath}
            """.trimIndent()
        )

        try {
            createStub(
                host = "localhost",
                port = port,
                timeoutMillis = STUB_SHUTDOWN_TIMEOUT,
                givenConfigFileName = specmaticConfig.canonicalPath
            ).use { stub ->
                val response = stub.client.execute(
                    HttpRequest(
                        method = "POST",
                        path = "/v1/clients/COE:CLIENTCODE/terms-conditions",
                        headers = mapOf("Accept" to "*/*", "Content-Type" to "application/json"),
                        body = parsedJSONObject(
                            """
                            {
                              "clientId": "COE:CLIENTCODE",
                              "businessContext": "CLAIM_UPDATE_PAYOUT_METHOD",
                              "termsCode": "PRU-TC-2024",
                              "version": "v1.0.3",
                              "status": "ACCEPTED"
                            }
                            """.trimIndent()
                        )
                    )
                )

                assertThat(response.status).isEqualTo(204)
            }
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun `should log summary and not full swagger specification payload in logs and console`() {
        LogTail.clear()
        val tempDir = Files.createTempDirectory("specmatic-swagger-spec-log").toFile()
        val openApiSpec = createOpenApiSpecWithImplicitOverlay(tempDir)
        val feature = parseContractFileToFeature(openApiSpec.canonicalPath)

        try {
            val (consoleOutput, _) = captureStandardOutput(trim = false) {
                HttpStub(features = listOf(feature), log = ::consoleLog, port = testPort()).use { stub ->
                    RestClient.builder()
                        .requestFactory(SimpleClientHttpRequestFactory())
                        .build()
                        .get()
                        .uri(stub.endPoint + "/swagger/v1/swagger.yaml")
                        .retrieve()
                        .toEntity(String::class.java)

                    val logResponse = RestClient.builder()
                        .requestFactory(SimpleClientHttpRequestFactory())
                        .build()
                        .get()
                        .uri(stub.endPoint + "/_specmatic/log")
                        .retrieve()
                        .toEntity(String::class.java)

                    assertThat(logResponse.body).contains("(specification in ${openApiSpec.canonicalPath} was returned)")
                    assertThat(logResponse.body).doesNotContain("\"openapi\"")
                }
            }

            assertThat(consoleOutput).contains("(specification in ${openApiSpec.canonicalPath} was returned)")
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun `should include matched inline example name in console logs for non 2xx inline example`() {
        val specFile = File("src/test/resources/openapi/has_multiple_inline_examples.yaml").canonicalFile
        val feature = parseContractFileToFeature(specFile)

        val (consoleOutput, _) = captureStandardOutput(trim = false) {
            HttpStub(features = listOf(feature), log = ::consoleLog, port = testPort()).use { stub ->
                stub.client.execute(
                    HttpRequest(
                        method = "GET",
                        path = "/findAvailableProducts",
                        headers = mapOf("pageSize" to "20"),
                        queryParametersMap = mapOf("type" to "other")
                    )
                )
            }
        }

        assertThat(consoleOutput).contains("Contract matched: ${specFile.path}")
        assertThat(consoleOutput).contains("Example matched: FIND_TIMEOUT")
        assertThat(consoleOutput).contains("503 Service Unavailable")
    }

    @Test
    fun `should include matched inline example name in console logs for 2xx inline example`() {
        val specFile = File("src/test/resources/openapi/has_multiple_inline_examples.yaml").canonicalFile
        val feature = parseContractFileToFeature(specFile)

        val (consoleOutput, _) = captureStandardOutput(trim = false) {
            HttpStub(features = listOf(feature), log = ::consoleLog, port = testPort()).use { stub ->
                stub.client.execute(
                    HttpRequest(
                        method = "GET",
                        path = "/findAvailableProducts",
                        headers = mapOf("pageSize" to "10"),
                        queryParametersMap = mapOf("type" to "gadget")
                    )
                )
            }
        }

        assertThat(consoleOutput).contains("Contract matched: ${specFile.path}")
        assertThat(consoleOutput).contains("Example matched: FIND_SUCCESS")
        assertThat(consoleOutput).contains("200 OK")
    }

    @Test
    fun `should return plain text 409 from swagger endpoints when only wsdl is mocked`() {
        LogTail.clear()
        val wsdlFeature = parseContractFileToFeature("src/test/resources/wsdl/hello.wsdl")

        val (consoleOutput, _) = captureStandardOutput(trim = false) {
            HttpStub(features = listOf(wsdlFeature), log = ::consoleLog, port = testPort()).use { stub ->
                val yamlException = Assertions.assertThrows(HttpClientErrorException.Conflict::class.java) {
                    RestClient.builder()
                        .requestFactory(SimpleClientHttpRequestFactory())
                        .build()
                        .get()
                        .uri(stub.endPoint + "/swagger/v1/swagger.yaml")
                        .retrieve()
                        .toEntity(String::class.java)
                }

                assertThat(yamlException.statusCode.value()).isEqualTo(409)
                assertThat(yamlException.responseHeaders?.contentType?.toString()).contains("text/plain")
                assertThat(yamlException.responseBodyAsString).contains("No OpenAPI specifications are loaded in this mock server")

                val jsonException = Assertions.assertThrows(HttpClientErrorException.Conflict::class.java) {
                    RestClient.builder()
                        .requestFactory(SimpleClientHttpRequestFactory())
                        .build()
                        .get()
                        .uri(stub.endPoint + "/swagger/v1/swagger.json")
                        .retrieve()
                        .toEntity(String::class.java)
                }

                assertThat(jsonException.statusCode.value()).isEqualTo(409)
                assertThat(jsonException.responseHeaders?.contentType?.toString()).contains("text/plain")
                assertThat(jsonException.responseBodyAsString).contains("No OpenAPI specifications are loaded in this mock server")
                val logResponse = RestClient.builder()
                    .requestFactory(SimpleClientHttpRequestFactory())
                    .build()
                    .get()
                    .uri(stub.endPoint + "/_specmatic/log")
                    .retrieve()
                    .toEntity(String::class.java)
                assertThat(logResponse.body).contains("409 Conflict")
            }
        }

        assertThat(consoleOutput).contains("409 Conflict")
    }

    @Test
    fun `should serve mocked data before stub`() {
        val gherkin = """
Feature: Math API

Scenario: Square of a number
  When POST /number
  And request-body (number)
  Then status 200
  And response-body (number)
""".trim()

        val request = HttpRequest(method = "POST", path = "/number", body = NumberValue(10))
        val response = HttpResponse(status = 200, body = "100")

        HttpStub(gherkin, listOf(ScenarioStub(request, response)), port = testPort()).use { fake ->
            val postResponse = RestClient.builder()
                .requestFactory(SimpleClientHttpRequestFactory())
                .build()
                .post()
                .uri(fake.endPoint + "/number")
                .body("10")
                .retrieve()
                .toEntity(String::class.java)
            assertThat(postResponse.body).isEqualTo("100")
        }
    }

    @Test
    fun `should accept mocks dynamically over http`() {
        val gherkin = """
Feature: Math API

Scenario: Get a number
  When GET /number
  Then status 200
  And response-body (number)
""".trim()

        HttpStub(gherkin, port = testPort()).use { fake ->
            val mockData =
                """{"http-request": {"method": "GET", "path": "/number"}, "http-response": {"status": 200, "body": 10}}"""
            val stubSetupURL = "${fake.endPoint}/_specmatic/expectations"
            val headers = HttpHeaders()
            headers.contentType = MediaType.APPLICATION_JSON
            val stubResponse = RestClient.builder()
                .requestFactory(SimpleClientHttpRequestFactory())
                .build()
                .post()
                .uri(stubSetupURL)
                .headers { it.addAll(headers) }
                .body(mockData)
                .retrieve()
                .toEntity(String::class.java)

            assertThat(stubResponse.statusCode.value()).isEqualTo(200)
            val postResponse = RestClient.builder()
                .requestFactory(SimpleClientHttpRequestFactory())
                .build()
                .get()
                .uri(fake.endPoint + "/number")
                .retrieve()
                .toEntity(String::class.java)

            assertThat(postResponse.body).isEqualTo("10")
        }
    }

    @Test
    @DisabledOnOs(OS.WINDOWS)
    fun `should accept mocks with externalised response command dynamically over http`() {
        val gherkin = """
Feature: Math API

Scenario: Multiply a number by 3
  When GET /multiply/(value:number)
  Then status 200
  And response-body (number)
""".trim()

        val testResourcesDir = Paths.get("src", "test", "resources")

        HttpStub(gherkin, port = testPort()).use { fake ->
            val mockData =
                """{"http-request": {"method": "GET", "path": "/multiply/(value:number)"}, "http-response": {"status": 200, "body": 10, "externalisedResponseCommand": "${testResourcesDir.absolutePathString()}/response.sh 3"}}"""
            val stubSetupURL = "${fake.endPoint}/_specmatic/expectations"
            val headers = HttpHeaders()
            headers.contentType = MediaType.APPLICATION_JSON
            val stubResponse = RestClient.builder()
                .requestFactory(SimpleClientHttpRequestFactory())
                .build()
                .post()
                .uri(stubSetupURL)
                .headers { it.addAll(headers) }
                .body(mockData)
                .retrieve()
                .toEntity(String::class.java)

            assertThat(stubResponse.statusCode.value()).isEqualTo(200)
            val postResponse = RestClient.builder()
                .requestFactory(SimpleClientHttpRequestFactory())
                .build()
                .get()
                .uri(fake.endPoint + "/multiply/5")
                .retrieve()
                .toEntity(String::class.java)

            assertThat(postResponse.body).isEqualTo("15")
        }
    }

    @Test
    fun `last dynamic mock should override earlier dynamic mocks`() {
        val gherkin = """
Feature: Math API

Scenario: Get a number
  When GET /number
  Then status 200
  And response-body (number)
""".trim()

        HttpStub(gherkin, port = testPort()).use { fake ->
            testMock(
                """{"http-request": {"method": "GET", "path": "/number"}, "http-response": {"status": 200, "body": 10}}""",
                "10",
                fake
            )
            testMock(
                """{"http-request": {"method": "GET", "path": "/number"}, "http-response": {"status": 200, "body": 20}}""",
                "20",
                fake
            )
        }
    }

    private fun testMock(mockData: String, output: String, fake: HttpStub) {
        val stubSetupURL = "${fake.endPoint}/_specmatic/expectations"
        val headers = HttpHeaders()
        headers.contentType = MediaType.APPLICATION_JSON

        val stubResponse = RestClient.builder()
            .requestFactory(SimpleClientHttpRequestFactory())
            .build()
            .post()
            .uri(stubSetupURL)
            .headers { it.addAll(headers) }
            .body(mockData)
            .retrieve()
            .toEntity(String::class.java)

        assertThat(stubResponse.statusCode.value()).isEqualTo(200)
        val postResponse = RestClient.builder()
            .requestFactory(SimpleClientHttpRequestFactory())
            .build()
            .get()
            .uri(fake.endPoint + "/number")
            .retrieve()
            .toEntity(String::class.java)

        assertThat(postResponse.body).isEqualTo(output)
    }

    private fun createOpenApiSpecWithImplicitOverlay(tempDir: File): File {
        val openApiSpec = tempDir.resolve("first-spec.yaml")
        openApiSpec.writeText(
            """
            openapi: 3.0.0
            info:
              title: Original title
              version: "1.0.0"
            paths:
              /hello:
                get:
                  responses:
                    '200':
                      description: Says hello
            """.trimIndent()
        )
        val implicitOverlay = tempDir.resolve("first-spec_overlay.yaml")
        implicitOverlay.writeText(
            """
            overlay: 1.0.0
            info:
              title: Update title
              version: 1.0.0
            actions:
              - target: ${'$'}.info.title
                update: Title from overlay
            """.trimIndent()
        )

        return openApiSpec
    }

    @Test
    fun `it should accept (datetime) as a value in the request, and match datetime values against that type`() {
        val gherkin = """Feature: Calendar
Scenario: Accept a date
When POST /date
And request-body (datetime)
Then status 200
And response-body (string)
        """.trim()

        val request = HttpRequest("POST", "/date", emptyMap(), StringValue("(datetime)"))
        val mock = ScenarioStub(request, HttpResponse(200, "done"))

        HttpStub(gherkin, listOf(mock), port = testPort()).use { fake ->
            val postResponse =
                RestClient.builder()
                    .requestFactory(SimpleClientHttpRequestFactory())
                    .build()
                    .post()
                    .uri(fake.endPoint + "/date")
                    .body("2020-04-12T00:00:00+05:00")
                    .retrieve()
                    .toEntity(String::class.java)

            assertThat(postResponse.statusCode.value()).isEqualTo(200)
            assertThat(postResponse.body).isEqualTo("done")
        }
    }

    @Test
    fun `it should accept (datetime) as a mock value in a json request, and match datetime values against that type`() {
        val gherkin = """Feature: Calendar
Scenario: Accept a date
When POST /date
And request-body
 | date | (datetime) |
Then status 200
And response-body (string)
        """.trim()

        val mockRequest = HttpRequest("POST", "/date", mapOf("Content-Type" to "application/json"), parsedValue("""{"date": "(datetime)"}"""))
        val mock = ScenarioStub(mockRequest, HttpResponse(200, "done"))

        HttpStub(gherkin, listOf(mock), port = testPort()).use { fake ->
            val request = HttpRequest(
                "POST",
                "/date",
                mapOf("Content-Type" to "application/json"),
                parsedValue("""{"date": "2020-04-12T00:00:00+05:00"}""")
            )
            val response = fake.client.execute(request)
            assertThat(response.body.toStringLiteral()).isEqualTo("done")
        }
    }

    @Test
    fun `it should not accept an incorrectly formatted value`() {
        val gherkin = """Feature: Calendar
Scenario: Accept a date
When POST /date
And request-body
 | date | (datetime) |
Then status 200
And response-body (string)
        """.trim()

        val request = HttpRequest("POST", "/date", emptyMap(), parsedValue("""{"date": "(datetime)"}"""))
        val mock = ScenarioStub(request, HttpResponse(200, "done"))

        try {
            HttpStub(gherkin, listOf(mock), port = testPort()).use { fake ->
                val postResponse =
                    RestClient.builder()
                        .requestFactory(SimpleClientHttpRequestFactory())
                        .build()
                        .post()
                        .uri(fake.endPoint + "/date")
                        .body("""2020-04-12T00:00:00""")
                        .retrieve()
                        .toEntity(String::class.java)

                assertThat(postResponse.statusCode.value()).isEqualTo(200)
                assertThat(postResponse.body).isEqualTo("done")
            }
        } catch (e: HttpClientErrorException) {
            return
        }

        fail("Should have thrown an exception")
    }

    @ExperimentalTime
    @Test
    fun `it should accept a stub with a delay and introduce the delay before returning the stubbed response`() {
        val gherkin = """Feature: Data API
Scenario: Return data
When GET /data
Then status 200
And response-body (string)
        """.trim()

        try {
            HttpStub(gherkin, port = testPort()).use { fake ->
                val expectation = """ {
"http-request": {
    "method": "GET",
    "path": "/data"
}, 
"http-response": {
    "status": 200,
    "headers": {
      "Content-Type": "text/plain"
    },
    "body": "123"
},
"$DELAY_IN_SECONDS": 1
}""".trimIndent()

                val stubResponse =
                    RestClient.builder()
                        .requestFactory(SimpleClientHttpRequestFactory())
                        .build()
                        .post()
                        .uri(fake.endPoint + "/_specmatic/expectations")
                        .body(expectation)
                        .retrieve()
                        .toEntity(String::class.java)

                assertThat(stubResponse.statusCode.value()).isEqualTo(200)

                val duration = measureTime {
                    val postResponse = RestClient.builder()
                        .requestFactory(SimpleClientHttpRequestFactory())
                        .build()
                        .get()
                        .uri(URI.create(fake.endPoint + "/data"))
                        .retrieve()
                        .toEntity(String::class.java)

                    assertThat(postResponse.statusCode.value()).isEqualTo(200)
                    assertThat(postResponse.body).isEqualTo("123")
                }

                assertThat(duration.toLong(DurationUnit.MILLISECONDS)).isGreaterThanOrEqualTo(1000L)
            }
        } catch (e: HttpClientErrorException) {
            fail("Threw an exception: ${e.message}")
        }
    }

    @ExperimentalTime
    @RepeatedTest(2)
    fun `the delay in one expectation should not block other expectations responses`() {
        val gherkin = """Feature: Data API
Scenario: Return data
When GET /data/(id:number)
Then status 200
And response-body (string)
        """.trim()

        try {
            val delayInSeconds = 3
            val delayInMilliseconds = delayInSeconds * 1000

            HttpStub(gherkin, port = testPort()).use { fake ->
                val expectation = """ {
"http-request": {
    "method": "GET",
    "path": "/data/1"
}, 
"http-response": {
    "status": 200,
    "headers": {
      "Content-Type": "text/plain"
    },
    "body": "123"
},
"$DELAY_IN_SECONDS": $delayInSeconds
}""".trimIndent()

                val stubResponse =
                    RestClient.builder()
                        .requestFactory(SimpleClientHttpRequestFactory())
                        .build()
                        .post()
                        .uri(fake.endPoint + "/_specmatic/expectations")
                        .body(expectation)
                        .retrieve()
                        .toEntity(String::class.java)

                assertThat(stubResponse.statusCode.value()).isEqualTo(200)

                data class TimedResponse(val id: Int, val duration: Long, val body: String)

                val responses = Vector<TimedResponse>()

                val threads = (1..10).map {
                    Thread {
                        var response: String

                        val duration = measureTime {
                            val postResponse =
                                RestClient.builder()
                                    .requestFactory(SimpleClientHttpRequestFactory())
                                    .build()
                                    .get()
                                    .uri(URI.create(fake.endPoint + "/data/${it}"))
                                    .retrieve()
                                    .toEntity(String::class.java)

                            assertThat(postResponse.statusCode.value()).isEqualTo(200)
                            response = postResponse.body ?: ""
                        }

                        val durationAsLong = duration.toLong(DurationUnit.MILLISECONDS)
                        responses.add(TimedResponse(it, durationAsLong, response))
                    }
                }

                threads.forEach { it.start() }
                threads.forEach { it.join() }

                responses.forEach {
                    println(it)
                }

                assertThat(responses.size).isEqualTo(10)

                val delayedResponses = responses.filter { it.duration >= delayInMilliseconds }
                assertThat(delayedResponses.size).isOne

                delayedResponses.single().let { response ->
                    assertThat(response.id).isEqualTo(1)
                    assertThat(response.body).isEqualTo("123")
                }
            }
        } catch (e: HttpClientErrorException) {
            fail("Threw an exception: ${e.message}")
        }
    }

    @Test
    fun `generate a bad request from an error message`() {
        val expectedResponse = HttpResponse(
            status = 400,
            headers = mapOf(SPECMATIC_RESULT_HEADER to "failure"),
            body = StringValue("error occurred")
        )
        assertThat(badRequest("error occurred")).isEqualTo(expectedResponse)
    }

    @Test
    fun `should be able to query stub logs`() {
        val feature = parseGherkinStringToFeature(
            """
Feature: Math API

Scenario: Square of a number
  When POST /number
  And request-body (number)
  Then status 200
  And response-body (number)
""".trim()
        )

        HttpStub(listOf(feature, feature), port = testPort()).use { stub ->
            val client = LegacyHttpClient(stub.endPoint)
            val request = HttpRequest(method = "POST", path = "/wrong_path", body = NumberValue(10))
            val squareResponse = client.execute(request)
            assertThat(squareResponse.status).isEqualTo(400)
            assertThat(squareResponse.body.toStringLiteral()).isEqualTo(request.requestNotRecognized())
        }
    }

    @Test
    fun `it should proxy all unstubbed requests to the specified end point`() {
        val feature = parseGherkinStringToFeature(
            """
Feature: Math API

Scenario: Square of a number
  When POST /
  And request-body (number)
  Then status 200
  And response-body (string)
""".trim()
        )

        val httpClient = mockk<LegacyHttpClient>()
        every { httpClient.execute(any()) } returns (HttpResponse.ok("it worked"))

        val httpClientFactory = mockk<HttpClientFactory>()
        every { httpClientFactory.client(any()) } returns (httpClient)

        HttpStub(
            listOf(feature),
            passThroughTargetBase = "http://example.com",
            httpClientFactory = httpClientFactory,
        port = testPort()).use { stub ->
            val client = LegacyHttpClient(stub.endPoint)
            val response = client.execute(HttpRequest(method = "POST", path = "/", body = NumberValue(10)))

            assertThat(response.status).isEqualTo(200)
            assertThat(response.body.toStringLiteral()).isEqualTo("it worked")
            assertThat(response.headers[SPECMATIC_SOURCE_HEADER]).isEqualTo("proxy")
        }
    }

    @Test
    fun `a proxied response should contain the header X-Specmatic-Source`() {
        val feature = parseGherkinStringToFeature(
            """
Feature: Math API

Scenario: Square of a number
  When POST /
  And request-body (number)
  Then status 200
  And response-body (string)
""".trim()
        )

        val httpClient = mockk<LegacyHttpClient>()
        every { httpClient.execute(any()) } returns (HttpResponse.ok("it worked"))

        val httpClientFactory = mockk<HttpClientFactory>()
        every { httpClientFactory.client(any()) } returns (httpClient)

        HttpStub(
            listOf(feature),
            passThroughTargetBase = "http://example.com",
            httpClientFactory = httpClientFactory,
        port = testPort()).use { stub ->
            val client = LegacyHttpClient(stub.endPoint)
            val response = client.execute(HttpRequest(method = "POST", path = "/", body = NumberValue(10)))

            assertThat(response.headers[SPECMATIC_SOURCE_HEADER]).isEqualTo("proxy")
        }
    }

    @Test
    fun `it should not proxy stubbed requests`() {
        val feature = parseGherkinStringToFeature(
            """
Feature: Math API

Scenario: Square of a number
  When POST /
  And request-body (number)
  Then status 200
  And response-body (string)
""".trim()
        )

        val httpClient = mockk<LegacyHttpClient>()
        every { httpClient.execute(any()) } returns (HttpResponse.ok("should not get here"))

        val httpClientFactory = mockk<HttpClientFactory>()
        every { httpClientFactory.client(any()) } returns (httpClient)

        HttpStub(
            listOf(feature),
            passThroughTargetBase = "http://example.com",
            httpClientFactory = httpClientFactory,
        port = testPort()).use { stub ->
            stub.setExpectation(
                ScenarioStub(
                    HttpRequest("POST", "/", body = NumberValue(10)),
                    HttpResponse.ok("success")
                )
            )
            val client = LegacyHttpClient(stub.endPoint)
            val response = client.execute(HttpRequest(method = "POST", path = "/", body = NumberValue(10)))

            assertThat(response.status).isEqualTo(200)
            assertThat(response.body.toStringLiteral()).isEqualTo("success")
        }
    }

    @Test
    fun `should stub out a request with body string matching a regex`() {
        val contract = OpenApiSpecification.fromYAML(
            """
openapi: 3.0.1
info:
  title: Data API
  version: "1"
paths:
  /:
    post:
      summary: Data
      parameters: []
      requestBody:
        content:
          text/plain:
            schema:
              type: string
      responses:
        "200":
          description: Data
          content:
            text/plain:
              schema:
                type: string
""".trim(), ""
        ).toFeature()

        HttpStub(contract, port = testPort()).use { stub ->
            val stubData = """
                {
                    "http-request": {
                        "method": "POST",
                        "path": "/",
                        "body": "(string)",
                        "bodyRegex": "^hello (.*)$"
                    },
                    "http-response": {
                        "status": 200,
                        "body": "Hi!"
                    }
                }
            """.trimIndent()

            val stubRequest = HttpRequest("POST", "/_specmatic/expectations", emptyMap(), StringValue(stubData))
            val stubResponse = stub.client.execute(stubRequest)

            assertThat(stubResponse.status).isEqualTo(200)

            HttpRequest("POST", "/", emptyMap(), StringValue("hello world")).let { actualRequest ->
                val actualResponse = stub.client.execute(actualRequest)
                assertThat(actualResponse.body.toStringLiteral()).isEqualTo("Hi!")
            }

            HttpRequest("POST", "/", emptyMap(), StringValue("hi world")).let { actualRequest ->
                val actualResponse = stub.client.execute(actualRequest)
                assertThat(actualResponse.headers).containsEntry("X-Specmatic-Type", "random")
            }
        }
    }

    @Test
    fun `persistent stubs should not populate the transient stub queue`() {
        val contract = OpenApiSpecification.fromYAML(
            """
openapi: 3.0.1
info:
  title: Data API
  version: "1"
paths:
  /:
    post:
      summary: Data
      parameters: []
      requestBody:
        content:
          text/plain:
            schema:
              type: string
      responses:
        "200":
          description: Data
          content:
            text/plain:
              schema:
                type: string
""".trim(), ""
        ).toFeature()

        HttpStub(
            contract, listOf(
                ScenarioStub(
                    HttpRequest(
                        method = "POST",
                        path = "/",
                        body = StringValue("(string)")
                    ),
                    HttpResponse(
                        status = 200,
                        body = "Hi!"
                    )
                )
            ),
        port = testPort()).use { stub ->
            assertThat(stub.stubCount).isEqualTo(1)
            assertThat(stub.transientStubCount).isEqualTo(0)
        }
    }

    @Test
    fun `should return health status as UP if the actuator health endpoint is hit`() {
        val specification =
            OpenApiSpecification.fromFile("src/test/resources/openapi/spec_with_space_in_path.yaml").toFeature()

        HttpStub(specification, port = testPort()).use { stub ->
            val request = HttpRequest("GET", "/_specmatic/health")

            val response = stub.client.execute(request)

            assertThat(response.status).isEqualTo(200)
            response.body.let {
                assertThat(it).isInstanceOf(JSONObjectValue::class.java)
                it as JSONObjectValue

                assertThat(it.jsonObject["status"]?.toStringLiteral()).isEqualTo("UP")
            }
        }

        HttpStub(specification, port = testPort()).use { stub ->
            val legacyHealthCheckRequest = HttpRequest("GET", "/actuator/health")

            val legacyHealthCheckResponse = stub.client.execute(legacyHealthCheckRequest)

            assertThat(legacyHealthCheckResponse.status).isEqualTo(200)
            legacyHealthCheckResponse.body.let {
                assertThat(it).isInstanceOf(JSONObjectValue::class.java)
                it as JSONObjectValue

                assertThat(it.jsonObject["status"]?.toStringLiteral()).isEqualTo("UP")
            }
        }

    }

    @Test
    fun `should return up status header when root HEAD endpoint is hit`() {
        val specification =
            OpenApiSpecification.fromFile("src/test/resources/openapi/spec_with_space_in_path.yaml").toFeature()

        HttpStub(specification, port = testPort()).use { stub ->
            val request = HttpRequest("HEAD", "/")

            val response = stub.client.execute(request)

            assertThat(response.status).isEqualTo(200)
            assertThat(response.headers["X-Specmatic-Status"]).isEqualTo("up")
            assertThat(response.headers[SPECMATIC_RESULT_HEADER]).isNotEqualTo("failure")
        }
    }

    @Test
    fun `runtime expectations should match the exact security header value`() {
        val feature = OpenApiSpecification.fromYAML(
            """
openapi: 3.0.0
info:
  title: Sample API
  description: Optional multiline or single-line description in [CommonMark](http://commonmark.org/help/) or HTML.
  version: 0.1.9
servers:
  - url: http://api.example.com/v1
    description: Optional server description, e.g. Main (production) server
  - url: http://staging-api.example.com
    description: Optional server description, e.g. Internal staging server for testing
paths:
  /hello:
    post:
      security:
        - BearerAuth: []
      summary: hello world
      description: Optional extended description in CommonMark or HTML.
      requestBody:
        content:
          application/json:
            schema:
              type: object
              required:
                - message
              properties:
                message:
                  type: string
            examples:
              SUCCESS:
                value:
                  message: Hello World!
      responses:
        '200':
          description: Says hello
          content:
            text/plain:
              schema:
                type: string
              examples:
                SUCCESS:
                  value:
                    Hello to you!
components:
  securitySchemes:
    BearerAuth:
      type: http
      scheme: bearer
         """.trimIndent(), ""
        ).toFeature()

        HttpStub(feature, port = testPort()).use { stub ->
            val firstRequest = HttpRequest(
                "POST",
                "/hello",
                mapOf("Authorization" to "Bearer runtime-token-a", "Content-Type" to "application/json"),
                parsedJSONObject("""{"message": "Hello there!"}""")
            )
            val secondRequest = firstRequest.copy(
                headers = firstRequest.headers.plus("Authorization" to "Bearer runtime-token-b")
            )

            stub.setExpectation(ScenarioStub(firstRequest, HttpResponse.ok("first response")))
            stub.setExpectation(ScenarioStub(secondRequest, HttpResponse.ok("second response")))

            val firstResponse = stub.client.execute(firstRequest)
            val secondResponse = stub.client.execute(secondRequest)

            assertThat(firstResponse.body).isEqualTo(StringValue("first response"))
            assertThat(secondResponse.body).isEqualTo(StringValue("second response"))
        }
    }

    @Test
    fun `runtime expectations should match exact API key header and query parameter values`() {
        val feature = OpenApiSpecification.fromFile(osAgnosticPath("src/test/resources/openapi/apiKeyAuthStub.yaml")).toFeature()

        HttpStub(feature, port = testPort()).use { stub ->
            val headerRequestA = HttpRequest(
                "GET",
                "/hello/10",
                mapOf("X-API-KEY" to "header-runtime-key-a")
            )
            val headerRequestB = headerRequestA.copy(
                headers = headerRequestA.headers.plus("X-API-KEY" to "header-runtime-key-b")
            )
            val queryRequestA = HttpRequest(
                "GET",
                "/hello/10",
                queryParametersMap = mapOf("apiKey" to "query-runtime-key-a")
            )
            val queryRequestB = queryRequestA.copy(
                queryParams = QueryParameters(mapOf("apiKey" to "query-runtime-key-b"))
            )
            fun jsonStringResponse(body: String) = HttpResponse(
                status = 200,
                headers = mapOf(CONTENT_TYPE to "application/json"),
                body = StringValue(body)
            )

            stub.setExpectation(ScenarioStub(headerRequestA, jsonStringResponse("header response a")))
            stub.setExpectation(ScenarioStub(headerRequestB, jsonStringResponse("header response b")))
            stub.setExpectation(ScenarioStub(queryRequestA, jsonStringResponse("query response a")))
            stub.setExpectation(ScenarioStub(queryRequestB, jsonStringResponse("query response b")))

            assertThat(stub.client.execute(headerRequestA).body).isEqualTo(StringValue("header response a"))
            assertThat(stub.client.execute(headerRequestB).body).isEqualTo(StringValue("header response b"))
            assertThat(stub.client.execute(queryRequestA).body).isEqualTo(StringValue("query response a"))
            assertThat(stub.client.execute(queryRequestB).body).isEqualTo(StringValue("query response b"))
        }
    }

    @Test
    fun `startup examples should match exact API key header and query parameter values`() {
        val feature = OpenApiSpecification.fromFile(osAgnosticPath("src/test/resources/openapi/apiKeyAuthStub.yaml")).toFeature()

        val examples = File(osAgnosticPath("src/test/resources/openapi/apiKeyAuthStub_examples")).listFiles().orEmpty().map { file ->
            ScenarioStub.parse(file.readText())
        }

        HttpStub(feature, examples, port = testPort()).use { stub ->
            val request = HttpRequest(
                "GET",
                "/hello/10",
                mapOf("X-API-KEY" to "abc123")
            )
            val queryRequest = HttpRequest(
                "GET",
                "/hello/10",
                queryParametersMap = mapOf("apiKey" to "query123")
            )

            val matchingHeaderResponse = stub.client.execute(request)
            val mismatchingHeaderResponse = stub.client.execute(
                request.copy(headers = request.headers.plus("X-API-KEY" to "different-key"))
            )
            val matchingQueryResponse = stub.client.execute(queryRequest)
            val mismatchingQueryResponse = stub.client.execute(
                queryRequest.copy(queryParams = QueryParameters(mapOf("apiKey" to "different-key")))
            )

            assertThat(matchingHeaderResponse.body.toStringLiteral()).isEqualTo("Hello from header key!")
            assertThat(mismatchingHeaderResponse.body.toStringLiteral()).isNotEqualTo("Hello from header key!")
            assertThat(matchingQueryResponse.body.toStringLiteral()).isEqualTo("Hello from query key!")
            assertThat(mismatchingQueryResponse.body.toStringLiteral()).isNotEqualTo("Hello from query key!")
        }
    }

    @Test
    fun `should load a get stub with headers and query params including extra query params`() {
        val feature = OpenApiSpecification.fromYAML("""
        openapi: 3.0.0
        info:
          title: Query Stub
          version: 1.0.0
        paths:
          /data:
            get:
              summary: query stub
              parameters:
                - name: id
                  in: query
                  required: true
                  schema:
                    type: string
                - name: X-Mode
                  in: header
                  required: true
                  schema:
                    type: string
              responses:
                '200':
                  description: Success
                  content:
                    application/json:
                      schema:
                        type: object
                        properties:
                          message:
                            type: string
                '422':
                  description: Unprocessable
                  content:
                    application/json:
                      schema:
                        type: object
                        properties:
                          message:
                            type: string
        """.trimIndent(), "").toFeature()

        val invalid422Request = HttpRequest(
            method = "GET",
            path = "/data",
            headers = mapOf("X-Mode" to "422"),
            queryParametersMap = mapOf("id" to "123", "extra" to "abc")
        )


        val valid200Request = HttpRequest(
            method = "GET",
            path = "/data",
            headers = mapOf("X-Mode" to "200"),
            queryParametersMap = mapOf("id" to "123")
        )

        val invalid422RespBody = parsedJSONObject("""{"message":"unprocessable"}""")
        val invalid422Example = ScenarioStub(invalid422Request, HttpResponse(422, body = invalid422RespBody))

        val valid200RespBody = parsedJSONObject("""{"message":"valid"}""")
        val valid200Example = ScenarioStub(valid200Request, HttpResponse(200, body = valid200RespBody))

        HttpStub(feature, listOf(invalid422Example, valid200Example), port = testPort()).use { stub ->
            val validResponse = stub.client.execute(valid200Request)
            assertThat(validResponse.status).isEqualTo(200)
            assertThat(validResponse.body).isEqualTo(valid200RespBody)

            val invalidResponse = stub.client.execute(invalid422Request)
            assertThat(invalidResponse.status).isEqualTo(422)
            assertThat(invalidResponse.body).isEqualTo(invalid422RespBody)
        }
    }

    @Test
    fun `stub should load an example for a spec with pattern as a path param`() {
        createStubFromContracts(listOf(("src/test/resources/openapi/spec_with_path_param.yaml")), timeoutMillis = 0, port = testPort()).use { stub ->
            val request = HttpRequest("GET", "/users/abc123", queryParametersMap = mapOf("item" to "10"))
            val response = stub.client.execute(request)

            assertThat(response.status).isEqualTo(200)
            val responseBody = response.body as JSONObjectValue
            assertThat(responseBody.findFirstChildByPath("id")).isEqualTo(NumberValue(10))
        }
    }

    @Test
    fun `stub should flag an error when a path param in an external example has an invalid type`() {
        val (output, _) = captureStandardOutput {
            withLogger(DebugLogger.logger) {
                val stub = createStubFromContracts(listOf(("src/test/resources/openapi/spec_with_invalid_path_param_example.yaml")), timeoutMillis = 0, port = testPort())
                stub.close()
            }
        }

        assertThat(output).contains(">> REQUEST.PARAMETERS.PATH.userId")
    }

    @Test
    fun `should stub out a template with only templated request`() {
        createStubFromContracts(listOf(("src/test/resources/openapi/substitutions/spec_with_template_in_response_body.yaml")), timeoutMillis = 0, port = testPort()).use { stub ->
            val request = HttpRequest(
                "POST",
                "/person",
                body = parsedJSONObject("""{"name": "Jodie", "department": "engineering"}""")
            )

            val response = stub.client.execute(request)

            assertThat(response.status).isEqualTo(200)
            val responseBody = response.body as JSONObjectValue
            assertThat(responseBody.findFirstChildByPath("location")?.toStringLiteral()).isEqualTo("Mumbai")
        }
    }

    @Test
    fun `example should favour concrete value over dictionary value`() {
        createStubFromContracts(listOf(("src/test/resources/openapi/substitutions/spec_with_dictionary_conflict.yaml")), timeoutMillis = 0, port = testPort()).use { stub ->
            val request = HttpRequest(
                "POST",
                "/person",
                body = parsedJSONObject("""{"name": "Jodie"}""")
            )

            val response = stub.client.execute(request)

            assertThat(response.status).isEqualTo(200)
            val responseBody = response.body as JSONObjectValue
            assertThat(responseBody.findFirstChildByPath("id")).isEqualTo(NumberValue(20))
        }
    }

    @Test
    fun `should intercept the request and response as configured`() {
        createStubFromContracts(
            contractPaths = listOf("src/test/resources/openapi/hello.yaml"),
            dataDirPaths = emptyList(),
            timeoutMillis = 0,
        port = testPort()).use { stub ->

            stub.registerRequestInterceptor(object: RequestInterceptor {
                override val name: String
                    get() = "requestInterceptor"

                override fun interceptRequest(httpRequest: HttpRequest): HttpRequest {
                    val id = httpRequest.path?.split("/")?.last()?.toInt() ?: 0
                    val updatedPath = httpRequest.path?.split("/")?.map {
                        if(it == "$id") return@map "${id * 10}"
                        it
                    }?.joinToString("/") ?: ""
                    return httpRequest.updatePath(updatedPath)
                }
            })

            stub.registerResponseInterceptor(object: ResponseInterceptor {
                override val name: String
                    get() = "responseInterceptor"

                override fun interceptResponse(
                    httpRequest: HttpRequest,
                    httpResponse: HttpResponse
                ): HttpResponse {
                    val id = httpRequest.path?.split("/")?.last()?.toInt() ?: 0
                    return httpResponse.copy(body = StringValue("This is a response for id : $id"))
                }
            })

            val request = HttpRequest(
                "GET",
                "/hello/10",
                headers = mapOf("Authorization" to "Bearer token")
            )

            val response = stub.client.execute(request).body.toStringLiteral()

            assertThat(response).isEqualTo("This is a response for id : 100")
        }
    }

    @Test
    fun `should apply global request interceptors before spec scoped request interceptors`() {
        val contractPath = "src/test/resources/openapi/hello.yaml"
        createStubFromContracts(contractPaths = listOf(contractPath), dataDirPaths = emptyList(), timeoutMillis = 0, port = testPort()).use { stub ->
            stub.registerRequestInterceptor(object : RequestInterceptor {
                override val name: String = "global-request-interceptor"
                override fun interceptRequest(httpRequest: HttpRequest): HttpRequest {
                    return httpRequest.copy(headers = httpRequest.headers + ("X-Global-Request-Interceptor" to "present"))
                }
            })

            stub.registerRequestInterceptor(FileAssociation.FileScoped(
                file = File(contractPath),
                data = object : RequestInterceptor {
                    override val name: String = "spec-request-interceptor"
                    override fun interceptRequest(httpRequest: HttpRequest): HttpRequest {
                        val selectedMarker = if (httpRequest.headers["X-Global-Request-Interceptor"] == "present") "spec-after-global" else "spec-before-global"
                        return httpRequest.copy(headers = httpRequest.headers + ("X-Selected-Spec" to selectedMarker))
                    }
                }
            ))

            stub.registerResponseInterceptor(object : ResponseInterceptor {
                override val name: String = "global-response-interceptor"
                override fun interceptResponse(httpRequest: HttpRequest, httpResponse: HttpResponse): HttpResponse {
                    return httpResponse.copy(body = StringValue(httpRequest.headers["X-Selected-Spec"] ?: "missing"))
                }
            })

            val response = stub.client.execute(HttpRequest("GET", "/hello/10", headers = mapOf("Authorization" to "Bearer token")))
            assertThat(response.body.toStringLiteral()).isEqualTo("spec-after-global")
        }
    }

    @Test
    fun `should use only global request interceptors when no spec scoped interceptor matches`() {
        val contractPath = "src/test/resources/openapi/hello.yaml"
        createStubFromContracts(contractPaths = listOf(contractPath), dataDirPaths = emptyList(), timeoutMillis = 0, port = testPort()).use { stub ->
            stub.registerRequestInterceptor(object : RequestInterceptor {
                override val name: String = "global-request-interceptor"
                override fun interceptRequest(httpRequest: HttpRequest): HttpRequest {
                    return httpRequest.copy(headers = httpRequest.headers + ("X-Selected-Spec" to "global-only"))
                }
            })

            stub.registerRequestInterceptor(FileAssociation.FileScoped(
                file = File("src/test/resources/openapi/non_existent.yaml"),
                data = object : RequestInterceptor {
                    override val name: String = "non-matching-spec-request-interceptor"
                    override fun interceptRequest(httpRequest: HttpRequest): HttpRequest {
                        return httpRequest.copy(headers = httpRequest.headers + ("X-Selected-Spec" to "unexpected-spec"))
                    }
                }
            ))

            stub.registerResponseInterceptor(object : ResponseInterceptor {
                override val name: String = "global-response-interceptor"
                override fun interceptResponse(httpRequest: HttpRequest, httpResponse: HttpResponse): HttpResponse {
                    return httpResponse.copy(body = StringValue(httpRequest.headers["X-Selected-Spec"] ?: "missing"))
                }
            })

            val response = stub.client.execute(HttpRequest("GET", "/hello/10", headers = mapOf("Authorization" to "Bearer token")))
            assertThat(response.body.toStringLiteral()).isEqualTo("global-only")
        }
    }

    @Test
    fun `should use first matching spec scoped request interceptor when multiple specs match`() {
        val firstContractPath = "src/test/resources/multi_base_url_dynamic_stubs/specs/product.yaml"
        val secondContractPath = "src/test/resources/multi_base_url_dynamic_stubs/specs/product-2.yaml"
        createStubFromContracts(contractPaths = listOf(firstContractPath, secondContractPath), dataDirPaths = emptyList(), timeoutMillis = 0, port = testPort()).use { stub ->
            stub.registerRequestInterceptor(FileAssociation.FileScoped(
                file = File(firstContractPath),
                data = object : RequestInterceptor {
                    override val name: String = "first-spec-request-interceptor"
                    override fun interceptRequest(httpRequest: HttpRequest): HttpRequest {
                        return httpRequest.copy(headers = httpRequest.headers + ("X-Selected-Spec" to "first"))
                    }
                }
            ))

            stub.registerRequestInterceptor(FileAssociation.FileScoped(
                file = File(secondContractPath),
                data = object : RequestInterceptor {
                    override val name: String = "second-spec-request-interceptor"
                    override fun interceptRequest(httpRequest: HttpRequest): HttpRequest {
                        return httpRequest.copy(headers = httpRequest.headers + ("X-Selected-Spec" to "second"))
                    }
                }
            ))

            stub.registerResponseInterceptor(object : ResponseInterceptor {
                override val name: String = "global-response-interceptor"
                override fun interceptResponse(httpRequest: HttpRequest, httpResponse: HttpResponse): HttpResponse {
                    return httpResponse.copy(body = StringValue(httpRequest.headers["X-Selected-Spec"] ?: "missing"))
                }
            })

            val response = stub.client.execute(
                HttpRequest(
                    method = "POST",
                    path = "/products",
                    headers = mapOf("Content-Type" to "application/json"),
                    body = parsedJSONObject("""{"name": "Widget", "price": 9.99, "category": "Books"}""")
                )
            )

            assertThat(response.body.toStringLiteral()).isEqualTo("first")
        }
    }

    @Test
    fun `should pick spec scoped request interceptor based on baseUrl before matching`() {
        val firstContractPath = "src/test/resources/multi_base_url_dynamic_stubs/specs/product.yaml"
        val firstPort = ServerSocket(0).use { it.localPort }
        val firstFeature = parseContractFileToFeature(firstContractPath)

        val secondContractPath = "src/test/resources/multi_base_url_dynamic_stubs/specs/product-2.yaml"
        val secondPort = ServerSocket(0).use { it.localPort }
        val secondFeature = parseContractFileToFeature(secondContractPath)

        HttpStub(
            features = listOf(firstFeature, secondFeature),
            port = firstPort,
            timeoutMillis = 0,
            specToStubBaseUrlMap = mapOf(firstFeature.path to "http://localhost:$firstPort", secondFeature.path to "http://localhost:$secondPort")
        ).use { stub ->
            stub.registerRequestInterceptor(FileAssociation.FileScoped(
                file = File(firstFeature.path),
                data = object : RequestInterceptor {
                    override val name: String = "first-port-request-interceptor"
                    override fun interceptRequest(httpRequest: HttpRequest): HttpRequest {
                        return httpRequest.copy(headers = httpRequest.headers + ("X-Selected-Spec" to "first"))
                    }
                }
            ))

            stub.registerRequestInterceptor(FileAssociation.FileScoped(
                file = File(secondFeature.path),
                data = object : RequestInterceptor {
                    override val name: String = "second-port-request-interceptor"
                    override fun interceptRequest(httpRequest: HttpRequest): HttpRequest {
                        return httpRequest.copy(headers = httpRequest.headers + ("X-Selected-Spec" to "second"))
                    }
                }
            ))

            stub.registerResponseInterceptor(object : ResponseInterceptor {
                override val name: String = "global-response-interceptor"
                override fun interceptResponse(httpRequest: HttpRequest, httpResponse: HttpResponse): HttpResponse {
                    return httpResponse.copy(body = StringValue(httpRequest.headers["X-Selected-Spec"] ?: "missing"))
                }
            })

            val firstPortResponse = LegacyHttpClient("http://localhost:$firstPort").execute(
                HttpRequest(
                    method = "POST",
                    path = "/products",
                    headers = mapOf("Content-Type" to "application/json"),
                    body = parsedJSONObject("""{"name": "Widget", "price": 9.99, "category": "Books"}""")
                )
            )

            val secondPortResponse = LegacyHttpClient("http://localhost:$secondPort").execute(
                HttpRequest(
                    method = "POST",
                    path = "/products",
                    headers = mapOf("Content-Type" to "application/json"),
                    body = parsedJSONObject("""{"name": "Widget", "price": 9.99, "category": "Books"}""")
                )
            )

            assertThat(firstPortResponse.body.toStringLiteral()).isEqualTo("first")
            assertThat(secondPortResponse.body.toStringLiteral()).isEqualTo("second")
        }
    }

    @Test
    fun `should apply spec scoped response interceptors before global scoped response interceptors`() {
        val contractPath = "src/test/resources/openapi/hello.yaml"
        createStubFromContracts(contractPaths = listOf(contractPath), dataDirPaths = emptyList(), timeoutMillis = 0, port = testPort()).use { stub ->
            stub.registerResponseInterceptor(object : ResponseInterceptor {
                override val name: String = "global-response-interceptor"
                override fun interceptResponse(httpRequest: HttpRequest, httpResponse: HttpResponse): HttpResponse {
                    return httpResponse.copy(headers = httpResponse.headers + ("X-Response-Interceptor-Order" to "global"))
                }
            })

            stub.registerResponseInterceptor(FileAssociation.FileScoped(
                file = File(contractPath),
                data = object : ResponseInterceptor {
                    override val name: String = "spec-response-interceptor"
                    override fun interceptResponse(httpRequest: HttpRequest, httpResponse: HttpResponse): HttpResponse {
                        val marker = if (httpResponse.headers["X-Response-Interceptor-Order"] == "global") "spec-after-global" else "spec-before-global"
                        return httpResponse.copy(body = StringValue(marker))
                    }
                }
            ))

            val response = stub.client.execute(HttpRequest("GET", "/hello/10", headers = mapOf("Authorization" to "Bearer token")))
            assertThat(response.body.toStringLiteral()).isEqualTo("spec-before-global")
        }
    }

    @Test
    fun `should choose spec scoped request interceptor based on globally rewritten request`() {
        val helloContractPath = "src/test/resources/openapi/hello.yaml"
        val productContractPath = "src/test/resources/multi_base_url_dynamic_stubs/specs/product.yaml"

        createStubFromContracts(contractPaths = listOf(helloContractPath, productContractPath), dataDirPaths = emptyList(), timeoutMillis = 0, port = testPort()).use { stub ->
            stub.registerRequestInterceptor(object : RequestInterceptor {
                override val name: String = "global-request-interceptor"
                override fun interceptRequest(httpRequest: HttpRequest): HttpRequest {
                    return httpRequest.copy(
                        method = "POST",
                        path = "/products",
                        headers = httpRequest.headers + ("Content-Type" to "application/json"),
                        body = parsedJSONObject("""{"name": "Widget", "price": 9.99, "category": "Books"}""")
                    )
                }
            })

            stub.registerRequestInterceptor(FileAssociation.FileScoped(
                file = File(helloContractPath),
                data = object : RequestInterceptor {
                    override val name: String = "hello-spec-request-interceptor"
                    override fun interceptRequest(httpRequest: HttpRequest): HttpRequest {
                        return httpRequest.copy(headers = httpRequest.headers + ("X-Selected-Spec" to "hello"))
                    }
                }
            ))

            stub.registerRequestInterceptor(FileAssociation.FileScoped(
                file = File(productContractPath),
                data = object : RequestInterceptor {
                    override val name: String = "product-spec-request-interceptor"
                    override fun interceptRequest(httpRequest: HttpRequest): HttpRequest {
                        return httpRequest.copy(headers = httpRequest.headers + ("X-Selected-Spec" to "product"))
                    }
                }
            ))

            stub.registerResponseInterceptor(object : ResponseInterceptor {
                override val name: String = "global-response-interceptor"
                override fun interceptResponse(httpRequest: HttpRequest, httpResponse: HttpResponse): HttpResponse {
                    return httpResponse.copy(body = StringValue(httpRequest.headers["X-Selected-Spec"] ?: "missing"))
                }
            })

            val response = stub.client.execute(HttpRequest("GET", "/hello/10", headers = mapOf("Authorization" to "Bearer token")))
            assertThat(response.body.toStringLiteral()).isEqualTo("product")
        }
    }

    @Test
    fun `should return the first non-null response returned by a request handler in a list of request handlers`() {
        createStubFromContracts(
            contractPaths = listOf("src/test/resources/openapi/hello.yaml"),
            dataDirPaths = emptyList(),
            timeoutMillis = 0,
        port = testPort()).use { stub ->

            stub.registerHandler(object: RequestHandler {
                override val name: String
                    get() = "POST request handler"

                override fun handleRequest(httpRequest: HttpRequest, baseUrl: String): HttpStubResponse? {
                    if(httpRequest.method != "POST") return null
                    return HttpStubResponse(
                        response = HttpResponse(body = "POST response", status = 200)
                    )
                }
            })
            stub.registerHandler(object: RequestHandler {
                override val name: String
                    get() = "GET request handler"

                override fun handleRequest(httpRequest: HttpRequest, baseUrl: String): HttpStubResponse? {
                    if(httpRequest.method != "GET") return null
                    return HttpStubResponse(
                        response = HttpResponse(body = "GET response", status = 200)
                    )
                }

            })

            val request = HttpRequest(
                "GET",
                "/hello/10",
                headers = mapOf("Authorization" to "Bearer token")
            )

            val response = stub.client.execute(request).body.toStringLiteral()

            assertThat(response).isEqualTo("GET response")
        }
    }

    @Test
    fun `request handler cancellation while call is active follows the HTTP error path`() {
        val feature = OpenApiSpecification.fromFile("src/test/resources/openapi/hello.yaml").toFeature()
        val observedEvent = java.util.concurrent.atomic.AtomicReference<MockEvent?>()
        val listener = object : MockEventListener {
            override fun onRespond(data: MockEvent) {
                observedEvent.set(data)
            }
        }

        HttpStub(feature, port = testPort(), log = {}, listeners = listOf(listener)).use { stub ->
            stub.registerHandler(object : RequestHandler {
                override val name = "cancelled request handler"

                override fun handleRequest(httpRequest: HttpRequest, baseUrl: String): HttpStubResponse? {
                    throw java.util.concurrent.CancellationException("handler cancellation")
                }
            })

            val response = stub.client.execute(
                HttpRequest("GET", "/hello/10", headers = mapOf("Authorization" to "Bearer token"))
            )

            assertThat(response.status).isEqualTo(500)
            assertThat(response.body.toStringLiteral()).contains("handler cancellation")
            assertThat(observedEvent.get()).isNotNull
            assertThat(observedEvent.get()?.response?.status).isEqualTo(500)
        }
    }

    @Test
    fun `should use the 400 response code based externalised example and respond accordingly`() {
        createStubFromContracts(
            contractPaths = listOf("src/test/resources/openapi/has_400_example_for_stub.yaml"),
            dataDirPaths = listOf("src/test/resources/openapi/has_400_example_for_stub_examples"),
        port = testPort()).use { stub ->
            val request = HttpRequest(
                "GET",
                "/items",
                queryParametersMap = mapOf(
                    "optional-param" to "optional"
                )
            )
            val response = (stub.client.execute(request).body as JSONObjectValue).jsonObject

            assertThat(response["message"]?.toStringLiteral()).isEqualTo("required-param is missing. Please provide.")
        }
    }

    @ParameterizedTest
    @CsvSource(
        "Expected, Actual, Status",
        "abc123, abc123, 204",
        "abc123, pqrxyz, 400",
        useHeadersInDisplayName = true
    )
    fun `should be able to stub out a 204 with no response headers in strict mode when an example is provided`(expectedFieldValue: String, fieldValue: String, status: Int) {
        val feature = OpenApiSpecification.fromYAML(
            """
            openapi: 3.0.3
            info:
              title: Simple API
              version: 1.0.0
            paths:
              /:
                post:
                  summary: Simple POST endpoint
                  requestBody:
                    content:
                      application/json:
                        schema:
                          type: object
                          required:
                            - field
                          properties:
                            field:
                              type: string
                        examples:
                          SUCCESS:
                            value:
                              field: "$expectedFieldValue"
                  responses:
                    '204':
                      description: A simple string response
            """.trimIndent(), ""
        ).toFeature()

        HttpStub(listOf(feature), strictMode = true, port = testPort()).use { stub ->
            val request = HttpRequest("POST", "/", body = parsedJSONObject("""{"field": "$fieldValue"}"""))
            val response = stub.client.execute(request)

            assertThat(response.status).isEqualTo(status)
        }
    }

    @ParameterizedTest
    @CsvSource(
        "Field value, Expected Status",
        "abc123, 204",
        "xyz789, 500",
        "pqr123, 400",
        useHeadersInDisplayName = true
    )
    fun `should be able to stub out a 204 with no headers in the presence of a 500 in strict mode`(fieldValue: String, expectedStatus: Int) {
        val feature: Feature = OpenApiSpecification.fromYAML(
            """
            openapi: 3.0.3
            info:
              title: Simple API
              version: 1.0.0
            paths:
              /:
                post:
                  summary: Simple POST endpoint
                  requestBody:
                    content:
                      application/json:
                        schema:
                          type: object
                          required:
                            - field
                          properties:
                            field:
                              type: string
                        examples:
                          SUCCESS:
                            value:
                              field: "abc123"
                          FAILED:
                            value:
                              field: "xyz789"
                  responses:
                    '204':
                      description: A simple string response
                    '500':
                      description: An internal server error occurred
                      content:
                        text/plain:
                          schema:
                            type: string
                          examples:
                            FAILED:
                              value: "Internal server error"
            """.trimIndent(), ""
        ).toFeature()

        HttpStub(listOf(feature), strictMode = true, port = testPort()).use { stub ->
            val request = HttpRequest("POST", "/", body = parsedJSONObject("""{"field": "$fieldValue"}"""))
            val response = stub.client.execute(request)

            assertThat(response.status).isEqualTo(expectedStatus)
        }
    }

    @Test
    fun `should generate response as a json object with strings keys with values of any type when additional properties is set as true`() {
        val openAPI =
            """
---
openapi: 3.0.1
info:
  title: API
  version: 1
paths:
  /data:
    get:
      summary: Retrieve data
      responses:
        '200':
          description: Successful response
          content:
            application/json:
              schema:
                type: object
                additionalProperties: true
""".trimIndent()
        val feature = OpenApiSpecification.fromYAML(openAPI, "").toFeature()
        HttpStub(feature, port = testPort()).use { stub ->
            stub.client.execute(HttpRequest("GET", "/data")).let { response ->
                assertThat(response.status).isEqualTo(200)
                val responseValue = parsedJSON(response.body.toStringLiteral())
                responseValue shouldMatch DictionaryPattern(StringPattern(), AnythingPattern)
            }
        }

    }

    @Test
    fun `should return stubbed response based on expectations set when additional properties is set as true`() {
        val openAPI =
            """
---
openapi: 3.0.1
info:
  title: API
  version: 1
paths:
  /data:
    post:
      summary: API
      parameters: []
      requestBody:
        content:
          application/json:
            schema:
              type: object
              additionalProperties: true
      responses:
        '200':
          description: Successful response
          content:
            text/plain:
              schema:
                type: string
""".trimIndent()
        val feature = OpenApiSpecification.fromYAML(openAPI, "").toFeature()
        HttpStub(feature, port = testPort()).use { stub ->
            stub.setExpectation(
                ScenarioStub(
                    HttpRequest(
                        method = "POST",
                        path = "/data",
                        body = parsedJSONObject("""{"id": 10}""")
                    ),
                    HttpResponse(
                        status = 200,
                        body = StringValue("response data")
                    )
                )
            )
            stub.client.execute(HttpRequest("POST", "/data", emptyMap(), parsedJSONObject("""{"id": 10}""")))
                .let { response ->
                    assertThat(response.status).isEqualTo(200)
                    assertThat(response.body).isEqualTo(StringValue("response data"))
                }
        }
    }

    @Test
    fun `should return descriptive error message when there are no valid specifications loaded`() {
        val httpStub = HttpStub(emptyList(), port = testPort())
        httpStub.use { stub ->
            val response =
                stub.client.execute(HttpRequest("POST", "/data", emptyMap(), parsedJSONObject("""{"id": 10}""")))
            assertThat(response.status).isEqualTo(400)
            assertThat(response.body).isEqualTo(StringValue("No valid API specifications loaded"))
        }
    }

    @Test
    fun `should be able to serve accurate requests using OAS that has shadowed paths`() {
        val openApiFile = File("src/test/resources/openapi/has_shadow_paths/api.yaml")
        val feature = OpenApiSpecification.fromFile(openApiFile.canonicalPath).toFeature()
        val booleanEndpoints = listOf("/test/latest", "/ABC/reports/DEF")
        val numberEndpoints = listOf("/test/ABC", "/reports/ABC/latest")

        HttpStub(listOf(feature), port = testPort()).use { stub ->
            booleanEndpoints.forEach { endpoint ->
                val request = HttpRequest("POST", endpoint, body = parsedJSONObject("""{"value": true}"""))
                val response = stub.client.execute(request)
                assertThat(response.status).withFailMessage(response.body.toStringLiteral()).isEqualTo(200)
                assertThat((response.body as JSONObjectValue).jsonObject["value"]).isInstanceOf(BooleanValue::class.java)
            }

            numberEndpoints.forEach { endpoint ->
                val request = HttpRequest("POST", endpoint, body = parsedJSONObject("""{"value": 123}"""))
                val response = stub.client.execute(request)
                assertThat(response.status).withFailMessage(response.body.toStringLiteral()).isEqualTo(200)
                assertThat((response.body as JSONObjectValue).jsonObject["value"]).isInstanceOf(NumberValue::class.java)
            }
        }
    }

    @Nested
    inner class ExtensibleSchemaBasedStubTest {
        @Test
        fun `should accept extra fields in the request when extensible schema is set with no examples`() {
            Flags.using(EXTENSIBLE_SCHEMA to "true") {
                val feature: Feature = OpenApiSpecification.fromYAML(
                    """
            openapi: 3.0.3
            info:
              title: Simple API
              version: 1.0.0
            paths:
              /:
                post:
                  summary: Simple POST endpoint
                  requestBody:
                    content:
                      application/json:
                        schema:
                          type: object
                          required:
                            - name
                          properties:
                            name:
                              type: string
                  responses:
                    '204':
                      description: OK
            """.trimIndent(), ""
                ).toFeature()

                HttpStub(listOf(feature), port = testPort()).use { stub ->
                    val request = HttpRequest("POST", "/", body = parsedJSONObject("""{"name": "John Doe", "age": 30}"""))
                    val response = stub.client.execute(request)

                    assertThat(response.status).withFailMessage(response.body.toStringLiteral()).isEqualTo(204)
                }
            }
        }

        @Test
        fun `should not accept extra fields in the request when extensible schema is not set`() {
            val feature: Feature = OpenApiSpecification.fromYAML(
                """
            openapi: 3.0.3
            info:
              title: Simple API
              version: 1.0.0
            paths:
              /:
                post:
                  summary: Simple POST endpoint
                  requestBody:
                    content:
                      application/json:
                        schema:
                          type: object
                          required:
                            - name
                          properties:
                            name:
                              type: string
                  responses:
                    '204':
                      description: OK
            """.trimIndent(), ""
            ).toFeature()

            HttpStub(listOf(feature), port = testPort()).use { stub ->
                val request = HttpRequest("POST", "/", body = parsedJSONObject("""{"name": "John Doe", "age": 30}"""))
                val response = stub.client.execute(request)

                assertThat(response.status).isEqualTo(400)
                assertThat(response.body.toStringLiteral()).isEqualToNormalizingWhitespace("""
                In scenario "Simple POST endpoint. Response: OK"
                API: POST / -> 204
                ${
                    toViolationReportString(
                        breadCrumb = "REQUEST.BODY.age",
                        details = SpecificationAndRequestMismatchMessages.unexpectedKey("property", "age"),
                        StandardRuleViolation.UNKNOWN_PROPERTY
                    )
                }
                """.trimIndent())
            }
        }

        @Test
        fun `should use examples with extra fields when extensible schema is enabled`() {
            Flags.using(EXTENSIBLE_SCHEMA to "true") {
                val feature: Feature = OpenApiSpecification.fromYAML(
                    """
            openapi: 3.0.3
            info:
              title: Simple API
              version: 1.0.0
            paths:
              /:
                post:
                  summary: Simple POST endpoint
                  requestBody:
                    content:
                      application/json:
                        schema:
                          type: object
                          required:
                            - name
                          properties:
                            name:
                              type: string
                  responses:
                    '201':
                      description: OK
                      content:
                        application/json:
                          schema:
                            type: object
                            properties:
                              id:
                                type: string
                            required:
                              - id
            """.trimIndent(), ""
                ).toFeature()

                val example = ScenarioStub(
                    request = HttpRequest(
                        method = "POST", path = "/",
                        body = parsedJSONObject("""{"name": "John Doe", "age": 30}""")
                    ),
                    response = HttpResponse(status = 201, body = parsedJSONObject("""{"id": "123"}"""))
                )

                HttpStub(feature, listOf(example), port = testPort()).use { stub ->
                    val request = HttpRequest("POST", "/", body = parsedJSONObject("""{"name": "John Doe", "age": 30}"""))
                    val response = stub.client.execute(request)

                    assertThat(response.status).withFailMessage(response.body.toStringLiteral()).isEqualTo(201)
                    val responseBody = response.body as JSONObjectValue
                    assertThat(responseBody.findFirstChildByPath("id")?.toStringLiteral()).isEqualTo("123")
                }
            }
        }
    }

    @Test
    fun `should accept extra headers in the request and respond with an matching example if exists with extensible schema`() {
        val feature: Feature = Flags.using(Flags.EXTENSIBLE_SCHEMA to "true") {
            OpenApiSpecification.fromYAML("""
            openapi: 3.0.3
            info:
              title: Simple API
              version: 1.0.0
            paths:
              /:
                get:
                  summary: Simple GET endpoint
                  parameters:
                    - name: HeaderKey
                      in: header
                      required: false
                      schema:
                        type: string
                  responses:
                    '200':
                      description: OK
                      content:
                        application/json:
                          schema:
                            type: object
                            properties:
                              id:
                                type: string
                            required:
                              - id
            """.trimIndent(), ""
            ).toFeature()
        }

        val headerKeys = listOf("HeaderKey", "X-Extra")
        val combinedKeys = headerKeys.joinToString("-")
        val stubScenarioFrom: (Map<String, String>, String) -> ScenarioStub = { headers, id ->
            ScenarioStub(
                request = HttpRequest("GET", "/", headers),
                response = HttpResponse(200, body = parsedJSONObject("""{"id": "$id"}"""))
            )
        }

        val separate = headerKeys.map { stubScenarioFrom(mapOf(it to it), it) }
        val combined = stubScenarioFrom(headerKeys.associateWith { combinedKeys }, combinedKeys)
        val examples = separate.plus(combined)

        HttpStub(feature, examples, port = testPort()).use { stub ->
            headerKeys.forEach {
                val request = HttpRequest("GET", "/", headers = mapOf(it to it))
                val response = stub.client.execute(request)

                assertThat(response.status).withFailMessage(response.body.toStringLiteral()).isEqualTo(200)
                assertThat((response.body as JSONObjectValue).findFirstChildByPath("id")?.toStringLiteral()).isEqualTo(it)
            }

            val request = HttpRequest("GET", "/", headers = headerKeys.associateWith { combinedKeys })
            val response = stub.client.execute(request)

            assertThat(response.status).withFailMessage(response.body.toStringLiteral()).isEqualTo(200)
            assertThat((response.body as JSONObjectValue).findFirstChildByPath("id")?.toStringLiteral()).isEqualTo(combinedKeys)
        }
    }

    @Test
    fun `should complain when mandatory headers are missing from the request with extensible schema`() {
        val feature: Feature = Flags.using(Flags.EXTENSIBLE_SCHEMA to "true") {
            OpenApiSpecification.fromYAML("""
            openapi: 3.0.3
            info:
              title: Simple API
              version: 1.0.0
            paths:
              /:
                get:
                  summary: Simple GET endpoint
                  parameters:
                    - name: Mandatory
                      in: header
                      required: true
                      schema:
                        type: string
                    - name: Optional
                      in: header
                      required: false
                      schema:
                        type: string
                  responses:
                    '200':
                      description: OK
                      content:
                        application/json:
                          schema:
                            type: object
                            properties:
                              id:
                                type: string
                            required:
                              - id
            """.trimIndent(), ""
            ).toFeature()
        }

        val example = ScenarioStub(
            request = HttpRequest("GET", "/", headers = mapOf("X-Extra" to "Value", "Mandatory" to "Value")),
            response = HttpResponse(status = 200, body = parsedJSONObject("""{"id": "123"}"""))
        )

        HttpStub(feature, listOf(example), port = testPort()).use { stub ->
            val badRequest = HttpRequest("GET", "/", headers = mapOf("X-Extra" to "Value"))
            val response = stub.client.execute(badRequest)

            assertThat(response.status).isNotEqualTo(200)
            assertThat(response.body.toStringLiteral()).isEqualToNormalizingWhitespace("""
            In scenario "Simple GET endpoint. Response: OK"
            API: GET / -> 200
            ${
                toViolationReportString(
                    breadCrumb = "REQUEST.PARAMETERS.HEADER.Mandatory",
                    details = SpecificationAndRequestMismatchMessages.expectedKeyWasMissing("header", "Mandatory"),
                    StandardRuleViolation.REQUIRED_PROPERTY_MISSING
                )
            }
            """.trimIndent())
        }
    }

    @Nested
    inner class GenerativeStubTest {
        @Test
        fun `a generative stub should respond to an invalid request with a 400 per the spec with the error in the message key`() {
            val spec = """
            openapi: 3.0.0
            info:
              title: Sample API
              description: Optional multiline or single-line description in [CommonMark](http://commonmark.org/help/) or HTML.
              version: 0.1.9
            servers:
              - url: http://api.example.com/v1
                description: Optional server description, e.g. Main (production) server
              - url: http://staging-api.example.com
                description: Optional server description, e.g. Internal staging server for testing
            paths:
              /hello:
                post:
                  summary: hello world
                  description: Optional extended description in CommonMark or HTML.
                  requestBody:
                    content:
                      application/json:
                        schema:
                          type: object
                          required:
                            - data
                          properties:
                            data:
                              type: string
                  responses:
                    '200':
                      description: Says hello
                      content:
                        text/plain:
                          schema:
                            type: string
                    '400':
                      description: Bad request
                      content:
                        application/json:
                          schema:
                            type: object
                            required:
                              - message
                            properties:
                              message:
                                type: string
        """.trimIndent()

            val feature = OpenApiSpecification.fromYAML(spec, "").toFeature()

            HttpStub(
                listOf(feature),
                specmaticConfigSource = SpecmaticConfigSource.fromConfigFile("src/test/resources/specmatic_config_wtih_generate_stub.yaml"),
            port = testPort()).use { stub ->
                val request = HttpRequest("POST", path = "/hello", body = parsedJSONObject("""{"data": 10}"""))
                val response = stub.client.execute(request)

                assertThat(response.status).isEqualTo(400)
                assertThat(response.body).isInstanceOf(JSONObjectValue::class.java)

                val responseBody = response.body as JSONObjectValue
                assertThat(responseBody.jsonObject["message"]?.toStringLiteral()).contains("REQUEST.BODY.data")
            }
        }

        @Test
        fun `a generative stub should respond to an invalid request with a 422 with the error in the message key`() {
            val spec = """
            openapi: 3.0.0
            info:
              title: Sample API
              description: Optional multiline or single-line description in [CommonMark](http://commonmark.org/help/) or HTML.
              version: 0.1.9
            servers:
              - url: http://api.example.com/v1
                description: Optional server description, e.g. Main (production) server
              - url: http://staging-api.example.com
                description: Optional server description, e.g. Internal staging server for testing
            paths:
              /hello:
                post:
                  summary: hello world
                  description: Optional extended description in CommonMark or HTML.
                  requestBody:
                    content:
                      application/json:
                        schema:
                          type: object
                          required:
                            - data
                          properties:
                            data:
                              type: string
                  responses:
                    '200':
                      description: Says hello
                      content:
                        text/plain:
                          schema:
                            type: string
                    '422':
                      description: Bad request
                      content:
                        application/json:
                          schema:
                            type: object
                            required:
                              - message
                            properties:
                              message:
                                type: string
        """.trimIndent()

            val feature = OpenApiSpecification.fromYAML(spec, "").toFeature()

            HttpStub(
                listOf(feature),
                specmaticConfigSource = SpecmaticConfigSource.fromConfigFile("src/test/resources/specmatic_config_wtih_generate_stub.yaml"),
            port = testPort()).use { stub ->
                val request = HttpRequest("POST", path = "/hello", body = parsedJSONObject("""{"data": 10}"""))
                val response = stub.client.execute(request)

                assertThat(response.status).isEqualTo(422)
                assertThat(response.body).isInstanceOf(JSONObjectValue::class.java)

                val responseBody = response.body as JSONObjectValue
                assertThat(responseBody.jsonObject["message"]?.toStringLiteral()).contains("REQUEST.BODY.data")
            }
        }

        @Test
        fun `a generative stub should respond to an invalid request with a 422 with the error in the message key 2 levels deep`() {
            val spec = """
            openapi: 3.0.0
            info:
              title: Sample API
              description: Optional multiline or single-line description in [CommonMark](http://commonmark.org/help/) or HTML.
              version: 0.1.9
            servers:
              - url: http://api.example.com/v1
                description: Optional server description, e.g. Main (production) server
              - url: http://staging-api.example.com
                description: Optional server description, e.g. Internal staging server for testing
            paths:
              /hello:
                post:
                  summary: hello world
                  description: Optional extended description in CommonMark or HTML.
                  requestBody:
                    content:
                      application/json:
                        schema:
                          type: object
                          required:
                            - data
                          properties:
                            data:
                              type: string
                  responses:
                    '200':
                      description: Says hello
                      content:
                        text/plain:
                          schema:
                            type: string
                    '422':
                      description: Bad request
                      content:
                        application/json:
                          schema:
                            type: object
                            required:
                              - error_info
                            properties:
                              error_info:
                                type: object
                                required:
                                  - message
                                properties:
                                  message:
                                    type: string
        """.trimIndent()

            val feature = OpenApiSpecification.fromYAML(spec, "").toFeature()

            HttpStub(
                listOf(feature),
                specmaticConfigSource = SpecmaticConfigSource.fromConfigFile("src/test/resources/specmatic_config_wtih_generate_stub.yaml"),
            port = testPort()).use { stub ->
                val request = HttpRequest("POST", path = "/hello", body = parsedJSONObject("""{"data": 10}"""))
                val response = stub.client.execute(request)

                assertThat(response.status).isEqualTo(422)
                assertThat(response.body).isInstanceOf(JSONObjectValue::class.java)

                val responseBody = response.body as JSONObjectValue
                assertThat(responseBody.findFirstChildByPath("error_info.message")?.toStringLiteral()).contains("REQUEST.BODY.data")
            }
        }

        @Test
        fun `a generative stub should return the error in any available string key in the 4xx response if message is not found`() {
            val spec = """
            openapi: 3.0.0
            info:
              title: Sample API
              description: Optional multiline or single-line description in [CommonMark](http://commonmark.org/help/) or HTML.
              version: 0.1.9
            servers:
              - url: http://api.example.com/v1
                description: Optional server description, e.g. Main (production) server
              - url: http://staging-api.example.com
                description: Optional server description, e.g. Internal staging server for testing
            paths:
              /hello:
                post:
                  summary: hello world
                  description: Optional extended description in CommonMark or HTML.
                  requestBody:
                    content:
                      application/json:
                        schema:
                          type: object
                          required:
                            - data
                          properties:
                            data:
                              type: string
                  responses:
                    '200':
                      description: Says hello
                      content:
                        text/plain:
                          schema:
                            type: string
                    '422':
                      description: Bad request
                      content:
                        application/json:
                          schema:
                            type: object
                            required:
                              - error_info
                            properties:
                              error_info:
                                type: string
        """.trimIndent()

            val feature = OpenApiSpecification.fromYAML(spec, "").toFeature()

            HttpStub(
                listOf(feature),
                specmaticConfigSource = SpecmaticConfigSource.fromConfigFile("src/test/resources/specmatic_config_wtih_generate_stub.yaml"),
            port = testPort()).use { stub ->
                val request = HttpRequest("POST", path = "/hello", body = parsedJSONObject("""{"data": 10}"""))
                val response = stub.client.execute(request)

                assertThat(response.status).isEqualTo(422)
                assertThat(response.body).isInstanceOf(JSONObjectValue::class.java)

                val responseBody = response.body as JSONObjectValue
                assertThat(responseBody.jsonObject["error_info"]?.toStringLiteral()).contains("REQUEST.BODY.data")
            }
        }

        @Test
        fun `a generative stub should return a randomized 4xx response when it cannot find a string key`() {
            val spec = """
            openapi: 3.0.0
            info:
              title: Sample API
              description: Optional multiline or single-line description in [CommonMark](http://commonmark.org/help/) or HTML.
              version: 0.1.9
            servers:
              - url: http://api.example.com/v1
                description: Optional server description, e.g. Main (production) server
              - url: http://staging-api.example.com
                description: Optional server description, e.g. Internal staging server for testing
            paths:
              /hello:
                post:
                  summary: hello world
                  description: Optional extended description in CommonMark or HTML.
                  requestBody:
                    content:
                      application/json:
                        schema:
                          type: object
                          required:
                            - data
                          properties:
                            data:
                              type: string
                  responses:
                    '200':
                      description: Says hello
                      content:
                        text/plain:
                          schema:
                            type: string
                    '422':
                      description: Bad request
                      content:
                        application/json:
                          schema:
                            type: object
                            required:
                              - message
                            properties:
                              message:
                                type: integer
        """.trimIndent()

            val feature = OpenApiSpecification.fromYAML(spec, "").toFeature()

            HttpStub(
                listOf(feature),
                specmaticConfigSource = SpecmaticConfigSource.fromConfigFile("src/test/resources/specmatic_config_wtih_generate_stub.yaml"),
            port = testPort()).use { stub ->
                val request = HttpRequest("POST", path = "/hello", body = parsedJSONObject("""{"data": 10}"""))
                val response = stub.client.execute(request)

                assertThat(response.status).isEqualTo(422)
                assertThat(response.body).isInstanceOf(JSONObjectValue::class.java)

                val responseBody = response.body as JSONObjectValue
                assertThat(responseBody.jsonObject["message"]).isInstanceOf(NumberValue::class.java)
            }
        }

        @Test
        fun `a generative stub should return a 422 error in the first available string key for path params in strict mode`() {
            val spec =
                """
                openapi: 3.0.0
                info:
                  title: Pet API
                  version: 0.1.0
                paths:
                  /doctor:
                    post:
                      summary: Create a doctor
                      requestBody:
                        content:
                          application/json:
                            schema:
                              type: object
                              required:
                                - name
                              properties:
                                name:
                                  type: string
                      responses:
                        '200':
                          description: Created
                          content:
                            application/json:
                              schema:
                                type: object
                                required:
                                  - id
                                properties:
                                  id:
                                    type: string
                        '400':
                          description: Bad request
                          content:
                            application/json:
                              schema:
                                type: object
                                required:
                                  - code
                                properties:
                                  code:
                                    type: integer
                  /pet/{id}:
                    put:
                      summary: Update a pet
                      parameters:
                        - name: id
                          in: path
                          required: true
                          schema:
                            type: integer
                          examples:
                            SUCCESS:
                              value: 10
                      requestBody:
                        content:
                          application/json:
                            schema:
                              type: object
                              required:
                                - name
                                - address
                              properties:
                                name:
                                  type: string
                                address:
                                  type: array
                                  items:
                                    type: string
                            examples:
                              SUCCESS:
                                value:
                                  name: Jack
                                  address:
                                  - "22B Baker Street"
                      responses:
                        '200':
                          description: Updated
                          content:
                            application/json:
                              schema:
                                type: object
                                required:
                                  - status
                                properties:
                                  status:
                                    type: string
                              examples:
                                SUCCESS:
                                  value:
                                    status: success
                        '422':
                          description: Validation error
                          content:
                            application/json:
                              schema:
                                type: object
                                required:
                                  - error
                                properties:
                                  error:
                                    type: string
                """.trimIndent()

            val feature = OpenApiSpecification.fromYAML(spec, "").toFeature()

            val config = SpecmaticConfigV1V2Common(stub = StubConfiguration(generative = true))
            HttpStub(
                listOf(feature),
                strictMode = true,
                specmaticConfigSource = SpecmaticConfigSource.fromConfigObject(config),
            port = testPort()).use { stub ->
                val request =
                    HttpRequest(
                        "PUT",
                        path = "/pet/10",
                        body = parsedJSONObject("""{"name": "Jack", "address": "22B Baker Street"}"""),
                    )
                val response = stub.client.execute(request)

                assertThat(response.status).isEqualTo(422)
                val responseBody = response.body as? JSONObjectValue ?: fail("Expected response body to be a JSONObjectValue")
                assertThat(responseBody.jsonObject["error"]?.toStringLiteral()).contains("REQUEST.BODY.address")
            }
        }
    }

    @Nested
    inner class ExpectationPrioritiesTest {
        private val featureWithInlineExample = OpenApiSpecification.fromYAML(
            """
openapi: 3.0.1
info:
  title: Data API
  version: "1"
paths:
  /:
    post:
      summary: Data
      parameters: []
      requestBody:
        content:
          application/json:
            schema:
              type: object
              properties:
                id:
                  type: integer
              required:
                - id
            examples:
              200_OK:
                value:
                  id: 10
      responses:
        "200":
          description: Data
          content:
            application/json:
              schema:
                type: object
                properties:
                  message:
                    type: string
                required:
                  - message
              examples:
                200_OK:
                  value:
                    message: inline_example_expectation
""".trim(), ""
        ).toFeature()

        @Test
        fun `should load and serve expectations for payload from inline examples`() {
            HttpStub(featureWithInlineExample, port = testPort()).use { stub ->
                val response = stub.client.execute(
                    HttpRequest(
                        method = "POST",
                        path = "/",
                        headers = emptyMap(),
                        body = parsedJSONObject("""{"id": 10}""")
                    )
                )

                assertThat(response.status).isEqualTo(200)
                assertThat(response.body).isEqualTo(parsedJSONObject("""{"message":"inline_example_expectation"}"""))
            }
        }

        @Test
        fun `should load and serve inline examples with media type parameters`() {
            val feature = OpenApiSpecification
                .fromFile(parameterizedMediaTypeSpec("inline/api.yaml").path)
                .toFeature()

            HttpStub(feature, port = testPort()).use { stub ->
                val response = stub.client.execute(
                    HttpRequest(
                        method = "POST",
                        path = "/orders",
                        headers = mapOf("Content-Type" to "application/json; charset=utf-8"),
                        body = parsedJSONObject("""{"id": 10}""")
                    )
                )

                assertThat(response.status).isEqualTo(201)
                assertThat(response.headers["Content-Type"]).isEqualTo("application/json; charset=utf-8")
                assertThat(response.body).isEqualTo(parsedJSONObject("""{"id": 10, "source": "inline"}"""))
            }
        }

        @Test
        fun `should load and serve external examples with media type parameters`() {
            val specFile = parameterizedMediaTypeSpec("mock/api.yaml")
            val examplesDir = parameterizedMediaTypeSpec("mock/api_examples")
            val loadResults = loadContractStubsFromFilesAsResults(
                contractPathDataList = listOf(ContractPathData("", specFile.path, exampleDirPaths = listOf(examplesDir.path))),
                dataDirPaths = emptyList(),
                specmaticConfig = SpecmaticConfig(),
                withImplicitStubs = false
            )
            val loadedStubs = loadResults.filterIsInstance<FeatureStubsResult.Success>().single()

            HttpStub(loadedStubs.feature, loadedStubs.scenarioStubs, port = testPort()).use { stub ->
                val response = stub.client.execute(
                    HttpRequest(
                        method = "POST",
                        path = "/orders",
                        headers = mapOf("Content-Type" to "application/json; charset=utf-8"),
                        body = parsedJSONObject("""{"id": 10}""")
                    )
                )

                assertThat(loadedStubs.scenarioStubs).hasSize(1)
                assertThat(response.status).isEqualTo(201)
                assertThat(response.headers["Content-Type"]).isEqualTo("application/json; charset=utf-8")
                assertThat(response.body).isEqualTo(parsedJSONObject("""{"id": 10, "source": "external"}"""))
            }
        }

        @Test
        fun `should load and serve expectations from external example over the inline example based expectation`() {
            HttpStub(
                featureWithInlineExample, listOf(
                    ScenarioStub(
                        HttpRequest(
                            method = "POST",
                            path = "/",
                            body = parsedJSONObject("""{"id": 10}""")
                        ),
                        HttpResponse(
                            status = 200,
                            body = parsedJSONObject("""{"message":"file_overrides_example_expectation"}""")
                        )
                    )
                ),
            port = testPort()).use { stub ->
                val response = stub.client.execute(
                    HttpRequest(
                        method = "POST",
                        path = "/",
                        headers = emptyMap(),
                        body = parsedJSONObject("""{"id": 10}""")
                    )
                )

                assertThat(response.status).isEqualTo(200)
                assertThat(response.body).isEqualTo(parsedJSONObject("""{"message":"file_overrides_example_expectation"}"""))
            }
        }

        private fun parameterizedMediaTypeSpec(relativePath: String): File {
            return File("src/test/resources/openapi/parameterized_media_type_examples/$relativePath")
        }

        @Test
        fun `should load and serve expectations from the dynamic expectation over the inline example based expectation`() {
            HttpStub(featureWithInlineExample, port = testPort()).use { stub ->
                stub.setExpectation(
                    ScenarioStub(
                        HttpRequest(
                            method = "POST",
                            path = "/",
                            body = parsedJSONObject("""{"id": 10}""")
                        ),
                        HttpResponse(
                            status = 200,
                            body = parsedJSONObject("""{"message":"dynamic_overrides_example_expectation"}""")
                        )
                    )
                )
                val response = stub.client.execute(
                    HttpRequest(
                        method = "POST",
                        path = "/",
                        headers = emptyMap(),
                        body = parsedJSONObject("""{"id": 10}""")
                    )
                )

                assertThat(response.status).isEqualTo(200)
                assertThat(response.body).isEqualTo(parsedJSONObject("""{"message":"dynamic_overrides_example_expectation"}"""))
            }
        }

        @Test
        fun `should load and serve expectations from the implicit_examples_directory over the inline_example based expectation`() =
            stubTest(
                specPaths = listOf("src/test/resources/stub_with_implicit_examples/api.yaml"),
                port = testPort(),
                dataDirPaths = emptyList()
            ) { stub ->
                val request = HttpRequest(
                    method = "POST",
                    path = "/",
                    body = parsedJSONObject("""{"id": 10}""")
                )
                val response = stub.client.execute(request)

                assertThat(response.status).isEqualTo(200)
                assertThat(response.body).isInstanceOf(JSONObjectValue::class.java)
                val responseBody = response.body as JSONObjectValue
                assertThat(
                    responseBody.findFirstChildByPath("message")?.toStringLiteral()
                ).isEqualTo("response_from_implicit_examples_dir")
            }

        @Test
        fun `should load and serve expectations from the explicit_examples_directory over the implicit_examples_directory based expectation`() =
            stubTest(
                specPaths = listOf("src/test/resources/stub_with_explicit_examples/api.yaml"),
                port = testPort(),
                dataDirPaths = listOf("src/test/resources/stub_with_explicit_examples/common")
            ) { stub ->
                val request = HttpRequest(
                    method = "POST",
                    path = "/",
                    body = parsedJSONObject("""{"id": 10}""")
                )
                val response = stub.client.execute(request)

                assertThat(response.status).isEqualTo(200)
                assertThat(response.body).isInstanceOf(JSONObjectValue::class.java)
                val responseBody = response.body as JSONObjectValue
                assertThat(
                    responseBody.findFirstChildByPath("message")?.toStringLiteral()
                ).isEqualTo("response_from_explicit_examples_dir")
            }

        @Test
        fun `should load and serve expectations from the implicit_directory_within_explicit_examples_directory over the orphaned expectation from explicit_examples_directory`() =
            stubTest(
                specPaths = listOf("src/test/resources/stub_with_implicit_example_from_explicit_dir/api.yaml"),
                port = testPort(),
                dataDirPaths = listOf("src/test/resources/stub_with_implicit_example_from_explicit_dir/common")
            ) { stub ->
                val request = HttpRequest(
                    method = "POST",
                    path = "/",
                    body = parsedJSONObject("""{"id": 10}""")
                )
                val response = stub.client.execute(request)

                assertThat(response.status).isEqualTo(200)
                assertThat(response.body).isInstanceOf(JSONObjectValue::class.java)
                val responseBody = response.body as JSONObjectValue
                assertThat(
                    responseBody.findFirstChildByPath("message")?.toStringLiteral()
                ).isEqualTo("response_from_implicit_example_in_explicit_dir")
            }

        @ParameterizedTest
        @CsvSource(
            "Example Directories, Expected Response",
            "'common,examples', response_from_implicit_example_in_common_dir",
            "'examples,common', response_from_examples_dir",
            useHeadersInDisplayName = true
        )
        fun `should load and serve expectations from the explicit examples directory that is loaded first over the ones which are loaded later`(
            directories: String,
            expectedResponse: String
        ) =
            stubTest(
                specPaths = listOf("src/test/resources/stub_with_multiple_explicit_example_dirs/api.yaml"),
                port = testPort(),
                dataDirPaths = directories.split(",").filter { it.isNotBlank() }.map {
                    "src/test/resources/stub_with_multiple_explicit_example_dirs/$it"
                }
            ) { stub ->
                val request = HttpRequest(
                    method = "POST",
                    path = "/",
                    body = parsedJSONObject("""{"id": 10}""")
                )
                val response = stub.client.execute(request)

                assertThat(response.status).isEqualTo(200)
                assertThat(response.body).isInstanceOf(JSONObjectValue::class.java)
                val responseBody = response.body as JSONObjectValue
                assertThat(
                    responseBody.findFirstChildByPath("message")?.toStringLiteral()
                ).isEqualTo(expectedResponse)
            }
    }

    @Nested
    inner class SpecialRequestCasesTest {
        @Test
        fun `should stub out a path having a space and return a randomised response`() {
            val pathWithSpace = "/da ta"

            val specification =
                OpenApiSpecification.fromFile("src/test/resources/openapi/spec_with_space_in_path.yaml").toFeature()

            HttpStub(specification, port = testPort()).use { stub ->
                val request = HttpRequest("GET", pathWithSpace)

                val response = stub.client.execute(request)

                assertThat(response.status).isEqualTo(200)
                response.body.let {
                    assertThat(it).isInstanceOf(JSONObjectValue::class.java)
                    it as JSONObjectValue

                    assertThat(it.jsonObject).containsKey("id")
                    assertThat(it.jsonObject["id"]).isInstanceOf(NumberValue::class.java)
                }
            }
        }

        @Test
        fun `should load a stub with a space in the path and return the stubbed response`() {
            val pathWithSpace = "/da ta"

            createStubFromContracts(listOf("src/test/resources/openapi/spec_with_space_in_path.yaml"), timeoutMillis = 0, port = testPort()).use { stub ->
                val request = HttpRequest("GET", pathWithSpace)

                val response = stub.client.execute(request)

                assertThat(response.status).isEqualTo(200)
                response.body.let {
                    assertThat(it).isInstanceOf(JSONObjectValue::class.java)
                    it as JSONObjectValue

                    assertThat(it.jsonObject).containsEntry("id", NumberValue(10))
                }
            }
        }

        @Test
        fun `should load a stub with query params and a space in the path and return the stubbed response`() {
            val pathWithSpace = "/da ta"

            createStubFromContracts(listOf("src/test/resources/openapi/spec_with_query_and_space_in_path.yaml"), timeoutMillis = 0, port = testPort()).use { stub ->
                val request = HttpRequest("GET", pathWithSpace, queryParametersMap = mapOf("id" to "5"))

                val response = stub.client.execute(request)

                assertThat(response.status).isEqualTo(200)
                response.body.let {
                    assertThat(it).isInstanceOf(JSONObjectValue::class.java)
                    it as JSONObjectValue

                    assertThat(it.jsonObject).containsEntry("id", NumberValue(10))
                }
            }
        }

        @Test
        fun `should load a stub with a space in query params and return the stubbed response`() {
            val queryParamWithSpace = "id entifier"

            val specification = OpenApiSpecification.fromYAML("""
            openapi: 3.0.1
            info:
              title: Random
              version: "1"
            paths:
              /data:
                get:
                  summary: Random
                  parameters:
                    - name: $queryParamWithSpace
                      in: query
                      schema:
                        type: integer
                  responses:
                    "200":
                      description: Random
                      content:
                        application/json:
                          schema:
                            type: object
                            properties:
                              id:
                                type: integer
        """.trimIndent(), ""
            ).toFeature()

            HttpStub(specification, port = testPort()).use { stub ->
                val request = HttpRequest("GET", "/data", queryParametersMap = mapOf(queryParamWithSpace to "5"))

                val response = stub.client.execute(request)

                assertThat(response.status).isEqualTo(200)
                response.body.let {
                    assertThat(it).isInstanceOf(JSONObjectValue::class.java)
                    it as JSONObjectValue

                    assertThat(it.jsonObject["id"]).isInstanceOf(NumberValue::class.java)
                }
            }
        }

        @Test
        fun `should stub out a request for boolean query param with capital T or F in the incoming request`() {
            val specification = createStubFromContracts(listOf("src/test/resources/openapi/spec_with_boolean_query.yaml"), timeoutMillis = 0, port = testPort())

            specification.use { stub ->
                val request = HttpRequest("GET", "/data", queryParametersMap = mapOf("enabled" to "True"))

                val response = stub.client.execute(request)

                assertThat(response.status).isEqualTo(200)
                response.body.let {
                    assertThat(it).isInstanceOf(JSONObjectValue::class.java)
                    it as JSONObjectValue

                    assertThat(it.jsonObject["id"]).isInstanceOf(NumberValue::class.java)
                }
            }
        }

        @Test
        fun `should recognize a request for boolean query param with capital T or F in the incoming request`() {
            val specification = OpenApiSpecification.fromYAML(
                """
            openapi: 3.0.1
            info:
              title: Random
              version: "1"
            paths:
              /data:
                get:
                  summary: Random
                  parameters:
                    - name: enabled
                      in: query
                      schema:
                        type: boolean
                  responses:
                    "200":
                      description: Random
                      content:
                        application/json:
                          schema:
                            type: object
                            properties:
                              id:
                                type: integer
        """.trimIndent(), ""
            ).toFeature()

            HttpStub(specification, port = testPort()).use { stub ->
                val request = HttpRequest("GET", "/data", queryParametersMap = mapOf("enabled" to "True"))

                val response = stub.client.execute(request)

                assertThat(response.status).isEqualTo(200)
                response.body.let {
                    assertThat(it).isInstanceOf(JSONObjectValue::class.java)
                    it as JSONObjectValue

                    assertThat(it.jsonObject["id"]).isInstanceOf(NumberValue::class.java)
                }
            }
        }

        @Test
        fun `stub out a spec with no request body and respond to a request which has no body`() {
            val specification = OpenApiSpecification.fromYAML("""
            openapi: 3.0.1
            info:
              title: Random
              version: "1"
            paths:
              /data:
                get:
                  summary: Random
                  responses:
                    "200":
                      description: Random
                      content:
                        application/json:
                          schema:
                            type: object
                            properties:
                              id:
                                type: integer
        """.trimIndent(), "").toFeature()

            HttpStub(specification, port = testPort()).use { stub ->
                val request = HttpRequest("GET", "/data", body = NoBodyValue)

                val response = stub.client.execute(request)

                assertThat(response.status).isEqualTo(200)
                response.body.let {
                    assertThat(it).isInstanceOf(JSONObjectValue::class.java)
                    it as JSONObjectValue

                    assertThat(it.jsonObject["id"]).isInstanceOf(NumberValue::class.java)
                }
            }
        }

        @Test
        fun `stub should load an expectation for a spec with no request body and respond to a request in the expectation`() {
            val specification = OpenApiSpecification.fromYAML("""
            openapi: 3.0.1
            info:
              title: Random
              version: "1"
            paths:
              /data:
                get:
                  summary: Random
                  responses:
                    "200":
                      description: Random
                      content:
                        application/json:
                          schema:
                            type: object
                            properties:
                              id:
                                type: integer
        """.trimIndent(), "").toFeature()

            HttpStub(specification, port = testPort()).use { stub ->
                val request = HttpRequest("GET", "/data", body = NoBodyValue)

                val response = stub.client.execute(request)

                assertThat(response.status).isEqualTo(200)
                response.body.let {
                    assertThat(it).isInstanceOf(JSONObjectValue::class.java)
                    it as JSONObjectValue

                    assertThat(it.jsonObject["id"]).isInstanceOf(NumberValue::class.java)
                }
            }
        }
    }

    @Nested
    inner class XmlStubTest {

        @Test
        fun `it should be able to stub out xml`() {
            val gherkin = """Feature: Number
Scenario: Accept a number
When POST /number
And request-body <data>(number)</data>
Then status 200
        """.trim()

            val request = HttpRequest("POST", "/number", emptyMap(), parsedValue("""<data>10</data>"""))
            val mock = ScenarioStub(request, HttpResponse.OK)

            val postResponse = HttpStub(gherkin, listOf(mock), port = testPort()).use { fake ->
                RestClient.builder()
                    .requestFactory(SimpleClientHttpRequestFactory())
                    .build()
                    .post()
                    .uri(fake.endPoint + "/number")
                    .body("""<data>10</data>""")
                    .retrieve()
                    .toEntity(String::class.java)
            }

            assertThat(postResponse.statusCode.value()).isEqualTo(200)
        }

        @Test
        fun `it should be able to stub out xml containing an optional number value`() {
            val gherkin = """Feature: Number
Scenario: Accept a number
When POST /number
And request-body <data>(number?)</data>
Then status 200
        """.trim()

            val request = HttpRequest("POST", "/number", emptyMap(), parsedValue("""<data>10</data>"""))
            val mock = ScenarioStub(request, HttpResponse.OK)

            val postResponse = HttpStub(gherkin, listOf(mock), port = testPort()).use { fake ->
                RestClient.builder()
                    .requestFactory(SimpleClientHttpRequestFactory())
                    .build()
                    .post()
                    .uri(fake.endPoint + "/number")
                    .body("""<data>10</data>""")
                    .retrieve()
                    .toEntity(String::class.java)
            }

            assertThat(postResponse.statusCode.value()).isEqualTo(200)
        }

        @Test
        fun `it should be able to stub out xml containing an optional number value using a type`() {
            val gherkin = """Feature: Number
Scenario: Accept a number
When POST /number
And request-body <data>(number?)</data>
Then status 200
        """.trim()

            val request = HttpRequest("POST", "/number", emptyMap(), parsedValue("""<data>(number)</data>"""))
            val mock = ScenarioStub(request, HttpResponse.OK)

            val postResponse = HttpStub(gherkin, listOf(mock), port = testPort()).use { fake ->
                RestClient.builder()
                    .requestFactory(SimpleClientHttpRequestFactory())
                    .build()
                    .post()
                    .uri(fake.endPoint + "/number")
                    .body("""<data>10</data>""")
                    .retrieve()
                    .toEntity(String::class.java)
            }

            assertThat(postResponse.statusCode.value()).isEqualTo(200)
        }

        @Test
        fun `if the xml request value does not match but structure does then it returns a fake response`() {
            val gherkin = """Feature: Number
Scenario: Accept a number
When POST /number
And request-body <data>(number?)</data>
Then status 200
And response-body (number)
        """.trim()

            val request = HttpRequest("POST", "/number", emptyMap(), parsedValue("""<data>10</data>"""))
            val expectedNumber = 100000
            val mock = ScenarioStub(request, HttpResponse.ok(NumberValue(expectedNumber)))

            HttpStub(gherkin, listOf(mock), port = testPort()).use { fake ->
                RestClient.builder()
                    .requestFactory(SimpleClientHttpRequestFactory())
                    .build()
                    .post()
                    .uri(fake.endPoint + "/number")
                    .body("""<data>10</data>""")
                    .retrieve()
                    .toEntity(String::class.java)
            }.let { postResponse ->
                assertThat(postResponse.statusCode.value()).isEqualTo(200)
                assertThat(postResponse.body?.toString()?.toInt() == expectedNumber)
            }

            HttpStub(gherkin, listOf(mock), port = testPort()).use { fake ->
                RestClient.builder()
                    .requestFactory(SimpleClientHttpRequestFactory())
                    .build()
                    .post()
                    .uri(fake.endPoint + "/number")
                    .body("""<data>20</data>""")
                    .retrieve()
                    .toEntity(String::class.java)
            }.let { postResponse ->
                assertThat(postResponse.statusCode.value()).isEqualTo(200)
                assertThat(postResponse.body?.toString()?.toInt() != expectedNumber)
            }
        }

        @Test
        fun `it should be able to stub out xml containing an optional number value with an empty string`() {
            val gherkin = """Feature: Number
Scenario: Accept a number
When POST /number
And request-body <data>(number?)</data>
Then status 200
        """.trim()

            val request = HttpRequest("POST", "/number", emptyMap(), parsedValue("""<data></data>"""))
            val mock = ScenarioStub(request, HttpResponse.OK)

            val postResponse = HttpStub(gherkin, listOf(mock), port = testPort()).use { fake ->
                RestClient.builder()
                    .requestFactory(SimpleClientHttpRequestFactory())
                    .build()
                    .post()
                    .uri(fake.endPoint + "/number")
                    .body("""<data></data>""")
                    .retrieve()
                    .toEntity(String::class.java)
            }

            assertThat(postResponse.statusCode.value()).isEqualTo(200)
        }

        @Test
        fun `it should be able to stub out xml containing an optional number value with an empty node`() {
            val gherkin = """Feature: Number
Scenario: Accept a number
When POST /number
And request-body <data>(number?)</data>
Then status 200
        """.trim()

            val request = HttpRequest("POST", "/number", emptyMap(), parsedValue("""<data></data>"""))
            val mock = ScenarioStub(request, HttpResponse.OK)

            val postResponse = HttpStub(gherkin, listOf(mock), port = testPort()).use { fake ->
                RestClient.builder()
                    .requestFactory(SimpleClientHttpRequestFactory())
                    .build()
                    .post()
                    .uri(fake.endPoint + "/number")
                    .body("""<data/>""")
                    .retrieve()
                    .toEntity(String::class.java)
            }

            assertThat(postResponse.statusCode.value()).isEqualTo(200)
        }

        @Test
        fun `it should be able to stub out xml with an attribute`() {
            val gherkin = """Feature: Number
Scenario: Accept a number
When POST /number
And request-body <data number="(number)"/>
Then status 200
        """.trim()

            val request = HttpRequest("POST", "/number", emptyMap(), parsedValue("""<data number="10"/>"""))
            val mock = ScenarioStub(request, HttpResponse.OK)

            val postResponse = HttpStub(gherkin, listOf(mock), port = testPort()).use { fake ->
                RestClient.builder()
                    .requestFactory(SimpleClientHttpRequestFactory())
                    .build()
                    .post()
                    .uri(fake.endPoint + "/number")
                    .body("""<data number="10"/>""")
                    .retrieve()
                    .toEntity(String::class.java)
            }

            assertThat(postResponse.statusCode.value()).isEqualTo(200)
        }

        @Test
        fun `it should be able to stub out xml with an attribute using a type`() {
            val gherkin = """Feature: Number
Scenario: Accept a number
When POST /number
And request-body <data number="(number)"/>
Then status 200
        """.trim()

            val request = HttpRequest("POST", "/number", emptyMap(), parsedValue("""<data number="(number)"/>"""))
            val mock = ScenarioStub(request, HttpResponse.OK)

            val postResponse = HttpStub(gherkin, listOf(mock), port = testPort()).use { fake ->
                RestClient.builder()
                    .requestFactory(SimpleClientHttpRequestFactory())
                    .build()
                    .post()
                    .uri(fake.endPoint + "/number")
                    .body("""<data number="10"/>""")
                    .retrieve()
                    .toEntity(String::class.java)
            }

            assertThat(postResponse.statusCode.value()).isEqualTo(200)
        }

    }

    @Nested
    inner class MultiBaseUrlStubTest {

        private val ports = mutableMapOf<Int, Int>()

        private fun multiPortTestPort(offset: Int = 0): Int = ports.getOrPut(offset) {
            generateSequence { ServerSocket(0).use { it.localPort } }
                .first { it !in ports.values }
        }

        private fun dynamicMultiPortConfig(configPath: String): File {
            val source = File(configPath).canonicalFile
            var contents = source.readText().replace("\r\n", "\n")
            listOf(9000, 9001, 9002, 9003).forEachIndexed { index, configuredPort ->
                contents = contents.replace(":$configuredPort", ":${multiPortTestPort(index)}")
            }
            if (!contents.contains("src/test/resources/")) {
                contents = contents.replace(
                    "directory: \".\"",
                    "directory: \"${source.parentFile.canonicalPath.replace('\\', '/')}\""
                )
            }

            // These fixtures rely on the implicit 9000 default, which can't be changed by
            // replacing a literal port in the YAML. Materialize that default in the copied config.
            contents = when (source.parentFile.name) {
                "multi_port_stub_without_examples" -> contents.replace(
                    "- src/test/resources/multi_port_stub_without_examples/product_without_category.yaml",
                    "- baseUrl: http://localhost:${multiPortTestPort(0)}\n        specs:\n          - src/test/resources/multi_port_stub_without_examples/product_without_category.yaml"
                )
                "multi_port_stub_string_syntax" -> contents.replace(
                    "- ./product.yaml\n      - ./order.yaml",
                    "- baseUrl: http://127.0.0.1:${multiPortTestPort(0)}\n        specs:\n          - ./product.yaml\n          - ./order.yaml"
                )
                "multi_spec_stub_on_same_port" -> contents.replace(
                    "- ./product/product.yaml\n      - ./order/order.yaml",
                    "- baseUrl: http://127.0.0.1:${multiPortTestPort(0)}\n        specs:\n          - ./product/product.yaml\n          - ./order/order.yaml"
                )
                "multi_port_stub_with_duplicated_spec" -> Regex("(?m)^      - product_with_category.yaml$").replace(
                    contents,
                    "      - baseUrl: http://127.0.0.1:${multiPortTestPort(0)}\n        specs:\n          - product_with_category.yaml"
                )
                else -> contents
            }

            val outputDirectory = File("build/tmp/dynamic-multi-port-configs").apply { mkdirs() }
            val output = File.createTempFile("multi-port-${multiPortTestPort()}-", ".yaml", outputDirectory)
            output.writeText(contents)
            return output
        }

        private fun dynamicConfiguredPort(configuredPort: Int): Int = when (configuredPort) {
            9000 -> multiPortTestPort(0)
            9001 -> multiPortTestPort(1)
            9002 -> multiPortTestPort(2)
            9003 -> multiPortTestPort(3)
            else -> configuredPort
        }

        private fun scenarioStubsFrom(
            specmaticConfigFile: File,
            contractPathData: List<ContractPathData>,
            specmaticConfig: SpecmaticConfig
        ): List<Pair<Feature, List<ScenarioStub>>> {
            return contractPathData.map {
                val specPath = specmaticConfigFile.parentFile.resolve(it.path).absolutePath
                OpenApiSpecification.fromFile(specPath).toFeature().copy(path = it.path) to loadContractStubsFromImplicitPaths(
                    contractPathDataList = listOf(ContractPathData("", specPath)),
                    specmaticConfig = specmaticConfig,
                    externalDataDirPaths = emptyList()
                ).flatMap { it.second }
            }
        }

        private fun implicitScenariosStubsFromExplicitDirs(
            specmaticConfigFile: File,
            contractPathData: List<ContractPathData>,
            specmaticConfig: SpecmaticConfig,
            dataDirPaths: List<String>
        ): List<Pair<Feature, List<ScenarioStub>>> {
            val features =  contractPathData.map {
                val specPath = specmaticConfigFile.parentFile.resolve(it.path).absolutePath
                it.path to OpenApiSpecification.fromFile(specPath).toFeature()
            }

            return loadImplicitExpectationsFromDataDirsForFeature(
                features,
                dataDirPaths,
                specmaticConfig
            ).map {
                val (feature, _) = it
                it.copy(
                    first = feature.copy(
                        path = specmaticConfigFile.parentFile.resolve(feature.path).absolutePath
                    )
                )
            }
        }

        private fun List<Pair<Feature, List<ScenarioStub>>>.features(): List<Feature> {
            return this.map { it.first }
        }

        @Test
        fun `should serve requests from multiple ports as configured in specmatic config where stubs are loaded from examples`() {
            val specmaticConfigFile = dynamicMultiPortConfig("src/test/resources/multi_port_stub/specmatic.yaml").canonicalPath

            createStub(timeoutMillis = STUB_SHUTDOWN_TIMEOUT, givenConfigFileName = specmaticConfigFile, port = multiPortTestPort()).use { _ ->
                val request = HttpRequest(
                    method = "POST",
                    path = "/products",
                    body = parsedJSONObject("""{"name": "Xiaomi", "category": "Mobile"}""")
                )
                val importedProductResponse = LegacyHttpClient(
                    endPointFromHostAndPort("localhost", dynamicConfiguredPort(9001), null)
                ).execute(request)
                assertThat(
                    (importedProductResponse.body as JSONObjectValue).findFirstChildByPath("id")?.toStringLiteral()
                ).isEqualTo("100")


                val exportedProductResponse = LegacyHttpClient(
                    endPointFromHostAndPort("localhost", dynamicConfiguredPort(9002), null)
                ).execute(request)
                assertThat(
                    (exportedProductResponse.body as JSONObjectValue).findFirstChildByPath("id")?.toStringLiteral()
                ).isEqualTo("200")


                val anotherExportedProductResponse = LegacyHttpClient(
                    endPointFromHostAndPort("localhost", dynamicConfiguredPort(9003), null)
                ).execute(request)
                assertThat(
                    (anotherExportedProductResponse.body as JSONObjectValue).findFirstChildByPath("id")?.toStringLiteral()
                ).isEqualTo("300")
            }
        }

        @Test
        fun `should serve requests from multiple baseUrls with a path as configured in specmatic config where stubs are loaded from examples`() {
            val specmaticConfigFile = dynamicMultiPortConfig("src/test/resources/multi_baseUrl_stub_with_path/specmatic.yaml").canonicalPath

            createStub(timeoutMillis = STUB_SHUTDOWN_TIMEOUT, givenConfigFileName = specmaticConfigFile, port = multiPortTestPort()).use { _ ->
                val request = HttpRequest(
                    method = "POST",
                    path = "/products",
                    body = parsedJSONObject("""{"name": "Xiaomi", "category": "Mobile"}""")
                )
                val importedProductResponse = LegacyHttpClient(
                    endPointFromHostAndPort("localhost", dynamicConfiguredPort(9001), null)
                ).execute(request.copy(path = "/base/products"))
                assertThat(
                    (importedProductResponse.body as JSONObjectValue).findFirstChildByPath("id")?.toStringLiteral()
                ).isEqualTo("100")


                val exportedProductResponse = LegacyHttpClient(
                    endPointFromHostAndPort("localhost", dynamicConfiguredPort(9002), null)
                ).execute(request.copy(path = "/random/products"))
                assertThat(
                    (exportedProductResponse.body as JSONObjectValue).findFirstChildByPath("id")?.toStringLiteral()
                ).isEqualTo("200")


                val anotherExportedProductResponse = LegacyHttpClient(
                    endPointFromHostAndPort("localhost", dynamicConfiguredPort(9003), null)
                ).execute(request.copy(path = "/random/base/products"))
                assertThat(
                    (anotherExportedProductResponse.body as JSONObjectValue).findFirstChildByPath("id")?.toStringLiteral()
                ).isEqualTo("300")
            }
        }

        @Test
        fun `should serve requests from multiple ports as configured in specmatic config where no examples are loaded as stubs`() {
            val specmaticConfigFile = dynamicMultiPortConfig("src/test/resources/multi_port_stub_without_examples/specmatic.yaml").canonicalPath

            createStub(timeoutMillis = STUB_SHUTDOWN_TIMEOUT, givenConfigFileName = specmaticConfigFile, port = multiPortTestPort()).use {
                val productWithoutCategoryResponse = LegacyHttpClient(
                    endPointFromHostAndPort("localhost", dynamicConfiguredPort(9000), null)
                ).execute(
                    HttpRequest(
                        method = "POST",
                        path = "/products",
                        body = parsedJSONObject("""{"name": "Nokia", "price": 100.0}""")
                    )
                ).body as JSONObjectValue

                assertThat(productWithoutCategoryResponse.jsonObject).doesNotContainKey("category")


                val productWithCategoryResponse = LegacyHttpClient(
                    endPointFromHostAndPort("localhost", dynamicConfiguredPort(9001), null)
                ).execute(
                    HttpRequest(
                        method = "POST",
                        path = "/products",
                        body = parsedJSONObject("""{"name": "Nokia", "price": 100.0, "category": "Electronics"}""")
                    )
                ).body as JSONObjectValue

                assertThat(productWithCategoryResponse.jsonObject).containsKey("category")
            }
        }

        @Test
        fun `should only start stub server on specified baseUrls`() {
            val specmaticConfigFile = dynamicMultiPortConfig("src/test/resources/multi_port_stub/specmatic.yaml").canonicalPath

            createStub(timeoutMillis = STUB_SHUTDOWN_TIMEOUT, givenConfigFileName = specmaticConfigFile, port = multiPortTestPort()).use {
                val request = HttpRequest(
                    method = "POST",
                    path = "/products",
                    body = parsedJSONObject("""{"name": "Xiaomi", "category": "Mobile"}""")
                )

                assertThrows<ConnectException> {
                    LegacyHttpClient(endPointFromHostAndPort(
                        "localhost", multiPortTestPort(4), null
                    )).execute(request)
                }
            }
        }

        @Test
        fun `should return an error if a request for a specific specification is sent to the wrong port`() {
            val specmaticConfigFile = dynamicMultiPortConfig("src/test/resources/multi_port_stub_without_examples/specmatic.yaml").canonicalPath

            createStub(timeoutMillis = STUB_SHUTDOWN_TIMEOUT, givenConfigFileName = specmaticConfigFile, port = multiPortTestPort()).use {

                val productWithoutCategoryExampleBasedRequest = HttpRequest(
                    method = "POST",
                    path = "/products",
                    body = parsedJSONObject("""{"name": "Widget", "price": 9.99}""")
                )
                val productWithCategoryResponse = LegacyHttpClient(
                    endPointFromHostAndPort("localhost", dynamicConfiguredPort(9001), null)
                ).execute(productWithoutCategoryExampleBasedRequest)

                assertThat(productWithCategoryResponse.status).isEqualTo(400)


                val productWithCategoryBasedRequest = HttpRequest(
                    method = "POST",
                    path = "/products",
                    body = parsedJSONObject("""{"name": "Nokia", "price": 100.0, "category": "Electronics"}""")
                )
                val productWithoutCategoryResponse = LegacyHttpClient(
                    endPointFromHostAndPort("localhost", dynamicConfiguredPort(9000), null)
                ).execute(productWithCategoryBasedRequest)

                assertThat(productWithoutCategoryResponse.status).isEqualTo(400)
            }
        }

        @Test
        fun `should return generated response even if the request matches the stub being served on another port`() {
            val specmaticConfigFile = dynamicMultiPortConfig("src/test/resources/multi_port_stub_with_stubbed_unstubbed_specs/specmatic.yaml").canonicalPath

            createStub(timeoutMillis = STUB_SHUTDOWN_TIMEOUT, givenConfigFileName = specmaticConfigFile, port = multiPortTestPort()).use {
                val exportedProductStubbedRequest = HttpRequest(
                    method = "POST",
                    path = "/products",
                    body = parsedJSONObject("""{"name": "Xiaomi", "category": "Mobile"}""")
                )

                val importedProductResponse = LegacyHttpClient(
                    endPointFromHostAndPort("localhost", dynamicConfiguredPort(9000), null)
                ).execute(exportedProductStubbedRequest)

                assertThat(
                    (importedProductResponse.body as JSONObjectValue).findFirstChildByPath("name")?.toStringLiteral()
                ).isNotEqualTo("Xiaomi").isNotEmpty()

                val exportedProductResponse = LegacyHttpClient(
                    endPointFromHostAndPort("localhost", dynamicConfiguredPort(9001), null)
                ).execute(exportedProductStubbedRequest)

                assertThat(
                    (exportedProductResponse.body as JSONObjectValue).findFirstChildByPath("name")?.toStringLiteral()
                ).isEqualTo("Xiaomi")
            }
        }

        @Test
        fun `should serve requests where the specs are configured using string based syntax`() {
            val specmaticConfigFile = dynamicMultiPortConfig("src/test/resources/multi_port_stub_string_syntax/specmatic.yaml")
            val specmaticConfig = loadSpecmaticConfig(specmaticConfigFile.absolutePath)
            val contractPathData = contractStubPaths(specmaticConfigFile.absolutePath)
            val scenarioStubs = scenarioStubsFrom(specmaticConfigFile, contractPathData, specmaticConfig)

            HttpStub(
                features = scenarioStubs.features(),
                rawHttpStubs = contractInfoToHttpExpectations(scenarioStubs),
                specmaticConfigSource = SpecmaticConfigSource.fromConfigFile(specmaticConfigFile.canonicalPath),
                specToStubBaseUrlMap = contractPathData.specToBaseUrlMap()
            ).use {
                val productsResponse = LegacyHttpClient(
                    endPointFromHostAndPort("127.0.0.1", dynamicConfiguredPort(9000), null)
                ).execute(
                    HttpRequest(
                        method = "POST",
                        path = "/products",
                        body = parsedJSONObject("""{"name": "Xiaomi", "category": "Mobile"}""")
                    )
                )

                assertThat(productsResponse.status).isEqualTo(201)
                assertThat(
                    (productsResponse.body as JSONObjectValue).findFirstChildByPath("name")?.toStringLiteral()
                ).isNotEqualTo("Xiaomi").isNotEmpty()

                val ordersResponse = LegacyHttpClient(
                    endPointFromHostAndPort("127.0.0.1", dynamicConfiguredPort(9000), null)
                ).execute(
                    HttpRequest(
                        method = "POST",
                        path = "/orders",
                        body = parsedJSONObject("""
                         {
                            "productId": "10",
                            "quantity": 500,
                            "totalPrice": 800.0
                         }
                    """.trimIndent())
                    )
                )

                assertThat(ordersResponse.status).isEqualTo(201)
            }
        }

        @Test
        fun `should serve requests from multiple ports when the specs are configured using a mixture of string based and object based syntax`() {
            val specmaticConfigFile = dynamicMultiPortConfig("src/test/resources/multi_port_stub_string_and_object_syntax/specmatic.yaml").canonicalPath

            createStub(timeoutMillis = STUB_SHUTDOWN_TIMEOUT, givenConfigFileName = specmaticConfigFile, port = multiPortTestPort()).use {
                val productsResponse = LegacyHttpClient(
                    endPointFromHostAndPort("localhost", dynamicConfiguredPort(9000), null)
                ).execute(
                    HttpRequest(
                        method = "POST",
                        path = "/products",
                        body = parsedJSONObject("""{"name": "Xiaomi", "category": "Mobile"}""")
                    )
                )

                assertThat(productsResponse.status).isEqualTo(201)
                assertThat(
                    (productsResponse.body as JSONObjectValue).findFirstChildByPath("name")?.toStringLiteral()
                ).isNotEqualTo("Xiaomi").isNotEmpty()


                val exportedProductsResponse = LegacyHttpClient(
                    endPointFromHostAndPort("localhost", dynamicConfiguredPort(9001), null)
                ).execute(
                    HttpRequest(
                        method = "POST",
                        path = "/products",
                        body = parsedJSONObject("""{"name": "Xiaomi", "category": "Mobile"}""")
                    )
                )

                assertThat(exportedProductsResponse.status).isEqualTo(201)
                assertThat(
                    (exportedProductsResponse.body as JSONObjectValue).findFirstChildByPath("id")?.toStringLiteral()
                ).isEqualTo("200")

                val ordersResponse = LegacyHttpClient(
                    endPointFromHostAndPort("localhost", dynamicConfiguredPort(9001), null)
                ).execute(
                    HttpRequest(
                        method = "POST",
                        path = "/orders",
                        body = parsedJSONObject("""
                         {
                            "productId": "10",
                            "quantity": 500,
                            "totalPrice": 800.0
                         }
                    """.trimIndent())
                    )
                )

                assertThat(ordersResponse.status).isEqualTo(201)
            }
        }

        @Test
        fun `should serve multiple specs on the same port`() {
            val specmaticConfigFile = dynamicMultiPortConfig("src/test/resources/multi_spec_stub_on_same_port/specmatic.yaml")
            val specmaticConfig = loadSpecmaticConfig(specmaticConfigFile.absolutePath)
            val contractPathData = contractStubPaths(specmaticConfigFile.absolutePath)
            val scenarioStubs = scenarioStubsFrom(specmaticConfigFile, contractPathData, specmaticConfig)

            HttpStub(
                features = scenarioStubs.features(),
                rawHttpStubs = contractInfoToHttpExpectations(scenarioStubs),
                specmaticConfigSource = SpecmaticConfigSource.fromConfigFile(specmaticConfigFile.canonicalPath),
                specToStubBaseUrlMap = contractPathData.specToBaseUrlMap()
            ).use {
                val postProductResponse = LegacyHttpClient(
                    endPointFromHostAndPort("127.0.0.1", dynamicConfiguredPort(9000), null)
                ).execute(
                    HttpRequest(
                        method = "POST",
                        path = "/products",
                        body = parsedJSONObject("""{"name": "Xiaomi", "category": "Mobile"}""")
                    )
                )

                assertThat(postProductResponse.status).isEqualTo(201)
                assertThat(
                    (postProductResponse.body as JSONObjectValue).findFirstChildByPath("id")?.toStringLiteral()
                ).isEqualTo("100")


                val postOrderResponse = LegacyHttpClient(
                    endPointFromHostAndPort("127.0.0.1", dynamicConfiguredPort(9000), null)
                ).execute(
                    HttpRequest(
                        method = "POST",
                        path = "/orders",
                        body = parsedJSONObject("""
                         {
                            "productId": "10",
                            "quantity": 500,
                            "totalPrice": 800.0
                         }
                    """.trimIndent())
                    )
                )

                assertThat(postOrderResponse.status).isEqualTo(201)
                assertThat(
                    (postOrderResponse.body as JSONObjectValue).findFirstChildByPath("id")?.toStringLiteral()
                ).isEqualTo("222")
            }
        }

        @Test
        fun `should serve requests from multiple ports as configured in specmatic config where stubs are loaded from explicit examples directory`() {
            val specmaticConfigFile = dynamicMultiPortConfig("src/test/resources/multi_port_stub_with_explicit_examples_dir/specmatic.yaml").canonicalPath

            createStub(timeoutMillis = STUB_SHUTDOWN_TIMEOUT, givenConfigFileName = specmaticConfigFile, dataDirPaths = listOf("src/test/resources/multi_port_stub_with_explicit_examples_dir/examples/stub"), port = multiPortTestPort()).use { _ ->
                val request = HttpRequest(
                    method = "POST",
                    path = "/products",
                    body = parsedJSONObject("""{"name": "Xiaomi", "category": "Mobile"}""")
                )
                val importedProductResponse = LegacyHttpClient(
                    endPointFromHostAndPort("localhost", dynamicConfiguredPort(9001), null)
                ).execute(request)
                assertThat(
                    (importedProductResponse.body as JSONObjectValue).findFirstChildByPath("id")?.toStringLiteral()
                ).isEqualTo("100")


                val exportedProductResponse = LegacyHttpClient(
                    endPointFromHostAndPort("localhost", dynamicConfiguredPort(9002), null)
                ).execute(request)
                assertThat(
                    (exportedProductResponse.body as JSONObjectValue).findFirstChildByPath("id")?.toStringLiteral()
                ).isEqualTo("200")


                val anotherExportedProductResponse = LegacyHttpClient(
                    endPointFromHostAndPort("localhost", dynamicConfiguredPort(9003), null)
                ).execute(request)
                assertThat(
                    (anotherExportedProductResponse.body as JSONObjectValue).findFirstChildByPath("id")
                        ?.toStringLiteral()
                ).isEqualTo("300")
            }
        }

        @Test
        fun `should be able to serve requests matching partial examples`() {
            val specmaticConfigFile = dynamicMultiPortConfig("src/test/resources/multi_port_stub_with_partials/specmatic.yaml").canonicalPath

            createStub(timeoutMillis = STUB_SHUTDOWN_TIMEOUT, givenConfigFileName = specmaticConfigFile, port = multiPortTestPort()).use { _ ->
                val request = HttpRequest(
                    method = "POST",
                    path = "/products",
                    body = parsedJSONObject("""{"name": "Xiaomi", "category": "Mobile"}""")
                )

                val exportedProductResponse = LegacyHttpClient(endPointFromHostAndPort("localhost", dynamicConfiguredPort(9002), null)).execute(request)
                assertThat(exportedProductResponse.body).isEqualTo(
                    parsedJSONObject("""{"id": "999", "name": "Nokia", "category": "Mobile"}""")
                )


                val importedProductResponse = LegacyHttpClient(endPointFromHostAndPort("localhost", dynamicConfiguredPort(9001), null)).execute(request)
                assertThat(importedProductResponse.body).isEqualTo(
                    parsedJSONObject("""{"id": "999", "name": "Nokia", "category": "Mobile", "senderName": "Payne"}""")
                )
            }
        }

        @Test
        fun `stub bound to loop-back or wildcard interface should be able to serve requests sent to any loop-back address`() {
            val specmaticConfigFile = dynamicMultiPortConfig("src/test/resources/multi_port_stub/specmatic.yaml").canonicalPath

            val loopBackAndWildcardHostnames = setOf("127.0.0.1","localhost", "0.0.0.0")
            val portToExpectedId = mapOf(dynamicConfiguredPort(9001) to "100", dynamicConfiguredPort(9002) to "200", dynamicConfiguredPort(9003) to "300")
            val hostPortIdCombos = portToExpectedId.flatMap { (port, expectedId) ->
                loopBackAndWildcardHostnames.map { host -> Triple(host, port, expectedId) }
            }

            createStub(timeoutMillis = STUB_SHUTDOWN_TIMEOUT, givenConfigFileName = specmaticConfigFile, port = multiPortTestPort()).use {
                assertThat(hostPortIdCombos).allSatisfy { (host, port, expectedId) ->
                    val request = HttpRequest(
                        method = "POST", path = "/products",
                        body = parsedJSONObject("""{"name": "Xiaomi", "category": "Mobile"}""")
                    )
                    val client = LegacyHttpClient(endPointFromHostAndPort(host, port, null))
                    val response = client.execute(request)
                    val actualId = (response.body as JSONObjectValue).findFirstChildByPath("id")?.toStringLiteral()

                    assertThat(actualId).isEqualTo(expectedId)
                }
            }
        }

        @Test
        fun `stub should warn when a single spec is mounted on multiple baseUrls`() {
            val specmaticConfigFile = dynamicMultiPortConfig("src/test/resources/multi_port_stub_with_duplicated_spec/specmatic.yaml")
            val specmaticConfig = loadSpecmaticConfig(specmaticConfigFile.absolutePath)
            val contractPathData = contractStubPaths(specmaticConfigFile.absolutePath)
            val scenarioStubs = scenarioStubsFrom(specmaticConfigFile, contractPathData, specmaticConfig)

            val consoleOutput = captureStandardOutput {
                HttpStub(
                    features = scenarioStubs.features(),
                    rawHttpStubs = contractInfoToHttpExpectations(scenarioStubs),
                    specmaticConfigSource = SpecmaticConfigSource.fromConfigFile(specmaticConfigFile.canonicalPath),
                    specToStubBaseUrlMap = contractPathData.specToBaseUrlMap()
                ).close()
            }

            assertThat(consoleOutput.first).containsIgnoringWhitespaces("""
            WARNING: The following specification are associated with multiple base URLs:
            - product_with_category.yaml
              - http://localhost:${dynamicConfiguredPort(9001)}
              - http://0.0.0.0:${dynamicConfiguredPort(9002)}
              - http://127.0.0.1:${dynamicConfiguredPort(9000)}
            Note: The logs below indicate the selected base URL for each specification
            """.trimIndent())
        }

        @Test
        fun `should exit with code non-zero exit code when invalid baseUrl is provided`() {
            val specmaticConfigFile = File("src/test/resources/multi_port_stub_with_invalid_url/specmatic.yaml")
            val specmaticConfig = loadSpecmaticConfig(specmaticConfigFile.absolutePath)
            val contractPathData = contractStubPaths(specmaticConfigFile.absolutePath)
            val scenarioStubs = scenarioStubsFrom(specmaticConfigFile, contractPathData, specmaticConfig)

            SystemExit.throwOnExit {  }

            val exception = assertThrows<SystemExitException> {
                SystemExit.throwOnExit {
                    HttpStub(
                        features = scenarioStubs.features(),
                        rawHttpStubs = contractInfoToHttpExpectations(scenarioStubs),
                        specmaticConfigSource = SpecmaticConfigSource.fromConfigFile(specmaticConfigFile.canonicalPath),
                        specToStubBaseUrlMap = contractPathData.specToBaseUrlMap()
                    ).close()
                }
            }

            assertThat(exception.code).isEqualTo(1)
            assertThat(exception.message).isEqualToNormalizingWhitespace("""
            >> Invalid baseURL "localhost:9001/api" for ${File(".").resolve("hello.yaml").path}
            Please specify a valid scheme / protocol (http or https)
            """.trimIndent())
        }

        @Nested
        inner class FeaturesAssociatedToTests {

            private fun String.canonicalPath(): String {
                return File(this).canonicalPath
            }

            @Test
            fun `should return feature associated with given baseUrl`() {
                val specToStubBaseUrlMap = mapOf(
                    "spec1.yaml" to 8080,
                    "spec2.yaml" to 9090
                ).toBaseUrlMap()
                val features = listOf<Feature>(
                    mockk {
                        every { path } returns "spec1.yaml"
                        every { specification } returns "spec1.yaml"
                        every { loadInlineExamplesAsStub() } returns emptyList()
                        every { scenarios } returns emptyList()
                        every { protocol } returns SpecmaticProtocol.HTTP
                    },
                    mockk {
                        every { path } returns "spec2.yaml"
                        every { specification } returns "spec2.yaml"
                        every { loadInlineExamplesAsStub() } returns emptyList()
                        every { scenarios } returns emptyList()
                        every { protocol } returns SpecmaticProtocol.HTTP
                    }
                )
                HttpStub(features = features, port = multiPortTestPort()).use { stub ->
                    val result = stub.featuresAssociatedTo(
                        "http://localhost:8080",
                        features,
                        specToStubBaseUrlMap,
                        urlPath = ""
                    )

                    assertEquals(features.take(1), result)
                }
            }

            @Test
            fun `should return feature associated with given baseUrl with a path`() {
                val specToStubBaseUrlMap = mapOf(
                    "spec1.yaml" to "http://localhost:8080/base",
                    "spec2.yaml" to "http://localhost:9090/random/base"
                )
                val features = listOf<Feature>(
                    mockk {
                        every { path } returns "spec1.yaml"
                        every { specification } returns "spec1.yaml"
                        every { loadInlineExamplesAsStub() } returns emptyList()
                        every { scenarios } returns emptyList()
                        every { protocol } returns SpecmaticProtocol.HTTP
                    },
                    mockk {
                        every { path } returns "spec2.yaml"
                        every { specification } returns "spec2.yaml"
                        every { loadInlineExamplesAsStub() } returns emptyList()
                        every { scenarios } returns emptyList()
                        every { protocol } returns SpecmaticProtocol.HTTP
                    }
                )
                HttpStub(features = features, port = multiPortTestPort()).use { stub ->
                    val result = stub.featuresAssociatedTo(
                        "http://localhost:${9090}",
                        features,
                        specToStubBaseUrlMap,
                        urlPath = "/random/base"
                    )

                    assertEquals(features.takeLast(1), result)
                }
            }

            @Test
            fun `should return empty list when no features match the given baseUrl`() {
                val specToStubBaseUrlMap = mapOf(
                    "spec1.yaml".canonicalPath() to 8080,
                    "spec2.yaml".canonicalPath() to 9090
                ).toBaseUrlMap()
                val features = listOf<Feature>(
                    mockk {
                        every { path } returns "spec3.yaml"
                        every { specification } returns "spec3.yaml"
                        every { loadInlineExamplesAsStub() } returns emptyList()
                        every { scenarios } returns emptyList()
                        every { protocol } returns SpecmaticProtocol.HTTP
                    },
                    mockk {
                        every { path } returns "spec4.yaml"
                        every { specification } returns "spec4.yaml"
                        every { loadInlineExamplesAsStub() } returns emptyList()
                        every { scenarios } returns emptyList()
                        every { protocol } returns SpecmaticProtocol.HTTP
                    }
                )
                HttpStub(features = emptyList(), port = 0, specToStubBaseUrlMap = specToStubBaseUrlMap).use { stub ->
                    val result = stub.featuresAssociatedTo(
                        "http://localhost:${7070}",
                        features,
                        specToStubBaseUrlMap,
                        urlPath = ""
                    )

                    assertEquals(emptyList<Feature>(), result)
                }
            }

            @Test
            fun `should return empty list when specToStubBaseUrlMap is empty`() {
                val specToStubBaseUrlMap = emptyMap<String, String>()
                val features = listOf<Feature>(
                    mockk {
                        every { path } returns "spec3.yaml"
                        every { specification } returns "spec3.yaml"
                        every { loadInlineExamplesAsStub() } returns emptyList()
                        every { scenarios } returns emptyList()
                        every { protocol } returns SpecmaticProtocol.HTTP
                    },
                    mockk {
                        every { path } returns "spec4.yaml"
                        every { specification } returns "spec4.yaml"
                        every { loadInlineExamplesAsStub() } returns emptyList()
                        every { scenarios } returns emptyList()
                        every { protocol } returns SpecmaticProtocol.HTTP
                    }
                )

                HttpStub(features = features, port = multiPortTestPort()).use { stub ->
                    val result = stub.featuresAssociatedTo(
                        "http://localhost:8080",
                        features,
                        specToStubBaseUrlMap,
                        urlPath = ""
                    )

                    assertEquals(emptyList<Feature>(), result)
                }
            }

            @Test
            fun `should return empty list when features list is empty`() {
                val specToStubBaseUrlMap = mapOf("spec1.yaml" to 8080).toBaseUrlMap()
                val features = emptyList<Feature>()

                HttpStub(features = features, port = multiPortTestPort()).use { stub ->
                    val result = stub.featuresAssociatedTo(
                        "http://localhost:8080",
                        features,
                        specToStubBaseUrlMap,
                        urlPath = ""
                    )

                    assertEquals(emptyList<Feature>(), result)
                }
            }

            @Test
            fun `should return multiple features associated with the same baseUrl`() {
                val specToStubBaseUrlMap = mapOf(
                    "spec1.yaml" to 8080,
                    "spec2.yaml" to 8080
                ).toBaseUrlMap()
                val feature1 = mockk<Feature> {
                    every { path } returns "spec1.yaml"
                    every { specification } returns "spec1.yaml"
                    every { loadInlineExamplesAsStub() } returns emptyList()
                    every { scenarios } returns emptyList()
                    every { protocol } returns SpecmaticProtocol.HTTP
                }
                val feature2 = mockk<Feature> {
                    every { path } returns "spec2.yaml"
                    every { specification } returns "spec2.yaml"
                    every { loadInlineExamplesAsStub() } returns emptyList()
                    every { scenarios } returns emptyList()
                    every { protocol } returns SpecmaticProtocol.HTTP
                }
                val features = listOf(feature1,feature2)

                HttpStub(features = features, port = 0, specToStubBaseUrlMap = specToStubBaseUrlMap).use { stub ->
                    val result = stub.featuresAssociatedTo(
                        "http://localhost:8080",
                        features,
                        specToStubBaseUrlMap,
                        urlPath = ""
                    )

                    assertThat(result).isEqualTo(listOf(feature1, feature2))
                }
            }

            @Test
            fun `should return multiple features associated with the same baseUrl with a path`() {
                val specToStubBaseUrlMap = mapOf(
                    "spec1.yaml" to "http://localhost:8080/base",
                    "spec2.yaml" to "http://localhost:8080/base"
                )
                val feature1 = mockk<Feature> {
                    every { path } returns "spec1.yaml"
                    every { specification } returns "spec1.yaml"
                    every { loadInlineExamplesAsStub() } returns emptyList()
                    every { scenarios } returns emptyList()
                    every { protocol } returns SpecmaticProtocol.HTTP
                }
                val feature2 = mockk<Feature> {
                    every { path } returns "spec2.yaml"
                    every { specification } returns "spec2.yaml"
                    every { loadInlineExamplesAsStub() } returns emptyList()
                    every { scenarios } returns emptyList()
                    every { protocol } returns SpecmaticProtocol.HTTP
                }
                val features = listOf(feature1,feature2)

                HttpStub(features = features, port = multiPortTestPort()).use { stub ->
                    val result = stub.featuresAssociatedTo(
                        "http://localhost:8080",
                        features,
                        specToStubBaseUrlMap,
                        urlPath = "/base"
                    )

                    assertThat(result).isEqualTo(listOf(feature1, feature2))
                }
            }

            @Test
            fun `should return features from the most specific matching baseUrl`() {
                val port = ServerSocket(0).use { it.localPort }
                val specToStubBaseUrlMap = linkedMapOf(
                    "root.yaml" to "http://localhost:$port",
                    "nested-first.yaml" to "http://localhost:$port/api",
                    "nested-second.yaml" to "http://localhost:$port/api"
                )
                val rootFeature = mockk<Feature> {
                    every { path } returns "root.yaml"
                    every { specification } returns "root.yaml"
                    every { loadInlineExamplesAsStub() } returns emptyList()
                    every { scenarios } returns emptyList()
                    every { protocol } returns SpecmaticProtocol.HTTP
                }
                val nestedFirstFeature = mockk<Feature> {
                    every { path } returns "nested-first.yaml"
                    every { specification } returns "nested-first.yaml"
                    every { loadInlineExamplesAsStub() } returns emptyList()
                    every { scenarios } returns emptyList()
                    every { protocol } returns SpecmaticProtocol.HTTP
                }
                val nestedSecondFeature = mockk<Feature> {
                    every { path } returns "nested-second.yaml"
                    every { specification } returns "nested-second.yaml"
                    every { loadInlineExamplesAsStub() } returns emptyList()
                    every { scenarios } returns emptyList()
                    every { protocol } returns SpecmaticProtocol.HTTP
                }
                val features = listOf(rootFeature, nestedFirstFeature, nestedSecondFeature)

                HttpStub(
                    features = features,
                    port = port,
                    specToStubBaseUrlMap = specToStubBaseUrlMap,
                ).use { stub ->
                    val result = stub.featuresForRequest(
                        baseUrl = "http://localhost:$port",
                        urlPath = "/api/widgets",
                    )

                    assertThat(result).isEqualTo(listOf(nestedFirstFeature, nestedSecondFeature))
                }
            }

            @Test
            fun `should de-duplicate features with same path for a given baseUrl`() {
                val specToStubBaseUrlMap = mapOf("spec1.yaml" to 8080).toBaseUrlMap()
                val feature1 = mockk<Feature> {
                    every { path } returns "spec1.yaml"
                    every { specification } returns "spec1.yaml"
                    every { loadInlineExamplesAsStub() } returns emptyList()
                    every { scenarios } returns emptyList()
                    every { protocol } returns SpecmaticProtocol.HTTP
                }
                val duplicatePathFeature = mockk<Feature> {
                    every { path } returns "spec1.yaml"
                    every { specification } returns "spec1.yaml"
                    every { loadInlineExamplesAsStub() } returns emptyList()
                    every { scenarios } returns emptyList()
                    every { protocol } returns SpecmaticProtocol.HTTP
                }
                val features = listOf(feature1, duplicatePathFeature)

                HttpStub(features = features, port = multiPortTestPort()).use { stub ->
                    val result = stub.featuresAssociatedTo(
                        "http://localhost:8080",
                        features,
                        specToStubBaseUrlMap,
                        urlPath = ""
                    )

                    assertThat(result).isEqualTo(listOf(feature1))
                }
            }
        }

        @Test
        fun `should map dynamic expectations to the spec on the correct port`() {
            val defaultPort = testPort()
            val configuredPort = testPort(1)

            stubTest(
                configYaml = """
                    version: 2
                    contracts:
                    - consumes:
                      - src/test/resources/multi_base_url_dynamic_stubs/specs/product.yaml
                      - specs:
                        - src/test/resources/multi_base_url_dynamic_stubs/specs/product-2.yaml
                        baseUrl: http://localhost:$configuredPort
                """.trimIndent(),
                port = defaultPort,
                dataDirPaths = emptyList<String>()
            ) {
                val configuredPortClient = LegacyHttpClient("http://localhost:$configuredPort")
                val defaultPortClient = LegacyHttpClient("http://localhost:$defaultPort")

                val dynamicExpectationRequest = HttpRequest(
                    method = "POST",
                    path = "/_specmatic/expectations",
                    body = parsedJSONObject("""
                            {
                                "http-request": {
                                    "method": "POST",
                                    "path": "/products",
                                    "headers": {
                                        "Content-Type": "application/json"
                                    },
                                    "body": {
                                        "name": "iPhone",
                                        "price": 19.99,
                                        "category": "Electronics"
                                    }
                                },
                                "http-response": {
                                    "status": 201,
                                    "headers": {
                                        "Content-Type": "application/json"
                                    },
                                    "body": {
                                        "id": "abc123",
                                        "name": "iPhone",
                                        "price": 19.99,
                                        "category": "Electronics"
                                    }
                                }
                            }
                        """.trimIndent())
                )

                val expectationStatusResponse = configuredPortClient.execute(dynamicExpectationRequest)
                assertThat(expectationStatusResponse.status).isEqualTo(200)

                val request = HttpRequest(
                    method = "POST",
                    path = "/products",
                    body = parsedJSONObject("""{"name": "iPhone", "price": 19.99, "category": "Electronics"}""")
                )

                val response = defaultPortClient.execute(request)
                val responseBody = response.body as JSONObjectValue

                assertThat(responseBody.findFirstChildByPath("id")?.toStringLiteral()).isEqualTo("123")
            }
        }

        private fun Map<String, Int>.toBaseUrlMap(): Map<String, String> {
            return this.mapValues { "http://localhost:${it.value}" }
        }
    }

    @Nested
    inner class ConfigStubTest {
        private val simpleProductIdSpec = File("src/test/resources/openapi/simple_products_spec.yaml")

        @Test
        fun `should server requests from specified baseUrl in specmatic config`() {
            val baseUrl = "http://localhost:${testPort(1)}/api/v2"
            stubTest(
                configYaml = """
                version: 2
                contracts:
                - consumes:
                  - baseUrl: $baseUrl
                    specs:
                    - ${simpleProductIdSpec.path}
                """.trimIndent()
            ) {
                val client = LegacyHttpClient(baseUrl)
                assertGetProductResponse(client)
            }
        }

        @Test
        fun `should server requests from specified host filling in missing scheme and port with defaults in specmatic config`() {
            val port = testPort(1)
            stubTest(
                port = port,
                configYaml = """
                version: 2
                stub:
                  baseUrl: http://localhost:$port
                contracts:
                - consumes:
                  - host: 0.0.0.0
                    specs:
                    - ${simpleProductIdSpec.path}
                """.trimIndent()
            ) {
                val client = LegacyHttpClient("http://0.0.0.0:$port")
                assertGetProductResponse(client)
            }
        }

        @Test
        fun `should server requests from specified port filling in missing scheme and host with defaults in specmatic config`() {
            stubTest(
                configYaml = """
                version: 2
                contracts:
                - consumes:
                  - port: 20000
                    specs:
                    - ${simpleProductIdSpec.path}
                """.trimIndent()
            ) {
                val client = LegacyHttpClient("http://0.0.0.0:20000")
                assertGetProductResponse(client)
            }
        }

        @Test
        fun `should server requests from specified basePath filling in missing scheme, host and port with defaults in specmatic config`() {
            val port = testPort(2)
            stubTest(
                port = port,
                configYaml = """
                version: 2
                stub:
                  baseUrl: http://localhost:$port
                contracts:
                - consumes:
                  - basePath: /api/v2
                    specs:
                    - ${simpleProductIdSpec.path}
                """.trimIndent()
            ) {
                val client = LegacyHttpClient("http://0.0.0.0:$port/api/v2")
                assertGetProductResponse(client)
            }
        }

        @Test
        fun `should server requests from combination of host, port and basePath`() {
            stubTest(
                configYaml = """
                version: 2
                contracts:
                - consumes:
                  - host: 0.0.0.0
                    port: 20000
                    basePath: /api/v2
                    specs:
                    - ${simpleProductIdSpec.path}
                """.trimIndent()
            ) {
                val client = LegacyHttpClient("http://0.0.0.0:20000/api/v2")
                assertGetProductResponse(client)
            }
        }

        private fun assertGetProductResponse(client: LegacyHttpClient) {
            val request = HttpRequest(method = "GET", path = "/products/123")
            val response = client.execute(request)

            assertThat(response.status).isEqualTo(200)
            assertThat(response.body).isInstanceOf(StringValue::class.java)
        }
    }

    @Nested
    inner class OverrideInlineExampleTest {
        @Test
        fun `should override inline example with an explicit external example with the same name`() {
            val defaultSpecmaticConfig = Configuration.configFilePath

            try {
                Configuration.configFilePath = "src/test/resources/overriding_external_example_specmatic.yaml"

                createStub(
                    host = "localhost",
                    port = testPort(),
                    timeoutMillis = 1000,
                    strict = false,
                    givenConfigFileName = "src/test/resources/overriding_external_example_specmatic.yaml",
                    dataDirPaths = listOf("src/test/resources/openapi/has_overriding_external_examples_examples")
                ).use { stub ->
                    // externalised stub data loads as expected
                    stub.client.execute(
                        HttpRequest("GET", "/person/overriding_external_id")
                    ).also {
                        val responseBody = (it.body as JSONObjectValue).jsonObject
                        assertThat(responseBody["id"]).isEqualTo(NumberValue(789))
                        assertThat(responseBody["name"]).isEqualTo(StringValue("John External Doe"))
                    }

                    // inline stub data does not load as expected
                    stub.client.execute(
                        HttpRequest("GET", "/person/overridden_inline_id")
                    ).also {
                        val responseBody = (it.body as JSONObjectValue).jsonObject
                        assertThat(responseBody["id"]).isNotEqualTo(NumberValue(1000))
                        assertThat(responseBody["name"]).isNotEqualTo(StringValue("Unknown"))
                    }
                }
            } finally {
                Configuration.configFilePath = defaultSpecmaticConfig
            }
        }

        @Test
        fun `should override inline example with an implicit external example with the same name`() {
            val defaultSpecmaticConfig = Configuration.configFilePath

            try {
                Configuration.configFilePath = "src/test/resources/overriding_external_example_specmatic.yaml"

                createStub(
                    host = "localhost",
                    port = testPort(),
                    timeoutMillis = 1000,
                    strict = false,
                    givenConfigFileName = "src/test/resources/overriding_external_example_specmatic.yaml"
                ).use { stub ->
                    // externalised stub data loads as expected
                    stub.client.execute(
                        HttpRequest("GET", "/person/overriding_external_id")
                    ).also {
                        val responseBody = (it.body as JSONObjectValue).jsonObject
                        assertThat(responseBody["id"]).isEqualTo(NumberValue(789))
                        assertThat(responseBody["name"]).isEqualTo(StringValue("John External Doe"))
                    }

                    // inline stub data does not load as expected
                    stub.client.execute(
                        HttpRequest("GET", "/person/overridden_inline_id")
                    ).also {
                        val responseBody = (it.body as JSONObjectValue).jsonObject
                        assertThat(responseBody["id"]).isNotEqualTo(NumberValue(1000))
                        assertThat(responseBody["name"]).isNotEqualTo(StringValue("Unknown"))
                    }
                }
            } finally {
                Configuration.configFilePath = defaultSpecmaticConfig
            }
        }
    }

    @Nested
    inner class TestResultRecordTimingTest {
        @Test
        fun `should capture request and response times in scenario result record`() {
            val feature = OpenApiSpecification.fromYAML(
                yamlContent = """
                openapi: 3.0.3
                info:
                  title: Timing API
                  version: 1.0.0
                paths:
                  /hello:
                    get:
                      responses:
                        "200":
                          description: OK
                """.trimIndent(),
                openApiFilePath = "timing.yaml"
            ).toFeature()

            HttpStub(feature, port = ServerSocket(0).use { it.localPort }).use { stub ->
                val response = stub.client.execute(HttpRequest(method = "GET", path = "/hello"))
                assertThat(response.status).isEqualTo(200)

                val testResultRecord = stub.ctrfTestResultRecords().single()
                val requestTime = requireNotNull(testResultRecord.requestTime)
                val responseTime = requireNotNull(testResultRecord.responseTime)
                assertThat(requestTime).isBeforeOrEqualTo(responseTime)
            }
        }
    }

    @Test
    fun `should capture scenario result from failure even when request does not match any scenario identifier`() {
        val tempDir = Files.createTempDirectory("specmatic-openapi-scenario-result").toFile()
        val openApiSpec = tempDir.resolve("api.yaml")
        openApiSpec.writeText("""
        openapi: 3.0.0
        info:
          title: Scenario Result API
          version: 1.0.0
        paths:
          /hello:
            post:
              requestBody:
                required: true
                content:
                  application/json:
                    schema:
                      type: object
                      required:
                        - name
                      properties:
                        name:
                          type: string
              responses:
                "200":
                  description: OK
        """.trimIndent())

        try {
            val feature = parseContractFileToFeature(openApiSpec)
            HttpStub(feature, port = testPort()).use { stub ->
                val response = stub.client.execute(
                    HttpRequest(
                        method = "POST",
                        path = "/hello",
                        headers = mapOf("Content-Type" to "application/json"),
                        body = StringValue("hello")
                    )
                )

                assertThat(response.status).isEqualTo(400)
                val testResultRecord = stub.ctrfTestResultRecords().single()
                assertThat(testResultRecord.scenarioResult).isNotNull
                assertThat(testResultRecord.scenarioResult?.scenario).isNotNull
                val scenario = testResultRecord.scenarioResult?.scenario as Scenario
                assertThat(scenario.method).isEqualTo("POST")
                assertThat(scenario.path).isEqualTo("/hello")
                assertThat(testResultRecord.requestTime).isNotNull()
                assertThat(testResultRecord.responseTime).isNotNull()
            }
        } finally {
            tempDir.deleteRecursively()
        }
    }

    private fun String.replaceFileSeparator(): String {
        return this.replace("/", File.separator)
    }

    private fun createSpecmaticConfigFileWith(stubSpecPaths: List<String>, configFilePath: String): File {
        val consumesEntries = stubSpecPaths.joinToString("\n") { "              - $it" }
        val content = """
            version: 2
            contracts:
              - filesystem:
                  directory: "."
                consumes:
                    $consumesEntries
        """.trimIndent()

        val file = File(configFilePath)
        file.createNewFile()
        file.writeText(content)
        return file
    }

    private fun stubTest(
        specPaths: List<String>,
        port: Int,
        dataDirPaths: List<String>,
        runTest: (ContractStub) -> Unit
    ) {
        val configFilePath = "src/test/resources/specmatic.yaml"
        try {
            createSpecmaticConfigFileWith(
                stubSpecPaths = specPaths,
                configFilePath = configFilePath
            )
            createStub(
                host = "localhost",
                port = port,
                timeoutMillis = 0,
                givenConfigFileName = configFilePath,
                dataDirPaths = dataDirPaths
            ).use { stub ->
                runTest(stub)
            }
        } finally {
            File(configFilePath).delete()
        }
    }


    private fun stubTest(
        configYaml: String,
        port: Int = testPort(),
        dataDirPaths: List<String> = emptyList(),
        runTest: (ContractStub) -> Unit,
    ) {
        val configFilePath = "src/test/resources/specmatic.yaml"
        try {
            val file = File(configFilePath)
            file.createNewFile()
            file.writeText(configYaml)

            createStub(
                host = "localhost",
                port = port,
                timeoutMillis = 0,
                givenConfigFileName = configFilePath,
                dataDirPaths = dataDirPaths
            ).use { stub ->
                runTest(stub)
            }
        } finally {
            File(configFilePath).delete()
        }
    }

    @Test
    fun `closing stub closes an active SSE connection`() {
        val port = testPort()
        val feature = parseGherkinStringToFeature("""
        Feature: SSE lifecycle
          Scenario: a response can be served
            When GET /
            Then status 200
        """.trimIndent())

        val stub = HttpStub(listOf(feature), host = "127.0.0.1", port = port, log = {})
        val socket = Socket("127.0.0.1", port).apply { soTimeout = 3000 }

        try {
            socket.getOutputStream().apply {
                write("GET /features/default HTTP/1.1\r\nHost: 127.0.0.1:$port\r\nConnection: keep-alive\r\n\r\n".toByteArray())
                flush()
            }

            val reader = BufferedReader(InputStreamReader(socket.getInputStream(), Charsets.ISO_8859_1))
            val headers = buildString {
                while (!endsWith("\r\n\r\n")) {
                    val next = reader.read()
                    check(next >= 0) { "SSE response ended before its headers" }
                    append(next.toChar())
                }
            }

            assertThat(headers).contains("200").containsIgnoringCase("content-type: text/event-stream")
            assertThat(reader.read()).isGreaterThanOrEqualTo(0)
            stub.close()

            try {
                while (reader.read() >= 0) { /* drain until the server closes the stream */ }
            } catch (_: SocketException) {
            }
        } finally {
            runCatching { stub.close() }
            socket.close()
        }
    }

    @Test
    fun `SSE subscribers receive ordered events and one disconnect does not stop the other`() {
        val port = testPort()
        val feature = parseGherkinStringToFeature("""
        Feature: SSE subscribers
          Scenario: a response can be served
            When GET /
            Then status 200
        """.trimIndent())

        HttpStub(listOf(feature), host = "127.0.0.1", port = port, log = {}).use {
            val first = openSseSubscriber(port)
            val second = openSseSubscriber(port)
            try {
                assertThat(publishSseEvent(port, "first")).isEqualTo(200)
                assertThat(readSseEvent(first.second, "first")).contains("event: probe", "data: first")
                assertThat(readSseEvent(second.second, "first")).contains("event: probe", "data: first")

                assertThat(publishSseEvent(port, "second")).isEqualTo(200)
                assertThat(readSseEvent(first.second, "second")).contains("event: probe", "data: second")
                assertThat(readSseEvent(second.second, "second")).contains("event: probe", "data: second")

                first.first.disconnect()
                assertThat(publishSseEvent(port, "third")).isEqualTo(200)
                assertThat(readSseEvent(second.second, "third")).contains("event: probe", "data: third")
                assertThat(publishSseEvent(port, "fourth")).isEqualTo(200)
                assertThat(readSseEvent(second.second, "fourth")).contains("event: probe", "data: fourth")
            } finally {
                first.first.disconnect()
                second.first.disconnect()
            }
        }
    }

    private fun openSseSubscriber(port: Int): Pair<HttpURLConnection, BufferedReader> {
        val connection = URL("http://127.0.0.1:$port/features/default").openConnection() as HttpURLConnection
        connection.readTimeout = 3000
        connection.connectTimeout = 3000
        connection.setRequestProperty("Accept", "text/event-stream")
        check(connection.responseCode == 200) { "Expected an SSE response" }
        return connection to BufferedReader(InputStreamReader(connection.inputStream, Charsets.UTF_8))
    }

    private fun publishSseEvent(port: Int, id: String): Int {
        val connection = URL("http://127.0.0.1:$port/_specmatic/sse-expectations").openConnection() as HttpURLConnection
        connection.doOutput = true
        connection.readTimeout = 3000
        connection.connectTimeout = 3000
        connection.requestMethod = "POST"
        connection.setRequestProperty("Content-Type", "application/json")
        val body = "{\"id\":\"$id\",\"event\":\"probe\",\"data\":\"$id\"}".toByteArray()
        connection.setFixedLengthStreamingMode(body.size)
        return try {
            connection.outputStream.use { it.write(body) }
            connection.responseCode
        } finally {
            connection.disconnect()
        }
    }

    private fun readSseEvent(reader: BufferedReader, eventId: String): String {
        repeat(10) {
            var hasEventLines = false
            val event = StringBuilder()

            while (true) {
                val line = reader.readLine() ?: error("SSE stream ended before event $eventId")
                if (line.isEmpty()) {
                    if (hasEventLines) break
                } else {
                    hasEventLines = true
                    event.append(line).append('\n')
                }
            }

            if (event.contains("id: $eventId")) return event.toString()
        }

        error("Did not receive SSE event $eventId")
    }
}
