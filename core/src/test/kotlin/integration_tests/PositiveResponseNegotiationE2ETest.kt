package integration_tests

import io.specmatic.conversions.OpenApiSpecification
import io.specmatic.core.*
import io.specmatic.core.pattern.parsedJSONObject
import io.specmatic.core.value.StringValue
import io.specmatic.reporter.model.OpenAPIOperation
import io.specmatic.test.ScenarioAsTest
import io.specmatic.test.TestExecutionReason
import io.specmatic.test.TestExecutor
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Nested
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import java.io.File

class PositiveResponseNegotiationE2ETest {
    private fun resource(name: String): File {
        return File(requireNotNull(javaClass.getResource("/positive-response-negotiation/$name")).toURI())
    }

    private fun feature(specification: String = "products.yaml"): Feature {
        return OpenApiSpecification.fromFile(resource(specification).absolutePath).toFeature()
    }

    private fun exampleFeature(): Feature {
        return OpenApiSpecification.fromFile(resource("examples.yaml").absolutePath).toFeature()
            .loadExternalisedExamples()
    }

    private fun defaultResponseExampleFeature(): Feature {
        return OpenApiSpecification.fromFile(resource("default-response.yaml").absolutePath).toFeature()
            .loadExternalisedExamples()
    }

    private fun jsonResponse() = HttpResponse(
        status = 200,
        body = parsedJSONObject("""{"id":10}"""),
        headers = mapOf(CONTENT_TYPE to "application/json"),
    )

    private fun textResponse() = HttpResponse(
        status = 200,
        body = StringValue("available"),
        headers = mapOf(CONTENT_TYPE to "text/plain"),
    )

    @Nested
    inner class AcceptGeneration {
        @Test
        fun `optional unconstrained Accept is normalized and generated requests negotiate alternatives`() {
            val tests = feature("products-optional-accept.yaml").generateContractTests()
                .filter { it.scenario.path == "/products" && it.scenario.status == 200 }
                .toList()

            assertThat(tests).hasSizeGreaterThanOrEqualTo(2)
            assertThat(tests.map { it.scenario.responseContentType }).contains("application/json", "text/plain")

            val sentAccept = mutableListOf<String?>()
            val results = tests.map { test ->
                test.runTest(object : TestExecutor {
                    override fun execute(request: HttpRequest): HttpResponse {
                        val accept = request.getHeader(ACCEPT)
                        sentAccept.add(accept)
                        return when (accept) {
                            "text/plain" -> textResponse()
                            "application/json" -> jsonResponse()
                            null if test.scenario.responseContentType == "text/plain" -> jsonResponse()
                            null if test.scenario.responseContentType == "application/json" -> textResponse()
                            else -> error("Unexpected response representation ${test.scenario.responseContentType}")
                        }
                    }
                }).result
            }

            assertThat(sentAccept)
                .hasSize(tests.size)
                .contains(null, "application/json", "text/plain")

            assertThat(results).allSatisfy {
                assertThat(it.isSuccess())
                    .withFailMessage(it.reportString())
                    .isTrue()
            }
        }

        @Test
        fun `missing Accept allows each declared response representation`() {
            val tests = feature("products-no-accept.yaml").generateContractTests()
                .filter { it.scenario.path == "/products" }
                .toList()

            assertThat(tests).hasSize(2)
            val results = tests.map { test ->
                test.runTest(object : TestExecutor {
                    override fun execute(request: HttpRequest): HttpResponse {
                        assertThat(request.getHeader(ACCEPT)).isNull()
                        return textResponse()
                    }
                }).result
            }

            assertThat(results).allSatisfy {
                assertThat(it.isSuccess())
                    .withFailMessage(it.reportString())
                    .isTrue()
            }
        }

        @ParameterizedTest
        @CsvSource("none", "positive", "positive-and-negative")
        fun `generates positive and negative requests according to the configured mode`(mode: String) {
            val base = feature("products-generative.yaml")
            val configuredFeature = when (mode) {
                "positive-and-negative" -> base.enableGenerativeTesting()
                "positive" -> base.enableGenerativeTesting(onlyPositive = true)
                else -> base
            }

            val productTests = configuredFeature.generateContractTests()
                .filter { it.scenario.path == "/products" }
                .toList()

            val positive = productTests.filterNot { it.scenario.isNegative }
            val negative = productTests.filter { it.scenario.isNegative }
            assertThat(positive).hasSizeGreaterThanOrEqualTo(2)

            val positiveGeneration = positive.filter {
                (it as ScenarioAsTest).reasoning.mainReason == TestExecutionReason.POSITIVE_GENERATION_ENABLED
            }

            if (mode == "none") {
                assertThat(positiveGeneration).isEmpty()
            } else {
                assertThat(positiveGeneration).isNotEmpty()
            }

            if (mode == "positive-and-negative") {
                assertThat(negative).isNotEmpty()
            } else {
                assertThat(negative).isEmpty()
            }

            val requests = mutableListOf<HttpRequest>()
            val negativeRequests = mutableListOf<HttpRequest>()
            val results = productTests.map { test ->
                test.runTest(object : TestExecutor {
                    override fun execute(request: HttpRequest): HttpResponse {
                        requests.add(request)
                        if (test.scenario.isNegative) {
                            negativeRequests.add(request)
                            return HttpResponse(
                                status = 400,
                                headers = mapOf(CONTENT_TYPE to "application/json"),
                                body = parsedJSONObject("""{"error":"invalid"}"""),
                            )
                        }

                        assertThat(request.getHeader(ACCEPT)).isEqualTo("*/*")
                        return textResponse()
                    }
                }).result
            }

            assertThat(requests).hasSize(productTests.size)
            assertThat(negativeRequests).hasSize(negative.size)

            val originalRequest = base.scenarios.first { it.path == "/products" && it.status == 200 }.httpRequestPattern
            assertThat(negativeRequests).allSatisfy {
                assertThat(originalRequest.matches(it, Resolver())
                    .isSuccess())
                    .isFalse()
            }

            assertThat(results).allSatisfy {
                assertThat(it.isSuccess())
                    .withFailMessage(it.reportString())
                    .isTrue()
            }
        }
    }

