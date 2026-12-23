package io.specmatic.conversions.diagnostics

import io.specmatic.core.Result

const val FALLBACK_APPLIED_PREFIX = "Fallback applied:"

data class SpecificationDiagnosticEntry(
    val failure: Result.Failure,
    val fallbackHint: String? = null,
) {
    fun toFailureWithFallbackHint(prefix: String = FALLBACK_APPLIED_PREFIX): Result.Failure {
        val hint = fallbackHint?.trim()?.takeIf { it.isNotEmpty() } ?: return failure
        return failure.withAppendedMessage("$prefix $hint")
    }
}

class SpecificationDiagnostics(entries: List<SpecificationDiagnosticEntry>) {
    val entries: List<SpecificationDiagnosticEntry> = entries.toList()

    fun hasFailures(): Boolean = entries.isNotEmpty()

    fun hasErrors(): Boolean = entries.any { !it.failure.isPartial }

    /** Raw failures without fallback hints (used when aborting or inspecting diagnostics). */
    fun toResult(): Result {
        if (entries.isEmpty()) return Result.Success()
        return Result.fromFailures(entries.map { it.failure })
    }

    /** Failures with fallback hints prefixed for continuation. */
    fun toResultWithFallbackHints(prefix: String = FALLBACK_APPLIED_PREFIX): Result {
        if (entries.isEmpty()) return Result.Success()
        return Result.fromFailures(entries.map { it.toFailureWithFallbackHint(prefix) })
    }
}
