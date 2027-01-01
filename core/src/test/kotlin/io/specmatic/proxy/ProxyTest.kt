package io.specmatic.proxy

import io.ktor.http.*
import io.specmatic.Waiter
import io.specmatic.testPort
import io.specmatic.conversions.OpenApiSpecification
import io.specmatic.core.HttpResponse
import io.specmatic.core.HttpRequest
import io.specmatic.core.HTTP_REQUEST_TRANSPORT_HEADERS
import io.specmatic.core.YAML
import io.specmatic.core.parseGherkinStringToFeature
import io.specmatic.core.pattern.parsedJSON
import io.specmatic.core.pattern.parsedJSONObject
import io.specmatic.core.value.JSONObjectValue
import io.specmatic.core.value.StringValue
import io.specmatic.stub.HttpStub
import io.ktor.util.*
import io.specmatic.core.pattern.QueryParameterScalarPattern
import io.specmatic.core.pattern.StringPattern
import io.specmatic.mock.DELAY_IN_MILLISECONDS
import io.specmatic.stub.SPECMATIC_RESPONSE_CODE_HEADER
import io.specmatic.test.HttpClient
import org.assertj.core.api.Assertions.*
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.fail
import org.springframework.http.client.SimpleClientHttpRequestFactory
import org.springframework.web.client.RestClient
import java.io.File
import java.net.InetSocketAddress
import java.nio.file.Files

internal class ProxyTest {
    private val simpleFeature =
        parseGherkinStringToFeature(
            """
            Feature: Math
              Scenario: Square
                When POST /
                And request-body (number)
                Then status 200
                And response-body 100
            
              Scenario: Square
                When POST /multiply
                And request-body (number)
                Then status 200
                And response-body 100
                
              Scenario: Random
                When GET /
                Then status 200
                And response-body (number)
            """.trimIndent(),
        )

    private var fakeFileWriter: FakeFileWriter = FakeFileWriter()
    private val generatedContracts = File("./build/generatedContracts")

    @BeforeEach
    fun setup() {
        if (generatedContracts.exists()) {
            generatedContracts.deleteRecursively()
        }
        generatedContracts.mkdirs()
    }

    @Test
    fun `basic test of the proxy`() {
        HttpStub(simpleFeature, port = testPort()).use {
            Proxy(host = "localhost", port = testPort(1), "http://localhost:${testPort()}", fakeFileWriter).use {
                val restProxy = java.net.Proxy(java.net.Proxy.Type.HTTP, InetSocketAddress("localhost", testPort(1)))
                val requestFactory = SimpleClientHttpRequestFactory()
                requestFactory.setProxy(restProxy)
                val client = RestClient.builder()
                    .requestFactory(requestFactory)
                    .build()

                val response = client
                    .post()
                    .uri("http://localhost:${testPort()}/")
                    .body("10")
                    .retrieve()
                    .toEntity(String::class.java)

                assertThat(response.statusCode.value()).isEqualTo(200)
                assertThatNoException().isThrownBy { response.body!!.toInt() }
            }
        }

        assertThat(fakeFileWriter.receivedContract?.trim()).startsWith("openapi:")
        assertThatCode {
            OpenApiSpecification.fromYAML(
                fakeFileWriter.receivedContract!!,
                "",
            )
        }.doesNotThrowAnyException()
        assertThatCode { parsedJSON(fakeFileWriter.receivedStub ?: "") }.doesNotThrowAnyException()
        assertThat(fakeFileWriter.receivedPaths.toList()).containsExactlyInAnyOrder(
            "proxy_generated.yaml",
            "POST_text_plain_200_text_plain_1.json",
        )
    }

