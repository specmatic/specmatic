package io.specmatic.conversions.lenient

import io.specmatic.core.BreadCrumb
import io.specmatic.core.Result
import io.specmatic.core.RuleViolation
import io.specmatic.core.jsonoperator.PathSegment
import io.specmatic.core.pattern.toFailure
import io.specmatic.core.value.toBigDecimal

data class CollectorContext(private val collector: DiagnosticCollector = DiagnosticCollector(), private val pathSegments: List<PathSegment> = emptyList()) {
    val path: String? = pathSegments.joinToString(".", transform = PathSegment::internalPointerRepresentation).takeUnless(String::isBlank)
    val hasPath: Boolean = path != null
    val pathOrRoot: String = path ?: "/"

    fun combineImmutable(other: CollectorContext): CollectorContext {
        val otherCollector = other.toCollector()
        collector.addEntries(otherCollector.getEntries())
        return this
    }

    fun at(name: String): CollectorContext {
        val newFullPath = BreadCrumb.combine(pathOrRoot, name)
        return CollectorContext(collector, pathSegments + PathSegment.Key(name, newFullPath))
    }

    fun at(index: Int): CollectorContext {
        val newFullPath = BreadCrumb.combine(pathOrRoot, index.toString())
        return CollectorContext(collector, pathSegments + PathSegment.Index(index, newFullPath))
    }

    fun withPath(path: String): CollectorContext {
        val newSegments = PathSegment.parsePath(path).withDefault(emptyList()) { it }
        return CollectorContext(collector, newSegments)
    }

    fun <T> check(value: T, isValid: CollectorContext.(T) -> Boolean): DiagnosticMessage<T> {
        return DiagnosticMessageBuilder(this, value = value, isValid = isValid(value))
    }

    fun <T> checkOptional(value: T?, isValid: CollectorContext.(T?) -> Boolean): DiagnosticMessage<T> {
        return DiagnosticMessageBuilder(this, value = value, isValid = isValid(value))
    }

    fun <T> check(name: String, value: T, isValid: CollectorContext.(T) -> Boolean): DiagnosticMessage<T> {
        return DiagnosticMessageBuilder(this, name, value, isValid(value))
    }

    fun <T> checkOptional(name: String, value: T?, isValid: CollectorContext.(T?) -> Boolean): DiagnosticMessage<T> {
        return DiagnosticMessageBuilder(this, name, value, isValid(value))
    }

    fun attempt(
        message: String? = null,
        ruleViolation: RuleViolation? = null,
        block: (CollectorContext) -> Unit
    ): Boolean {
        return runCatching { block(this); true }.getOrElse { e ->
            recordEntry(exceptionFailure(e, message, ruleViolation))
            false
        }
    }

    fun record(
        message: String,
        isWarning: Boolean = false,
        ruleViolation: RuleViolation? = null,
        fallbackHint: String? = null
    ) {
        val failure = Result.Failure(message = message, isPartial = isWarning, ruleViolation = ruleViolation)
        recordEntry(failure.breadCrumb(pathOrRoot), fallbackHint)
    }

    fun buildPath(name: String): String {
        return (pathSegments + PathSegment.Key(name, pathOrRoot)).joinToString(
            separator = ".",
            transform = PathSegment::internalPointerRepresentation
        )
    }

    fun recordEntry(entry: Result.Failure, fallbackHint: String? = null) = collector.record(entry, fallbackHint)

    fun toCollector(): DiagnosticCollector = collector

    fun recordException(
        message: String,
        exception: Throwable,
        fallbackHint: String,
        ruleViolation: RuleViolation? = null
    ) {
        recordEntry(exceptionFailure(exception, message, ruleViolation), fallbackHint)
    }

    private fun exceptionFailure(exception: Throwable, message: String?, ruleViolation: RuleViolation?): Result.Failure {
        val cause = exception.toFailure()
        val failure = when {
            message != null -> Result.Failure(message = message, cause = cause, ruleViolation = ruleViolation)
            ruleViolation != null -> cause.withRuleViolation(ruleViolation)
            else -> cause
        }
        return failure.breadCrumb(pathOrRoot)
    }

    fun <T: Number> requireMinimum(name: String, value: T, minimum: T, ruleViolation: RuleViolation, message: ((T, T) -> String)? = null): T {
        val valueInBigDecimal = value.toBigDecimal()
        val minimumInBigDecimal = minimum.toBigDecimal()
        return check(name = name, value = value, isValid = { valueInBigDecimal >= minimumInBigDecimal })
            .violation { ruleViolation }
            .message { message?.invoke(value, minimum) ?: "$name $value cannot be less than $minimum" }
            .orUse("Using $minimum for $name.") { minimum }
            .build()
    }

    fun <T: Number> requireGreaterThanOrEqualOrDrop(name: String, value: T, minimum: T, ruleViolation: RuleViolation, message: ((T, T) -> String)? = null): T? {
        val valueInBigDecimal = value.toBigDecimal()
        val minimumInBigDecimal = minimum.toBigDecimal()
        return check<T?>(name = name, value = value, isValid = { valueInBigDecimal >= minimumInBigDecimal })
            .violation { ruleViolation }
            .message { message?.invoke(value, minimum) ?: "$name must be greater than or equal to $minimum" }
            .orUse("Ignoring $name.") { null }
            .build()
    }
}
