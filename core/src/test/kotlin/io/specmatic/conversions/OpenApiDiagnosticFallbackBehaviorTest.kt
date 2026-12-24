package io.specmatic.conversions

import io.mockk.mockk
import io.mockk.verify
import io.specmatic.conversions.diagnostics.FALLBACK_APPLIED_PREFIX
import io.specmatic.core.log.LogStrategy
import io.specmatic.core.pattern.ContractException
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test

class OpenApiDiagnosticFallbackBehaviorTest {
    @Test
    fun `strict mode with warning only logs fallback hint with standard prefix`() {
        val logger = mockk<LogStrategy>(relaxed = true)
        val loggedMessages = mutableListOf<String>()

        OpenApiSpecification.fromYAML(
            specWithWarningOnly,
            "warning-strict.yaml",
            logger = logger,
            lenientMode = false,
        ).toFeature()

        verify(atLeast = 1) { logger.log(capture(loggedMessages)) }
        assertThat(loggedMessages.joinToString("\n"))
            .contains("""Required property "missingField" is not defined in properties""")
            .contains("""$FALLBACK_APPLIED_PREFIX Ignoring the missing "missingField" requirement.""")
            .doesNotContain("lenient mode")
    }

    @Test
    fun `lenient mode with warning only logs fallback hint without lenient wording in core`() {
        val logger = mockk<LogStrategy>(relaxed = true)
        val loggedMessages = mutableListOf<String>()

        OpenApiSpecification.fromYAML(
            specWithWarningOnly,
            "warning-lenient.yaml",
            logger = logger,
            lenientMode = true,
        ).toFeature()

        verify(atLeast = 1) { logger.log(capture(loggedMessages)) }
        assertThat(loggedMessages.joinToString("\n"))
            .contains("""Required property "missingField" is not defined in properties""")
            .contains("""$FALLBACK_APPLIED_PREFIX Ignoring the missing "missingField" requirement.""")
            .doesNotContain("lenient mode")
    }

    @Test
    fun `strict mode with recoverable error throws without fallback hint`() {
        val logger = mockk<LogStrategy>(relaxed = true)

        assertThatThrownBy {
            OpenApiSpecification.fromYAML(
                specWithRecoverableError,
                "error-strict.yaml",
                logger = logger,
                lenientMode = false,
            ).toFeature()
        }
            .isInstanceOf(ContractException::class.java)
            .hasMessageContaining("""Discriminator property "kind" is missing from schema "Cat"""")
            .hasMessageNotContaining(FALLBACK_APPLIED_PREFIX)
            .hasMessageNotContaining("lenient mode")
            .hasMessageNotContaining("""Leaving schema "Cat" without the "kind" discriminator constraint.""")
    }

    @Test
    fun `diagnostics returned by toFeatureLenient include fallback hint text without lenient wording`() {
        val logger = mockk<LogStrategy>(relaxed = true)

        val (_, diagnostics) = OpenApiSpecification.fromYAML(
            specWithRecoverableError,
            "error-lenient.yaml",
            logger = logger,
            lenientMode = true,
        ).toFeatureLenient()

        assertThat(diagnostics.reportString())
            .contains("""Discriminator property "kind" is missing from schema "Cat"""")
            .contains("""$FALLBACK_APPLIED_PREFIX Leaving schema "Cat" without the "kind" discriminator constraint.""")
            .doesNotContain("lenient mode")
    }

    private companion object {
        val specWithWarningOnly = """
            openapi: 3.0.0
            info:
              title: Warning Only API
              version: "1.0.0"
            paths:
              /items:
                get:
                  responses:
                    '200':
                      description: OK
                      content:
                        application/json:
                          schema:
                            type: object
                            required:
                              - missingField
                            properties:
                              id:
                                type: string
        """.trimIndent()

        val specWithRecoverableError = """
            openapi: 3.0.0
            info:
              title: Recoverable Error API
              version: "1.0.0"
            paths:
              /pets:
                get:
                  responses:
                    '200':
                      description: OK
                      content:
                        application/json:
                          schema:
                            ${'$'}ref: '#/components/schemas/Pet'
            components:
              schemas:
                Pet:
                  oneOf:
                    - ${'$'}ref: '#/components/schemas/Cat'
                  discriminator:
                    propertyName: kind
                    mapping:
                      cat: '#/components/schemas/Cat'
                Cat:
                  type: object
                  properties:
                    name:
                      type: string
        """.trimIndent()
    }
}
