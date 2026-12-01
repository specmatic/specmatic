package io.specmatic.core.pattern

import io.specmatic.core.matchers.MatcherEngine
import io.specmatic.core.FailureReason
import io.specmatic.core.Resolver
import io.specmatic.core.Result
import io.specmatic.core.Substitution
import io.specmatic.core.pattern.config.NegativePatternConfiguration
import io.specmatic.core.pattern.fold.OpaquePatternCase
import io.specmatic.core.pattern.fold.PatternVisitor
import io.specmatic.core.value.NullValue
import io.specmatic.core.value.ScalarValue
import io.specmatic.core.value.StringValue
import io.specmatic.core.value.Value

/**
 * Changes to any Pattern operation may affect matching, generation, derivation,
 * repair, completion, substitution and compatibility. Audit these together,
 * including intentional exceptions for negative/partial values and projections.
 */
interface Pattern {
    fun <C, R> accept(visitor: PatternVisitor<C, R>, context: C = visitor.rootContext): R {
        return visitor.opaque(OpaquePatternCase(pattern = this, context = context))
    }

    fun matches(sampleData: Value?, resolver: Resolver): Result
    fun matches(sampleData: List<Value>, resolver: Resolver): ConsumeResult<Value, Value> {
        val sample = sampleData.firstOrNull() ?: return ConsumeResult(Result.Failure("No data found. There should have been at least one."), emptyList())

        val result = this.matches(sample, resolver)

        return ConsumeResult(result, sampleData.drop(1))
    }

    fun generate(resolver: Resolver): Value
    fun generateWithAll(resolver: Resolver) = resolver.withCyclePrevention(this, this::generate)
    fun newBasedOn(row: Row, resolver: Resolver): Sequence<ReturnValue<Pattern>>
    fun negativeBasedOn(
        row: Row,
        resolver: Resolver,
        config: NegativePatternConfiguration = NegativePatternConfiguration()
    ): Sequence<ReturnValue<Pattern>>
    fun newBasedOn(resolver: Resolver): Sequence<Pattern>
    fun parse(value: String, resolver: Resolver): Value

    fun patternSet(resolver: Resolver): List<Pattern> = listOf(this)

    fun parseToType(valueString: String, resolver: Resolver): Pattern {
        return parse(valueString, resolver).exactMatchElseType()
    }

    fun encompasses(otherPattern: Pattern, thisResolver: Resolver, otherResolver: Resolver, typeStack: TypeStack = emptySet()): Result
    fun encompasses(others: List<Pattern>, thisResolver: Resolver, otherResolver: Resolver, lengthError: String, typeStack: TypeStack = emptySet()): ConsumeResult<Pattern, Pattern> {
        val otherOne = others.firstOrNull()
                ?: return ConsumeResult(Result.Failure(lengthError), emptyList())

        val result = when {
            otherOne is ExactValuePattern && otherOne.pattern is StringValue -> ExactValuePattern(this.parse(otherOne.pattern.string, thisResolver))
            else -> otherOne
        }.let { otherOneAdjustedForExactValue -> this.encompasses(otherOneAdjustedForExactValue, thisResolver, otherResolver, typeStack) }

        return ConsumeResult(result, others.drop(1))
    }

    fun fitsWithin(otherPatterns: List<Pattern>, thisResolver: Resolver, otherResolver: Resolver, typeStack: TypeStack): Result {
        val myPatternSet = patternSet(thisResolver)

        val result = myPatternSet.map { myPattern ->
            var firstFailure: Result.Failure? = null
            var enumMismatch: Result.Failure? = null
            for (otherPattern in otherPatterns) {
                when (val result = biggerEncompassesSmaller(otherPattern, myPattern, thisResolver, otherResolver, typeStack)) {
                    is Result.Success -> return@map result
                    is Result.Failure -> {
                        if (firstFailure == null) firstFailure = result
                        if (enumMismatch == null && result.hasReason(FailureReason.NumericEnumerationBaseMismatch)) enumMismatch = result
                    }
                }
            }
            enumMismatch ?: firstFailure ?: Result.Failure("No matching patterns.")
        }

        val failures = result.filterIsInstance<Result.Failure>()
        return failures.firstOrNull { it.hasReason(FailureReason.NumericEnumerationBaseMismatch) }
            ?: failures.firstOrNull()
            ?: Result.Success()
    }

    fun listOf(valueList: List<Value>, resolver: Resolver): Value

    fun toNullable(defaultValue: String?): Pattern {
        val patterns = listOf(NullPattern, this)
        return AnyPattern(patterns, example = defaultValue, extensions = patterns.extractCombinedExtensions())
    }

