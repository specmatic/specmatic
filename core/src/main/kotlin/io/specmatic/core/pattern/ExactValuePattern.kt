package io.specmatic.core.pattern

import io.specmatic.core.FailureReason
import io.specmatic.core.Resolver
import io.specmatic.core.Result
import io.specmatic.core.StandardRuleViolation
import io.specmatic.core.pattern.config.NegativePatternConfiguration
import io.specmatic.core.pattern.fold.ConstantPatternCase
import io.specmatic.core.pattern.fold.PatternVisitor
import io.specmatic.core.utilities.firstSuccessOrFailures
import io.specmatic.core.value.NullValue
import io.specmatic.core.value.ScalarValue
import io.specmatic.core.value.Value
import io.specmatic.core.valueMismatchResult

data class ExactValuePattern(
    override val pattern: Value,
    override val typeAlias: String? = null,
    val discriminator: Boolean = false,
    private val mutationProvenance: Boolean = false,
) : Pattern {
    override fun <C, R> accept(visitor: PatternVisitor<C, R>, context: C): R {
        return visitor.constant(ConstantPatternCase(pattern = this, context = context))
    }

    override fun matches(sampleData: Value?, resolver: Resolver): Result {
        return when (pattern == sampleData) {
            true -> Result.Success()
            else -> {
                if (discriminator) {
                    val errorMessage = "Expected the value of discriminator property to be ${pattern.displayableValue()} but it was ${sampleData?.displayableValue().takeUnless { it.isNullOrEmpty() } ?: "\"\""}"
                    Result.Failure(errorMessage, failureReason = FailureReason.DiscriminatorMismatch, ruleViolation = StandardRuleViolation.DISCRIMINATOR_MISMATCH)
                } else
                    valueMismatchResult(pattern, sampleData, resolver.mismatchMessages)
            }
        }
    }

    override fun encompasses(otherPattern: Pattern, thisResolver: Resolver, otherResolver: Resolver, typeStack: TypeStack): Result {
        return encompasses(this, otherPattern, thisResolver, otherResolver, typeStack)
    }

    override fun fitsWithin(otherPatterns: List<Pattern>, thisResolver: Resolver, otherResolver: Resolver, typeStack: TypeStack): Result {
        return otherPatterns.firstSuccessOrFailures { it.matches(pattern, otherResolver) }.fold(
            onSuccess = { Result.Success() },
            onFailure = { failures -> failures.firstOrNull() ?: Result.Failure("No matching patterns.") }
        )
    }

    override fun listOf(valueList: List<Value>, resolver: Resolver): Value {
        return pattern.listOf(valueList)
    }

    override fun generate(resolver: Resolver) = pattern
    override fun newBasedOn(row: Row, resolver: Resolver): Sequence<ReturnValue<Pattern>> {
        return sequenceOf(HasValue(this, "is set to exact value of ${pattern.displayableValue()}"))
    }

    override fun newBasedOn(resolver: Resolver): Sequence<Pattern> = sequenceOf(this)
    override fun negativeBasedOn(row: Row, resolver: Resolver, config: NegativePatternConfiguration): Sequence<ReturnValue<Pattern>> = sequence {
        if (pattern is ScalarValue && pattern !is NullValue) {
            val alteredValue = pattern.alterValue()
            yield(HasValue(ExactValuePattern(alteredValue, mutationProvenance = true), "is mutated from ${pattern.displayableValue()} to ${alteredValue.displayableValue()}"))
        }

        yieldAll(pattern.type().negativeBasedOn(Row(), resolver))
    }

    override fun parse(value: String, resolver: Resolver): Value = pattern.type().parse(value, resolver)

    override val typeName: String = pattern.displayableValue()

    override fun toString(): String = pattern.toStringLiteral()

    fun isMutation(): Boolean = mutationProvenance

    // Mutation provenance describes how a pattern was produced, not the exact pattern's structural identity.
    override fun equals(other: Any?): Boolean {
        return other is ExactValuePattern &&
            pattern == other.pattern &&
            typeAlias == other.typeAlias &&
            discriminator == other.discriminator
    }

    override fun hashCode(): Int {
        var result = pattern.hashCode()
        result = 31 * result + typeAlias.hashCode()
        result = 31 * result + discriminator.hashCode()
        return result
    }
}