    @Test
    fun `basic test of the proxy with a request containing a path variable`() {
        HttpStub(simpleFeature, port = testPort()).use {
            Proxy(host = "localhost", port = testPort(1), "http://localhost:${testPort()}", fakeFileWriter).use {
                val restProxy = java.net.Proxy(java.net.Proxy.Type.HTTP, InetSocketAddress("localhost", testPort(1)))
                val requestFactory = SimpleClientHttpRequestFactory()
                requestFactory.setProxy(restProxy)
                val client = RestClient.builder()
                    .requestFactory(requestFactory)
                    .build()

                val response = client
                    .post()
                    .uri("http://localhost:${testPort()}/multiply")
                    .body("10")
                    .retrieve()
                    .toEntity(String::class.java)

                assertThat(response.statusCode.value()).isEqualTo(200)
                assertThatNoException().isThrownBy { response.body!!.toInt() }
            }
        }

        assertThat(fakeFileWriter.receivedContract?.trim()).startsWith("openapi:")
        assertThatCode {
            OpenApiSpecification.fromYAML(
                fakeFileWriter.receivedContract!!,
                "",
            )
        }.doesNotThrowAnyException()
        assertThatCode { parsedJSON(fakeFileWriter.receivedStub ?: "") }.doesNotThrowAnyException()
        assertThat(fakeFileWriter.receivedPaths.toList()).containsExactlyInAnyOrder(
            "proxy_generated.yaml",
            "multiply_POST_text_plain_200_text_plain_1.json",
        )
    }

    @Test
    fun `proxy should record large numeric path segments as ids`() {
        val feature =
            parseGherkinStringToFeature(
                """
                Feature: Orders
                  Scenario: Get order
                    When GET /orders/(id:string)
                    Then status 200
                """.trimIndent(),
            )

        HttpStub(feature, port = testPort()).use {
            Proxy(host = "localhost", port = testPort(1), "http://localhost:${testPort()}", fakeFileWriter).use {
                val restProxy = java.net.Proxy(java.net.Proxy.Type.HTTP, InetSocketAddress("localhost", testPort(1)))
                val requestFactory = SimpleClientHttpRequestFactory()
                requestFactory.setProxy(restProxy)
                val client = RestClient.builder()
                    .requestFactory(requestFactory)
                    .build()

                val response = client
                    .get()
                    .uri("http://localhost:${testPort()}/orders/5432154321")
                    .retrieve()
                    .toEntity(String::class.java)

                assertThat(response.statusCode.value()).isEqualTo(200)
            }
        }

        assertThat(fakeFileWriter.receivedContract?.trim()).contains("/orders/{param}")
    }

    @Test
    fun `basic test of the reverse proxy`() {
        HttpStub(simpleFeature, port = testPort()).use {
            Proxy(host = "localhost", port = testPort(1), "http://localhost:${testPort()}", fakeFileWriter).use {
                val client = RestClient.builder()
                    .requestFactory(SimpleClientHttpRequestFactory())
                    .build()

                val response = client
                    .post()
                    .uri("http://localhost:${testPort(1)}/")
                    .body("10")
                    .retrieve()
                    .toEntity(String::class.java)

                assertThat(response.statusCode.value()).isEqualTo(200)
                assertThatNoException().isThrownBy { response.body!!.toInt() }
            }
        }

        assertThat(fakeFileWriter.receivedContract?.trim()).startsWith("openapi:")
        assertThatCode {
            OpenApiSpecification.fromYAML(
                fakeFileWriter.receivedContract!!,
                "",
            )
        }.doesNotThrowAnyException()
        assertThatCode { parsedJSON(fakeFileWriter.receivedStub ?: "") }.doesNotThrowAnyException()
        assertThat(fakeFileWriter.receivedPaths).containsExactlyInAnyOrder("proxy_generated.yaml", "POST_text_plain_200_text_plain_1.json")
    }

    @Test
    fun `reverse proxy should record a space appropriately`() {
        val spec =
            OpenApiSpecification
                .fromYAML(
                    """
                    openapi: 3.0.1
                    info:
                      title: Data
                      version: "1"
                    paths:
                      /da ta:
                        get:
                          summary: Data
                          responses:
                            "200":
                              description: Data
                              content:
                                text/plain:
                                  schema:
                                    type: string
                    """.trimIndent(),
                    "",
                ).toFeature()

        HttpStub(spec, port = testPort()).use {
            Proxy(host = "localhost", port = testPort(1), "http://localhost:${testPort()}", fakeFileWriter).use {
                val client = RestClient.builder()
                    .requestFactory(SimpleClientHttpRequestFactory())
                    .build()

                client
                    .get()
                    .uri("http://localhost:${testPort(1)}/da ta")
                    .retrieve()
                    .toEntity(String::class.java)
            }
        }

        assertThat(fakeFileWriter.receivedContract?.trim()).startsWith("openapi:")
        assertThat(fakeFileWriter.receivedContract!!).contains("/da ta")
    }

