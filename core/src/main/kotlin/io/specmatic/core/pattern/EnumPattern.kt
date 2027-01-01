package io.specmatic.core.pattern

import io.specmatic.conversions.OpenApiLintViolations
import io.specmatic.conversions.lenient.CollectorContext
import io.specmatic.core.Resolver
import io.specmatic.core.Result
import io.specmatic.core.Substitution
import io.specmatic.core.pattern.config.NegativePatternConfiguration
import io.specmatic.core.pattern.fold.DelegatedPatternCase
import io.specmatic.core.value.NullValue
import io.specmatic.core.value.StringValue
import io.specmatic.core.value.Value
import io.specmatic.core.pattern.fold.PatternVisitor

private fun validEnumValues(values: List<Value>, key: String?, typeAlias: String?, example: String?, nullable: Boolean, multiType: Boolean): AnyPattern {
    validateEnumValues(values, nullable, multiType)
    val sortedValues = values.sortedWith(compareBy { it is StringValue })
    val patterns = sortedValues.map { ExactValuePattern(it) }
    return AnyPattern(
        patterns,
        key,
        typeAlias,
        example,
        extensions = patterns.extractCombinedExtensions()
    )
}

fun not(boolean: Boolean) = !boolean
fun validateEnumValues(values: List<Value>, enumIsNullable: Boolean, multiType: Boolean) {
    val enumOptionsContainNull = values.any { it is NullValue }
    if (not(enumIsNullable) yet enumOptionsContainNull) throw ContractException("Enum values cannot be null as the enum is not nullable")
    if (enumIsNullable yet not(enumOptionsContainNull)) throw ContractException("Enum values must contain null as the enum is nullable")
    if (multiType) return

    val types = values.filterNot { it is NullValue }.map { it.displayableType() }
    val distinctTypes = types.distinct()
    if (distinctTypes.size > 1) throw ContractException("""
    One or more enum values do not match the specified type, Found types: ${distinctTypes.joinToString(", ")}
    """.trimIndent())
}

private infix fun Boolean.yet(otherBooleanValue: Boolean): Boolean {
    return this && otherBooleanValue
}

data class EnumPattern(override val pattern: AnyPattern, val nullable: Boolean) : Pattern by pattern, ScalarType {
    override fun <C, R> accept(visitor: PatternVisitor<C, R>, context: C): R {
        return visitor.delegated(
            case = DelegatedPatternCase(
                pattern = this,
                context = context,
                delegate = pattern,
                delegateClass = AnyPattern::class.java,
                rewrapPattern = { delegate -> copy(pattern = delegate) },
            ),
        )
    }

    constructor(
        values: List<Value>,
        key: String? = null,
        typeAlias: String? = null,
        example: String? = null,
        nullable: Boolean = false,
        multiType: Boolean = false
    ) : this (validEnumValues(values, key, typeAlias, example, nullable, multiType), nullable)

    override fun resolveSubstitutions(
        substitution: Substitution,
        value: Value,
        resolver: Resolver,
        key: String?
    ): ReturnValue<Value> {
        return scalarResolveSubstitutions(substitution, value, key, this, resolver)
    }

    override fun matches(sampleData: Value?, resolver: Resolver): Result {
        if(sampleData is StringValue && (sampleData.hasSupportedTemplate())) {
            return Result.Success()
        }

        return pattern.matches(sampleData, resolver)
    }

    fun withExample(example: String?): EnumPattern {
        return this.copy(pattern = pattern.copy(example = example))
    }

    override fun newBasedOn(row: Row, resolver: Resolver): Sequence<ReturnValue<Pattern>> {
        return pattern.newBasedOn(row, resolver).map {
            it.ifHasValue {
                HasValue(it.value, "is set to '${it.value}' from enum")
            }
        }
    }

    override fun negativeBasedOn(row: Row, resolver: Resolver, config: NegativePatternConfiguration): Sequence<ReturnValue<Pattern>> {
        if (!config.withDataTypeNegatives) return emptySequence()
        if (nullable && pattern.pattern.size == 1) {
            return pattern.pattern.single().negativeBasedOn(row, resolver).map { it: ReturnValue<Pattern> ->
                it.ifHasValue {scalarAnnotation(this@EnumPattern, it.value)}
            }
        }

        val enumValues = pattern.pattern.mapNotNull { (it as? ExactValuePattern)?.pattern }.toSet()
        val enumDataTypes = enumValues.map { it.deepPattern() }.toSet()
        return pattern.negativeBasedOn(row, resolver).filter { negativePattern: ReturnValue<Pattern> ->
            if (negativePattern !is HasValue) return@filter true
            when (val candidate = negativePattern.value) {
                is ExactValuePattern -> candidate.pattern !in enumValues
                else -> candidate !in enumDataTypes
            }
        }.distinctBy { it: ReturnValue<Pattern> ->
            if (it !is HasValue) return@distinctBy it
            when (val candidate = it.value) {
                is ExactValuePattern -> candidate.pattern.deepPattern()
                else -> candidate
            }
        }.map { it: ReturnValue<Pattern> ->
            it.ifHasValue {
                scalarAnnotation(this@EnumPattern, it.value)
            }
        }
    }

