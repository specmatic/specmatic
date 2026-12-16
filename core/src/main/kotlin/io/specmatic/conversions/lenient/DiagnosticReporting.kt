package io.specmatic.conversions.lenient

import io.specmatic.core.FailureReport
import io.specmatic.core.MatchFailureDetails
import io.specmatic.core.Result
import io.specmatic.core.log.LogStrategy
import io.specmatic.core.pattern.ContractException

private const val ERRORS = "============================ Errors ============================="
private const val WARNINGS = "=========================== Warnings ============================"
private const val END = "================================================================="

private fun section(heading: String, text: String): String {
    return if (text.isBlank()) "" else "$heading\n\n$text"
}

internal fun Result.Failure.conversionReport(lenient: Boolean): String {
    val (warnings, errors) = toMatchFailureDetailList().partition { lenient || it.isPartial }
    fun render(heading: String, diagnostics: List<MatchFailureDetails>): String {
        if (diagnostics.isEmpty()) return ""
        return section(
            heading = heading,
            text = FailureReport(
                scenario = scenario,
                scenarioMessage = null,
                contractPath = contractPath,
                matchFailureDetailList = diagnostics,
            ).toText()
        )
    }

    val sections = listOf(render(ERRORS, errors), render(WARNINGS, warnings))
        .filter(String::isNotBlank)
    return if (sections.isEmpty()) "" else sections.joinToString("\n\n") + "\n\n$END"
}

internal fun <T> Result.returnLenientlyElseFail(logger: LogStrategy, lenient: Boolean, value: T): T {
    if (this !is Result.Failure) return value

    val report = conversionReport(lenient)
    if (lenient || isPartial) {
        if (report.isNotBlank()) logger.log(report)
        return value
    }

    throw ContractException(errorMessage = report)
}
