package io.specmatic.conversions.diagnostics

import io.specmatic.core.log.LogStrategy

internal object DefaultSpecificationDiagnosticHandler : SpecificationDiagnosticHandler {
    override fun handle(diagnostics: SpecificationDiagnostics, lenientMode: Boolean, logger: LogStrategy) {
        if (!diagnostics.hasFailures()) return
        if (diagnostics.hasErrors()) {
            diagnostics.toResult().throwOnFailure()
        } else {
            logger.log(diagnostics.toResultWithFallbackHints().reportString())
        }
    }
}