    @Test
    fun `proxy should remove base url from recorded response and update content length`() {
        val feature =
            OpenApiSpecification
                .fromYAML(
                    """
                    openapi: 3.0.1
                    info:
                      title: Links
                      version: "1"
                    paths:
                      /info:
                        get:
                          responses:
                            "200":
                              description: ok
                              headers:
                                Content-Length:
                                  schema:
                                    type: string
                                Transfer-Encoding:
                                  schema:
                                    type: string
                              content:
                                text/plain:
                                  schema:
                                    type: string
                    """.trimIndent(),
                    "",
                ).toFeature()

        var recordedResponse: HttpResponse? = null
        val requestObserver =
            RequestObserver { _, response ->
                recordedResponse = response
            }

        HttpStub(feature, port = testPort()).use { stub ->
            val bodyWithBaseURL = "Visit ${stub.endPoint}/info"
            val expectation =
                """
                {
                  "http-request": {
                    "method": "GET",
                    "path": "/info"
                  },
                      "http-response": {
                        "status": 200,
                        "headers": {
                          "Content-Type": "text/plain",
                          "Content-Length": "${bodyWithBaseURL.length}",
                          "Transfer-Encoding": "chunked"
                        },
                        "body": "$bodyWithBaseURL"
                      }
                }
                """.trimIndent()

            val stubResponse =
                RestClient.builder()
                    .requestFactory(SimpleClientHttpRequestFactory())
                    .build()
                    .post()
                    .uri(stub.endPoint + "/_specmatic/expectations")
                    .body(expectation)
                    .retrieve()
                    .toEntity(String::class.java)

            assertThat(stubResponse.statusCode.value()).isEqualTo(200)

            Proxy(host = "localhost", port = testPort(1), stub.endPoint, fakeFileWriter, requestObserver = requestObserver).use {
                val response = RestClient.builder()
                    .requestFactory(SimpleClientHttpRequestFactory())
                    .build()
                    .get()
                    .uri("http://localhost:${testPort(1)}/info")
                    .retrieve()
                    .toEntity(String::class.java)

                assertThat(response.statusCode.value()).isEqualTo(200)
                assertThat(response.body).isEqualTo("Visit /info")
            }
        }

        val observedResponse = recordedResponse ?: fail("Expected recorded response to be captured")
        assertThat(observedResponse.body.toStringLiteral()).isEqualTo("Visit /info")
        assertThat(observedResponse.getHeader(HttpHeaders.ContentLength)).isEqualTo("Visit /info".length.toString())
        assertThat(fakeFileWriter.receivedContract).doesNotContainIgnoringCase(HttpHeaders.TransferEncoding)
        assertThat(fakeFileWriter.receivedStub).doesNotContainIgnoringCase(HttpHeaders.TransferEncoding)
    }

    @Test
    fun `should not include standard http headers in the generated specification`() {
        HttpStub(simpleFeature, port = testPort()).use {
            Proxy(host = "localhost", port = testPort(1), "http://localhost:${testPort()}", fakeFileWriter).use {
                val client = RestClient.builder()
                    .requestFactory(SimpleClientHttpRequestFactory())
                    .build()

                val response = client
                    .post()
                    .uri("http://localhost:${testPort(1)}/")
                    .body("10")
                    .retrieve()
                    .toEntity(String::class.java)

                assertThat(response.statusCode.value()).isEqualTo(200)
                assertThatNoException().isThrownBy { response.body!!.toInt() }
            }
        }

        assertThat(fakeFileWriter.receivedContract?.trim()).startsWith("openapi:")

        HTTP_REQUEST_TRANSPORT_HEADERS.forEach {
            assertThat(fakeFileWriter.receivedContract)
                .withFailMessage("Specification should not have contained $it")
                .doesNotContainIgnoringCase("name: $it")
            assertThat(fakeFileWriter.receivedStub).withFailMessage("Stub should not have contained $it")
        }
    }

