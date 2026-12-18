package io.specmatic.conversions.diagnostics

import io.mockk.mockk
import io.mockk.verify
import io.specmatic.core.pattern.ContractException
import io.specmatic.core.Result
import io.specmatic.core.log.LogStrategy
import org.assertj.core.api.Assertions.assertThatCode
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource

class DefaultSpecificationDiagnosticHandlerTest {
    private val logger = mockk<LogStrategy>(relaxed = true)

    @ParameterizedTest
    @ValueSource(booleans = [false, true])
    fun `accepts successful conversion`(lenientMode: Boolean) {
        assertThatCode { DefaultSpecificationDiagnosticHandler.handle(Result.Success(), lenientMode, logger) }
            .doesNotThrowAnyException()
    }

    @ParameterizedTest
    @ValueSource(booleans = [false, true])
    fun `reports warnings and continues`(lenientMode: Boolean) {
        val warning = Result.Failure("warning", isPartial = true)
        assertThatCode { DefaultSpecificationDiagnosticHandler.handle(warning, lenientMode, logger) }
            .doesNotThrowAnyException()

        verify(exactly = 1) { logger.log(warning.reportString()) }
    }

    @ParameterizedTest
    @ValueSource(booleans = [false, true])
    fun `rejects errors`(lenientMode: Boolean) {
        assertThatThrownBy {
            DefaultSpecificationDiagnosticHandler.handle(Result.Failure("error"), lenientMode, logger)
        }.isInstanceOf(ContractException::class.java)
    }

    @ParameterizedTest
    @ValueSource(booleans = [false, true])
    fun `rejects mixed warnings and errors`(lenientMode: Boolean) {
        val mixed = Result.Failure.fromFailures(
            buildList {
                add(Result.Failure("warning", isPartial = true))
                add(Result.Failure("error"))
            }
        )

        assertThatThrownBy {
            DefaultSpecificationDiagnosticHandler.handle(mixed, lenientMode, logger)
        }.isInstanceOf(ContractException::class.java)
    }
}
