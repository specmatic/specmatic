package io.specmatic.core

import io.specmatic.core.pattern.ExactValuePattern
import io.specmatic.core.pattern.JSONObjectPattern
import io.specmatic.core.pattern.NumberPattern
import io.specmatic.core.pattern.Row
import io.specmatic.core.pattern.StringPattern
import io.specmatic.core.value.EmptyString
import io.specmatic.core.value.StringValue
import io.specmatic.license.core.SpecmaticProtocol
import io.specmatic.reporter.model.SpecType
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Nested
import org.junit.jupiter.api.Test

class AcceptResponseExpectationsTest {
    private val json = Scenario(
        name = "JSON",
        specType = SpecType.OPENAPI,
        specification = "products.yaml",
        protocol = SpecmaticProtocol.HTTP,
        httpRequestPattern = HttpRequestPattern(
            method = "GET",
            httpPathPattern = buildHttpPathPattern("/products"),
            headersPattern = HttpHeadersPattern(contentType = "application/json"),
        ),
        httpResponsePattern = HttpResponsePattern(
            status = 200,
            headersPattern = HttpHeadersPattern(contentType = "application/json"),
        ),
    )

    private val xml = json.copy(
        name = "XML",
        httpResponsePattern = json.httpResponsePattern.copy(
            headersPattern = HttpHeadersPattern(contentType = "application/xml"),
        ),
    )

    @Nested
    inner class CandidateAssociation {
        @Test
        fun `collects alternatives for the same operation status and request representation`() {
            val otherSpecification = xml.copy(specification = "other.yaml")
            val otherStatus = xml.copy(httpResponsePattern = xml.httpResponsePattern.copy(status = 201))
            val otherMethod = xml.copy(httpRequestPattern = xml.httpRequestPattern.copy(method = "POST"))
            val otherPath = xml.copy(
                httpRequestPattern = xml.httpRequestPattern.copy(
                    httpPathPattern = buildHttpPathPattern("/orders"),
                ),
            )
            val otherRequestType = xml.copy(
                httpRequestPattern = xml.httpRequestPattern.copy(
                    headersPattern = HttpHeadersPattern(contentType = "text/plain"),
                ),
            )

            val scenarios = listOf(json, xml, otherSpecification, otherPath, otherMethod, otherStatus, otherRequestType)
            val expectations = AcceptResponseExpectations(scenarios).forScenarioWithAccept(json, json, "*/*")

            assertThat(expectations?.defaultResponses).isEmpty()
            assertThat(expectations?.responsesByStatus?.get(200)).containsExactly(json, xml)
        }

        @Test
        fun `does not associate different SOAP operations sharing a path and status`() {
            val add = json.copy(
                protocol = SpecmaticProtocol.SOAP,
                httpRequestPattern = json.httpRequestPattern.copy(
                    method = "POST",
                    headersPattern = HttpHeadersPattern(
                        contentType = "text/xml",
                        pattern = mapOf("SOAPAction" to ExactValuePattern(StringValue("/addInventory"))),
                    ),
                ),
                httpResponsePattern = json.httpResponsePattern.copy(
                    headersPattern = HttpHeadersPattern(contentType = "text/xml"),
                ),
            )

            val get = add.copy(
                name = "Get inventory",
                httpRequestPattern = add.httpRequestPattern.copy(
                    headersPattern = HttpHeadersPattern(
                        contentType = "text/xml",
                        pattern = mapOf("SOAPAction" to ExactValuePattern(StringValue("/getInventory"))),
                    ),
                ),
            )

            assertThat(AcceptResponseExpectations(listOf(add, get))
                .forScenarioWithAccept(get, get, null))
                .isNull()
        }

        @Test
        fun `uses shared Accept compatibility for response candidates`() {
            val text = xml.copy(
                name = "Text",
                httpResponsePattern = xml.httpResponsePattern.copy(
                    headersPattern = HttpHeadersPattern(contentType = "text/plain"),
                ),
            )

            val expectations = AcceptResponseExpectations(listOf(json, xml, text))
                .forScenarioWithAccept(xml, xml, "application/json;q=0, */*;q=1")

            assertThat(expectations?.responsesByStatus?.get(200)?.map { it.name })
                .containsExactly("JSON", "XML", "Text")
        }

        @Test
        fun `only associates response representations accepted by the request`() {
            val text = json.copy(
                name = "Text",
                httpResponsePattern = json.httpResponsePattern.copy(
                    headersPattern = HttpHeadersPattern(contentType = "text/plain"),
                ),
            )

            val expectations = AcceptResponseExpectations(listOf(json, xml, text))
                .forScenarioWithAccept(json, json, "application/json, application/xml")

            assertThat(expectations?.responsesByStatus?.get(200)?.map { it.name })
                .containsExactly("JSON", "XML")
        }

        @Test
        fun `applies the originating request attribute selection to every candidate`() {
            val originating = json.copy(
                attributeSelectionPattern = AttributeSelectionPattern(queryParamKey = "fields", defaultFields = emptyList()),
                httpResponsePattern = json.httpResponsePattern.copy(
                    body = JSONObjectPattern(mapOf("id" to NumberPattern(), "name" to StringPattern())),
                ),
            )
            val alternative = originating.copy(
                name = "JSON alternative",
                httpResponsePattern = originating.httpResponsePattern.copy(
                    headersPattern = HttpHeadersPattern(contentType = "application/vnd.product+json"),
                ),
            )
            val generated = originating.copy(
                exampleRow = Row(
                    requestExample = HttpRequest(
                        method = "GET",
                        path = "/products",
                        queryParams = QueryParameters(mapOf("fields" to "id")),
                    ),
                ),
            )

            val candidates = AcceptResponseExpectations(listOf(originating, alternative))
                .forScenarioWithAccept(originating, generated, "*/*")
                ?.responsesByStatus
                ?.get(200)

            assertThat(candidates).hasSize(2).allSatisfy { candidate ->
                assertThat((candidate.httpResponsePattern.body as JSONObjectPattern).pattern.keys)
                    .containsExactly("id")
            }
        }

        @Test
        fun `does not attach a delegate for a single representation`() {
            assertThat(AcceptResponseExpectations(listOf(json))
                .forScenarioWithAccept(json, json, null))
                .isNull()
        }

    }

    @Nested
    inner class AuthoredResponses {
        @Test
        fun `does not associate alternatives when a response example only declares a status`() {
            val generated = json.copy(
                exampleRow = Row(
                    responseExample = HttpResponse(status = 200, headers = emptyMap(), body = EmptyString),
                ),
            )

            assertThat(AcceptResponseExpectations(listOf(json, xml))
                .forScenarioWithAccept(json, generated, "*/*"))
                .isNull()
        }

        @Test
        fun `does not attach a delegate to an authored response example`() {
            val generated = json.copy(
                exampleRow = Row(
                    responseExample = HttpResponse(
                        status = 200,
                        body = EmptyString,
                        headers = mapOf(CONTENT_TYPE to "application/json"),
                    ),
                ),
            )

            assertThat(AcceptResponseExpectations(listOf(json, xml))
                .forScenarioWithAccept(json, generated, "*/*"))
                .isNull()
        }

        @Test
        fun `does not attach a delegate without a declared response content type`() {
            val noContentType = json.copy(httpResponsePattern = json.httpResponsePattern.copy(headersPattern = HttpHeadersPattern()))
            assertThat(AcceptResponseExpectations(listOf(noContentType, xml))
                .forScenarioWithAccept(noContentType, noContentType, null))
                .isNull()
        }
    }
}
