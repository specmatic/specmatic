package io.specmatic.core

import io.specmatic.core.pattern.NumberPattern
import io.specmatic.core.pattern.StringPattern
import io.specmatic.core.value.NumberValue
import io.specmatic.core.value.StringValue
import io.specmatic.license.core.SpecmaticProtocol
import io.specmatic.reporter.model.SpecType
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Nested
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource

class ResponseExpectationsTest {
    @Nested
    inner class SupportsStatus {
        @Test
        fun `should return true when bad request status exists`() {
            val responseExpectations = ResponseExpectations(responsesByStatus = mapOf(400 to listOf(scenario(status = 400, contentType = "application/json"))))
            assertThat(responseExpectations.supportsStatus("400")).isTrue()
        }

        @Test
        fun `should return false for non numeric status when default response exists`() {
            val responseExpectations = ResponseExpectations(defaultResponses = listOf(scenario(status = DEFAULT_RESPONSE_CODE, contentType = "application/json")))
            assertThat(responseExpectations.supportsStatus("invalid")).isFalse()
        }

        @Test
        fun `should return false when status absent and no default response exists`() {
            val responseExpectations = ResponseExpectations(responsesByStatus = mapOf(401 to listOf(scenario(status = 401, contentType = "application/json"))))
            assertThat(responseExpectations.supportsStatus("400")).isFalse()
        }

        @ParameterizedTest
        @CsvSource("400, false", "401, true")
        fun `default response should only support undeclared statuses`(status: String, expected: Boolean) {
            val responseExpectations = ResponseExpectations(
                defaultResponses = listOf(
                    scenario(
                        status = DEFAULT_RESPONSE_CODE,
                        contentType = "application/json",
                        explicitlyDefinedStatuses = setOf(400),
                    )
                )
            )

            assertThat(responseExpectations.supportsStatus(status)).isEqualTo(expected)
        }
    }

    @Nested
    inner class SupportsResponseContentType {
        @Test
        fun `should return true when bad request response content type exists`() {
            val responseExpectations = ResponseExpectations(responsesByStatus = mapOf(400 to listOf(scenario(status = 400, contentType = "application/json"))))
            assertThat(responseExpectations.supportsResponseContentType("application/json")).isTrue()
        }

        @Test
        fun `should return true when default response content type exists`() {
            val responseExpectations = ResponseExpectations(defaultResponses = listOf(scenario(status = DEFAULT_RESPONSE_CODE, contentType = "application/problem+json")))
            assertThat(responseExpectations.supportsResponseContentType("application/problem+json")).isTrue()
        }

        @Test
        fun `should return false when response content type absent across bad request and default responses`() {
            val responseExpectations = ResponseExpectations(
                responsesByStatus = mapOf(400 to listOf(scenario(status = 400, contentType = "application/xml"))),
                defaultResponses = listOf(scenario(status = DEFAULT_RESPONSE_CODE, contentType = "text/plain"))
            )

            assertThat(responseExpectations.supportsResponseContentType("application/json")).isFalse()
        }
    }

