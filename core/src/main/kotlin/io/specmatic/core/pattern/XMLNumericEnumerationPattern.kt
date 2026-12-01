package io.specmatic.core.pattern

import io.specmatic.core.FailureReason
import io.specmatic.core.Resolver
import io.specmatic.core.Result
import io.specmatic.core.constraintMismatchResult
import io.specmatic.core.dataTypeMismatchResult
import io.specmatic.core.pattern.config.NegativePatternConfiguration
import io.specmatic.core.value.CDATAValue
import io.specmatic.core.value.JSONArrayValue
import io.specmatic.core.value.NumberValue
import io.specmatic.core.value.StringValue
import io.specmatic.core.value.Value

private const val decimalSyntax = "[+-]?(?:[0-9]+(?:\\.[0-9]*)?|\\.[0-9]+)"
private val floatingLiteral = Regex("$decimalSyntax(?:[eE][+-]?[0-9]+)?")

private enum class XsdNumericSyntax(
    private val syntax: Regex,
    private val parse: (String) -> Number,
    private val isFloatingPoint: Boolean = false,
) {
    INTEGER(Regex("[+-]?[0-9]+"), { it.toBigInteger() }),
    DECIMAL(Regex(decimalSyntax), { it.toBigDecimal().stripTrailingZeros() }),
    FLOAT(floatingLiteral, { it.toFloat().let { value -> if (value == 0f) 0f else value } }, true),
    DOUBLE(floatingLiteral, { it.toDouble().let { value -> if (value == 0.0) 0.0 else value } }, true);

    fun comparisonValue(baseType: String, literal: String): Number {
        val text = XsdStringWhitespace.COLLAPSE.normalize(literal)
        if (isFloatingPoint && text in setOf("INF", "-INF", "NaN")) {
            throw ContractException("Value '$literal' is non-finite and unsupported for xs:$baseType enumerations.")
        }
        if (!syntax.matches(text)) throw ContractException("Value '$literal' is invalid for xs:$baseType.")

        val value = parse(text)
        if (isFloatingPoint && !value.toDouble().isFinite()) {
            throw ContractException("Value '$literal' is non-finite for xs:$baseType.")
        }
        return value
    }

    companion object {
        fun forBaseType(baseType: String): XsdNumericSyntax = when (baseType) {
            "decimal" -> DECIMAL
            "float" -> FLOAT
            "double" -> DOUBLE
            else -> INTEGER
        }
    }
}

@ConsistentCopyVisibility
internal data class XMLNumericEnumerationPattern private constructor(
    private val baseType: String,
    private val members: Map<Number, String>,
) : ScalarType {
    override val typeAlias: String? = null
    override val typeName: String get() = "xs:$baseType enumeration"
    override val pattern: String get() = "$typeName (${members.values.joinToString()})"

    override fun parse(value: String, resolver: Resolver): Value = StringValue(value, xml = true)

    override fun matches(sampleData: Value?, resolver: Resolver): Result {
        if (sampleData !is StringValue) return dataTypeMismatchResult(this, sampleData, resolver.mismatchMessages)
        if (sampleData.hasSupportedTemplate()) return Result.Success()

        val number = try {
            XsdNumericSyntax.forBaseType(baseType).comparisonValue(baseType, sampleData.string)
        } catch (e: ContractException) {
            return e.failure()
        }
        return if (number in members) Result.Success()
        else constraintMismatchResult("one of ${members.values.joinToString()}", sampleData, resolver.mismatchMessages)
    }

    override fun matches(sampleData: List<Value>, resolver: Resolver): ConsumeResult<Value, Value> {
        if (sampleData.any { it !is StringValue && it !is CDATAValue }) return super.matches(sampleData, resolver)
        return ConsumeResult(matches(StringValue(sampleData.joinToString("") { it.toStringLiteral() }), resolver), emptyList())
    }

    override fun generate(resolver: Resolver): Value = StringValue(members.values.random(), xml = true)

    override fun newBasedOn(row: Row, resolver: Resolver): Sequence<ReturnValue<Pattern>> =
        variants().map { HasValue(it, "is set to '${it.members.values.single()}' from enum") }

    override fun newBasedOn(resolver: Resolver): Sequence<Pattern> = variants()

    private fun variants(): Sequence<XMLNumericEnumerationPattern> =
        members.asSequence().map { (number, spelling) -> copy(members = mapOf(number to spelling)) }

    override fun negativeBasedOn(
        row: Row,
        resolver: Resolver,
        config: NegativePatternConfiguration,
    ): Sequence<ReturnValue<Pattern>> =
        EnumPattern(members.values.map { StringValue(it, xml = true) })
            .negativeBasedOn(row, resolver, config)
            .filter { candidate ->
                val exact = (candidate as? HasValue)?.value as? ExactValuePattern
                exact == null || !matches(exact.pattern, resolver).isSuccess()
            }

    override fun encompasses(
        otherPattern: Pattern,
        thisResolver: Resolver,
        otherResolver: Resolver,
        typeStack: TypeStack,
    ): Result = when (val other = resolvedHop(otherPattern, otherResolver)) {
        is ExactValuePattern -> matches(other.pattern, thisResolver)
        is XMLNumericEnumerationPattern -> when {
            baseType != other.baseType -> Result.Failure(
                "Compatibility could not be established between $typeName and ${other.typeName}. " +
                    "Numeric enumeration compatibility requires the same XSD base type.",
                failureReason = FailureReason.NumericEnumerationBaseMismatch,
            )
            members.keys.containsAll(other.members.keys) -> Result.Success()
            else -> Result.Failure("Expected an enumeration within ${members.values.joinToString()}, actual was ${other.members.values.joinToString()}")
        }
        else -> Result.Failure("Compatibility could not be established between $typeName and ${other.typeName}")
    }

    internal fun fitsWithinNumberPattern(numberPattern: NumberPattern, resolver: Resolver): Result =
        Result.fromResults(members.values.map { spelling ->
            try {
                val text = XsdStringWhitespace.COLLAPSE.normalize(spelling)
                numberPattern.matches(numberPattern.parse(text, resolver), resolver)
            } catch (e: ContractException) {
                e.failure()
            }
        })

    override fun listOf(valueList: List<Value>, resolver: Resolver): Value = JSONArrayValue(valueList)

    companion object {
        fun from(
            baseType: String,
            declaredBase: String,
            literals: Set<String>,
            constraints: NumberPattern,
            inherited: XMLNumericEnumerationPattern?,
        ): XMLNumericEnumerationPattern {
            val resolver = Resolver()
            val members = linkedMapOf<Number, String>()
            val syntax = XsdNumericSyntax.forBaseType(baseType)
            for (literal in literals) {
                try {
                    val value = syntax.comparisonValue(baseType, literal)
                    val validation = constraints.matches(NumberValue(value), resolver)
                    if (!validation.isSuccess()) throw ContractException(validation.reportString())
                    if (inherited != null && value !in inherited.members)
                        throw ContractException("Value is outside the inherited enumeration of $declaredBase.")
                    members.putIfAbsent(value, literal)
                } catch (e: ContractException) {
                    throw ContractException("Invalid XSD enumeration member '$literal' for '$declaredBase'.", exceptionCause = e)
                }
            }
            return XMLNumericEnumerationPattern(baseType, members)
        }
    }
}