    fun resolveSubstitutions(substitution: Substitution, value: Value, resolver: Resolver, key: String? = null): ReturnValue<Value> {
        return scalarResolveSubstitutions(substitution, value, key, this, resolver)
    }

    fun getTemplateTypes(key: String, value: Value, resolver: Resolver): ReturnValue<Map<String, Pattern>> {
        return if(value is StringValue && value.string.startsWith("{{@") && value.string.endsWith("}}"))
            HasValue(mapOf(key to this))
        else
            HasValue(emptyMap())
    }

    fun fillInTheBlanks(value: Value, resolver: Resolver, removeExtraKeys: Boolean = false): ReturnValue<Value> {
        return fillInTheBlanksWithPattern(value, resolver, this)
    }

    fun addTypeAliasesToConcretePattern(concretePattern: Pattern, resolver: Resolver, typeAlias: String? = null): Pattern {
        return concretePattern
    }

    fun eliminateOptionalKey(value: Value, resolver: Resolver): Value {
        return value
    }

    fun fixValue(value: Value, resolver: Resolver): Value {
        return fixValue(value, this, resolver)
    }

    fun patternFrom(
        value: Value,
        resolver: Resolver,
        parseValueToType: (Value) -> Pattern = { it.deepPattern() }
    ): Pattern =
        patternFromValueUsing(this, value, resolver, parseValueToType)

    val typeAlias: String?
    val typeName: String
    val pattern: Any
}

private val matcherEngine: MatcherEngine? by lazy { MatcherEngine.load() }

fun patternFromValueUsing(
    originalPattern: Pattern,
    value: Value,
    resolver: Resolver,
    parseValueToType: (Value) -> Pattern
): Pattern {
    if(value !is StringValue) return parseValueToType(value)
    if(isPatternToken(value)) return DeferredPattern(value.string)
    if (isDollarMethodOrLookup(value) && !isSubstitution(value)) {
        val loadedMatcherEngine =
            matcherEngine ?: throw IllegalStateException("Matcher is not supported in Specmatic Open Source")
        return loadedMatcherEngine.patternFrom(
            value = value,
            originalPattern = originalPattern,
            resolver = resolver,
        )
    }
    return parseValueToType(value)
}

fun fillInTheBlanksWithPattern(value: Value, resolver: Resolver, self: Pattern): ReturnValue<Value> {
    val resolvedPattern = when (val resolvedPattern = resolveToPattern(value, resolver, self)) {
        is ReturnFailure -> return resolvedPattern.cast()
        else -> resolvedPattern.value
    }

    return when {
        isPatternToken(value) -> runCatching { resolver.generate(resolvedPattern) }.map(::HasValue).getOrElse(::HasException)
        resolver.isNegative -> HasValue(value)
        else -> resolvedPattern.matches(value, resolver).toReturnValue(value)
    }
}

fun resolveToPattern(value: Value, resolver: Resolver, self: Pattern): ReturnValue<Pattern> {
    if (value !is StringValue || !value.isPatternToken()) return HasValue(self)

    return runCatching {
        val pattern = resolver.getPattern(value.string)
        if (pattern is AnyValuePattern) return@runCatching HasValue(self)
        if (resolver.isNegative) return@runCatching HasValue(pattern)
        self.encompasses(pattern, resolver, resolver).toReturnValue(pattern)
    }.getOrElse(::HasException)
}

fun Pattern.isDiscriminator(): Boolean {
    return this is ExactValuePattern && this.discriminator
}

fun fillInIfPatternToken(value: Value, pattern: Pattern, resolver: Resolver): ReturnValue<Value> {
    if (value !is StringValue || !value.isPatternToken()) return HasValue(value)
    return runCatching { pattern.fillInTheBlanks(StringValue("(anyvalue)"), resolver) }.getOrElse(::HasException)
}

fun fixValue(value: Value, pattern: Pattern, resolver: Resolver): Value {
    val parsedValueIfScalar = if (value !is NullValue && pattern is ScalarType && value is ScalarValue) {
        runCatching { pattern.parse(value.toStringLiteral(), resolver) }.getOrDefault(value)
    } else {
        value
    }

    return parsedValueIfScalar.takeIf {
        resolver.matchesPattern(pattern, parsedValueIfScalar).isSuccess()
    } ?: resolver.generate(pattern)
}

fun scalarResolveSubstitutions(substitution: Substitution, value: Value, key: String?, pattern: Pattern, resolver: Resolver): ReturnValue<Value> {
    return substitution.substitute(value, pattern, resolver, key)
}
