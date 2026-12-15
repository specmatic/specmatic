package io.specmatic.conversions

import io.specmatic.core.HttpRequest
import io.specmatic.core.HttpResponse
import io.specmatic.mock.ScenarioStub
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test

class OperationIdentifierTest {
    @Test
    fun `projects URI paths and falls back to the stored path when it is not a valid URI`() {
        val paths = listOf("/a%2Fb", "/x?kind=1", "https://example.com/a", "/a b")

        val identifiers = paths.map { path ->
            OpenApiSpecification.OperationIdentifier(
                ScenarioStub(request = HttpRequest(method = "GET", path = path))
            )
        }

        assertThat(identifiers.map { it.requestPath }).containsExactly("/a/b", "/x", "/a", "/a b")
    }

    @Test
    fun `uses the whole partial request and response for operation identification`() {
        val scenarioStub = ScenarioStub(
            request = HttpRequest(method = "GET", path = "/outer", headers = mapOf("Content-Type" to "outer/type")),
            response = HttpResponse(status = 201, headers = mapOf("Content-Type" to "outer/type")),
            partial = ScenarioStub(
                request = HttpRequest(method = "POST", path = "/partial", headers = mapOf("cOnTeNt-TyPe" to "application/json; charset=utf-8")),
                response = HttpResponse(status = 415, headers = mapOf("content-type" to "text/plain; charset=utf-8")),
            ),
        )

        val identifier = OpenApiSpecification.OperationIdentifier(scenarioStub)

        assertThat(identifier.requestMethod).isEqualTo("POST")
        assertThat(identifier.requestPath).isEqualTo("/partial")
        assertThat(identifier.requestContentType).isEqualTo("application/json")
        assertThat(identifier.responseStatus).isEqualTo(415)
        assertThat(identifier.responseContentType).isEqualTo("text/plain")
    }

    @Test
    fun `uses empty method and path and zero status when selected values are absent`() {
        val identifier = OpenApiSpecification.OperationIdentifier(
            ScenarioStub(
                request = HttpRequest(method = "GET", path = "/outer"),
                response = HttpResponse(status = 200),
                partial = ScenarioStub(),
            )
        )

        assertThat(identifier.requestMethod).isEmpty()
        assertThat(identifier.requestPath).isEmpty()
        assertThat(identifier.responseStatus).isZero()
    }
}
