package io.specmatic.core

import com.ezylang.evalex.Expression
import com.ezylang.evalex.config.ExpressionConfiguration
import io.mockk.every
import io.mockk.mockk
import io.specmatic.conversions.*
import io.specmatic.core.filters.HttpFilterContext
import io.specmatic.core.filters.ScenarioFilterVariablePopulator
import io.specmatic.core.pattern.*
import io.specmatic.core.utilities.Flags
import io.specmatic.core.utilities.Decision
import io.specmatic.core.utilities.Reasoning
import io.specmatic.core.value.JSONArrayValue
import io.specmatic.core.value.JSONObjectValue
import io.specmatic.core.value.NumberValue
import io.specmatic.core.value.StringValue
import io.specmatic.license.core.SpecmaticProtocol
import io.specmatic.mock.ScenarioStub
import io.specmatic.reporter.internal.dto.operation.APIOperation
import io.specmatic.reporter.model.OpenAPIOperation
import io.specmatic.reporter.model.SpecType
import io.specmatic.stub.NamedExampleMismatchMessages
import io.specmatic.toViolationReportString
import org.apache.http.HttpHeaders.AUTHORIZATION
import org.assertj.core.api.Assertions.*
import org.junit.jupiter.api.Nested
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertDoesNotThrow
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import org.junit.jupiter.params.provider.MethodSource
import org.junit.jupiter.params.provider.ValueSource
import java.util.function.Consumer
import java.util.stream.Stream
import io.specmatic.test.TestExecutionReason
import io.specmatic.test.TestSkipReason
import org.assertj.core.api.Assertions.assertThat

class ScenarioTest {

    @Nested
    inner class ResponseExpectationsTests {
        private val json = Scenario(
            name = "JSON",
            specType = SpecType.OPENAPI,
            protocol = SpecmaticProtocol.HTTP,
            httpRequestPattern = HttpRequestPattern(method = "GET", httpPathPattern = buildHttpPathPattern("/products")),
            httpResponsePattern = HttpResponsePattern(status = 200, headersPattern = HttpHeadersPattern(contentType = "application/json")),
        )

        private val xml = json.copy(
            name = "XML",
            httpResponsePattern = HttpResponsePattern(status = 200, headersPattern = HttpHeadersPattern(contentType = "application/xml")),
        )

        private val scenario = json.copy(responseExpectations = ResponseExpectations(responsesByStatus = mapOf(200 to listOf(json, xml)), fallbackScenario = json))

        @Test
        fun `delegates positive matching to the response expectations`() {
            val response = HttpResponse(status = 200, headers = mapOf(CONTENT_TYPE to "application/xml"))

            assertThat(scenario.matches(response, Resolver()).isSuccess()).isTrue()
            assertThat(scenario.updateBasedOnResponse(response).name).isEqualTo("XML")
        }

        @Test
        fun `validates the originating response when no content type identifies an alternative`() {
            val response = HttpResponse(status = 200)

            assertThat(scenario.matches(response, Resolver()).isSuccess()).isEqualTo(json.matches(response, Resolver()).isSuccess())
            assertThat(scenario.updateBasedOnResponse(response).name).isEqualTo("JSON")
        }

        @Test
        fun `does not validate an unidentified response against an alternative body`() {
            val originating = json.copy(httpResponsePattern = json.httpResponsePattern.copy(body = NumberPattern()))
            val alternative = xml.copy(httpResponsePattern = xml.httpResponsePattern.copy(body = StringPattern()))
            val withExpectations = originating.copy(
                responseExpectations = ResponseExpectations(
                    fallbackScenario = originating,
                    responsesByStatus = mapOf(200 to listOf(originating, alternative)),
                )
            )

            val response = HttpResponse(status = 200, headers = emptyMap(), body = StringValue("text"))
            assertThat(withExpectations.matches(response, Resolver()).isSuccess()).isFalse()
            assertThat(withExpectations.updateBasedOnResponse(response).name).isEqualTo("JSON")
        }

        @Test
        fun `requires a 4xx response for negative scenarios even when expectations exist`() {
            val negative = scenario.copy(isNegative = true)
            val result = negative.matches(HttpResponse(status = 200, headers = mapOf(CONTENT_TYPE to "application/xml")), Resolver())

            assertThat(result.isSuccess()).isFalse()
            assertThat(result.reportString()).contains("Expected 4xx status")
        }

        @Test
        fun `reports missing negative expectations`() {
            val result = json.copy(isNegative = true).matches(HttpResponse(status = 400), Resolver())

            assertThat(result.isSuccess()).isFalse()
            assertThat(result.reportString()).contains("does not contain a 4xx or default response")
        }
    }

    @Nested
    inner class ResponseStatusMatching {
        @ParameterizedTest
        @CsvSource("400, true", "401, false")
        fun `default response should match the status from its response example`(responseStatus: Int, expected: Boolean) {
            val scenario = scenarioWithResponseStatus(
                status = DEFAULT_RESPONSE_CODE,
                explicitlyDefinedStatuses = emptySet(),
            ).copy(exampleRow = Row(responseExample = HttpResponse(status = 400)))

            val result = scenario.matches(HttpResponse(status = responseStatus))
            assertThat(result.isSuccess()).isEqualTo(expected)
        }

        @Test
        fun `mock matching should retain default response status matching when an example exists`() {
            val scenario = scenarioWithResponseStatus(
                status = DEFAULT_RESPONSE_CODE,
                explicitlyDefinedStatuses = emptySet(),
            ).copy(exampleRow = Row(responseExample = HttpResponse(status = 400)))

            val result = scenario.matchesMock(
                request = HttpRequest(method = "GET", path = "/items"),
                response = HttpResponse(status = 401),
            )

            assertThat(result).isInstanceOf(Result.Success::class.java)
        }

        @ParameterizedTest
        @CsvSource("200, false", "201, true")
        fun `scenario status matching should respect explicitly defined statuses`(responseStatus: Int, expected: Boolean) {
            val scenario = scenarioWithResponseStatus(status = DEFAULT_RESPONSE_CODE, explicitlyDefinedStatuses = setOf(200))
            assertThat(scenario.matchesStatusAndContentType(HttpResponse(status = responseStatus))).isEqualTo(expected)
        }

        @ParameterizedTest
        @CsvSource("200, false", "201, true")
        fun `full request response matching should respect explicitly defined statuses`(responseStatus: Int, expected: Boolean) {
            val scenario = scenarioWithResponseStatus(status = DEFAULT_RESPONSE_CODE, explicitlyDefinedStatuses = setOf(200))
            val result = scenario.matches(
                flagsBased = DefaultStrategies,
                mismatchMessages = DefaultMismatchMessages,
                httpResponse = HttpResponse(status = responseStatus),
                httpRequest = HttpRequest(method = "GET", path = "/items"),
            )

            assertThat(result).isInstanceOf(if (expected) Result.Success::class.java else Result.Failure::class.java)
        }

        @ParameterizedTest
        @CsvSource("200, RequestMismatchButStatusAlsoWrong", "201, null")
        fun `mock matching should use the centralized status predicate when request also mismatches`(responseStatus: Int, expectedFailureReason: String) {
            val scenario = scenarioWithResponseStatus(status = DEFAULT_RESPONSE_CODE, explicitlyDefinedStatuses = setOf(200))
            val result = scenario.matchesMock(
                request = HttpRequest(method = "GET", path = "/other-items"),
                response = HttpResponse(status = responseStatus),
            ) as Result.Failure

            assertThat(result.failureReason?.name).isEqualTo(expectedFailureReason.takeUnless { it == "null" })
        }
    }