    @Nested
    inner class Matches {
        @Test
        fun `should fail when no matching or fallback response exists`() {
            val responseExpectations = ResponseExpectations()
            val result = responseExpectations.matches(httpResponse(status = 400, contentType = "application/json"), Resolver())

            assertThat(result).isInstanceOf(Result.Failure::class.java)
            assertThat((result as Result.Failure).message)
                .isEqualTo("No matching or default response found for status 400.")
        }

        @Test
        fun `should return success without partial when matching same status scenario is found`() {
            val matchingScenario = scenario(status = 400, contentType = "application/json")
            val responseExpectations = ResponseExpectations(responsesByStatus = mapOf(400 to listOf(matchingScenario)))
            val result = responseExpectations.matches(httpResponse(status = 400, contentType = "application/json"), Resolver())

            assertThat(result).isInstanceOf(Result.Success::class.java)
            assertThat((result as Result.Success).partialSuccessMessage).isNull()
        }

        @Test
        fun `should return partial success when default response matches`() {
            val defaultScenario = scenario(status = DEFAULT_RESPONSE_CODE, contentType = "application/json")
            val responseExpectations = ResponseExpectations(defaultResponses = listOf(defaultScenario))
            val result = responseExpectations.matches(httpResponse(status = 499, contentType = "application/json"), Resolver())

            assertThat(result).isInstanceOf(Result.Success::class.java)
            assertThat((result as Result.Success).partialSuccessMessage)
                .isEqualTo("The response matched the default response, but the contract should declare a 499 response.")
        }

        @Test
        fun `should not select default response for an explicitly defined status`() {
            val defaultScenario = scenario(status = DEFAULT_RESPONSE_CODE, contentType = "application/json", explicitlyDefinedStatuses = setOf(400))
            val responseExpectations = ResponseExpectations(defaultResponses = listOf(defaultScenario))
            val result = responseExpectations.matches(httpResponse(status = 400, contentType = "application/json"), Resolver())
            assertThat(result).isInstanceOf(Result.Failure::class.java)
            assertThat((result as Result.Failure).message)
                .isEqualTo("No matching or default response found for status 400.")
        }

        @Test
        fun `should return failure when default scenario is selected but response validation fails`() {
            val defaultScenario = scenario(status = 404, contentType = "application/json")
            val responseExpectations = ResponseExpectations(defaultResponses = listOf(defaultScenario))
            val result = responseExpectations.matches(httpResponse(status = 499, contentType = "application/json"), Resolver())
            assertThat(result).isInstanceOf(Result.Failure::class.java)
        }

        @Test
        fun `should fail with content type mismatch when first same status fallback is selected`() {
            val responseExpectations = ResponseExpectations(
                responsesByStatus = mapOf(
                    400 to listOf(
                        scenario(status = 400, contentType = "text/plain", name = "first-same-status"),
                        scenario(status = 400, contentType = "application/xml", name = "second-same-status")
                    )
                ),
            )

            val result = responseExpectations.matches(httpResponse(status = 400, contentType = "application/json"), Resolver())
            assertThat(result).isInstanceOf(Result.Failure::class.java)
            assertThat((result as Result.Failure).hasReason(FailureReason.ContentTypeMismatch)).isTrue()
        }

        @Test
        fun `should fail with status mismatch when other status content type match is selected`() {
            val responseExpectations = ResponseExpectations(
                responsesByStatus = mapOf(
                    401 to listOf(scenario(status = 401, contentType = "application/json", name = "other-status-content-match"))
                ),
            )

            val result = responseExpectations.matches(httpResponse(status = 400, contentType = "application/json"), Resolver())
            assertThat(result).isInstanceOf(Result.Failure::class.java)
            assertThat((result as Result.Failure).hasReason(FailureReason.StatusMismatch)).isTrue()
        }

        @Test
        fun `should fail with content type mismatch when first default fallback is selected`() {
            val responseExpectations = ResponseExpectations(
                responsesByStatus = mapOf(401 to listOf(scenario(status = 401, contentType = "application/pdf", name = "other-status"))),
                defaultResponses = listOf(
                    scenario(status = DEFAULT_RESPONSE_CODE, contentType = "application/xml", name = "first-default"),
                    scenario(status = DEFAULT_RESPONSE_CODE, contentType = "text/plain", name = "second-default")
                )
            )

            val result = responseExpectations.matches(httpResponse(status = 400, contentType = "application/json"), Resolver())
            assertThat(result).isInstanceOf(Result.Failure::class.java)
            assertThat((result as Result.Failure).hasReason(FailureReason.ContentTypeMismatch)).isTrue()
        }

        @Test
        fun `should fail with status mismatch when first other status fallback is selected`() {
            val responseExpectations = ResponseExpectations(
                responsesByStatus = mapOf(
                    401 to listOf(scenario(status = 401, contentType = "application/xml", name = "first-other-status")),
                    402 to listOf(scenario(status = 402, contentType = "text/plain", name = "second-other-status"))
                ),
            )

            val result = responseExpectations.matches(httpResponse(status = 400, contentType = "application/json"), Resolver())
            assertThat(result).isInstanceOf(Result.Failure::class.java)
            assertThat((result as Result.Failure).hasReason(FailureReason.StatusMismatch)).isTrue()
        }
    }

