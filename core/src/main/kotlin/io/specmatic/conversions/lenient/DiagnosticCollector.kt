package io.specmatic.conversions.lenient

import io.specmatic.conversions.diagnostics.SpecificationDiagnosticEntry
import io.specmatic.conversions.diagnostics.SpecificationDiagnostics
import io.specmatic.core.Result

class DiagnosticCollector {
    private val entries = mutableListOf<SpecificationDiagnosticEntry>()

    fun record(entry: Result.Failure, fallbackHint: String? = null) {
        entries.add(SpecificationDiagnosticEntry(entry, fallbackHint))
    }

    fun toDiagnostics(): SpecificationDiagnostics {
        val uniqueEntries = entries.distinctBy {
            it.failure.reportString() to it.fallbackHint?.trim()?.takeIf(String::isNotEmpty)
        }
        return SpecificationDiagnostics(uniqueEntries)
    }

    fun toResult(): Result = toDiagnostics().toResult()

    fun addEntries(entries: List<SpecificationDiagnosticEntry>) {
        this.entries.addAll(entries)
    }

    fun getEntries(): List<SpecificationDiagnosticEntry> = entries
}