    override fun fillInTheBlanks(value: Value, resolver: Resolver, removeExtraKeys: Boolean): ReturnValue<Value> {
        val patternToConsider = when (val resolvedPattern = resolveToPattern(value, resolver, this)) {
            is ReturnFailure -> return resolvedPattern.cast()
            else -> resolvedPattern.value
        }

        return if (isPatternToken(value) && patternToConsider == this) HasValue(resolver.generate(this))
        else pattern.fillInTheBlanks(value, resolver, removeExtraKeys)
    }

    override fun fixValue(value: Value, resolver: Resolver): Value {
        return fixValue(value, this, resolver)
    }

    override fun equals(other: Any?): Boolean = other is EnumPattern && other.pattern == this.pattern

    override fun hashCode(): Int = pattern.hashCode()

    override fun toNullable(defaultValue: String?): EnumPattern {
        if (nullable) return this
        return copy(nullable = true, pattern = pattern.copy(pattern = pattern.pattern.plus(ExactValuePattern(NullValue))))
    }

    companion object {
        fun from(values: List<Value>, pattern: Pattern, isNullable: Boolean, isMultiType: Boolean, typeAlias: String, collectorContext: CollectorContext): EnumPattern {
            val (nullableFixed, derivedNullable) = fixNullableMismatch(values, isNullable, collectorContext)
            val (fixedValues, derivedMultiType) = fixEnumPatternMismatch(nullableFixed, pattern, isMultiType, collectorContext)
            return runCatching {
                EnumPattern(
                    values = fixedValues,
                    typeAlias = typeAlias,
                    nullable = derivedNullable,
                    multiType = derivedMultiType
                )
            }.getOrElse { e ->
                collectorContext.at("enum").recordException(
                    message = "Failed to validate enum definition",
                    exception = e,
                    fallbackHint = "Accepting the remaining enum values as nullable and without enforcing a single schema type."
                )
                EnumPattern(values = fixedValues, typeAlias = typeAlias, nullable = true, multiType = true)
            }
        }

        private fun fixNullableMismatch(values: List<Value>, isNullable: Boolean, collectorContext: CollectorContext): Pair<List<Value>, Boolean> {
            if (!isNullable && values.all { it is NullValue }) {
                collectorContext.at("enum").record(
                    message = "Only nullable enums can contain null, converting the enum to be nullable",
                    ruleViolation = OpenApiLintViolations.ENUM_NULLABILITY_COERCION
                )
                return Pair(values.distinct(), true)
            }

            val distinctValues = values.distinct()
            val indexOfNullValue = distinctValues.indexOfFirst { it is NullValue }
            val nullValueContext = if (indexOfNullValue != -1) {
                collectorContext.at("enum").at(indexOfNullValue)
            } else {
                collectorContext.at("enum")
            }

            return nullValueContext.check(
                value = Pair(distinctValues, isNullable),
                isValid = {
                    when {
                        isNullable && indexOfNullValue == -1 -> false
                        !isNullable && indexOfNullValue != -1 -> false
                        else -> true
                    }
                }
            ).violation {
                OpenApiLintViolations.ENUM_NULLABILITY_COERCION
            }.message {
                if (isNullable) "Enum values must contain null if the enum is marked nullable"
                else "Enum values cannot contain null if the enum is not nullable"
            }.orUse(
                if (isNullable) "Allowing null as a valid enum value."
                else "Removing null from allowed enum values."
            ) {
                Pair(if (isNullable) distinctValues.plus(NullValue) else distinctValues.filterNot { it is NullValue }, isNullable)
            }.build()
        }

        private fun fixEnumPatternMismatch(values: List<Value>, pattern: Pattern, isMultiType: Boolean, collectorContext: CollectorContext): Pair<List<Value>, Boolean> {
            if (isMultiType || values.none { it !is NullValue }) return values to true
            val validValues = values.withIndex().mapNotNull { (index, value) ->
                if (value is NullValue) return@mapNotNull value
                if (pattern.matches(value, Resolver()).isSuccess()) return@mapNotNull value
                val parsedValue = runCatching { pattern.parse(value.toUnformattedString(), Resolver()) }.getOrNull()
                collectorContext.at("enum").at(index).record(
                    message = "Enum value ${value.displayableValue()} does not match the declared enum schema",
                    ruleViolation = OpenApiLintViolations.ENUM_VALUE_SCHEMA_MISMATCH,
                    fallbackHint = if (parsedValue != null) "Converting ${value.displayableValue()} to ${parsedValue.displayableValue()}." else "Ignoring this enum value."
                )
                parsedValue
            }

            return when {
                validValues.isEmpty() || validValues.all { it is NullValue } -> {
                    collectorContext.record(
                        message = "No enum value matches the declared schema. Retaining all values and treating enum as multi-type",
                        ruleViolation = OpenApiLintViolations.ENUM_VALUE_SCHEMA_MISMATCH
                    )
                    values to true
                }
                validValues.size < values.size -> validValues to false
                else -> validValues to false
            }
        }
    }
}