    @Nested
    inner class PositiveRepresentations {
        private val json = scenario(status = 200, contentType = "application/json").let {
            it.copy(httpResponsePattern = it.httpResponsePattern.copy(body = NumberPattern()))
        }

        private val xml = scenario(status = 200, contentType = "application/xml").let {
            it.copy(httpResponsePattern = it.httpResponsePattern.copy(body = StringPattern()))
        }

        private val expectations = ResponseExpectations(responsesByStatus = mapOf(200 to listOf(json, xml)))

        @Test
        fun `validates the body of the selected representation`() {
            val response = HttpResponse(200, headers = mapOf(CONTENT_TYPE to "application/xml"), body = StringValue("product"))

            assertThat(expectations.matches(response, Resolver()).isSuccess()).isTrue()
            assertThat(expectations.updateScenarioWithResponse(response, json).httpResponsePattern).isEqualTo(xml.httpResponsePattern)
        }

        @Test
        fun `rejects a body belonging to another representation`() {
            val response = HttpResponse(200, headers = mapOf(CONTENT_TYPE to "application/json"), body = StringValue("product"))

            assertThat(expectations.matches(response, Resolver()).isSuccess()).isFalse()
        }

        @Test
        fun `rejects an undeclared content type even when the body matches the fallback`() {
            val response = HttpResponse(200, headers = mapOf(CONTENT_TYPE to "text/plain"), body = NumberValue(10))

            val result = expectations.matches(response, Resolver())
            assertThat(result.isSuccess()).isFalse()
            assertThat((result as Result.Failure).hasReason(FailureReason.ContentTypeMismatch)).isTrue()
        }

        @Test
        fun `rejects an unexpected status even when the representation matches`() {
            val response = HttpResponse(201, headers = mapOf(CONTENT_TYPE to "application/xml"), body = StringValue("product"))

            val result = expectations.matches(response, Resolver())
            assertThat(result.isSuccess()).isFalse()
            assertThat((result as Result.Failure).hasReason(FailureReason.StatusMismatch)).isTrue()
        }
    }

