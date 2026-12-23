package io.specmatic.conversions.diagnostics

import io.specmatic.core.Result
import io.specmatic.core.log.LogStrategy
import java.util.ServiceLoader

// TODO: Move ownership of lenient recovery behind an SPI instead of delegating only the handling of the final result.
interface SpecificationDiagnosticHandler {
    fun handle(result: Result, lenientMode: Boolean, logger: LogStrategy)

    companion object {
        private val handler: SpecificationDiagnosticHandler by lazy {
            ServiceLoader.load(SpecificationDiagnosticHandler::class.java).firstOrNull() ?: DefaultSpecificationDiagnosticHandler
        }

        fun handle(result: Result, lenientMode: Boolean, logger: LogStrategy) {
            handler.handle(result, lenientMode, logger)
        }
    }
}
