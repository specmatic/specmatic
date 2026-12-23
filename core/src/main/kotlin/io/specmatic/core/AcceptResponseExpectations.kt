package io.specmatic.core

internal class AcceptResponseExpectations(private val scenarios: List<Scenario>) {
    fun forScenarioWithAccept(original: Scenario, generated: Scenario, accept: String?): ResponseExpectations? {
        if (generated.exampleRow?.responseExample != null) return null

        val candidates = matchingScenarios(original, accept)
        if (candidates.size <= 1) {
            return null
        }

        val queryParams = generated.exampleRow?.requestExample?.queryParams
        val projectedCandidates = candidates.map {
            it.newBasedOnAttributeSelectionFields(queryParams)
        }

        return ResponseExpectations(
            fallbackScenario = generated,
            responsesByStatus = mapOf(original.status to projectedCandidates),
        )
    }

    private fun matchingScenarios(original: Scenario, accept: String?): List<Scenario> {
        return scenarios.filter { scenario ->
            val contentType = scenario.responseContentType ?: return@filter false
            val isAccepted = accept.isNullOrBlank() || isResponseContentTypeAccepted(
                acceptHeader = accept,
                responseContentType = contentType,
            )

            if (!isAccepted) return@filter false
            scenario.path == original.path &&
                scenario.method == original.method &&
                scenario.status == original.status &&
                scenario.specification == original.specification &&
                scenario.requestContentType == original.requestContentType &&
                scenario.soapActionUnescaped == original.soapActionUnescaped
        }
    }
}
