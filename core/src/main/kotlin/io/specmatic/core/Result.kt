package io.specmatic.core

import io.specmatic.core.Result.Failure
import io.specmatic.core.pattern.*
import io.specmatic.core.utilities.capitalizeFirstChar
import io.specmatic.core.value.Value
import io.specmatic.reporter.model.TestResult
import kotlinx.serialization.Serializable

sealed class Result {
    abstract val scenario: ScenarioDetailsForResult?
    abstract val contractPath: String?

    companion object {
        fun fromFailures(failures: List<Failure>): Result {
            return if(failures.isNotEmpty())
                Failure.fromFailures(failures)
            else
                Success()
        }

        fun fromResults(results: List<Result>): Result {
            val failures = results.filterIsInstance<Failure>()
            return fromFailures(failures)
        }
    }

    fun reportString(addSourceLocation: Boolean = false): String {
        return toReport(addSourceLocation = addSourceLocation).toText()
    }

    fun isFluffy(): Boolean {
        return isFluffy(0)
    }

    fun isFluffy(acceptableFluffLevel: Int): Boolean {
        return when(this) {
            is Failure ->
                failureReason?.let { it.fluffLevel > acceptableFluffLevel } == true || cause?.isFluffy(acceptableFluffLevel) == true
            else -> false
        }
    }

    abstract fun isAnyFluffy(acceptableFluffLevel: Int): Boolean
    abstract fun updateScenario(scenario: ScenarioDetailsForResult?): Result
    abstract fun updatePath(path: String?): Result

    abstract fun isSuccess(): Boolean

    abstract fun ifSuccess(function: () -> Result): Result
    abstract fun breadCrumb(breadCrumb: String): Result
    open fun breadCrumb(breadCrumb: String, sourceLocation: SourceLocation?): Result = breadCrumb(breadCrumb)
    abstract fun failureReason(failureReason: FailureReason?): Result
    open fun toIssues(breadCrumbToJsonPathConverter: BreadCrumbToJsonPathConverter = BreadCrumbToJsonPathConverter()): List<Issue> = emptyList()
    open fun withRuleViolation(ruleViolation: RuleViolation): Result = this
    open fun withoutFailureReasons(): Result = this

    abstract fun shouldBeIgnored(): Boolean

    fun toReport(scenarioMessage: String? = null, addSourceLocation: Boolean = false): Report {
        return when (this) {
            is Failure -> toFailureReport(scenarioMessage, addSourceLocation)
            else -> SuccessReport
        }
    }

    abstract fun partialSuccess(message: String): Result
    abstract fun isPartialSuccess(): Boolean

    abstract fun isPartialFailure(): Boolean

    abstract fun testResult(): TestResult
    abstract fun withFailureReason(urlPathMisMatch: FailureReason): Result
    abstract fun throwOnFailure(): Success
    abstract fun <T> toReturnValue(returnValue: T, errorMessage: String? = null): ReturnValue<T>
    abstract fun <V> onSuccessElseNull(function: () -> V): V?

    data class FailureCause(val message: String="", var cause: Failure? = null) {
        fun hasReason(failureReason: FailureReason): Boolean {
            return cause?.hasReason(failureReason) ?: false
        }

        fun filterByReason(failureReason: FailureReason): FailureCause? {
            val cause = cause ?: return null

            if(cause.failureReason == failureReason)
                return this

            val filteredCause = cause.filterByReason(failureReason)

            if(filteredCause.isEmpty())
                return null

            return this.copy(cause = filteredCause)
        }

        fun hasAnyOfTheseReasons(failureReasons: List<FailureReason>): Boolean {
            return cause?.hasAnyOfTheseReasons(*failureReasons.toTypedArray()) ?: false
        }

        fun removeReasonsFromCauses(): FailureCause {
            return this.copy(cause = cause?._removeReasonsFromCauses())
        }

        fun removeViolationReport(): FailureCause {
            return this.copy(cause = cause?.removeViolationReport())
        }

        fun reasonIs(reasonFilter: (failureReason: FailureReason) -> Boolean): Boolean {
            return (cause ?: return false).reasonIs(reasonFilter)
        }

