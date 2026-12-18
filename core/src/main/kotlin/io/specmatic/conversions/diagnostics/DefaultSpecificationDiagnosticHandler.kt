package io.specmatic.conversions.diagnostics

import io.specmatic.core.Result
import io.specmatic.core.log.LogStrategy

internal object DefaultSpecificationDiagnosticHandler : SpecificationDiagnosticHandler {
    override fun handle(result: Result, lenientMode: Boolean, logger: LogStrategy) {
        when (result) {
            is Result.Success -> Unit
            is Result.Failure -> if (result.isPartial) {
                logger.log(result.reportString())
            } else {
                result.throwOnFailure()
            }
        }
    }
}