    @Test
    fun `should not include transport and browser metadata headers in recorded proxy artifacts`() {
        HttpStub(simpleFeature, port = testPort()).use {
            Proxy(host = "localhost", port = testPort(1), "http://localhost:${testPort()}", fakeFileWriter).use {
                HttpClient("http://localhost:${testPort(1)}").use { client ->
                    val response = client.execute(
                        HttpRequest(
                            method = "POST",
                            path = "/",
                            headers = mapOf(
                                HttpHeaders.AcceptEncoding to "gzip, deflate, br, zstd",
                                HttpHeaders.Forwarded to "for=192.0.2.60;proto=https;host=example.com",
                                HttpHeaders.XForwardedHost to "example.com",
                                HttpHeaders.XForwardedPort to "443",
                                HttpHeaders.XForwardedProto to "https",
                                "DNT" to "1",
                                "Sec-CH-UA" to "\"Brave\";v=\"135\", \"Chromium\";v=\"135\"",
                                "Sec-CH-UA-Mobile" to "?0",
                                "Sec-CH-UA-Platform" to "\"macOS\"",
                                "Sec-Fetch-Site" to "cross-site",
                                "Sec-Fetch-Mode" to "cors",
                                "Sec-Fetch-Dest" to "empty",
                                "Sec-Fetch-User" to "?1",
                                "Sec-GPC" to "1",
                                "Save-Data" to "on",
                                "Priority" to "u=1, i",
                                HttpHeaders.ContentType to "text/plain"
                            ),
                            body = StringValue("10")
                        )
                    )

                    assertThat(response.status).isEqualTo(200)
                }
            }
        }

        listOf(
            HttpHeaders.AcceptEncoding,
            HttpHeaders.Forwarded,
            HttpHeaders.XForwardedHost,
            HttpHeaders.XForwardedPort,
            HttpHeaders.XForwardedProto,
            "DNT",
            "Sec-CH-UA",
            "Sec-CH-UA-Mobile",
            "Sec-CH-UA-Platform",
            "Sec-Fetch-Site",
            "Sec-Fetch-Mode",
            "Sec-Fetch-Dest",
            "Sec-Fetch-User",
            "Sec-GPC",
            "Save-Data",
            "Priority",
        ).forEach { headerName ->
            assertThat(fakeFileWriter.receivedContract).doesNotContainIgnoringCase("name: $headerName")
            assertThat(fakeFileWriter.receivedStub).doesNotContainIgnoringCase("\"$headerName\"")
        }
    }

    @Test
    fun `should not include a body for GET requests with no body`() {
        HttpStub(simpleFeature, port = testPort()).use {
            Proxy(host = "localhost", port = testPort(1), "http://localhost:${testPort()}", fakeFileWriter).use {
                val client = RestClient.builder()
                    .requestFactory(SimpleClientHttpRequestFactory())
                    .build()

                val response = client
                    .get()
                    .uri("http://localhost:${testPort(1)}/")
                    .retrieve()
                    .toEntity(String::class.java)

                assertThat(response.statusCode.value()).isEqualTo(200)
                assertThatNoException().isThrownBy { response.body!!.toInt() }
            }
        }

        assertThat(fakeFileWriter.receivedContract?.trim()).doesNotContainIgnoringCase("requestBody")

        val requestInTheGeneratedExpectation =
            (parsedJSONObject(fakeFileWriter.receivedStub!!).jsonObject["http-request"] as JSONObjectValue).jsonObject
        assertThat(requestInTheGeneratedExpectation).doesNotContainKeys("body")
    }

    @Test
    fun `should use the text-html content type from the actual response instead of inferring it`() {
        val featureWithHTMLResponse =
            OpenApiSpecification
                .fromYAML(
                    """
                    openapi: 3.0.1
                    info:
                      title: Data
                      version: "1"
                    paths:
                      /:
                        get:
                          summary: Data
                          responses:
                            "200":
                              description: Data
                              content:
                                text/html:
                                  schema:
                                    type: string
                    """.trimIndent(),
                    "",
                ).toFeature()

        HttpStub(featureWithHTMLResponse, port = testPort()).use {
            Proxy(host = "localhost", port = testPort(1), "http://localhost:${testPort()}", fakeFileWriter).use {
                val client = RestClient.builder()
                    .requestFactory(SimpleClientHttpRequestFactory())
                    .build()

                client
                    .get()
                    .uri("http://localhost:${testPort(1)}/")
                    .retrieve()
                    .toEntity(String::class.java)
            }
        }

        assertThat(fakeFileWriter.receivedStub).withFailMessage(fakeFileWriter.receivedStub).contains("text/html")
        assertThat(fakeFileWriter.receivedContract).withFailMessage(fakeFileWriter.receivedContract).contains("text/html")

        HttpStub(OpenApiSpecification.fromYAML(fakeFileWriter.receivedContract!!, "").toFeature(), port = testPort()).use { stub ->
        }
    }