        fun failureCount(): Int {
            return cause?.failureCount() ?: 1
        }

        fun transformRecursive(transform: (Failure) -> Failure): FailureCause {
            return this.copy(cause = cause?.transformRecursive(transform))
        }
    }

    data class Failure(
        val causes: List<FailureCause> = emptyList(),
        val breadCrumb: String = "",
        val failureReason: FailureReason? = null,
        val isPartial: Boolean = false,
        val ruleViolationReport: RuleViolationReport? = null,
        override val scenario: ScenarioDetailsForResult? = null,
        override val contractPath: String? = null,
        val sourceLocation: SourceLocation? = null
    ) : Result() {
        constructor(
            message: String = "",
            cause: Failure? = null,
            breadCrumb: String = "",
            failureReason: FailureReason? = null,
            isPartial: Boolean? = false,
            ruleViolation: RuleViolation? = null,
            scenario: ScenarioDetailsForResult? = null,
            contractPath: String? = null
        ) : this (
            causes = listOf(element = FailureCause(message, cause)),
            breadCrumb = breadCrumb,
            failureReason = failureReason,
            isPartial = isPartial ?: false,
            ruleViolationReport = ruleViolation?.let(RuleViolationReport::from),
            scenario = scenario,
            contractPath = contractPath
        )

        companion object {
            fun fromFailures(failures: List<Failure>): Failure {
                return Failure(failures.map {
                    it.toFailureCause()
                }, isPartial = failures.all { it.isPartial })
            }

            fun empty(): Failure {
                return Failure(causes = emptyList())
            }
        }

        val message = causes.firstOrNull()?.message ?: ""
        val cause = causes.firstOrNull()?.cause

        fun toFailureCause(): FailureCause {
            return FailureCause(cause = this)
        }

        fun getFailureBreadCrumbs(prefix: String): List<String> {
            return causes.mapNotNull { it.cause?.getFailureBreadCrumbs("$prefix$breadCrumb.") }
                .flatten()
                .plus("$prefix$breadCrumb")
        }

        fun withResponseRelatedCauses(): Failure {
            val responseRelatedCause = if (this.cause?.breadCrumb?.contains("RESPONSE") == true) {
                this.cause
            } else null

            return this.copy(
                causes = listOfNotNull(responseRelatedCause?.toFailureCause()) + this.causes.mapNotNull {
                    it.cause?.withResponseRelatedCauses()?.toFailureCause()
                }
            )
        }

        override fun ifSuccess(function: () -> Result) = this
        override fun shouldBeIgnored(): Boolean {
            return this.scenario?.ignoreFailure == true
        }

        override fun updatePath(path: String?): Failure {
            return this.copy(contractPath = path)
        }

        override fun updateScenario(scenario: ScenarioDetailsForResult?): Failure {
            return this.copy(scenario = scenario)
        }

        override fun partialSuccess(message: String): Result {
            return this
        }

        override fun isPartialSuccess(): Boolean = false
        override fun isPartialFailure(): Boolean = isPartial
        override fun testResult(): TestResult = TestResult.Failed

        override fun withFailureReason(failureReason: FailureReason): Failure {
            return copy(failureReason = failureReason)
        }

        override fun throwOnFailure(): Success {
            throw ContractException(this.toFailureReport())
        }

        override fun <T> toReturnValue(returnValue: T, errorMessage: String?): ReturnValue<T> {
            return HasFailure(this, errorMessage.orEmpty())
        }

        override fun <V> onSuccessElseNull(function: () -> V): V? {
            return null
        }

        fun reason(errorMessage: String) = Failure(errorMessage, this, scenario = scenario, contractPath = contractPath)
        override fun breadCrumb(breadCrumb: String) = Failure(cause = this, breadCrumb = breadCrumb, isPartial = isPartial, scenario = scenario, contractPath = contractPath)
        override fun breadCrumb(breadCrumb: String, sourceLocation: SourceLocation?): Failure =
            Failure(cause = this, breadCrumb = breadCrumb, isPartial = isPartial, scenario = scenario, contractPath = contractPath)
                .copy(sourceLocation = sourceLocation)

        fun withAppendedMessage(note: String): Failure {
            val firstCause = causes.firstOrNull() ?: return copy(causes = listOf(FailureCause(note)))
            val nestedCause = firstCause.cause
            val updatedFirst = if (firstCause.message.isEmpty() && nestedCause != null) {
                firstCause.copy(cause = nestedCause.withAppendedMessage(note))
            } else {
                val updatedMessage = if (firstCause.message.isEmpty()) note else "${firstCause.message}\n$note"
                firstCause.copy(message = updatedMessage)
            }
            return copy(causes = listOf(updatedFirst) + causes.drop(1))
        }

        override fun failureReason(failureReason: FailureReason?): Result {
            return this.copy(failureReason = failureReason)
        }

        fun toFailureReport(scenarioMessage: String? = null, addSourceLocation: Boolean = false): FailureReport {
            return FailureReport(contractPath, scenarioMessage, scenario, toMatchFailureDetailList(), addSourceLocation)
        }

        fun toMatchFailureDetails(): MatchFailureDetails {
            return (cause?.toMatchFailureDetails() ?: MatchFailureDetails()).let { reason ->
                when {
                    message.isNotEmpty() -> reason.copy(errorMessages = listOf(message).plus(reason.errorMessages), isPartial = isPartial)
                    else -> reason
                }
            }.let { reason ->
                val withLocation = reason.copy(sourceLocation = reason.sourceLocation ?: sourceLocation)
                when {
                    breadCrumb.isNotEmpty() -> withLocation.copy(breadCrumbs = listOf(breadCrumb).plus(withLocation.breadCrumbs))
                    else -> withLocation
                }
            }
        }

        fun toMatchFailureDetailList(): List<MatchFailureDetails> {
            return causes.flatMap {
                (it.cause?.toMatchFailureDetailList() ?: listOf(MatchFailureDetails())).map { matchFailureDetails ->
                    val withReason = when {
                        message.isNotEmpty() -> matchFailureDetails.copy(errorMessages = listOf(message).plus(matchFailureDetails.errorMessages), isPartial = isPartial)
                        else -> matchFailureDetails
                    }

                    val withLocation = withReason.copy(sourceLocation = withReason.sourceLocation ?: sourceLocation)
                    val withBreadCrumbs = when {
                        breadCrumb.isNotEmpty() -> withLocation.copy(breadCrumbs = listOf(breadCrumb).plus(withLocation.breadCrumbs))
                        else -> withLocation
                    }

                    when {
                        ruleViolationReport != null -> withBreadCrumbs.copy(ruleViolationReport = ruleViolationReport.plus(withBreadCrumbs.ruleViolationReport))
                        else -> withBreadCrumbs
                    }
                }
            }
        }

        // Rewrite the file path of every source location in this failure tree (and the `via` chains),
        // e.g. to make absolute paths relative to a repo root before they reach a report.
        fun mapSourceLocations(transform: (String) -> String): Failure =
            copy(
                sourceLocation = sourceLocation?.mapFilePath(transform),
                causes = causes.map { it.copy(cause = it.cause?.mapSourceLocations(transform)) }
            )

        override fun isAnyFluffy(acceptableFluffLevel: Int): Boolean {
            return failureReason?.let { it.fluffLevel > acceptableFluffLevel } == true || causes.any { it.cause?.isAnyFluffy(acceptableFluffLevel) == true }
        }

        override fun isSuccess() = false

        override fun withRuleViolation(ruleViolation: RuleViolation): Failure {
            val ruleViolationReport = this.ruleViolationReport ?: RuleViolationReport()
            return copy(ruleViolationReport = ruleViolationReport.withViolation(ruleViolation))
        }

        fun withoutRuleViolation(): Failure {
            val causesWithoutFailure = this.causes.map { it.copy(cause = it.cause?.withoutRuleViolation()) }
            return this.copy(causes = causesWithoutFailure, ruleViolationReport = null)
        }

        override fun withoutFailureReasons(): Failure {
            return this._removeReasonsFromCauses()
        }

        override fun toIssues(breadCrumbToJsonPathConverter: BreadCrumbToJsonPathConverter): List<Issue> {
            return toFailureReport().toIssues(breadCrumbToJsonPathConverter)
        }

        fun withRuleViolationReport(ruleViolationReport: RuleViolationReport? = null): Failure {
            if (this.ruleViolationReport == null) return copy(ruleViolationReport = ruleViolationReport)
            return copy(ruleViolationReport = this.ruleViolationReport.plus(ruleViolationReport))
        }

        fun traverseFailureReason(): FailureReason? {
            return failureReason ?: causes.asSequence().map {
                it.cause?.traverseFailureReason()
            }.firstOrNull()
        }

        fun hasReason(failureReason: FailureReason): Boolean {
            return this.failureReason == failureReason || causes.any { it.hasReason(failureReason) }
        }

        fun hasAnyOfTheseReasons(vararg failureReasons: FailureReason): Boolean {
            return this.failureReason != null && this.failureReason in failureReasons || causes.any { it.hasAnyOfTheseReasons(failureReasons.toList()) }
        }

        fun filterByReason(failureReason: FailureReason): Failure {
            if(this.failureReason == FailureReason.DiscriminatorMismatch)
                return this

            val causesFilteredByReason: List<FailureCause> = this.causes.mapNotNull {
                it.filterByReason(failureReason)
            }

            return this.copy(causes = causesFilteredByReason)
        }

        fun isEmpty(): Boolean {
            return this.causes.isEmpty()
        }

        fun removeViolationReport(): Failure {
            return this.copy(causes = causes.map { it.removeViolationReport() }, ruleViolationReport = null)
        }

        fun removeReasonsFromCauses(): Failure {
            return this.copy(causes = causes.map { it.removeReasonsFromCauses() })
        }

        fun _removeReasonsFromCauses(): Failure {
            return this.copy(causes = causes.map { it.removeReasonsFromCauses() }, failureReason = null)
        }

        fun reasonIs(reasonFilter: (failureReason: FailureReason) -> Boolean): Boolean {
            return (failureReason?.let { reasonFilter(it) } ?: false) || causes.any { it.reasonIs(reasonFilter) }
        }

        fun failureCount(): Int {
            return causes.sumOf { it.failureCount() }
        }

        fun transformRecursive(transform: (Failure) -> Failure): Failure {
            return transform(this.copy(causes = causes.map { it.transformRecursive(transform) }))
        }
    }

