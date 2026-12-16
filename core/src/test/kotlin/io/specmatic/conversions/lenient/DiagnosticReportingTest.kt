package io.specmatic.conversions.lenient

import io.specmatic.conversions.OpenApiSpecification
import io.specmatic.core.Result
import io.specmatic.core.log.LogStrategy
import io.specmatic.core.log.Verbose
import io.specmatic.core.pattern.ContractException
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

class DiagnosticReportingTest {
    private val messages = mutableListOf<String>()
    private val logger = object : LogStrategy by Verbose() {
        override fun log(msg: String) { messages.add(msg) }
    }

    private fun failure(message: String, warning: Boolean = false): Result.Failure {
        return Result.Failure(message = message, breadCrumb = "paths.$message", isPartial = warning)
    }

    @Test
    fun `success returns without logging`() {
        assertThat(Result.Success().returnLenientlyElseFail(logger, true, 42)).isEqualTo(42)
        assertThat(messages).isEmpty()
    }

    @Test
    fun `warnings return and log once in strict mode`() {
        val warning = failure("warning", true)
        assertThat(warning.returnLenientlyElseFail(logger, false, 42)).isEqualTo(42)
        assertThat(messages).containsExactly(warning.conversionReport(false))
        assertThat(messages.single()).contains("Warnings", "paths.warning").doesNotContain("Errors")
        assertThat(messages.single()).endsWith("=================================================================")
        assertThat(messages.single().windowed(65).count { it == "=================================================================" }).isEqualTo(1)
    }

    @Test
    fun `errors throw without logging`() {
        val exception = assertThrows<ContractException> { failure("error").returnLenientlyElseFail(logger, false, 42) }
        assertThat(exception.message).contains("Errors").doesNotContain("Warnings")
        assertThat(exception.breadCrumb).isEmpty()
        assertThat(exception.message).contains("paths.error", "error")
        assertThat(exception.report()).contains("paths.error", "error")
        assertThat(messages).isEmpty()
    }

    @Test
    fun `strict mixed nested results retain context and order without logging twice`() {
        val result = Result.Failure.fromFailures(listOf(
            failure("warning1", true),
            Result.Failure.fromFailures(listOf(failure("error1"), failure("warning2", true))),
            failure("error2")
        )).breadCrumb("outer")

        val report = result.conversionReport(false)
        val errors = report.substringBefore("Warnings")
        val warnings = report.substringAfter("Warnings")

        assertThat(messages).isEmpty()
        assertThat(errors).containsSubsequence("outer.paths.error1", "outer.paths.error2")
        assertThat(errors).doesNotContain("warning1", "warning2")
        assertThat(warnings).containsSubsequence("outer.paths.warning1", "outer.paths.warning2")
        assertThat(report).endsWith("=================================================================")
        assertThat(report.windowed(65).count { it == "=================================================================" }).isEqualTo(1)
        assertThatThrownBy { result.returnLenientlyElseFail(logger, false, 42) }
            .isInstanceOf(ContractException::class.java).hasMessage(report)
    }

    @Test
    fun `lenient mixed results return and log everything as warnings`() {
        val result = Result.Failure.fromFailures(listOf(failure("warning", true), failure("error")))
        assertThat(result.returnLenientlyElseFail(logger, true, 42)).isEqualTo(42)
        assertThat(messages).containsExactly(result.conversionReport(true))
        assertThat(messages.single()).contains("Warnings").containsSubsequence("paths.error", "paths.warning").doesNotContain("Errors")
    }

    @Test
    fun `OpenAPI conversion reports recovered length constraints once`() {
        val spec = """
        openapi: 3.0.3
        info: {title: Test, version: '1'}
        paths:
          /names:
            get:
              responses:
                '200':
                  description: OK
                  content:
                    application/json:
                      schema: {type: string, maxLength: 4194305}
        """.trimIndent()

        val specification = OpenApiSpecification.fromYAML(spec, "test.yaml", logger = logger)
        messages.clear()
        assertThat(specification.toFeature().scenarios).hasSize(1)

        val reports = messages.filter { it.contains("=========================== Warnings ============================") }
        assertThat(reports).hasSize(1)
        assertThat(reports.single()).contains("maxLength", "4194305").doesNotContain("Errors")
    }

    @Test
    fun `sectioning uses individual details even for identical messages`() {
        val result = Result.Failure.fromFailures(listOf(failure("same", true), failure("same")))
        val report = result.conversionReport(false)
        assertThat(report).contains("Errors", "Warnings")
        assertThat(report).endsWith("=================================================================")
        assertThat(report.windowed(65).count { it == "=================================================================" }).isEqualTo(1)
    }

    @Test
    fun `empty diagnostic failure renders no section or separator`() {
        assertThat(Result.Failure.empty().conversionReport(lenient = false)).isEmpty()
        assertThat(Result.Failure.empty().conversionReport(lenient = true)).isEmpty()
    }
}