    @Test
    fun `should return health status as UP if the actuator health endpoint is hit`() {
        HttpStub(simpleFeature, port = testPort()).use {
            Proxy(host = "localhost", port = testPort(1), "http://localhost:${testPort(1)}", fakeFileWriter).use {
                val client = RestClient.builder()
                    .requestFactory(SimpleClientHttpRequestFactory())
                    .build()

                val legacyHealthCheckResponse = client
                    .get()
                    .uri("http://localhost:${testPort(1)}/actuator/health")
                    .retrieve()
                    .toEntity(Map::class.java)

                assertThat(legacyHealthCheckResponse.statusCode.value()).isEqualTo(200)
                assertThat(legacyHealthCheckResponse.body).isEqualTo(mapOf("status" to "UP"))
                val healthCheckResponse = client
                    .get()
                    .uri("http://localhost:${testPort(1)}/_specmatic/health")
                    .retrieve()
                    .toEntity(Map::class.java)

                assertThat(healthCheckResponse.statusCode.value()).isEqualTo(200)
                assertThat(healthCheckResponse.body).isEqualTo(mapOf("status" to "UP"))
            }
        }
    }

    @Test
    fun `should dump the examples and spec if the specmatic proxy dump endpoint is hit`() {
        HttpStub(simpleFeature, port = testPort()).use {
            Proxy(host = "localhost", port = testPort(1), "http://localhost:${testPort()}", fakeFileWriter).use {
                val restProxy = java.net.Proxy(java.net.Proxy.Type.HTTP, InetSocketAddress("localhost", testPort(1)))
                val requestFactory = SimpleClientHttpRequestFactory()
                requestFactory.setProxy(restProxy)
                val client = RestClient.builder()
                    .requestFactory(requestFactory)
                    .build()

                client
                    .post()
                    .uri("http://localhost:${testPort()}/multiply")
                    .body("10")
                    .retrieve()
                    .toEntity(String::class.java)

                val response = client
                    .post()
                    .uri("http://localhost:${testPort(1)}/_specmatic/proxy/dump")
                    .retrieve()
                    .toEntity(String::class.java)

                assertThat(response.statusCode.value()).isEqualTo(202)
                assertThat(response.body).isEqualTo("Dump process of spec and examples has started in the background")

                val waiter = Waiter(1000L, 30000L)

                while (waiter.canWaitForMoreTime()) {
                    if (fakeFileWriter.receivedContract != null) {
                        break
                    }

                    waiter.waitForMoreTime()
                }

                if (fakeFileWriter.receivedContract == null && waiter.hasTimeRunOut()) {
                    throw Exception("Timed out waiting for the contract to be written")
                }

                assertThat(fakeFileWriter.receivedContract?.trim()).startsWith("openapi:")
                assertThatCode {
                    OpenApiSpecification.fromYAML(
                        fakeFileWriter.receivedContract!!,
                        "",
                    )
                }.doesNotThrowAnyException()
                assertThatCode { parsedJSON(fakeFileWriter.receivedStub ?: "") }.doesNotThrowAnyException()
                assertThat(fakeFileWriter.receivedPaths.toList()).contains(
                    "proxy_generated.yaml",
                    "multiply_POST_text_plain_200_text_plain_1.json",
                )
            }
        }
    }

    @Test
    fun `should not timeout if custom timeout is greater than backend service delay`() {
        HttpStub(simpleFeature, port = testPort()).use { stub ->
            val expectation =
                """
                 {
                    "http-request": {
                        "method": "POST",
                        "path": "/",
                        "body": "10"
                    },
                    "http-response": {
                        "status": 200,
                        "body": "100"
                    },
                    "$DELAY_IN_MILLISECONDS": 100
                }
                """.trimIndent()

            val stubResponse =
                RestClient.builder()
                    .requestFactory(SimpleClientHttpRequestFactory())
                    .build()
                    .post()
                    .uri(stub.endPoint + "/_specmatic/expectations")
                    .body(expectation)
                    .retrieve()
                    .toEntity(String::class.java)

            assertThat(stubResponse.statusCode.value()).isEqualTo(200)

            Proxy(host = "localhost", port = testPort(1), stub.endPoint, fakeFileWriter, timeoutInMilliseconds = 5000).use {
                val restProxy = java.net.Proxy(java.net.Proxy.Type.HTTP, InetSocketAddress("localhost", testPort(1)))
                val requestFactory = SimpleClientHttpRequestFactory()
                requestFactory.setProxy(restProxy)
                val client = RestClient.builder()
                    .requestFactory(requestFactory)
                    .build()

                val response = client
                    .post()
                    .uri("http://localhost:${testPort()}/")
                    .body("10")
                    .retrieve()
                    .toEntity(String::class.java)

                assertThat(response.statusCode.value()).isEqualTo(200)
                assertThatNoException().isThrownBy { response.body!!.toInt() }
            }
        }
    }