    @Nested
    inner class UnauthorizedExampleValidation {
        private val scenario = scenarioWithResponseStatus(401, setOf(401)).let {
            it.copy(httpRequestPattern = it.httpRequestPattern.copy(
                securitySchemes = listOf(CompositeSecurityScheme(listOf(
                    BearerSecurityScheme("generated-token"),
                    APIKeyInQueryParamSecurityScheme(name = "key", apiKey = "generated-key"),
                ))),
                httpQueryParamPattern = HttpQueryParamPattern(mapOf(
                    "page" to QueryParameterScalarPattern(NumberPattern()),
                )),
            ))
        }

        @ParameterizedTest
        @ValueSource(ints = [400, 422])
        fun `mock request matching uses supplied error status even when response status is incompatible`(responseStatus: Int) {
            val request = HttpRequest(
                method = "GET",
                path = "/items",
                headers = mapOf(AUTHORIZATION to "malformed"),
                queryParametersMap = mapOf("page" to "wrong"),
            )

            val result = scenario.matchesMock(request, HttpResponse(responseStatus)) as Result.Failure
            assertThat(result.reportString().lowercase()).contains("status").doesNotContain("page")
        }

        @ParameterizedTest
        @CsvSource("401, true", "200, false", "400, true", "422, true")
        fun `mock example uses the request policy for its response status`(status: Int, accepted: Boolean) {
            val example = scenario.copy(httpResponsePattern = HttpResponsePattern(status = status))
            val request = HttpRequest(
                method = "GET",
                path = "/items",
                queryParametersMap = mapOf("page" to "1"),
                headers = mapOf(AUTHORIZATION to "malformed"),
            )

            assertThat(example.matchesMock(request, HttpResponse(status)).isSuccess()).isEqualTo(accepted)
        }

        @ParameterizedTest
        @ValueSource(strings = ["", "malformed", "Bearer authored-token"])
        fun `401 validates business fields independently of composite credentials`(authorization: String) {
            val request = HttpRequest(
                method = "GET",
                path = "/items",
                headers = mapOf(AUTHORIZATION to authorization),
                queryParams = QueryParameters(mapOf("key" to "", "page" to "1")),
            )

            assertThat(scenario.matchesMock(request, HttpResponse(401)).isSuccess()).isTrue()
            val invalid = request.copy(queryParams = QueryParameters(mapOf("key" to "", "page" to "wrong")))
            assertThat(scenario.matchesMock(invalid, HttpResponse(401)).reportString()).contains("page")
        }

        @ParameterizedTest
        @CsvSource(
            "401, false, 1, true",
            "401, false, wrong, true",
            "401, false, omitted, true",
            "401, true, omitted, true",
            "401, true, wrong, true",
            "400, false, wrong, true",
            "422, false, wrong, true",
            "200, false, wrong, false",
        )
        fun `row validation retains the existing 4xx failure policy`(
            status: Int,
            isPartial: Boolean,
            page: String,
            accepted: Boolean,
        ) {
            val request = HttpRequest(
                method = "GET",
                path = "/items",
                headers = mapOf(AUTHORIZATION to "malformed"),
                queryParametersMap = if (page == "omitted") emptyMap() else mapOf("page" to page),
            )

            val row = Row(requestExample = request, responseExample = HttpResponse(status), isPartial = isPartial)
            val example = scenario.copy(
                examples = listOf(Examples(emptyList(), listOf(row))),
                httpResponsePattern = HttpResponsePattern(status = status),
            )

            if (accepted) {
                assertDoesNotThrow { example.validExamplesOrException(DefaultStrategies) }
            } else {
                val failure = assertThrows<ContractException> { example.validExamplesOrException(DefaultStrategies) }
                assertThat(failure.message).contains("page")
            }
        }

        @ParameterizedTest
        @CsvSource("1, true", "wrong, false")
        fun `a default response skips 401 security but retains row request validation`(page: String, accepted: Boolean) {
            val request = HttpRequest(
                method = "GET",
                path = "/items",
                queryParametersMap = mapOf("page" to page),
                headers = mapOf(AUTHORIZATION to "malformed"),
            )

            val row = Row(requestExample = request, responseExample = HttpResponse(401))
            val example = scenario.copy(
                examples = listOf(Examples(emptyList(), listOf(row))),
                httpResponsePattern = HttpResponsePattern(status = DEFAULT_RESPONSE_CODE),
            )

            if (accepted) {
                assertDoesNotThrow { example.validExamplesOrException(DefaultStrategies) }
            } else {
                val failure = assertThrows<ContractException> { example.validExamplesOrException(DefaultStrategies) }
                assertThat(failure.message).contains("page").doesNotContain("must be prefixed")
            }
        }

        @ParameterizedTest
        @CsvSource("400, true", "422, true", "200, false")
        fun `default response rows use the explicit 400 and 422 request validation policy`(status: Int, accepted: Boolean) {
            val request = HttpRequest(
                method = "GET",
                path = "/items",
                headers = mapOf(AUTHORIZATION to "malformed"),
                queryParametersMap = mapOf("page" to "wrong"),
            )

            val row = Row(requestExample = request, responseExample = HttpResponse(status))
            val example = scenario.copy(
                examples = listOf(Examples(emptyList(), listOf(row))),
                httpResponsePattern = HttpResponsePattern(status = DEFAULT_RESPONSE_CODE),
            )

            if (accepted) {
                assertDoesNotThrow { example.validExamplesOrException(DefaultStrategies) }
            } else {
                val failure = assertThrows<ContractException> { example.validExamplesOrException(DefaultStrategies) }
                assertThat(failure.message).contains("page")
            }
        }

        @ParameterizedTest
        @CsvSource("401, omitted, true", "401, wrong, false", "400, wrong, true", "422, wrong, true")
        fun `partial mocks keep their resolver and status-dependent request checks`(status: Int, page: String, accepted: Boolean) {
            val example = scenario.copy(httpResponsePattern = HttpResponsePattern(status = status))
            val request = HttpRequest(
                method = "GET",
                path = "/items",
                headers = mapOf(AUTHORIZATION to "malformed"),
                queryParametersMap = if (page == "omitted") emptyMap() else mapOf("page" to page),
            )

            val result = example.matchesPartial(ScenarioStub(request = request, response = HttpResponse(status)), DefaultMismatchMessages)
            assertThat(result.isSuccess()).withFailMessage(result.reportString()).isEqualTo(accepted)
        }

        @Test
        fun `401 mock example still validates the response body`() {
            val example = scenario.copy(httpResponsePattern = HttpResponsePattern(status = 401, body = NumberPattern()))
            val request = HttpRequest(method = "GET", path = "/items", queryParametersMap = mapOf("page" to "1"))
            assertThat(example.matchesMock(request, HttpResponse(401, "invalid")).reportString()).contains("RESPONSE.BODY")
        }
    }

    @Test
    fun `operation is derived through the scenario operation provider`() {
        val delegatedOperation = OpenAPIOperation(
            path = "/delegated",
            method = "POST",
            responseCode = 202,
            protocol = SpecmaticProtocol.HTTP
        )
        val operationProvider = object : ScenarioOperationProvider {
            override fun operationFor(scenario: Scenario): APIOperation = delegatedOperation
        }
        val scenario = Scenario(
            name = "orders",
            httpRequestPattern = HttpRequestPattern(
                method = "GET",
                httpPathPattern = buildHttpPathPattern("/orders")
            ),
            httpResponsePattern = HttpResponsePattern(status = 200),
            protocol = SpecmaticProtocol.HTTP,
            specType = SpecType.OPENAPI,
            operationProvider = operationProvider
        )

        assertThat(scenario.toApiOperation()).isSameAs(delegatedOperation)
    }

    @Nested
    inner class FixRequestResponseTests {
        @ParameterizedTest
        @ValueSource(booleans = [false, true])
        fun `should use the partial key check without adding absent security`(isPartial: Boolean) {
            val scenario = Scenario(
                name = "GET /orders",
                specType = SpecType.OPENAPI,
                protocol = SpecmaticProtocol.HTTP,
                httpResponsePattern = HttpResponsePattern(status = 200),
                httpRequestPattern = HttpRequestPattern(
                    method = "GET",
                    httpPathPattern = buildHttpPathPattern("/orders"),
                    securitySchemes = listOf(BearerSecurityScheme("generated-bearer")),
                    headersPattern = HttpHeadersPattern(mapOf("X-Request-ID" to ExactValuePattern(StringValue("expected-request-id")))),
                    httpQueryParamPattern = HttpQueryParamPattern(mapOf("page" to QueryParameterScalarPattern(ExactValuePattern(StringValue("expected-page"))))),
                ),
            )

            val request = HttpRequest(method = "GET", path = "/orders")
            val response = HttpResponse(status = 200)
            val (fixedRequest, fixedResponse) = scenario.fixRequestResponse(
                isPartial = isPartial,
                httpRequest = request,
                httpResponse = response,
                flagsBased = DefaultStrategies,
            )

            val expectedRequest = if (isPartial) {
                request
            } else {
                request.copy(
                    headers = mapOf("X-Request-ID" to "expected-request-id"),
                    queryParams = QueryParameters(mapOf("page" to "expected-page"))
                )
            }

            assertThat(fixedRequest).isEqualTo(expectedRequest)
            assertThat(fixedResponse).isEqualTo(response)
        }
    }

