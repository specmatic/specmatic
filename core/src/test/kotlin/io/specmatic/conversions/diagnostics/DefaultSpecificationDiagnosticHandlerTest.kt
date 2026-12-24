package io.specmatic.conversions.diagnostics

import io.mockk.mockk
import io.mockk.verify
import io.specmatic.conversions.lenient.DiagnosticCollector
import io.specmatic.core.Result
import io.specmatic.core.log.LogStrategy
import io.specmatic.core.pattern.ContractException
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatCode
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource

class DefaultSpecificationDiagnosticHandlerTest {
    private val logger = mockk<LogStrategy>(relaxed = true)

    @ParameterizedTest
    @ValueSource(booleans = [false, true])
    fun `accepts empty diagnostics without logging`(lenientMode: Boolean) {
        val diagnostics = SpecificationDiagnostics(emptyList())

        assertThatCode { DefaultSpecificationDiagnosticHandler.handle(diagnostics, lenientMode, logger) }
            .doesNotThrowAnyException()

        verify(exactly = 0) { logger.log(any<String>()) }
    }

    @ParameterizedTest
    @ValueSource(booleans = [false, true])
    fun `logs warnings with fallback applied prefix and continues without lenient wording`(lenientMode: Boolean) {
        val diagnostics = SpecificationDiagnostics(
            listOf(SpecificationDiagnosticEntry(Result.Failure("missing property", isPartial = true), "Ignoring it."))
        )

        assertThatCode { DefaultSpecificationDiagnosticHandler.handle(diagnostics, lenientMode, logger) }
            .doesNotThrowAnyException()

        verify(exactly = 1) {
            logger.log(match<String> {
                it.contains("missing property") &&
                    it.contains("$FALLBACK_APPLIED_PREFIX Ignoring it.") &&
                    !it.contains("lenient mode")
            })
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = [false, true])
    fun `throws without fallback hint when encountering errors`(lenientMode: Boolean) {
        val diagnostics = SpecificationDiagnostics(
            listOf(SpecificationDiagnosticEntry(Result.Failure("fatal conversion error"), "Would use fallback."))
        )

        assertThatThrownBy {
            DefaultSpecificationDiagnosticHandler.handle(diagnostics, lenientMode, logger)
        }
            .isInstanceOf(ContractException::class.java)
            .hasMessageContaining("fatal conversion error")
            .hasMessageNotContaining(FALLBACK_APPLIED_PREFIX)
            .hasMessageNotContaining("lenient mode")
    }

    @ParameterizedTest
    @ValueSource(booleans = [false, true])
    fun `throws without fallback hints on either entry when warnings and errors are mixed`(lenientMode: Boolean) {
        val diagnostics = SpecificationDiagnostics(
            listOf(
                SpecificationDiagnosticEntry(Result.Failure("warning message", isPartial = true), "Warning fallback."),
                SpecificationDiagnosticEntry(Result.Failure("error message"), "Error fallback."),
            )
        )

        assertThatThrownBy {
            DefaultSpecificationDiagnosticHandler.handle(diagnostics, lenientMode, logger)
        }
            .isInstanceOf(ContractException::class.java)
            .hasMessageContaining("warning message")
            .hasMessageContaining("error message")
            .hasMessageNotContaining("Warning fallback.")
            .hasMessageNotContaining("Error fallback.")
            .hasMessageNotContaining(FALLBACK_APPLIED_PREFIX)
            .hasMessageNotContaining("lenient mode")
    }

    @Test
    fun `leaves entries without fallback hint unchanged when continuing`() {
        val diagnostics = SpecificationDiagnostics(
            listOf(SpecificationDiagnosticEntry(Result.Failure("warning without hint", isPartial = true)))
        )

        DefaultSpecificationDiagnosticHandler.handle(diagnostics, lenientMode = false, logger)

        verify(exactly = 1) {
            logger.log(match<String> {
                it.contains("warning without hint") &&
                    !it.contains(FALLBACK_APPLIED_PREFIX) &&
                    !it.contains("lenient mode")
            })
        }
    }

    @Test
    fun `does not deduplicate entries with identical failure message but distinct fallback hints`() {
        val collector = DiagnosticCollector()
        val failure = Result.Failure("duplicate message", isPartial = true)

        collector.record(failure, "First fallback.")
        collector.record(failure, "Second fallback.")

        val diagnostics = collector.toDiagnostics()
        assertThat(diagnostics.entries).hasSize(2)
        assertThat(diagnostics.toResultWithFallbackHints().reportString())
            .contains("$FALLBACK_APPLIED_PREFIX First fallback.")
            .contains("$FALLBACK_APPLIED_PREFIX Second fallback.")
    }

    @Test
    fun `preserves original failure metadata without mutating raw entry failure`() {
        val original = Result.Failure("bad value", breadCrumb = "components.schemas.Item", isPartial = true)
        val entry = SpecificationDiagnosticEntry(original, "Using default value.")

        val rendered = entry.toFailureWithFallbackHint()

        assertThat(original.message).isEqualTo("bad value")
        assertThat(rendered.message).isEqualTo("bad value\n$FALLBACK_APPLIED_PREFIX Using default value.")
        assertThat(rendered.breadCrumb).isEqualTo("components.schemas.Item")
        assertThat(rendered.isPartial).isTrue()
    }

    @Test
    fun `appends fallback hint after original diagnostic message for breadcrumb wrapped failures`() {
        val original = Result.Failure("missing discriminator", isPartial = true)
        val wrapped = original.breadCrumb("components.schemas.Pet").breadCrumb("discriminator")
        val entry = SpecificationDiagnosticEntry(wrapped, "Keeping schema unchanged.")

        val rendered = entry.toFailureWithFallbackHint()
        val report = rendered.reportString()

        assertThat(wrapped.message).isEmpty()
        assertThat(rendered.message).isEmpty()
        assertThat(original.message).isEqualTo("missing discriminator")
        assertThat(report).contains("    missing discriminator\n    $FALLBACK_APPLIED_PREFIX Keeping schema unchanged.")
        assertThat(report.indexOf("missing discriminator"))
            .isLessThan(report.indexOf("$FALLBACK_APPLIED_PREFIX Keeping schema unchanged."))
    }

    @Test
    fun `appends fallback hint to diagnostic message rather than nested cause when message is non empty`() {
        val nestedCause = Result.Failure("root exception")
        val diagnostic = Result.Failure(message = "Failed to convert schema", cause = nestedCause, isPartial = true)
        val entry = SpecificationDiagnosticEntry(diagnostic, "Defaulting to any schema.")

        val rendered = entry.toFailureWithFallbackHint()

        assertThat(rendered.message).isEqualTo("Failed to convert schema\n$FALLBACK_APPLIED_PREFIX Defaulting to any schema.")
        assertThat(rendered.cause?.message).isEqualTo("root exception")
        assertThat(diagnostic.message).isEqualTo("Failed to convert schema")
    }
}
