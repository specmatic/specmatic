package io.specmatic.conversions.diagnostics

import io.specmatic.core.Result
import io.specmatic.core.log.LogStrategy
import java.util.ServiceLoader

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