    @Suppress("SameParameterValue")
    private fun scenarioWithResponseStatus(status: Int, explicitlyDefinedStatuses: Set<Int>): Scenario {
        return Scenario(
            name = "GET /items",
            httpRequestPattern = HttpRequestPattern(
                method = "GET",
                httpPathPattern = buildHttpPathPattern("/items"),
            ),
            httpResponsePattern = HttpResponsePattern(
                status = status,
                explicitlyDefinedStatuses = explicitlyDefinedStatuses,
            ),
            protocol = SpecmaticProtocol.HTTP,
            specType = SpecType.OPENAPI,
        )
    }

    companion object {
        @JvmStatic
        fun securitySchemaProvider(): Stream<OpenAPISecurityScheme> {
            return Stream.of(
                APIKeyInHeaderSecurityScheme(name = "API-KEY", apiKey = "1234"),
                APIKeyInQueryParamSecurityScheme(name = "API-KEY", apiKey = "1234"),
                BasicAuthSecurityScheme("am9objoxMjM0"),
                BearerSecurityScheme("1234"),
                CompositeSecurityScheme(listOf(
                    BearerSecurityScheme("1234"),
                    APIKeyInQueryParamSecurityScheme(name = "API-KEY", apiKey = "1234"),
                ))
            )
        }
    }

    @Test
    fun `should validate and reject an invalid response in an example row`() {
        val responseExample = HttpResponse(200, """{"id": "abc123"}""")
        val scenario = Scenario(
            "",
            HttpRequestPattern(
                method = "POST",
                body = JSONObjectPattern(
                    pattern = mapOf(
                        "id" to NumberPattern()
                    )
                )
            ),
            HttpResponsePattern(
                status = 200,
                body = JSONObjectPattern(
                    pattern = mapOf(
                        "id" to NumberPattern()
                    )
                )
            ),
            listOf(
                Examples(
                    listOf("(REQUEST-BODY)"),
                    listOf(
                        Row(
                            mapOf("(REQUEST-BODY)" to """{"id": 10}""")
                        ).copy(
                            responseExample = responseExample
                        )
                    )
                )
            ),
            emptyMap(),
            protocol = SpecmaticProtocol.HTTP, specType = SpecType.OPENAPI
        )

        assertThatThrownBy {
            scenario.validExamplesOrException(DefaultStrategies)
        }.satisfies(Consumer {
            assertThat(it)
                .hasMessageContaining("abc123")
                .hasMessageContaining("RESPONSE.BODY.id")
        })
    }

    @Test
    fun `should validate and reject an invalid request in an example row`() {
        val scenario = Scenario(
            "",
            HttpRequestPattern(
                method = "POST",
                body = JSONObjectPattern(
                    pattern = mapOf(
                        "id" to NumberPattern()
                    )
                )
            ),
            HttpResponsePattern(
                status = 200,
                body = JSONObjectPattern(
                    pattern = mapOf(
                        "id" to NumberPattern()
                    )
                )
            ),
            listOf(
                Examples(
                    listOf("(REQUEST-BODY)"),
                    listOf(
                        Row(
                            mapOf("(REQUEST-BODY)" to """{"id": "abc123" }""")
                        ).copy(responseExample = HttpResponse(200, """{"id": 10}"""))
                    )
                )
            ),
            emptyMap(),
            protocol = SpecmaticProtocol.HTTP, specType = SpecType.OPENAPI
        )

        assertThatThrownBy {
            scenario.validExamplesOrException(DefaultStrategies)
        }.satisfies(Consumer {
            assertThat(it)
                .hasMessageContaining("abc123")
                .hasMessageContaining("REQUEST.BODY.id")
        })
    }

    @Test
    fun `should validate and accept a response in an example row with pattern specification as value`() {
        val scenario = Scenario(
            "",
            HttpRequestPattern(
                method = "POST",
                body = JSONObjectPattern(
                    pattern = mapOf(
                        "id" to NumberPattern()
                    )
                )
            ),
            HttpResponsePattern(
                status = 200,
                body = JSONObjectPattern(
                    pattern = mapOf(
                        "id" to NumberPattern()
                    )
                )
            ),
            listOf(
                Examples(
                    listOf("(REQUEST-BODY)"),
                    listOf(
                        Row(
                            mapOf("(REQUEST-BODY)" to """{"id": 10}""")
                        ).copy(responseExample = HttpResponse(200, """{"id": "(number)"}"""))
                    )
                )
            ),
            emptyMap(),
            protocol = SpecmaticProtocol.HTTP, specType = SpecType.OPENAPI
        )

        assertThatCode {
            scenario.validExamplesOrException(DefaultStrategies)
        }.doesNotThrowAnyException()
    }

    @Test
    fun `should validate and accept a request in an example row  with pattern specification as value`() {
        val scenario = Scenario(
            "",
            HttpRequestPattern(
                method = "POST",
                body = JSONObjectPattern(
                    pattern = mapOf(
                        "id" to NumberPattern()
                    )
                )
            ),
            HttpResponsePattern(
                status = 200,
                body = JSONObjectPattern(
                    pattern = mapOf(
                        "id" to NumberPattern()
                    )
                )
            ),
            listOf(
                Examples(
                    listOf("(REQUEST-BODY)"),
                    listOf(
                        Row(
                            mapOf("(REQUEST-BODY)" to """{"id": "(number)" }""")
                        )
                    )
                )
            ),
            emptyMap(),
            protocol = SpecmaticProtocol.HTTP, specType = SpecType.OPENAPI
        )

        assertThatCode {
            scenario.validExamplesOrException(DefaultStrategies)
        }.doesNotThrowAnyException()
    }

    @Test
    fun `should validate and reject a response in an example row with a non-matching pattern specification as value`() {
        val responseExample = HttpResponse(200, """{"id": "(string)"}""")
        val scenario = Scenario(
            "",
            HttpRequestPattern(
                method = "POST",
                body = JSONObjectPattern(
                    pattern = mapOf(
                        "id" to NumberPattern()
                    )
                )
            ),
            HttpResponsePattern(
                status = 200,
                body = JSONObjectPattern(
                    pattern = mapOf(
                        "id" to NumberPattern()
                    )
                )
            ),
            listOf(
                Examples(
                    listOf("(REQUEST-BODY)"),
                    listOf(
                        Row(
                            mapOf("(REQUEST-BODY)" to """{"id": 10}""")
                        ).copy(
                            responseExample = responseExample
                        )
                    )
                )
            ),
            emptyMap(),
            protocol = SpecmaticProtocol.HTTP, specType = SpecType.OPENAPI
        )

        assertThatCode {
            scenario.validExamplesOrException(DefaultStrategies)
        }.satisfies(Consumer {
            assertThat(it)
                .hasMessageContaining("string")
                .hasMessageContaining("RESPONSE.BODY.id")
        })
    }

    @Test
    fun `should validate and accept a request in an example row  with a non-matching pattern specification as value`() {
        val scenario = Scenario(
            "",
            HttpRequestPattern(
                method = "POST",
                body = JSONObjectPattern(
                    pattern = mapOf(
                        "id" to NumberPattern()
                    )
                )
            ),
            HttpResponsePattern(
                status = 200,
                body = JSONObjectPattern(
                    pattern = mapOf(
                        "id" to NumberPattern()
                    )
                )
            ),
            listOf(
                Examples(
                    listOf("(REQUEST-BODY)"),
                    listOf(
                        Row(
                            mapOf("(REQUEST-BODY)" to """{"id": "(string)" }""")
                        )
                    )
                )
            ),
            emptyMap(),
            protocol = SpecmaticProtocol.HTTP, specType = SpecType.OPENAPI
        )

        assertThatThrownBy {
            scenario.validExamplesOrException(DefaultStrategies)
        }.satisfies(Consumer {
            assertThat(it)
                .hasMessageContaining("string")
                .hasMessageContaining("REQUEST.BODY.id")
        })
    }