    data class Success(
        val partialSuccessMessage: String? = null,
        override val scenario: ScenarioDetailsForResult? = null,
        override val contractPath: String? = null
    ) : Result() {
        override fun isAnyFluffy(acceptableFluffLevel: Int): Boolean {
            return false
        }

        override fun isSuccess() = true
        override fun ifSuccess(function: () -> Result) = function()

        override fun updatePath(path: String?): Success {
            return this.copy(contractPath = path)
        }

        override fun updateScenario(scenario: ScenarioDetailsForResult?): Success {
            return this.copy(scenario = scenario)
        }

        override fun breadCrumb(breadCrumb: String): Result {
            return this
        }

        override fun failureReason(failureReason: FailureReason?): Result {
            return this
        }

        override fun shouldBeIgnored(): Boolean = false
        override fun partialSuccess(message: String): Result {
            return this.copy(partialSuccessMessage = message)
        }

        override fun isPartialSuccess(): Boolean = partialSuccessMessage != null
        override fun isPartialFailure(): Boolean = false
        override fun testResult(): TestResult {
            return TestResult.Success
        }

        override fun withFailureReason(urlPathMisMatch: FailureReason): Result {
            return this
        }

        override fun throwOnFailure(): Success {
            return this
        }

        override fun <T> toReturnValue(returnValue: T, errorMessage: String?): ReturnValue<T> {
            return HasValue(returnValue)
        }

        override fun <V> onSuccessElseNull(function: () -> V): V? {
            return function()
        }
    }
}

