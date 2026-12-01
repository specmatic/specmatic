package io.specmatic.core

import io.ktor.http.ContentType
import io.specmatic.core.log.logger
import io.specmatic.core.pattern.ContractException
import io.specmatic.core.pattern.IgnoreUnexpectedKeys
import io.specmatic.core.pattern.XMLPattern
import io.specmatic.core.pattern.resolvedHop
import io.specmatic.core.pattern.toFailure
import io.specmatic.core.utilities.ResponseMediaTypeMatcher
import io.specmatic.reporter.model.SpecType
import java.io.File
import java.util.Collections
import java.util.IdentityHashMap

class OpenApiBackwardCompatibilityChecker(
    private val oldFeature: Feature,
    private val newFeature: Feature,
    private val repoDir: String? = null,
) {
    private val responseMediaTypeMatcher = ResponseMediaTypeMatcher()
    private val newScenariosByMethodAndReqContentType = newFeature.scenarios.groupBy { it.method to it.requestContentType }
    private val oldChangeTrackingScenariosByPathAndMethod = oldFeature.scenariosForChangeTracking()
        .groupBy { it.openApiPath to it.method }
    private val newChangeTrackingScenariosByPathAndMethod = newFeature.scenariosForChangeTracking()
        .groupBy { it.openApiPath to it.method }

    fun run(): List<OpenApiBackwardCompatibilityCheckRecord> {
        val requestFamilies = groupScenariosByPathAndMethod(oldFeature)
        return buildList {
            requestFamilies.forEach { requestFamily ->
                val changeStatusFor = operationChangeStatus(requestFamily)
                val requestResults = validateRequestCompatibility(requestFamily, changeStatusFor).also(::addAll)
                val responseResults = validateResponseCompatibility(requestFamily, requestResults, changeStatusFor).also(::addAll)
                logOperationResult(requestResults.plus(responseResults))
            }
        }
    }

    private fun operationChangeStatus(requestFamily: RequestFamily): (Scenario) -> ChangeStatus {
        val operationIdentifier = requestFamily.openApiPath to requestFamily.method
        val oldScenariosForOperation = oldChangeTrackingScenariosByPathAndMethod[operationIdentifier].orEmpty()
        val newScenariosForOperation = newChangeTrackingScenariosByPathAndMethod[operationIdentifier].orEmpty()
        return ScenarioFingerprint.changeStatusBetween(oldScenariosForOperation, newScenariosForOperation)
    }

    private fun groupScenariosByPathAndMethod(feature: Feature): List<RequestFamily> {
        return feature.scenarios
            .groupBy { scenario -> scenario.path to scenario.method }.values
            .map(::RequestFamily)
    }

    private fun validateRequestCompatibility(requestFamily: RequestFamily, changeStatusFor: (Scenario) -> ChangeStatus): List<OpenApiBackwardCompatibilityCheckRecord> {
        val scenarioPerReqIdentifier = requestFamily.oneScenarioPerReqIdentifiers()
        val positiveVariations = generatePositiveVariations(scenarioPerReqIdentifier)
        val totalPositiveVariations = positiveVariations.size

        logger.boundary()
        logger.log(initialLogMessage(requestFamily, totalPositiveVariations))
        return positiveVariations.withIndex().flatMap { (index, variation) ->
            evaluateVariation(variation, changeStatusFor).also {
                logProgress(index.inc(), totalPositiveVariations)
            }
        }
    }

    private fun generatePositiveVariations(scenarios: List<Scenario>): List<Scenario> {
        return scenarios.flatMap { scenario ->
            scenario.withoutExamples().generateBackwardCompatibilityScenarios()
        }
    }

    private fun initialLogMessage(requestFamily: RequestFamily, totalMutations: Int): String {
        return "[Compatibility Check] Executing $totalMutations scenarios for ${requestFamily.description()}"
    }

    private fun logProgress(current: Int, total: Int) {
        if (total >= PROGRESSION_LOG_THRESHOLD && (current % PROGRESSION_LOG_INCREMENT == 0 || current == total)) {
            logger.log("[Compatibility Check] Completed $current/$total")
        }
    }

    private fun logOperationResult(results: List<OpenApiBackwardCompatibilityCheckRecord>) {
        val verdict = if (results.any { it.compatResult is Result.Failure }) "FAIL" else "PASS"
        logger.log("[Compatibility Check] Verdict: $verdict")
    }

    private fun evaluateVariation(variationFromOldScenario: Scenario, changeStatusFor: (Scenario) -> ChangeStatus): List<OpenApiBackwardCompatibilityCheckRecord> {
        return try {
            val request = variationFromOldScenario.generateHttpRequest(backwardCompatibilityStrategies)
            requestMatches(request, variationFromOldScenario, changeStatusFor)
        } catch (contractException: ContractException) {
            val result = contractException.failure()
            listOf(newRecord(variationFromOldScenario, result, changeStatusFor))
        } catch (_: StackOverflowError) {
            val result = Result.Failure(STACK_OVERFLOW_MESSAGE)
            listOf(newRecord(variationFromOldScenario, result, changeStatusFor))
        } catch (_: EmptyContract) {
            val newFilePath = if (newFeature.path.isNotEmpty()) " at ${newFeature.path}" else ""
            val result = Result.Failure("The contract$newFilePath had no operations")
            listOf(newRecord(variationFromOldScenario, result, changeStatusFor))
        } catch (throwable: Throwable) {
            val result = Result.Failure("Exception: ${throwable.localizedMessage}")
            listOf(newRecord(variationFromOldScenario, result, changeStatusFor))
        }
    }

    private fun requestMatches(request: HttpRequest, variationFromOldScenario: Scenario, changeStatusFor: (Scenario) -> ChangeStatus): List<OpenApiBackwardCompatibilityCheckRecord> {
        if (newFeature.scenarios.isEmpty()) throw EmptyContract()
        val identifierMatches = newScenariosByMethodAndReqContentType.findExactOrSingle(
            first = variationFromOldScenario.method,
            second = variationFromOldScenario.requestContentType,
            valueFilter = { it.matchesPathStructureAndMethod(request) }
        )

        if (identifierMatches.isEmpty()) {
            val result = Result.Failure("This API exists in the old contract but not in the new contract")
                .copy(sourceLocation = locateRemovedOperation(variationFromOldScenario))
            return listOf(newRecord(variationFromOldScenario, result, changeStatusFor))
        }

        val candidate = identifierMatches.first()
        // This is a performance optimization: If Path + Method + RequestContentType has many scenarios,
        // then the request schemas will be the same across so we only evaluate the first time
        val matchResult = candidate.matches(
            httpRequest = request,
            unexpectedKeyCheck = IgnoreUnexpectedKeys,
            mismatchMessages = NewAndOldSpecificationRequestMismatches,
        )
        val enumBaseMismatch = if (matchResult.isSuccess())
            wsdlRequestEnumerationBaseMismatch(variationFromOldScenario, candidate)
        else null

        // This is a performance optimization: As there can be multiple scenarios with responseCode and contentTypes,
        // we can associate first result with remaining avoiding re-valuation as they will share the same request schema as per OAS
        return identifierMatches.map { newScenario ->
            newRecord(newScenario, enumBaseMismatch ?: matchResult, changeStatusFor)
        }
    }

    private fun wsdlRequestEnumerationBaseMismatch(oldScenario: Scenario, newScenario: Scenario): Result? {
        if (oldScenario.specType != SpecType.WSDL || newScenario.specType != SpecType.WSDL) return null
        val oldBody = resolvedHop(oldScenario.httpRequestPattern.body, oldScenario.resolver)
        val newBody = resolvedHop(newScenario.httpRequestPattern.body, newScenario.resolver)
        if (oldBody !is XMLPattern || newBody !is XMLPattern) return null

        val comparison = newBody.encompasses(oldBody, newScenario.resolver, oldScenario.resolver)
        return if (comparison is Result.Failure && comparison.hasReason(FailureReason.NumericEnumerationBaseMismatch))
            comparison.breadCrumb("REQUEST.BODY")
        else null
    }

    private fun validateResponseCompatibility(requestFamily: RequestFamily, requestResults: List<OpenApiBackwardCompatibilityCheckRecord>, changeStatusFor: (Scenario) -> ChangeStatus): List<OpenApiBackwardCompatibilityCheckRecord> {
        val oldScenarios = requestFamily.oneScenarioPerResIdentifiers()
        val newScenarios = dedupeNewScenariosByIdentity(requestResults)
        val newScenariosByStatusAndResContentType = newScenarios.groupBy { it.status to it.responseContentType }

        return oldScenarios.flatMap { oldScenario ->
            val identifierMatches = findResponseCandidates(oldScenario, newScenariosByStatusAndResContentType)
            if (identifierMatches.isEmpty()) {
                val result = Result.Failure("This API exists in the old contract but not in the new contract")
                    .copy(sourceLocation = locateRemovedResponse(oldScenario))
                return@flatMap listOf(newRecord(oldScenario, result, changeStatusFor))
            }

            identifierMatches.map { newScenario -> checkResponseEncompasses(oldScenario, newScenario, changeStatusFor) }
        }
    }

    private fun dedupeNewScenariosByIdentity(requestResults: List<OpenApiBackwardCompatibilityCheckRecord>): List<Scenario> {
        val seenScenarios = Collections.newSetFromMap(IdentityHashMap<Scenario, Boolean>())
        return requestResults.asSequence().map { it.scenario }.filter(seenScenarios::add).toList()
    }

    private fun findResponseCandidates(
        oldScenario: Scenario,
        scenariosByStatusAndContentType: Map<Pair<Int, String?>, List<Scenario>>,
    ): List<Scenario> {
        val sameStatus = scenariosByStatusAndContentType.filterKeys { it.first == oldScenario.status }
        val exactMatch = sameStatus[oldScenario.status to oldScenario.responseContentType]
        if (!exactMatch.isNullOrEmpty()) return exactMatch

        val parseCT: (String) -> ContentType? = { runCatching { ContentType.parse(it) }.getOrNull() }
        val previousType = oldScenario.responseContentType
            ?.let(parseCT)
            ?: return scenariosByStatusAndContentType.findExactOrSingle(
                first = oldScenario.status,
                second = oldScenario.responseContentType
            )

        val comparable = sameStatus.filterKeys { (_, contentType) ->
            val rawContentType = contentType ?: return@filterKeys false
            val contentType = parseCT(rawContentType) ?: return@filterKeys false
            responseMediaTypeMatcher.canCompareSchemas(previousType, contentType)
        }.values.flatten()

        return comparable.ifEmpty {
            scenariosByStatusAndContentType.findExactOrSingle(
                first = oldScenario.status,
                second = oldScenario.responseContentType
            )
        }
    }

    private fun checkResponseEncompasses(oldScenario: Scenario, newScenario: Scenario, changeStatusFor: (Scenario) -> ChangeStatus): OpenApiBackwardCompatibilityCheckRecord {
        return try {
            newRecord(
                scenario = newScenario,
                result = oldScenario.httpResponsePattern.encompasses(
                    other = newScenario.httpResponsePattern,
                    olderResolver = oldScenario.resolver.copy(mismatchMessages = NewAndOldSpecificationResponseMismatches),
                    newerResolver = newScenario.resolver.copy(mismatchMessages = NewAndOldSpecificationResponseMismatches),
                ),
                changeStatusFor = changeStatusFor,
            )
        } catch (_: StackOverflowError) {
            newRecord(newScenario, Result.Failure(STACK_OVERFLOW_MESSAGE), changeStatusFor)
        } catch (throwable: Throwable) {
            newRecord(newScenario, throwable.toFailure(), changeStatusFor)
        }
    }

    private fun newRecord(scenario: Scenario, result: Result, changeStatusFor: (Scenario) -> ChangeStatus): OpenApiBackwardCompatibilityCheckRecord {
        val compatResult = result.updateScenario(scenario).withoutFailureReasons().relativizeSourceLocations()
        return OpenApiBackwardCompatibilityCheckRecord(
            feature = newFeature,
            scenario = scenario,
            compatResult = compatResult,
            changeStatus = changeStatusFor(scenario),
        )
    }

    // Make every source-location path in a failure relative to the repo root, so the console report,
    // the CTRF message and the structured breakages all show repo-relative paths. No-op when the repo
    // dir is unknown (e.g. in-memory checks).
    private fun Result.relativizeSourceLocations(): Result =
        if (this is Result.Failure && !repoDir.isNullOrBlank()) mapSourceLocations(::relativizeToRepoRoot) else this

    private fun relativizeToRepoRoot(filePath: String): String {
        val root = repoDir
        if (root.isNullOrBlank() || filePath.isBlank()) return filePath
        return runCatching {
            File(filePath).canonicalFile.relativeTo(File(root).canonicalFile).invariantSeparatorsPath
        }.getOrDefault(filePath)
    }

    private fun <First, Second, Item> Map<Pair<First, Second?>, List<Item>>.findExactOrSingle(
        first: First,
        second: Second?,
        valueFilter: (Item) -> Boolean = { true },
    ): List<Item> {
        val exact = this[first to second]?.filter(valueFilter)
        if (!exact.isNullOrEmpty()) return exact

        val matchingGroups = entries.asSequence()
            .filter { it.key.first == first }
            .map { it.value.filter(valueFilter) }
            .filter { it.isNotEmpty() }

        return matchingGroups.singleOrNull().orEmpty()
    }

    private fun locateRemovedOperation(scenario: Scenario): SourceLocation? {
        val operationPointer = operationPointer(scenario) ?: return null
        return scenario.resolver.locate(operationPointer)
    }

    private fun locateRemovedResponse(scenario: Scenario): SourceLocation? {
        val operationPointer = operationPointer(scenario) ?: return null
        val statusToken = if (scenario.status == DEFAULT_RESPONSE_CODE) "default" else scenario.status.toString()
        return scenario.resolver.locate("$operationPointer/responses/$statusToken")
            ?: scenario.resolver.locate(operationPointer)
    }

    private fun operationPointer(scenario: Scenario): String? {
        scenario.operationSourcePointer?.let { return it }
        val openApiPath = scenario.httpRequestPattern.httpPathPattern?.toOpenApiPath() ?: return null
        return "/paths/${escapeJsonPointer(openApiPath)}/${scenario.method.lowercase()}"
    }

    private fun escapeJsonPointer(token: String): String =
        token.replace("~", "~0").replace("/", "~1")

    companion object {
        private const val PROGRESSION_LOG_INCREMENT = 100
        private const val PROGRESSION_LOG_THRESHOLD = 1000
        private const val BACKWARD_COMPATIBILITY_RANDOM_ARRAY_SIZE = 1
        private const val STACK_OVERFLOW_MESSAGE = "Exception: Stack overflow error, most likely caused by a recursive definition. Please report this with a sample contract as a bug!"
        private val backwardCompatibilityStrategies = DefaultStrategies.copy(randomArraySize = BACKWARD_COMPATIBILITY_RANDOM_ARRAY_SIZE)
    }
}

private data class RequestFamily(val scenarios: List<Scenario>) {
    private val representativeScenario: Scenario = scenarios.first()
    private val groupedByRequestIdentifiers = scenarios.groupBy { Triple(it.path, it.method, it.requestContentType) }
    private val groupedByResponseIdentifiers = scenarios.groupBy { Pair(it.status, it.responseContentType) }

    val openApiPath: String get() = representativeScenario.openApiPath
    val method: String get() = representativeScenario.method

    fun oneScenarioPerReqIdentifiers(): List<Scenario> {
        return groupedByRequestIdentifiers.values.mapNotNull { scenarios -> scenarios.firstOrNull() }
    }

    fun oneScenarioPerResIdentifiers(): List<Scenario> {
        return groupedByResponseIdentifiers.values.mapNotNull { scenarios -> scenarios.firstOrNull() }
    }

    fun description(): String {
        val header = buildString {
            append("${representativeScenario.method} ${representativeScenario.path}")
            append(" against ${scenarios.size} operations")
        }

        val scenarioLines = scenarios.joinToString(separator = "\n") { scenario ->
            "  - ${scenario.fullApiDescription}"
        }

        return "$header\n$scenarioLines"
    }
}