    @Test
    fun `validateAndFilterExamples should retain valid rows and remove invalid rows`() {
        val scenario = Scenario(
            name = "SIMPLE POST",
            protocol = SpecmaticProtocol.HTTP, specType = SpecType.OPENAPI,
            httpRequestPattern = HttpRequestPattern(httpPathPattern = buildHttpPathPattern("/"), method = "POST", body = JSONObjectPattern(mapOf("id" to NumberPattern()))),
            httpResponsePattern = HttpResponsePattern(status = 200, body = JSONObjectPattern(mapOf("id" to NumberPattern()))),
            examples = listOf(
                Examples(
                    rows = listOf(
                        Row(
                            name = "valid-example",
                            requestExample = HttpRequest(path = "/", method = "POST", body = JSONObjectValue(mapOf("id" to NumberValue(10)))),
                            responseExample = HttpResponse(status = 200, body = JSONObjectValue(mapOf("id" to NumberValue(20))))
                        ),
                        Row(
                            name = "invalid-example",
                            requestExample = HttpRequest(path = "/", method = "POST", body = JSONObjectValue(mapOf("id" to StringValue("not-a-number")))),
                            responseExample = HttpResponse(status = 200, body = JSONObjectValue(mapOf("id" to NumberValue(20))))
                        )
                    )
                )
            )
        )

        val (filteredScenario, result) = scenario.validateAndFilterExamples(DefaultStrategies)
        assertThat(filteredScenario.examples).hasSize(1)
        assertThat(filteredScenario.examples.single().rows).hasSize(1)
        assertThat(filteredScenario.examples.single().rows.single().name).isEqualTo("valid-example")
        assertThat(result).isInstanceOf(Result.Failure::class.java)
        assertThat(result.reportString())
            .contains("Error loading example named invalid-example for POST / -> 200")
            .contains("REQUEST.BODY")
    }

    @Test
    fun `validateAndFilterExamples should drop example groups with no valid rows`() {
        val scenario = Scenario(
            name = "SIMPLE POST",
            protocol = SpecmaticProtocol.HTTP, specType = SpecType.OPENAPI,
            httpRequestPattern = HttpRequestPattern(httpPathPattern = buildHttpPathPattern("/"), method = "POST", body = JSONObjectPattern(mapOf("id" to NumberPattern()))),
            httpResponsePattern = HttpResponsePattern(status = 200, body = JSONObjectPattern(mapOf("id" to NumberPattern()))),
            examples = listOf(
                Examples(
                    rows = listOf(
                        Row(
                            name = "invalid-example",
                            requestExample = HttpRequest(path = "/", method = "POST", body = JSONObjectValue(mapOf("id" to StringValue("not-a-number")))),
                            responseExample = HttpResponse(status = 200, body = JSONObjectValue(mapOf("id" to NumberValue(20))))
                        )
                    )
                )
            )
        )

        val (filteredScenario, result) = scenario.validateAndFilterExamples(DefaultStrategies)
        assertThat(filteredScenario.examples).isEmpty()
        assertThat(result).isInstanceOf(Result.Failure::class.java)
        assertThat(result.reportString()).contains("Error loading example named invalid-example for POST / -> 200")
    }

    @Test
    fun `validateAndFilterExamples should retain partial example rows without failing`() {
        val scenario = Scenario(
            name = "SIMPLE POST",
            protocol = SpecmaticProtocol.HTTP, specType = SpecType.OPENAPI,
            httpRequestPattern = HttpRequestPattern(httpPathPattern = buildHttpPathPattern("/"), method = "POST", headersPattern = HttpHeadersPattern(mapOf("USER-ID" to UUIDPattern))),
            httpResponsePattern = HttpResponsePattern(status = 200, headersPattern = HttpHeadersPattern(mapOf("TICKET-ID" to UUIDPattern))),
            examples = listOf(
                Examples(
                    rows = listOf(
                        Row(
                            name = "partial-example",
                            isPartial = true,
                            requestExample = HttpRequest(path = "/", method = "POST", headers = mapOf("USER-ID" to "123e4567-e89b-12d3-a456-426655440000", "X-EXTRA-HEADERS" to "ExtraValue")),
                            responseExample = HttpResponse(status = 200, headers = mapOf("TICKET-ID" to "123e4567-e89b-12d3-a456-426655440000", "X-EXTRA-HEADERS" to "ExtraValue"))
                        )
                    )
                )
            )
        )

        val (filteredScenario, result) = scenario.validateAndFilterExamples(DefaultStrategies)
        assertThat(filteredScenario.examples).hasSize(1)
        assertThat(filteredScenario.examples.single().rows).hasSize(1)
        assertThat(filteredScenario.examples.single().rows.single().name).isEqualTo("partial-example")
        assertThat(result).isInstanceOf(Result.Success::class.java)
    }

    @Test
    fun `should return scenarioMetadata from scenario`() {
        val httpRequestPattern = mockk<HttpRequestPattern> {
            every {
                getHeaderKeys()
            } returns setOf("Authorization", "X-Request-ID")

            every {
                getQueryParamKeys()
            } returns setOf("productId", "orderId")

            every { method } returns "POST"
            every { httpPathPattern } returns HttpPathPattern(emptyList(), "/createProduct")
        }

        val scenario = Scenario(
            "",
            httpRequestPattern,
            HttpResponsePattern(status = 200),
            exampleName = "example",
            protocol = SpecmaticProtocol.HTTP, specType = SpecType.OPENAPI
        )
        val scenarioMetadata = scenario.toScenarioMetadata()

        assertThat(scenarioMetadata).isInstanceOf(ScenarioFilterVariablePopulator::class.java)
        val expression = Expression("true", ExpressionConfiguration.builder().binaryAllowed(true).build())
        scenarioMetadata.populateExpressionData(expression)
        assertThat(expression.dataAccessor.getData("context").value).isEqualTo(HttpFilterContext(scenario))
    }

    @ParameterizedTest
    @MethodSource("securitySchemaProvider")
    fun `should load examples with security schemas missing`(securitySchema: OpenAPISecurityScheme) {
        val scenario = Scenario(
            name = "SIMPLE POST",
            httpRequestPattern = HttpRequestPattern(
                httpPathPattern = buildHttpPathPattern("/"), method = "POST",
                securitySchemes = listOf(securitySchema)
            ),
            httpResponsePattern = HttpResponsePattern(status = 200),
            examples = listOf(
                Examples(
                    emptyList(),
                    listOf(Row(requestExample = HttpRequest(path = "/", method = "POST")))
                )
            ),
            protocol = SpecmaticProtocol.HTTP, specType = SpecType.OPENAPI
        )

        assertDoesNotThrow { scenario.validExamplesOrException(DefaultStrategies) }
    }

    @Test
    fun `should throw an exception when security schema defined in the example is invalid`() {
        val scenario = Scenario(
            name = "SIMPLE POST",
            httpRequestPattern = HttpRequestPattern(
                httpPathPattern = buildHttpPathPattern("/"), method = "POST",
                securitySchemes = listOf(BasicAuthSecurityScheme())
            ),
            httpResponsePattern = HttpResponsePattern(status = 200),
            examples = listOf(
                Examples(
                    emptyList(),
                    listOf(
                        Row(
                            requestExample = HttpRequest(
                                path = "/", method = "POST",
                                headers = mapOf(AUTHORIZATION to "Invalid")
                            )
                        )
                    )
                )
            ),
            protocol = SpecmaticProtocol.HTTP, specType = SpecType.OPENAPI
        )

        val exception = assertThrows<ContractException> { scenario.validExamplesOrException(DefaultStrategies) }
        assertThat(exception.report()).contains(
            "Error loading example named  for POST / -> 200",
            "In scenario \"SIMPLE POST\"",
            "API: POST / -> 200",
            ">> REQUEST.PARAMETERS.HEADER.Authorization",
            "R1001: Type mismatch",
            "Authorization header must be prefixed with \"Basic\""
        )
    }

