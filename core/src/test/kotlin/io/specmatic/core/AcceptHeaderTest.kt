package io.specmatic.core

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource

class AcceptHeaderTest {
    @Test
    fun `should match exact media type`() {
        assertThat(isResponseContentTypeAccepted("application/json", "application/json")).isTrue()
    }

    @Test
    fun `should support wildcard media type`() {
        assertThat(isResponseContentTypeAccepted("application/*", "application/json")).isTrue()
        assertThat(isResponseContentTypeAccepted("*/*", "application/json")).isTrue()
    }

    @Test
    fun `should support multiple accepted media types`() {
        assertThat(isResponseContentTypeAccepted("application/xml, application/json", "application/json")).isTrue()
    }

    @Test
    fun `should reject when none of accepted media types match`() {
        assertThat(isResponseContentTypeAccepted("application/xml, text/plain", "application/json")).isFalse()
    }

    @Test
    fun `should reject media type when q is zero`() {
        assertThat(isResponseContentTypeAccepted("application/json; q=0", "application/json")).isFalse()
    }

    @ParameterizedTest
    @CsvSource(
        "'application/json;q=0, */*;q=1', application/json, true",
        "'application/*;q=0, */*;q=1', application/json, true",
        "'application/json;q=0.2, application/*;q=0', application/json, true",
        "'application/json;q=0, application/xml;q=0.5', application/xml, true",
        "'application/json;q=0, application/xml;q=0.5', application/json, false",
        "'text/*;q=1, application/json;q=0.1', 'application/json; charset=utf-8', true",
        "'application/xml', application/json, false"
    )
    fun `matches media ranges with positive quality`(accept: String, contentType: String, accepted: Boolean) {
        assertThat(isResponseContentTypeAccepted(accept, contentType)).isEqualTo(accepted)
    }
}
