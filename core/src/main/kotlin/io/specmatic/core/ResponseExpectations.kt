package io.specmatic.core

class ResponseExpectations(
    val responsesByStatus: Map<Int, List<Scenario>> = emptyMap(),
    val defaultResponses: List<Scenario> = emptyList(),
    private val fallbackScenario: Scenario? = null,
) {
    fun matches(httpResponse: HttpResponse, resolver: Resolver): Result {
        val bestMatch = findBestMatchingScenario(httpResponse) ?: return Result.Failure("No matching or default response found for status ${httpResponse.status}.")
        val result = bestMatch.scenario.httpResponsePattern.matchesResponse(httpResponse, resolver)
        return if (bestMatch.fromDefault) {
            result.partialSuccess("The response matched the default response, but the contract should declare a ${httpResponse.status} response.")
        } else {
            result
        }
    }

    fun updateScenarioWithResponse(httpResponse: HttpResponse, scenario: Scenario): Scenario {
        val matchingScenario = findBestMatchingScenario(httpResponse)?.scenario ?: return scenario
        return scenario.withDetailsFrom(matchingScenario)
    }

    fun supportsStatus(status: String): Boolean {
        val statusInt = status.toIntOrNull() ?: return false
        return responsesByStatus.containsKey(statusInt) || defaultResponses.any { it.httpResponsePattern.matchesStatus(statusInt) }
    }

    fun supportsResponseContentType(contentType: String): Boolean {
        return responsesByStatus.values.asSequence().flatten().plus(defaultResponses).any { scenario ->
            val responseToMatch = HttpResponse(status = scenario.status, headers = mapOf(CONTENT_TYPE to contentType))
            scenario.matchesContentType(responseToMatch)
        }
    }

    private fun findBestMatchingScenario(httpResponse: HttpResponse): BestEffortMatch? {
        // TODO: Content-Type can be absent and still pass header validation.
        if (fallbackScenario != null && httpResponse.contentType().isNullOrBlank()) {
            return BestEffortMatch(fallbackScenario)
        }

        val sameStatus = responsesByStatus[httpResponse.status].orEmpty()
        val otherStatuses = responsesByStatus.filterKeys { it != httpResponse.status }.values.flatten()
        val matchingDefaultResponses = defaultResponses.filter { it.httpResponsePattern.matchesStatus(httpResponse.status) }

        val sameStatusAndContentType = matchByContentType(sameStatus, httpResponse)
        if (sameStatusAndContentType != null) return BestEffortMatch(sameStatusAndContentType)

        val defaultAndContentType = matchByContentType(matchingDefaultResponses, httpResponse)
        if (defaultAndContentType != null) return BestEffortMatch(defaultAndContentType, fromDefault = true)

        val sameStatusFirst = sameStatus.firstOrNull()
        if (sameStatusFirst != null) return BestEffortMatch(sameStatusFirst)

        val otherStatusAndContentType = matchByContentType(otherStatuses, httpResponse)
        if (otherStatusAndContentType != null) return BestEffortMatch(otherStatusAndContentType)

        val defaultFirst = matchingDefaultResponses.firstOrNull()
        if (defaultFirst != null) return BestEffortMatch(defaultFirst, fromDefault = true)

        val otherStatusFirst = otherStatuses.firstOrNull()
        if (otherStatusFirst != null) return BestEffortMatch(otherStatusFirst)

        return null
    }

    private fun matchByContentType(scenarios: List<Scenario>, httpResponse: HttpResponse): Scenario? {
        return scenarios.firstOrNull { it.matchesContentType(httpResponse) }
    }

    private data class BestEffortMatch(val scenario: Scenario, val fromDefault: Boolean = false)
}