    @Test
    fun `should throw exception when request-response contains out-of-spec headers`() {
        val scenario = Scenario(
            name = "SIMPLE POST",
            httpRequestPattern = HttpRequestPattern(
                httpPathPattern = buildHttpPathPattern("/"), method = "POST",
                headersPattern = HttpHeadersPattern(mapOf("USER-ID" to UUIDPattern))
            ),
            httpResponsePattern = HttpResponsePattern(
                status = 200,
                headersPattern = HttpHeadersPattern(mapOf("TICKET-ID" to UUIDPattern))
            ),
            examples = listOf(
                Examples(
                    emptyList(),
                    listOf(
                        Row(
                            requestExample = HttpRequest(
                                path = "/", method = "POST",
                                headers = mapOf(
                                    "X-EXTRA-HEADERS" to "ExtraValue",
                                    "USER-ID" to "123e4567-e89b-12d3-a456-426655440000"
                                )
                            ),
                            responseExample = HttpResponse(
                                status = 200,
                                headers = mapOf(
                                    "TICKET-ID" to "123e4567-e89b-12d3-a456-426655440000",
                                    "X-EXTRA-HEADERS" to "ExtraValue"
                                )
                            ),
                            name = "example.json"
                        )
                    )
                )
            ),
            protocol = SpecmaticProtocol.HTTP, specType = SpecType.OPENAPI
        )

        val exception = assertThrows<ContractException> { scenario.validExamplesOrException(DefaultStrategies) }
        assertThat(exception.report()).contains(
            "Error loading example named example.json for POST / -> 200",
            "In scenario \"SIMPLE POST\"",
            "API: POST / -> 200",
            ">> REQUEST.PARAMETERS.HEADER.X-EXTRA-HEADERS",
            "Header \"X-EXTRA-HEADERS\" in the example \"example.json\" was not in the specification",
            ">> RESPONSE.HEADER.X-EXTRA-HEADERS",
            "R2003: Unknown property"
        )
    }

    @Test
    fun `should throw exception when request-response contains out-of-spec headers for partials`() {
        val scenario = Scenario(
            name = "SIMPLE POST",
            httpRequestPattern = HttpRequestPattern(
                httpPathPattern = buildHttpPathPattern("/"), method = "POST",
                headersPattern = HttpHeadersPattern(mapOf("USER-ID" to UUIDPattern))
            ),
            httpResponsePattern = HttpResponsePattern(
                status = 200,
                headersPattern = HttpHeadersPattern(mapOf("TICKET-ID" to UUIDPattern))
            ),
            examples = listOf(
                Examples(
                    emptyList(),
                    listOf(
                        Row(
                            requestExample = HttpRequest(
                                path = "/", method = "POST",
                                headers = mapOf(
                                    "X-EXTRA-HEADERS" to "ExtraValue",
                                    "USER-ID" to "123e4567-e89b-12d3-a456-426655440000"
                                )
                            ),
                            responseExample = HttpResponse(
                                status = 200,
                                headers = mapOf(
                                    "TICKET-ID" to "123e4567-e89b-12d3-a456-426655440000",
                                    "X-EXTRA-HEADERS" to "ExtraValue"
                                )
                            ),
                            name = "partial-example.json",
                            isPartial = true
                        )
                    )
                )
            ),
            protocol = SpecmaticProtocol.HTTP, specType = SpecType.OPENAPI
        )

        val exception = assertThrows<ContractException> { scenario.validExamplesOrException(DefaultStrategies) }
        assertThat(exception.report()).contains(
            "Error loading example named partial-example.json for POST / -> 200",
            "In scenario \"SIMPLE POST\"",
            "API: POST / -> 200",
            ">> REQUEST.PARAMETERS.HEADER.X-EXTRA-HEADERS",
            "Header \"X-EXTRA-HEADERS\" in the example \"partial-example.json\" was not in the specification",
            ">> RESPONSE.HEADER.X-EXTRA-HEADERS",
            "R2003: Unknown property"
        )
    }

    @Test
    fun `should allow out-of-spec headers when extensible-schema is enabled`() {
        val scenario = Scenario(
            name = "SIMPLE POST",
            httpRequestPattern = HttpRequestPattern(
                httpPathPattern = buildHttpPathPattern("/"), method = "POST",
                headersPattern = HttpHeadersPattern(mapOf("USER-ID" to UUIDPattern))
            ),
            httpResponsePattern = HttpResponsePattern(
                status = 200,
                headersPattern = HttpHeadersPattern(mapOf("TICKET-ID" to UUIDPattern))
            ),
            examples = listOf(
                Examples(
                    emptyList(),
                    listOf(
                        Row(
                            requestExample = HttpRequest(
                                path = "/", method = "POST",
                                headers = mapOf(
                                    "X-EXTRA-HEADERS" to "ExtraValue",
                                    "USER-ID" to "123e4567-e89b-12d3-a456-426655440000"
                                )
                            ),
                            responseExample = HttpResponse(
                                status = 200,
                                headers = mapOf(
                                    "TICKET-ID" to "123e4567-e89b-12d3-a456-426655440000",
                                    "X-EXTRA-HEADERS" to "ExtraValue"
                                )
                            ),
                            name = "example.json"
                        )
                    )
                )
            ),
            protocol = SpecmaticProtocol.HTTP, specType = SpecType.OPENAPI
        )

        Flags.using(Flags.EXTENSIBLE_SCHEMA to "true") {
            val flagBased = strategiesFromFlags(SpecmaticConfig())
            assertDoesNotThrow { scenario.validExamplesOrException(flagBased) }
        }
    }

    @Test
    fun `disambiguate should return the provided value with a space`() {
        val scenario = Scenario(
            name = "test scenario",
            httpRequestPattern = HttpRequestPattern(method = "GET", httpPathPattern = HttpPathPattern.from("/")),
            httpResponsePattern = HttpResponsePattern(status = 200),
            disambiguate = { "[1] " },
            protocol = SpecmaticProtocol.HTTP, specType = SpecType.OPENAPI
        )
        assertThat(scenario.testDescription().trim()).isEqualTo("Scenario: GET / [1] -> 200")
    }

    @Nested
    inner class GenerateTestScenariosTests {
        @Test
        fun `generateTestScenarios should not generate positive mutations for undeclared request variant examples`() {
            val requestExample = HttpRequest(
                method = "POST",
                path = "/orders",
                headers = mapOf(CONTENT_TYPE to "text/plain"),
                body = StringValue("request sent here")
            )
            val scenario = unsupportedMediaTypeScenario(
                examples = listOf(
                    Examples(
                        emptyList(),
                        listOf(
                            Row(
                                name = "post-text-plain",
                                requestExample = requestExample,
                                responseExample = HttpResponse(status = 415)
                            )
                        )
                    )
                )
            )

            val generatedScenarios = scenario.generateTestScenarios(generativeFlagsBased()).toList()

            assertThat(generatedScenarios).hasSize(1)
            val generatedScenario = generatedScenarios.single().value
            assertThat(generatedScenario.generatedFrom).isEqualTo(GeneratedScenarioOrigin.EXAMPLE_ROW)
            assertThat(generatedScenario.generateHttpRequest().contentType()).isEqualTo("text/plain")
        }

        private fun unsupportedMediaTypeScenario(examples: List<Examples> = emptyList()): Scenario {
            return Scenario(
                name = "unsupported-media-type",
                httpRequestPattern = HttpRequestPattern(
                    httpPathPattern = buildHttpPathPattern("/orders"),
                    method = "POST",
                    headersPattern = HttpHeadersPattern(contentType = "application/json"),
                    body = JSONObjectPattern(mapOf("id" to NumberPattern())),
                    undeclaredRequestVariantMetadata = UndeclaredRequestVariantMetadata(
                        responseStatus = 415,
                        requestContentTypesForOperation = setOf("application/json")
                    )
                ),
                httpResponsePattern = HttpResponsePattern(status = 415),
                examples = examples,
                protocol = SpecmaticProtocol.HTTP,
                specType = SpecType.OPENAPI
            )
        }

        private fun generativeFlagsBased(): FlagsBased =
            DefaultStrategies.copy(
                generation = GenerativeTestsEnabled(positiveOnly = false),
                positivePrefix = POSITIVE_TEST_DESCRIPTION_PREFIX,
                negativePrefix = NEGATIVE_TEST_DESCRIPTION_PREFIX
            )
    }