enum class FailureReason(val fluffLevel: Int, val objectMatchOccurred: Boolean) {
    PartNameMisMatch(0, false),
    StatusMismatch(2, false),
    IdentifierMismatch(1, false),
    MethodMismatch(2, false),
    MethodNotAllowedNoDisallowedMethod(0, false),
    ContentTypeMismatch(1, false),
    UndeclaredRequestVariantMismatch(0, false),
    RequestMismatchButStatusAlsoWrong(2, false),
    URLPathMisMatch(2, false),
    URLPathParamMismatchButSameStructure(1, false),
    URLPathParamMatchButConflict(2, false),
    SOAPActionMismatch(2, false),
    DiscriminatorMismatch(0, true),
    FailedButDiscriminatorMatched(0, true),
    FailedButObjectTypeMatched(0, true),
    ScenarioMismatch(2, false),
    ConnectivityFailure(0, false)
}

data class MatchFailureDetails(
    val breadCrumbs: List<String> = emptyList(),
    val errorMessages: List<String> = emptyList(),
    val path: String? = null,
    val isPartial: Boolean = false,
    val ruleViolationReport: RuleViolationReport? = null,
    val sourceLocation: SourceLocation? = null
)

@Serializable
data class Offset(val start: Int, val end: Int)

// `via` holds the ordered $ref use-site hops that lead to this location, head-first (the use-site in
// the spec under check), excluding this location itself which is the tail (the actual source of the
// breakage). Empty for locations that live directly in the entry spec.
@Serializable
data class SourceLocation(
    val filePath: String,
    val line: Int,
    val column: Int,
    val pointer: String,
    val valueOffset: Offset? = null,
    val via: List<SourceLocation> = emptyList()
) {
    fun mapFilePath(transform: (String) -> String): SourceLocation =
        copy(filePath = transform(filePath), via = via.map { it.mapFilePath(transform) })
}