    @Test
    fun `should timeout if custom timeout is less than backend service delay`() {
        HttpStub(simpleFeature, port = testPort()).use { fake ->
            val expectation =
                """
                 {
                    "http-request": {
                        "method": "POST",
                        "path": "/",
                        "body": "10"
                    },
                    "http-response": {
                        "status": 200,
                        "body": "100"
                    },
                    "$DELAY_IN_MILLISECONDS": 5000
                }
                """.trimIndent()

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

            assertThrows<Exception> {
                Proxy(host = "localhost", port = testPort(1), "", fakeFileWriter, timeoutInMilliseconds = 100).use {
                    val restProxy = java.net.Proxy(java.net.Proxy.Type.HTTP, InetSocketAddress("localhost", testPort(1)))
                    val requestFactory = SimpleClientHttpRequestFactory()
                    requestFactory.setProxy(restProxy)
                    val client = RestClient.builder()
                        .requestFactory(requestFactory)
                        .build()

                    client
                        .post()
                        .uri("http://localhost:${testPort()}/")
                        .body("10")
                        .retrieve()
                        .toEntity(String::class.java)
                }
            }
        }
    }

    @Test
    fun `should not include any specmatic headers in the final stubs and api specification`() {
        val openApiFile = File("src/test/resources/openapi/partial_with_discriminator/openapi.yaml")
        val feature = OpenApiSpecification.fromFile(openApiFile.canonicalPath).toFeature()

        HttpStub(feature, port = testPort()).use {
            Proxy(host = "localhost", port = testPort(1), "http://localhost:${testPort()}", fakeFileWriter).use {
                val request = feature.scenarios.first().generateHttpRequest().addHeaderIfMissing(SPECMATIC_RESPONSE_CODE_HEADER, "201")
                val response = HttpClient(baseURL = "http://localhost:${testPort(1)}").use { it.execute(request) }

                assertThat(response.status).isEqualTo(201)
                assertThat(response.headers.keys.map(String::toLowerCasePreservingASCIIRules)).contains(
                    "x-specmatic-result", "x-specmatic-type", "content-type"
                )
            }
        }

        assertThat(fakeFileWriter.receivedContract).doesNotContainIgnoringCase("Specmatic", "Content-Type")
        assertThat(fakeFileWriter.receivedStub).doesNotContainIgnoringCase("Specmatic").containsIgnoringCase("Content-Type")
    }

    @Test
    fun `dumped specification headers and query params should be in-sync with dumped examples and also scalar type`() {
        val openApiFile = File("src/test/resources/openapi/partial_with_discriminator/openapi.yaml")
        val feature = OpenApiSpecification.fromFile(openApiFile.canonicalPath).toFeature()

        HttpStub(feature, port = testPort()).use {
            Proxy(host = "localhost", port = testPort(1), "http://localhost:${testPort()}", fakeFileWriter).use {
                val request = feature.scenarios.first().generateHttpRequest()
                    .addHeaderIfMissing(SPECMATIC_RESPONSE_CODE_HEADER, "201")
                    .addHeaderIfMissing(HttpHeaders.AccessControlAllowOrigin, "*")
                    .addHeaderIfMissing(HttpHeaders.ContentDisposition, "*")

                val response = HttpClient(baseURL = "http://localhost:${testPort(1)}").use { it.execute(request) }
                assertThat(response.status).isEqualTo(201)
                assertThat(response.headers.keys.map(String::toLowerCasePreservingASCIIRules)).contains(
                    "x-specmatic-result", "x-specmatic-type", "content-type"
                )
            }
        }

        assertThat(fakeFileWriter.receivedContract).doesNotContainIgnoringCase("Specmatic", "Content-Type", HttpHeaders.AccessControlAllowOrigin, HttpHeaders.ContentDisposition)
        assertThat(fakeFileWriter.receivedStub).doesNotContainIgnoringCase("Specmatic").containsIgnoringCase("Content-Type")
        val scenario = OpenApiSpecification.fromYAML(fakeFileWriter.receivedContract!!, "").toFeature().scenarios.first()
        val reqHeader = scenario.httpRequestPattern.headersPattern.pattern["my-req-header"]
        if (reqHeader == null) {
            fail("Expected request header 'my-req-header' to be of type StringPattern but did not get it")
        }
        assertThat(reqHeader).isInstanceOf(StringPattern::class.java)

        val queryParam = scenario.httpRequestPattern.httpQueryParamPattern.queryPatterns["my-req-query?"]
        if (queryParam == null) {
            fail("Expected query param 'my-req-query' to be of type StringPattern but did not get it")
        }
        assertThat(queryParam).isInstanceOf(QueryParameterScalarPattern::class.java)
        assertThat(queryParam.pattern).isInstanceOf(StringPattern::class.java)

        val resHeader = scenario.httpResponsePattern.headersPattern.pattern["my-res-header"]
        if (resHeader == null) {
            fail("Expected response header 'my-res-header' to be of type StringPattern but did not get it")
        }
        assertThat(resHeader).isInstanceOf(StringPattern::class.java)
    }