    @Nested
    inner class AttributeSelectionTest {
        @Test
        fun `should validate unexpected keys when the request is attribute based`() {
            val httpRequestPattern = HttpRequestPattern(
                httpPathPattern = buildHttpPathPattern("/test"),
                method = "GET",
                httpQueryParamPattern = HttpQueryParamPattern(
                    queryPatterns = mapOf("fields?" to ListPattern(StringPattern()))
                )
            )

            val httpResponsePattern = HttpResponsePattern(
                status = 200,
                body = JSONObjectPattern(
                    pattern = mapOf("id" to NumberPattern(), "name" to StringPattern())
                )
            )

            val scenario = Scenario(
                "",
                httpRequestPattern,
                httpResponsePattern,
                attributeSelectionPattern = AttributeSelectionPattern(
                    queryParamKey = "fields",
                    defaultFields = emptyList()
                ),
                protocol = SpecmaticProtocol.HTTP, specType = SpecType.OPENAPI
            )

            val httpRequest = HttpRequest(
                path = "/test",
                method = "GET",
                queryParams = QueryParameters(mapOf("fields" to "id"))
            )

            val httpResponse = HttpResponse(
                status = 200,
                body = """{"id": 10, "extraKey": "extraValue"}"""
            )

            val result = scenario.matchesResponse(httpRequest, httpResponse, DefaultMismatchMessages, IgnoreUnexpectedKeys)
            println(result.reportString())
            assertThat(result).isInstanceOf(Result.Failure::class.java)
            assertThat(result.reportString()).isEqualToNormalizingWhitespace("""
            In scenario ""
            API: GET /test -> 200
            ${
                toViolationReportString(
                    breadCrumb = "RESPONSE.BODY.extraKey",
                    details = AttributeSelectionWithResponseMismatchMessages.unexpectedKey("property", "extraKey"),
                    StandardRuleViolation.UNKNOWN_PROPERTY
                )
            }
            """.trimIndent())
        }

        @Test
        fun `should fallback to flag based when the request is not attribute based`() {
            val httpRequestPattern = HttpRequestPattern(
                httpPathPattern = buildHttpPathPattern("/test"),
                method = "GET",
                httpQueryParamPattern = HttpQueryParamPattern(
                    queryPatterns = mapOf("fields?" to ListPattern(StringPattern()))
                )
            )

            val httpResponsePattern = HttpResponsePattern(
                status = 200,
                body = JSONObjectPattern(
                    pattern = mapOf("id" to NumberPattern(), "name" to StringPattern())
                )
            )

            val scenario = Scenario(
                "",
                httpRequestPattern,
                httpResponsePattern,
                attributeSelectionPattern = AttributeSelectionPattern(
                    queryParamKey = "fields",
                    defaultFields = emptyList()
                ),
                protocol = SpecmaticProtocol.HTTP, specType = SpecType.OPENAPI
            )

            val httpRequest = HttpRequest(
                path = "/test",
                method = "GET"
            )

            val httpResponse = HttpResponse(
                status = 200,
                body = """{"id": 10, "name": "name", "extraKey": "extraValue"}"""
            )

            val extensibleResult = scenario.matchesResponse(httpRequest, httpResponse, DefaultMismatchMessages, IgnoreUnexpectedKeys)
            println(extensibleResult.reportString())
            assertThat(extensibleResult).isInstanceOf(Result.Success::class.java)

            val nonExtensibleResult = scenario.matchesResponse(httpRequest, httpResponse, DefaultMismatchMessages, ValidateUnexpectedKeys)
            println(nonExtensibleResult.reportString())
            assertThat(nonExtensibleResult).isInstanceOf(Result.Failure::class.java)
            assertThat(nonExtensibleResult.reportString()).isEqualToNormalizingWhitespace("""
            In scenario ""
            API: GET /test -> 200
            ${
                toViolationReportString(
                    breadCrumb = "RESPONSE.BODY.extraKey",
                    details = DefaultMismatchMessages.unexpectedKey("property", "extraKey"),
                    StandardRuleViolation.UNKNOWN_PROPERTY
                )
            }
            """.trimIndent())
        }
    }