interface MismatchMessages {
    fun mismatchMessage(expected: String, actual: String): String
    fun unexpectedKey(keyLabel: String, keyName: String): String
    fun expectedKeyWasMissing(keyLabel: String, keyName: String): String

    fun optionalKeyMissing(keyLabel: String, keyName: String): String {
        return expectedKeyWasMissing("optional $keyLabel", keyName)
    }

    fun valueMismatch(expected: String, actual: String): String {
        return mismatchMessage(expected, actual)
    }

    fun typeMismatch(expectedType: String, actualValue: String?, actualType: String?): String {
        val expectedPart = "type $expectedType"
        val actualPart = if (actualValue == null || setOf(null, "null").contains(actualType)) {
            "null"
        } else {
            "value $actualValue of type $actualType"
        }
        return mismatchMessage(expectedPart, actualPart)
    }

    fun patternMismatch(expected: String, actual: String): String {
        return mismatchMessage(expected, actual)
    }

    fun patternMismatch(expected: Pattern, actual: Pattern): String {
        return patternMismatch(inferTypeFromPattern(expected), inferTypeFromPattern(actual))
    }

    fun valueMismatch(expected: Value, actual: Value?): String {
        return mismatchMessage(toPartFromValue(expected), toPartFromValue(actual))
    }

    fun typeMismatch(expectedType: Pattern, actualValue: Value?): String {
        return typeMismatch(
            inferTypeFromPattern(expectedType),
            toPartFromValue(actualValue),
            inferTypeFromValue(actualValue)
        )
    }

    fun inferTypeFromPattern(pattern: Pattern): String = pattern.typeName
    fun inferTypeFromValue(value: Value?): String? = value?.displayableType()
    fun toPartFromValue(value: Value?): String = value?.displayableValue() ?: "null"
}

object DefaultMismatchMessages: MismatchMessages {
    override fun mismatchMessage(expected: String, actual: String): String {
        return "Expected $expected, actual was $actual"
    }

    override fun unexpectedKey(keyLabel: String, keyName: String): String {
        return "${keyLabel.capitalizeFirstChar()} \"$keyName\" was unexpected"
    }

    override fun expectedKeyWasMissing(keyLabel: String, keyName: String): String {
        return "Expected $keyLabel \"$keyName\" was missing"
    }

    override fun optionalKeyMissing(keyLabel: String, keyName: String): String {
        return "Expected optional $keyLabel \"$keyName\" was missing"
    }
}