    @Nested
    inner class UpdateScenarioWithResponse {
        @Test
        fun `should choose same status and content type first`() {
            val target = scenario(status = 400, contentType = "application/json", name = "same-status-and-content-type")
            val nonMatchingSameStatus = scenario(status = 400, contentType = "text/plain", name = "same-status-non-matching-content")
            val responseExpectations = ResponseExpectations(
                responsesByStatus = mapOf(400 to listOf(nonMatchingSameStatus, target)),
                defaultResponses = listOf(scenario(status = DEFAULT_RESPONSE_CODE, contentType = "application/json", name = "default"))
            )

            val updated = responseExpectations.updateScenarioWithResponse(
                httpResponse(status = 400, contentType = "application/json"),
                scenario(status = 201, contentType = "application/xml", name = "input")
            )

            assertThat(updated.statusInDescription).isEqualTo("400")
            assertThat(updated.httpResponsePattern).isEqualTo(target.httpResponsePattern)
        }

        @Test
        fun `should choose default and content type when same status content type does not match`() {
            val responseExpectations = ResponseExpectations(
                responsesByStatus = mapOf(400 to listOf(scenario(status = 400, contentType = "text/plain", name = "same-status"))),
                defaultResponses = listOf(scenario(status = DEFAULT_RESPONSE_CODE, contentType = "application/json", name = "default"))
            )

            val updated = responseExpectations.updateScenarioWithResponse(
                httpResponse(status = 400, contentType = "application/json"),
                scenario(status = 201, contentType = "application/xml", name = "input")
            )

            assertThat(updated.statusInDescription).isEqualTo(DEFAULT_RESPONSE_CODE.toString())
        }

        @Test
        fun `should choose first same status when no content type matches`() {
            val firstSameStatus = scenario(status = 400, contentType = "text/plain", name = "first-same-status")
            val responseExpectations = ResponseExpectations(
                responsesByStatus = mapOf(400 to listOf(firstSameStatus, scenario(status = 400, contentType = "application/xml", name = "second-same-status"))),
                defaultResponses = listOf(scenario(status = DEFAULT_RESPONSE_CODE, contentType = "application/json", name = "default"))
            )

            val updated = responseExpectations.updateScenarioWithResponse(
                httpResponse(status = 400, contentType = "application/pdf"),
                scenario(status = 201, contentType = "application/xml", name = "input")
            )

            assertThat(updated.statusInDescription).isEqualTo("400")
            assertThat(updated.httpResponsePattern).isEqualTo(firstSameStatus.httpResponsePattern)
        }

        @Test
        fun `should choose other status and content type when same status absent`() {
            val otherStatusMatch = scenario(status = 401, contentType = "application/json", name = "other-status-match")
            val responseExpectations = ResponseExpectations(responsesByStatus = mapOf(401 to listOf(otherStatusMatch)))
            val updated = responseExpectations.updateScenarioWithResponse(
                httpResponse(status = 400, contentType = "application/json"),
                scenario(status = 201, contentType = "application/xml", name = "input")
            )

            assertThat(updated.statusInDescription).isEqualTo("401")
            assertThat(updated.httpResponsePattern).isEqualTo(otherStatusMatch.httpResponsePattern)
        }

        @Test
        fun `should choose first default when no content type matches and same status absent`() {
            val firstDefault = scenario(status = DEFAULT_RESPONSE_CODE, contentType = "application/xml", name = "first-default")
            val secondDefault = scenario(status = DEFAULT_RESPONSE_CODE, contentType = "text/plain", name = "second-default")

            val responseExpectations = ResponseExpectations(
                responsesByStatus = mapOf(401 to listOf(scenario(status = 401, contentType = "application/pdf", name = "other-status"))),
                defaultResponses = listOf(firstDefault, secondDefault)
            )

            val updated = responseExpectations.updateScenarioWithResponse(
                httpResponse(status = 400, contentType = "application/json"),
                scenario(status = 201, contentType = "application/xml", name = "input")
            )

            assertThat(updated.statusInDescription).isEqualTo(DEFAULT_RESPONSE_CODE.toString())
            assertThat(updated.httpResponsePattern).isEqualTo(firstDefault.httpResponsePattern)
        }

        @Test
        fun `should choose first other status when no content type matches and no default exists`() {
            val firstOtherStatus = scenario(status = 401, contentType = "application/xml", name = "first-other")
            val secondOtherStatus = scenario(status = 402, contentType = "text/plain", name = "second-other")
            val responseExpectations = ResponseExpectations(responsesByStatus = mapOf(401 to listOf(firstOtherStatus), 402 to listOf(secondOtherStatus)))

            val updated = responseExpectations.updateScenarioWithResponse(
                httpResponse(status = 400, contentType = "application/json"),
                scenario(status = 201, contentType = "application/xml", name = "input")
            )

            assertThat(updated.statusInDescription).isEqualTo("401")
            assertThat(updated.httpResponsePattern).isEqualTo(firstOtherStatus.httpResponsePattern)
        }

        @Test
        fun `should return original scenario when no candidates exist`() {
            val responseExpectations = ResponseExpectations()
            val inputScenario = scenario(status = 201, contentType = "application/json", name = "input")
            val updated = responseExpectations.updateScenarioWithResponse(httpResponse(status = 400, contentType = "application/json"), inputScenario)
            assertThat(updated).isEqualTo(inputScenario)
        }

        @Test
        fun `should use the configured fallback when response content type is blank`() {
            val originating = scenario(status = 200, contentType = "application/json", name = "originating")
            val alternative = scenario(status = 200, contentType = "application/xml", name = "alternative")
            val responseExpectations = ResponseExpectations(
                fallbackScenario = originating,
                responsesByStatus = mapOf(200 to listOf(originating, alternative)),
            )

            val updated = responseExpectations.updateScenarioWithResponse(
                scenario = originating,
                httpResponse = HttpResponse(status = 200, headers = mapOf(CONTENT_TYPE to " ")),
            )

            assertThat(updated.name).isEqualTo("originating")
        }
    }

    private fun scenario(
        status: Int,
        contentType: String,
        name: String = "scenario-$status",
        explicitlyDefinedStatuses: Set<Int> = emptySet()
    ) =
        Scenario(
            name = name,
            specType = SpecType.OPENAPI,
            protocol = SpecmaticProtocol.HTTP,
            httpRequestPattern = HttpRequestPattern(),
            httpResponsePattern = HttpResponsePattern(
                status = status,
                explicitlyDefinedStatuses = explicitlyDefinedStatuses,
                headersPattern = HttpHeadersPattern(contentType = contentType),
            ),
        )

    private fun httpResponse(status: Int, contentType: String): HttpResponse {
        return HttpResponse(status = status, headers = mapOf("Content-Type" to contentType))
    }
}