    @Nested
    inner class CalculatePathTests {
        @Test
        fun `calculatePath should handle JSONObjectPattern body`() {
            val scenario = Scenario(
                name = "test",
                httpRequestPattern = HttpRequestPattern(
                    body = JSONObjectPattern(
                        mapOf("data" to AnyPattern(listOf(StringPattern()), extensions = emptyMap())),
                        typeAlias = "(TestRequest)"
                    )
                ),
                httpResponsePattern = HttpResponsePattern(
                    headersPattern = HttpHeadersPattern(),
                    status = 200,
                    body = StringPattern()
                ),
                protocol = SpecmaticProtocol.HTTP, specType = SpecType.OPENAPI
            )
            val httpRequest = HttpRequest(
                method = "POST",
                path = "/test",
                body = JSONObjectValue(mapOf("data" to StringValue("test")))
            )

            val paths = scenario.calculatePath(httpRequest)

            assertThat(paths).containsExactly("{TestRequest}.data{string}")
        }

        @Test
        fun `calculatePath should handle AnyPattern body with scalar wrapping`() {
            val scenario = Scenario(
                name = "test",
                httpRequestPattern = HttpRequestPattern(
                    body = AnyPattern(listOf(StringPattern(), NumberPattern()), extensions = emptyMap())
                ),
                httpResponsePattern = HttpResponsePattern(
                    headersPattern = HttpHeadersPattern(),
                    status = 200,
                    body = StringPattern()
                ),
                protocol = SpecmaticProtocol.HTTP, specType = SpecType.OPENAPI
            )
            val httpRequest = HttpRequest(
                method = "POST",
                path = "/test",
                body = StringValue("test")
            )

            val paths = scenario.calculatePath(httpRequest)

            assertThat(paths).containsExactly("{string}")
        }

        @Test
        fun `calculatePath should handle AnyPattern body with non-scalar types`() {
            val objectPattern = JSONObjectPattern(
                mapOf("field" to StringPattern()),
                typeAlias = "(CustomObject)"
            )
            val scenario = Scenario(
                name = "test",
                httpRequestPattern = HttpRequestPattern(
                    body = AnyPattern(listOf(objectPattern), extensions = emptyMap())
                ),
                httpResponsePattern = HttpResponsePattern(
                    headersPattern = HttpHeadersPattern(),
                    status = 200,
                    body = StringPattern()
                ),
                protocol = SpecmaticProtocol.HTTP, specType = SpecType.OPENAPI
            )
            val httpRequest = HttpRequest(
                method = "POST",
                path = "/test",
                body = JSONObjectValue(mapOf("field" to StringValue("test")))
            )

            val paths = scenario.calculatePath(httpRequest)

            assertThat(paths).containsExactly("{CustomObject}")
        }

        @Test
        fun `calculatePath should handle ListPattern body`() {
            val scenario = Scenario(
                name = "test",
                httpRequestPattern = HttpRequestPattern(
                    body = ListPattern(AnyPattern(listOf(StringPattern(), NumberPattern()), extensions = emptyMap()))
                ),
                httpResponsePattern = HttpResponsePattern(
                    headersPattern = HttpHeadersPattern(),
                    status = 200,
                    body = StringPattern()
                ),
                protocol = SpecmaticProtocol.HTTP, specType = SpecType.OPENAPI
            )
            val httpRequest = HttpRequest(
                method = "POST",
                path = "/test",
                body = JSONArrayValue(listOf(StringValue("test"), NumberValue(42)))
            )

            val paths = scenario.calculatePath(httpRequest)

            assertThat(paths).containsExactlyInAnyOrder("{[0]}{string}", "{[1]}{number}")
        }

        @Test
        fun `calculatePath should handle JSONArrayPattern body`() {
            val scenario = Scenario(
                name = "test",
                httpRequestPattern = HttpRequestPattern(
                    body = JSONArrayPattern(listOf(AnyPattern(listOf(StringPattern()), extensions = emptyMap())))
                ),
                httpResponsePattern = HttpResponsePattern(
                    headersPattern = HttpHeadersPattern(),
                    status = 200,
                    body = StringPattern()
                ),
                protocol = SpecmaticProtocol.HTTP, specType = SpecType.OPENAPI
            )
            val httpRequest = HttpRequest(
                method = "POST",
                path = "/test",
                body = JSONArrayValue(listOf(StringValue("test1"), StringValue("test2")))
            )

            val paths = scenario.calculatePath(httpRequest)

            assertThat(paths).containsExactlyInAnyOrder("{[0]}{string}", "{[1]}{string}")
        }

        @Test
        fun `calculatePath should return empty set for unsupported body pattern types`() {
            val scenario = Scenario(
                name = "test",
                httpRequestPattern = HttpRequestPattern(
                    method = "POST",
                    httpPathPattern = buildHttpPathPattern("/test"),
                    body = StringPattern()
                ),
                httpResponsePattern = HttpResponsePattern(
                    headersPattern = HttpHeadersPattern(),
                    status = 200,
                    body = StringPattern()
                ),
                protocol = SpecmaticProtocol.HTTP, specType = SpecType.OPENAPI
            )
            val httpRequest = HttpRequest(
                method = "POST",
                path = "/test",
                body = StringValue("test")
            )

            val paths = scenario.calculatePath(httpRequest)

            assertThat(paths).isEmpty()
        }

        @Test
        fun `calculatePath should handle nested complex patterns`() {
            val nestedPattern = JSONObjectPattern(
                mapOf(
                    "items" to ListPattern(
                        JSONObjectPattern(
                            mapOf(
                                "value" to AnyPattern(
                                    listOf(StringPattern(), NumberPattern()),
                                    extensions = emptyMap()
                                )
                            ),
                            typeAlias = "(Item)"
                        )
                    )
                ),
                typeAlias = "(Container)"
            )
            val scenario = Scenario(
                name = "test",
                httpRequestPattern = HttpRequestPattern(body = nestedPattern),
                httpResponsePattern = HttpResponsePattern(
                    headersPattern = HttpHeadersPattern(),
                    status = 200,
                    body = StringPattern()
                ),
                protocol = SpecmaticProtocol.HTTP, specType = SpecType.OPENAPI
            )
            val httpRequest = HttpRequest(
                method = "POST",
                path = "/test",
                body = JSONObjectValue(mapOf(
                    "items" to JSONArrayValue(listOf(
                        JSONObjectValue(mapOf("value" to StringValue("test"))),
                        JSONObjectValue(mapOf("value" to NumberValue(42)))
                    ))
                ))
            )

            val paths = scenario.calculatePath(httpRequest)

            assertThat(paths).containsExactlyInAnyOrder(
                "{Container}.items[0]{Item}.value{string}",
                "{Container}.items[1]{Item}.value{number}"
            )
        }

        @Test
        fun `calculatePath should handle DeferredPattern in resolver`() {
            val patterns = mapOf(
                "(CustomType)" to JSONObjectPattern(
                    mapOf("data" to AnyPattern(listOf(StringPattern()), extensions = emptyMap())),
                    typeAlias = "(CustomType)"
                )
            )
            val scenario = Scenario(
                name = "test",
                httpRequestPattern = HttpRequestPattern(
                    body = DeferredPattern("(CustomType)")
                ),
                httpResponsePattern = HttpResponsePattern(
                    headersPattern = HttpHeadersPattern(),
                    status = 200,
                    body = StringPattern()
                ),
                patterns = patterns,
                protocol = SpecmaticProtocol.HTTP, specType = SpecType.OPENAPI
            )
            val httpRequest = HttpRequest(
                method = "POST",
                path = "/test",
                body = JSONObjectValue(mapOf("data" to StringValue("test")))
            )

            val paths = scenario.calculatePath(httpRequest)

            assertThat(paths).containsExactly("{CustomType}.data{string}")
        }

        @Test
        fun `calculatePath should handle empty object without AnyPatterns`() {
            val scenario = Scenario(
                name = "test",
                httpRequestPattern = HttpRequestPattern(
                    body = JSONObjectPattern(mapOf("field" to StringPattern()))
                ),
                httpResponsePattern = HttpResponsePattern(
                    headersPattern = HttpHeadersPattern(),
                    status = 200,
                    body = StringPattern()
                ),
                protocol = SpecmaticProtocol.HTTP, specType = SpecType.OPENAPI
            )
            val httpRequest = HttpRequest(
                method = "POST",
                path = "/test",
                body = JSONObjectValue(mapOf("field" to StringValue("test")))
            )

            val paths = scenario.calculatePath(httpRequest)

            assertThat(paths).isEmpty()
        }
    }

    @Nested
    inner class NewBasedOnWithDecisionTests {
        @Test
        fun `newBasedOnWithDecision should execute scenario with examples`() {
            val original = exampleScenarioForNewBasedOnWithDecision(name = "original")

            val decision = original.newBasedOnWithDecision(strictMode = false, resiliencyTestSuite = ResiliencyTestSuite.all)
            assertThat(decision).isEqualTo(
                Decision.Execute(
                    context = original,
                    reasoning = Reasoning(mainReason = TestExecutionReason.HAS_EXAMPLE),
                    value = original,
                )
            )
        }

        @Test
        fun `newBasedOnWithDecision should execute with no example reasoning when scenario has no examples`() {
            val original = scenarioForNewBasedOnWithDecision(status = 200)
            val decision = original.newBasedOnWithDecision(strictMode = false, resiliencyTestSuite = ResiliencyTestSuite.all)
            assertThat(decision).isEqualTo(
                Decision.Execute(
                    value = original,
                    context = original,
                    reasoning = Reasoning(mainReason = TestExecutionReason.NO_EXAMPLE)
                )
            )
        }

        @Test
        fun `newBasedOnWithDecision should skip bad request scenarios without examples when resiliency suite is not all`() {
            val original = scenarioForNewBasedOnWithDecision(status = 400)
            val decision = original.newBasedOnWithDecision(strictMode = false, resiliencyTestSuite = ResiliencyTestSuite.positiveOnly)
            assertThat(decision).isEqualTo(
                Decision.Skip(
                    context = original,
                    reasoning = Reasoning(mainReason = TestSkipReason.GENERATIVE_DISABLED, otherReasons = listOf(TestSkipReason.EXAMPLES_REQUIRED))
                )
            )
        }

        @Test
        fun `newBasedOnWithDecision should return null for bad request scenarios without examples when resiliency suite is all`() {
            val original = scenarioForNewBasedOnWithDecision(status = 400)
            val decision = original.newBasedOnWithDecision(strictMode = false, resiliencyTestSuite = ResiliencyTestSuite.all)
            assertThat(decision).isEqualTo(null)
        }

        @Test
        fun `newBasedOnWithDecision should skip non 2xx and non 400 scenarios without examples with no examples reasoning`() {
            val original = scenarioForNewBasedOnWithDecision(status = 500)
            val decision = original.newBasedOnWithDecision(strictMode = false, resiliencyTestSuite = ResiliencyTestSuite.all)
            assertThat(decision).isEqualTo(
                Decision.Skip(
                    context = original,
                    reasoning = Reasoning(mainReason = TestSkipReason.EXAMPLES_REQUIRED)
                )
            )
        }

        @Test
        fun `newBasedOnWithDecision should execute bad request scenarios with examples`() {
            val original = exampleScenarioForNewBasedOnWithDecision(status = 400)
            val decision = original.newBasedOnWithDecision(strictMode = false, resiliencyTestSuite = ResiliencyTestSuite.positiveOnly)
            assertThat(decision).isEqualTo(
                Decision.Execute(
                    value = original,
                    context = original,
                    reasoning = Reasoning(mainReason = TestExecutionReason.HAS_EXAMPLE)
                )
            )
        }

        @Test
        fun `newBasedOnWithDecision should execute gherkin scenarios without examples even when status is non 2xx`() {
            val original = scenarioForNewBasedOnWithDecision(status = 500, isGherkinScenario = true)
            val decision = original.newBasedOnWithDecision(strictMode = false, resiliencyTestSuite = ResiliencyTestSuite.all)
            assertThat(decision).isEqualTo(
                Decision.Execute(
                    value = original,
                    context = original,
                    reasoning = Reasoning(mainReason = TestExecutionReason.NO_EXAMPLE)
                )
            )
        }

        @Test
        fun `newBasedOnWithDecision should skip 2xx scenarios without examples in strict mode`() {
            val original = scenarioForNewBasedOnWithDecision(status = 200)
            val decision = original.newBasedOnWithDecision(strictMode = true, resiliencyTestSuite = ResiliencyTestSuite.all)
            assertThat(decision).isEqualTo(
                Decision.Skip(
                    context = original,
                    reasoning = Reasoning(mainReason = TestSkipReason.EXAMPLES_REQUIRED_STRICT_MODE)
                )
            )
        }

        @Test
        fun `negativeBasedOnWithDecision should return examples required in strict mode for 400 response when resiliency is enabled`() {
            val original = scenarioForNewBasedOnWithDecision(status = 400)
            val decision = original.newBasedOnWithDecision(strictMode = true, resiliencyTestSuite = ResiliencyTestSuite.all)

            assertThat(decision).isInstanceOf(Decision.Skip::class.java); decision as Decision.Skip
            assertThat(decision.reasoning.mainReason).isEqualTo(TestSkipReason.EXAMPLES_REQUIRED_STRICT_MODE)
            assertThat(decision.reasoning.otherReasons).isEmpty()
        }

        @Test
        fun `negativeBasedOnWithDecision should return examples required in strict mode and resiliency disabled for 400 response`() {
            val original = scenarioForNewBasedOnWithDecision(status = 400)
            val decision = original.newBasedOnWithDecision(strictMode = true, resiliencyTestSuite = ResiliencyTestSuite.none)

            assertThat(decision).isInstanceOf(Decision.Skip::class.java); decision as Decision.Skip
            assertThat(decision.reasoning.mainReason).isEqualTo(TestSkipReason.GENERATIVE_DISABLED)
            assertThat(decision.reasoning.otherReasons).containsExactlyInAnyOrder(TestSkipReason.EXAMPLES_REQUIRED_STRICT_MODE)
        }

        private fun scenarioForNewBasedOnWithDecision(name: String = "scenario-name", method: String = "GET", status: Int = 200, examples: List<Examples> = emptyList(), isGherkinScenario: Boolean = false): Scenario {
            return Scenario(
                name = name,
                httpRequestPattern = HttpRequestPattern(method = method),
                httpResponsePattern = HttpResponsePattern(status = status),
                examples = examples,
                protocol = SpecmaticProtocol.HTTP,
                specType = SpecType.OPENAPI,
                isGherkinScenario = isGherkinScenario
            )
        }

        private fun exampleScenarioForNewBasedOnWithDecision(name: String = "scenario-name", status: Int = 200) = scenarioForNewBasedOnWithDecision(
            name = name,
            status = status,
            examples = listOf(Examples(listOf("id"), listOf(Row(mapOf("id" to "123")))))
        )
    }