fun mismatchFailure(
    expected: String,
    actual: String,
    mismatchMessages: MismatchMessages,
    ruleViolation: RuleViolation,
): Failure = Failure(message = mismatchMessages.mismatchMessage(expected, actual), ruleViolation = ruleViolation)

// Value Mismatch Result
fun valueMismatchResult(
    expected: String,
    actual: String,
    mismatchMessages: MismatchMessages = DefaultMismatchMessages
): Failure = Failure(
    message = mismatchMessages.valueMismatch(expected, actual),
    ruleViolation = StandardRuleViolation.VALUE_MISMATCH
)

fun valueMismatchResult(
    expected: String,
    actual: Value?,
    mismatchMessages: MismatchMessages = DefaultMismatchMessages
): Failure = Failure(
    message = mismatchMessages.valueMismatch(expected, mismatchMessages.toPartFromValue(actual)),
    ruleViolation = StandardRuleViolation.VALUE_MISMATCH
)

fun valueMismatchResult(
    expected: Value,
    actual: Value?,
    mismatchMessages: MismatchMessages = DefaultMismatchMessages
): Failure = Failure(
    message = mismatchMessages.valueMismatch(expected, actual),
    ruleViolation = StandardRuleViolation.VALUE_MISMATCH
)

// Data Type Mismatch Result
fun dataTypeMismatchResult(
    expectedType: String,
    actual: String?,
    actualType: String?,
    mismatchMessages: MismatchMessages = DefaultMismatchMessages
): Failure = Failure(
    message = mismatchMessages.typeMismatch(expectedType, actual, actualType),
    ruleViolation = StandardRuleViolation.TYPE_MISMATCH
)

fun dataTypeMismatchResult(
    expected: Pattern,
    actual: String?,
    actualType: String?,
    mismatchMessages: MismatchMessages = DefaultMismatchMessages
): Failure = Failure(
    message = mismatchMessages.typeMismatch(mismatchMessages.inferTypeFromPattern(expected), actual, actualType),
    ruleViolation = StandardRuleViolation.TYPE_MISMATCH
)

fun dataTypeMismatchResult(
    expected: String,
    sampleData: Value?,
    mismatchMessages: MismatchMessages = DefaultMismatchMessages
): Failure = Failure(
    message = mismatchMessages.typeMismatch(
        expectedType = expected,
        actualValue = mismatchMessages.toPartFromValue(sampleData),
        actualType = mismatchMessages.inferTypeFromValue(sampleData)
    ),
    ruleViolation = StandardRuleViolation.TYPE_MISMATCH
)

fun dataTypeMismatchResult(
    pattern: Pattern,
    sampleData: Value?,
    mismatchMessages: MismatchMessages = DefaultMismatchMessages
): Failure = Failure(
    message = mismatchMessages.typeMismatch(pattern, sampleData),
    ruleViolation = StandardRuleViolation.TYPE_MISMATCH
)

// Constraint Mismatch
fun constraintMismatchResult(
    expected: String,
    actual: String,
    mismatchMessages: MismatchMessages = DefaultMismatchMessages
): Failure = Failure(
    message = mismatchMessages.valueMismatch(expected = expected, actual = actual),
    ruleViolation = StandardRuleViolation.CONSTRAINT_VIOLATION
)

fun constraintMismatchResult(
    expected: String,
    actual: Value?,
    mismatchMessages: MismatchMessages = DefaultMismatchMessages
): Failure = Failure(
    message = mismatchMessages.typeMismatch(
        expectedType = expected,
        actualValue = mismatchMessages.toPartFromValue(actual),
        actualType = mismatchMessages.inferTypeFromValue(actual)
    ),
    ruleViolation = StandardRuleViolation.CONSTRAINT_VIOLATION
)

// Pattern Mismatch Result
fun patternMismatchResult(
    thisPattern: Pattern,
    otherPattern: Pattern,
    mismatchMessages: MismatchMessages = DefaultMismatchMessages
): Failure = Failure(
    message = mismatchMessages.patternMismatch(thisPattern, otherPattern),
    ruleViolation = StandardRuleViolation.TYPE_MISMATCH
)