    @Test
    fun `isFullURL should recognise absolute URLs regardless of scheme case`() {
        Proxy(host = "localhost", port = testPort(1), "http://localhost:${testPort()}", fakeFileWriter).use { proxy ->
            // URL schemes are case-insensitive (RFC 3986); an absolute URI must be routed
            // to its target rather than combined with the configured base URL.
            assertThat(proxy.isFullURL("http://example.com/pets")).isTrue()
            assertThat(proxy.isFullURL("HTTP://example.com/pets")).isTrue()
            assertThat(proxy.isFullURL("Https://example.com/pets")).isTrue()
            assertThat(proxy.isFullURL("/pets")).isFalse()
        }
    }

    @Test
    fun `isFullURL should recognise absolute URLs whose host java net URI cannot parse`() {
        Proxy(host = "localhost", port = testPort(1), "http://localhost:${testPort()}", fakeFileWriter).use { proxy ->
            // Hosts such as Docker/k8s service names contain underscores, which URI.host rejects (returns null)
            // even though the URL is reachable. These must still be treated as absolute and routed as-is.
            assertThat(proxy.isFullURL("http://backend_service/pets")).isTrue()
            assertThat(proxy.isFullURL("https://contract_service:8080/pets")).isTrue()
        }
    }
}

class FakeFileWriter private constructor(
    private val state: FakeFileWriterState,
    private val pathPrefix: String,
) : FileWriter {
    constructor() : this(FakeFileWriterState(), "")

    var receivedContract: String?
        get() = state.receivedContract
        set(value) {
            state.receivedContract = value
        }

    var receivedStub: String?
        get() = state.receivedStub
        set(value) {
            state.receivedStub = value
        }

    val flags: MutableList<String>
        get() = state.flags

    val receivedPaths: MutableList<String>
        get() = state.receivedPaths

    override fun createDirectory() {
        state.flags.add("createDirectory")
        File(state.baseDir, pathPrefix).mkdirs()
    }

    override fun clearDirectory() {
        state.flags.add("removeDirectory")
        File(state.baseDir, pathPrefix).deleteRecursively()
    }

    override fun writeText(
        path: String,
        content: String,
    ) {
        val fullPath = fullPath(path)
        state.receivedPaths.add(path)

        if (path.endsWith(".$YAML")) {
            state.receivedContract = content
        } else {
            state.receivedStub = content
        }

        val target = File(state.baseDir, fullPath)
        target.parentFile?.mkdirs()
        target.writeText(content)
    }

    override fun subDirectory(path: String): FileWriter =
        FakeFileWriter(state, fullPath(path))

    override fun fileName(path: String): String =
        File(state.baseDir, fullPath(path)).path

    private fun fullPath(path: String): String =
        if (pathPrefix.isBlank()) path else File(pathPrefix, path).path
}

private class FakeFileWriterState {
    val baseDir: File = Files.createTempDirectory("specmatic-proxy-test").toFile()
    var receivedContract: String? = null
    var receivedStub: String? = null
    val flags: MutableList<String> = mutableListOf()
    val receivedPaths: MutableList<String> = mutableListOf()
}