    @Nested
    inner class FullApiDescriptionTests {
        @Test
        fun `fullApiDescription should return base description when no content types are declared`() {
            val scenario = scenarioForFullApiDescription()
            assertThat(scenario.fullApiDescription).isEqualTo("POST /products -> 201")
        }

        @Test
        fun `fullApiDescription should include request content type only`() {
            val scenario = scenarioForFullApiDescription(requestContentType = "application/json")
            assertThat(scenario.fullApiDescription).isEqualTo("POST /products -> 201 (requestContentType application/json)")
        }

        @Test
        fun `fullApiDescription should include response content type only`() {
            val scenario = scenarioForFullApiDescription(responseContentType = "application/xml")
            assertThat(scenario.fullApiDescription).isEqualTo("POST /products -> 201 (responseContentType application/xml)")
        }

        @Test
        fun `fullApiDescription should include request and response content types`() {
            val scenario = scenarioForFullApiDescription(requestContentType = "application/json", responseContentType = "application/xml")
            assertThat(scenario.fullApiDescription).isEqualTo("POST /products -> 201 (requestContentType application/json, responseContentType application/xml)")
        }

        @Test
        fun `fullApiDescription should prefer custom api description but include contentDescription`() {
            val scenario = scenarioForFullApiDescription(requestContentType = "application/json", responseContentType = "application/xml", customAPIDescription = "Create product")
            assertThat(scenario.fullApiDescription).startsWith("Create product").contains("requestContentType application/json").contains("responseContentType application/xml")
        }

        private fun scenarioForFullApiDescription(requestContentType: String? = null, responseContentType: String? = null, customAPIDescription: String? = null, ): Scenario {
            return Scenario(
                name = "content-types",
                specType = SpecType.OPENAPI,
                protocol = SpecmaticProtocol.HTTP,
                customAPIDescription = customAPIDescription,
                httpRequestPattern = HttpRequestPattern(method = "POST", httpPathPattern = buildHttpPathPattern("/products"), headersPattern = HttpHeadersPattern(contentType = requestContentType)),
                httpResponsePattern = HttpResponsePattern(status = 201, headersPattern = HttpHeadersPattern(contentType = responseContentType)),
            )
        }
    }

    @Nested
    inner class NegativeBasedOnWithDecisionTests {
        @Test
        fun `negativeBasedOnWithDecision should return null for non 2xx scenarios`() {
            val original = scenarioForNegativeBasedOnWithDecision(status = 400)
            val decision = original.negativeBasedOnWithDecision(responseExpectations = null, strictMode = false)
            assertThat(decision).isNull()
        }

        @Test
        fun `negativeBasedOnWithDecision should return null for 2xx scenarios without examples in strict mode`() {
            val original = scenarioForNegativeBasedOnWithDecision(status = 200)
            val decision = original.negativeBasedOnWithDecision(responseExpectations = null, strictMode = true)
            assertThat(decision).isNull()
        }

        @Test
        fun `negativeBasedOnWithDecision should execute negative generation for 2xx scenarios`() {
            val original = scenarioForNegativeBasedOnWithDecision(status = 200, examples = listOf(Examples(listOf("id"), listOf(Row(mapOf("id" to "123"))))))
            val decision = original.negativeBasedOnWithDecision(responseExpectations = null, strictMode = false)
            assertThat(decision).isEqualTo(
                Decision.Execute(
                    value = original.negativeBasedOn(null),
                    context = original,
                    reasoning = Reasoning(mainReason = TestExecutionReason.NEGATIVE_GENERATION_ENABLED)
                )
            )
        }

        @Test
        fun `negativeBasedOnWithDecision should execute negative generation even without examples when strict mode is false`() {
            val original = scenarioForNegativeBasedOnWithDecision(status = 200)
            val decision = original.negativeBasedOnWithDecision(responseExpectations = null, strictMode = false)
            assertThat(decision).isEqualTo(
                Decision.Execute(
                    value = original.negativeBasedOn(null),
                    context = original,
                    reasoning = Reasoning(mainReason = TestExecutionReason.NEGATIVE_GENERATION_ENABLED)
                )
            )
        }

        private fun scenarioForNegativeBasedOnWithDecision(name: String = "scenario-name", method: String = "GET", status: Int = 200, examples: List<Examples> = emptyList(), isGherkinScenario: Boolean = false): Scenario {
            return Scenario(
                name = name,
                httpRequestPattern = HttpRequestPattern(method = method),
                httpResponsePattern = HttpResponsePattern(status = status),
                examples = examples,
                protocol = SpecmaticProtocol.HTTP,
                specType = SpecType.OPENAPI,
                isGherkinScenario = isGherkinScenario
            )
        }
    }

    @Test
    fun `response with stub error should return a failure header`() {
        val scenario = Scenario(
            name = "test scenario",
            httpRequestPattern = HttpRequestPattern(method = "GET", httpPathPattern = HttpPathPattern.from("/")),
            httpResponsePattern = HttpResponsePattern(status = 200, body = JSONObjectPattern(mapOf("error" to StringPattern()))),
            protocol = SpecmaticProtocol.HTTP, specType = SpecType.OPENAPI,
        )

        val response = scenario.responseWithStubError("error")
        val jsonResponseBody = response.body as JSONObjectValue
        assertThat(jsonResponseBody.getString("error")).isEqualTo("error")
        assertThat(response.headers["X-Specmatic-Result"]).isEqualTo("failure")
    }
}