    @Nested
    inner class ResponseValidation {
        @ParameterizedTest
        @CsvSource("content-type", "body", "status")
        fun `rejects an incompatible response for a wildcard request`(invalid: String) {
            val tests = feature().generateContractTests().filter { it.scenario.path == "/products" }.toList()
            assertThat(tests).hasSize(2)

            val test = tests.single { it.scenario.responseContentType == "application/json" }
            val response = when (invalid) {
                "content-type" -> textResponse().copy(headers = mapOf(CONTENT_TYPE to "application/xml"))
                "body" -> jsonResponse().copy(body = parsedJSONObject("""{"id":"wrong"}"""))
                else -> textResponse().copy(status = 201)
            }

            val execution = test.runTest(object : TestExecutor {
                override fun execute(request: HttpRequest): HttpResponse {
                    assertThat(request.getHeader(ACCEPT)).isEqualTo("*/*")
                    return response
                }
            })

            assertThat(execution.result.isSuccess()).isFalse()
        }

        @Test
        fun `reports the representation that was actually returned`() {
            val test = feature().generateContractTests()
                .filter { it.scenario.path == "/products" }
                .single { it.scenario.responseContentType == "application/json" }

            val execution = test.runTest(object : TestExecutor {
                override fun execute(request: HttpRequest): HttpResponse {
                    assertThat(request.getHeader(ACCEPT)).isEqualTo("*/*")
                    return textResponse()
                }
            })

            assertThat(execution.result.isSuccess())
                .withFailMessage(execution.result.reportString())
                .isTrue()

            val record = requireNotNull(test.testResultRecord(execution))
            assertThat(record.responseContentType).isEqualTo("text/plain")
            assertThat(record.actualResponseContentType).isEqualTo("text/plain")
            assertThat((record.operations.single() as OpenAPIOperation).responseCode).isEqualTo(200)
        }

        @Test
        fun `keeps no-content responses on ordinary validation`() {
            val test = feature().generateContractTests()
                .filter { it.scenario.path == "/empty" }
                .single { it.scenario.status == 204 }

            val execution = test.runTest(object : TestExecutor {
                override fun execute(request: HttpRequest): HttpResponse {
                    assertThat(request.path).isEqualTo("/empty")
                    return HttpResponse(204)
                }
            })

            assertThat(execution.result.isSuccess())
                .withFailMessage(execution.result.reportString())
                .isTrue()
        }
    }

    @Nested
    inner class ExamplePreservation {
        @Test
        fun `runs inline external request-only and partial examples`() {
            val tests = exampleFeature().generateContractTests().toList()
            val paths = mutableListOf<String?>()
            val results = tests.map { test ->
                test.runTest(object : TestExecutor {
                    override fun execute(request: HttpRequest): HttpResponse {
                        paths.add(request.path)
                        if (request.path == "/requests/request-only") return HttpResponse(204)
                        return if (test.scenario.responseContentType == "text/plain") {
                            textResponse()
                        } else {
                            jsonResponse().copy(body = parsedJSONObject("""{"id":7}"""))
                        }
                    }
                }).result
            }

            assertThat(paths).contains(
                "/examples/inline",
                "/requests/request-only",
                "/examples/external",
                "/examples/partial",
                "/examples/status-only",
            )
            assertThat(results).allSatisfy {
                assertThat(it.isSuccess())
                    .withFailMessage(it.reportString())
                    .isTrue()
            }

            val requestOnly = tests.single { it.scenario.exampleName == "REQUEST_ONLY" }
            assertThat(requestOnly.scenario.exampleRow?.values).contains("request-only")
            assertThat(requestOnly.scenario.status).isEqualTo(204)
        }

        @Test
        fun `authored response example rejects an eligible alternative representation`() {
            val test = exampleFeature().generateContractTests().single { it.scenario.exampleName == "INLINE" }
            val execution = test.runTest(object : TestExecutor {
                override fun execute(request: HttpRequest): HttpResponse = textResponse()
            })

            assertThat(execution.result.isSuccess()).isFalse()
        }

        @Test
        fun `authored response example rejects a body outside its declared schema`() {
            val test = exampleFeature().generateContractTests().single { it.scenario.exampleName == "external" }
            val execution = test.runTest(object : TestExecutor {
                override fun execute(request: HttpRequest): HttpResponse = jsonResponse().copy(
                    body = parsedJSONObject("""{"id":"wrong"}"""),
                )
            })

            assertThat(execution.result.isSuccess()).isFalse()
        }

        @ParameterizedTest
        @CsvSource(
            "application/json, application/json, 200, true",
            "text/plain, text/plain, 200, true",
            "application/json, text/plain, 200, false",
            "text/plain, application/json, 200, false",
            "application/json, application/json, 500, false",
            "text/plain, text/plain, 500, false",
        )
        fun `status-only partial example keeps its declared representation and status`(
            declaredContentType: String,
            actualContentType: String,
            status: Int,
            expectedSuccess: Boolean,
        ) {
            val tests = exampleFeature().generateContractTests()
                .filter { it.scenario.path == "/examples/status-only" && it.scenario.exampleRow?.isPartial == true }
                .toList()
            assertThat(tests).hasSize(2)
            val test = tests.single { it.scenario.responseContentType == declaredContentType }
            val response = when (actualContentType) {
                "application/json" -> jsonResponse().copy(status = status)
                else -> textResponse().copy(status = status)
            }

            val execution = test.runTest(object : TestExecutor {
                override fun execute(request: HttpRequest): HttpResponse = response
            })

            assertThat(execution.result.isSuccess()).isEqualTo(expectedSuccess)
        }
    }

    @Nested
    inner class NegativeResponseBehaviour {
        @Test
        fun `negative requests can match a default response`() {
            val base = feature()
            val configuredFeature = base
                .copy(scenarios = base.scenarios.filterNot { it.path == "/products" && it.status == 400 })
                .enableGenerativeTesting()

            val negative = configuredFeature.generateContractTests()
                .filter { it.scenario.path == "/products" && it.scenario.isNegative }
                .toList()

            assertThat(negative).isNotEmpty()
            assertThat(negative.first().scenario.responseExpectations?.defaultResponses).hasSize(1)

            val execution = negative.first().runTest(object : TestExecutor {
                override fun execute(request: HttpRequest): HttpResponse {
                    assertThat(request.path).isEqualTo("/products")
                    return HttpResponse(422, headers = mapOf(CONTENT_TYPE to "text/plain"), body = StringValue("invalid"))
                }
            })

            assertThat(execution.result.isSuccess())
                .withFailMessage(execution.result.reportString())
                .isTrue()

            assertThat((execution.result.scenario as Scenario).statusInDescription)
                .isEqualTo(DEFAULT_RESPONSE_CODE.toString())
        }
    }

    @Nested
    inner class DefaultResponseExamples {
        @ParameterizedTest
        @CsvSource("application/json, 400, true", "text/plain, 400, true", "application/json, 500, false", "text/plain, 500, false")
        fun `status-only default response example keeps its declared representation and status`(contentType: String, status: Int, expectedSuccess: Boolean) {
            val tests = defaultResponseExampleFeature().generateContractTests()
                .filter { it.scenario.path == "/default-response" && it.scenario.exampleRow?.isPartial == true }
                .toList()
            assertThat(tests).hasSize(2)
            assertThat(tests.map { it.scenario.responseContentType })
                .containsExactlyInAnyOrder("application/json", "text/plain")

            val test = tests.single { it.scenario.responseContentType == contentType }
            val response = when (contentType) {
                "application/json" -> HttpResponse(
                    status = status,
                    body = parsedJSONObject("""{"id":10}"""),
                    headers = mapOf(CONTENT_TYPE to contentType),
                )
                else -> HttpResponse(
                    status = status,
                    body = StringValue("available"),
                    headers = mapOf(CONTENT_TYPE to contentType),
                )
            }

            val execution = test.runTest(object : TestExecutor {
                override fun execute(request: HttpRequest): HttpResponse {
                    assertThat(request.path).isEqualTo("/default-response")
                    return response
                }
            })

            assertThat(execution.result.isSuccess()).isEqualTo(expectedSuccess)
            assertThat((execution.result.scenario as Scenario).statusInDescription)
                .isEqualTo(DEFAULT_RESPONSE_CODE.toString())

            if (expectedSuccess) {
                val record = requireNotNull(test.testResultRecord(execution))
                assertThat(record.responseContentType).isEqualTo(contentType)
                assertThat(record.actualResponseContentType).isEqualTo(contentType)
                assertThat((record.operations.single() as OpenAPIOperation).responseCode)
                    .isEqualTo(DEFAULT_RESPONSE_CODE)
            }
        }
    }
}
