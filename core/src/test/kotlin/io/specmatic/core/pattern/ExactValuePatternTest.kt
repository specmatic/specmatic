package io.specmatic.core.pattern

import io.specmatic.GENERATION
import io.specmatic.core.Resolver
import io.specmatic.core.Result
import io.specmatic.core.StandardRuleViolation
import io.specmatic.toViolationReportString
import io.specmatic.core.value.BooleanValue
import org.junit.jupiter.api.Test
import io.specmatic.core.value.NullValue
import io.specmatic.core.value.NumberValue
import io.specmatic.core.value.StringValue
import io.specmatic.core.value.Value
import io.specmatic.core.DefaultMismatchMessages
import io.specmatic.shouldNotMatch
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Tag
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.Arguments
import org.junit.jupiter.params.provider.MethodSource
import java.util.stream.Stream

internal class ExactValuePatternTest {
    @Test
    fun `should gracefully fail when matching non null value to null value`() {
        NullValue shouldNotMatch ExactValuePattern(NumberValue(10))
    }

    @Test
    @Tag(GENERATION)
    fun `negative patterns should be generated`() {
        val result = ExactValuePattern(StringValue("data")).negativeBasedOn(Row(), Resolver()).map { it.value }.toList()
        assertThat(result.map { it.typeName }).containsExactlyInAnyOrder("\"data_\"", "null", "number", "boolean")
    }

    @ParameterizedTest
    @MethodSource("constValuesToNegativeExpectations")
    fun `should generate altered version of the value when executing negativeBasedOn`(value: Value, expectations: List<String>) {
        val pattern = ExactValuePattern(value)
        val negativePatterns = pattern.negativeBasedOn(Row(), Resolver()).toList()
        assertThat(negativePatterns.map { it.value.typeName }).containsExactlyInAnyOrderElementsOf(expectations)
    }

    @Test
    fun `mutation provenance does not change structural equality or hash code`() {
        val original = ExactValuePattern(StringValue("id-1"), typeAlias = "identifier", discriminator = true)
        val mutation = original.copy(mutationProvenance = true)

        assertThat(mutation).isEqualTo(original)
        assertThat(mutation.hashCode()).isEqualTo(original.hashCode())

        val withoutAlias = ExactValuePattern(StringValue("id-2"))
        assertThat(withoutAlias.copy(mutationProvenance = true).hashCode()).isEqualTo(withoutAlias.hashCode())
    }

    @Test
    fun `structural equality includes pattern type alias and discriminator`() {
        val original = ExactValuePattern(StringValue("id-1"), typeAlias = "identifier", discriminator = true)

        assertThat(original.copy(pattern = StringValue("id-2"))).isNotEqualTo(original)
        assertThat(original.copy(typeAlias = "other")).isNotEqualTo(original)
        assertThat(original.copy(discriminator = false)).isNotEqualTo(original)
    }

    @Test
    fun `copy retains mutation provenance`() {
        val mutation = ExactValuePattern(StringValue("id-1"), mutationProvenance = true)

        assertThat(mutation.isMutation()).isTrue()
        assertThat(mutation.copy()).isEqualTo(mutation)
        assertThat(mutation.copy().isMutation()).isTrue()
        assertThat(ExactValuePattern(StringValue("id-1")).isMutation()).isFalse()
    }

    @Test
    fun `positive string and number boundaries are marked as mutations`() {
        val stringBoundaries = StringPattern(minLength = 2, maxLength = 3)
            .newBasedOn(Row(), Resolver())
            .mapNotNull { (it as? HasValue)?.value as? ExactValuePattern }
            .toList()

        val numberBoundaries = NumberPattern(minimum = 1.toBigDecimal(), maximum = 5.toBigDecimal())
            .newBasedOn(Row(), Resolver())
            .mapNotNull { (it as? HasValue)?.value as? ExactValuePattern }
            .toList()

        assertThat(stringBoundaries).hasSize(2).allSatisfy { assertThat(it.isMutation()).isTrue() }
        assertThat(numberBoundaries).hasSize(2).allSatisfy { assertThat(it.isMutation()).isTrue() }
    }

    @Test
    fun `negative exact mutations are marked while other negative patterns remain unchanged`() {
        val exactMutation = ExactValuePattern(StringValue("id-1"))
            .negativeBasedOn(Row(), Resolver())
            .mapNotNull { (it as? HasValue)?.value as? ExactValuePattern }
            .single()

        val numberMutation = NumberPattern(minimum = 1.toBigDecimal())
            .negativeBasedOn(Row(), Resolver())
            .mapNotNull { (it as? HasValue)?.value as? ExactValuePattern }
            .single()

        assertThat(exactMutation.isMutation()).isTrue()
        assertThat(numberMutation.isMutation()).isTrue()
    }

    @Test
    fun `should encompass an any-value pattern with only one pattern that matches self`() {
        val constPattern = ExactValuePattern(NumberValue(100))
        val anyValueOneOf = AnyPattern(pattern = listOf(constPattern), extensions = emptyMap())
        val result = constPattern.encompasses(anyValueOneOf, Resolver(), Resolver())

        assertThat(result).isInstanceOf(Result.Success::class.java)
    }

    @Test
    fun `should not encompass an any-value pattern with more than one pattern that does not matches self`() {
        val constPattern = ExactValuePattern(NumberValue(100))
        val anyValueOneOf = AnyPattern(
            pattern = listOf(ExactValuePattern(NumberValue(99)), constPattern, ExactValuePattern(NumberValue(101))),
            extensions = emptyMap()
        )

        val result = constPattern.encompasses(anyValueOneOf, Resolver(), Resolver())
        assertThat(result).isInstanceOf(Result.Failure::class.java)
        assertThat(result.reportString()).isEqualToIgnoringWhitespace("""
        ${
            toViolationReportString(
                breadCrumb = null,
                details = DefaultMismatchMessages.patternMismatch("100", "99"),
                StandardRuleViolation.VALUE_MISMATCH
            )
        }
        ${
            toViolationReportString(
                breadCrumb = null,
                details = DefaultMismatchMessages.patternMismatch("100", "101"),
                StandardRuleViolation.VALUE_MISMATCH
            )
        }
        """.trimIndent())
    }

    companion object {
        @JvmStatic
        fun constValuesToNegativeExpectations(): Stream<Arguments> {
            return Stream.of(
                Arguments.of(
                    StringValue("ExactValue"),
                    listOf("\"ExactValue_\"", "number", "boolean", "null")
                ),
                Arguments.of(
                    StringValue("101"),
                    listOf("\"101_\"", "number", "boolean", "null")
                ),
                Arguments.of(
                    StringValue("false"),
                    listOf("\"false_\"", "number", "boolean", "null")
                ),
                Arguments.of(
                    NumberValue(100),
                    listOf("101", "string", "boolean", "null")
                ),
                Arguments.of(
                    BooleanValue(false),
                    listOf("true", "string", "number", "null")
                ),
                Arguments.of(
                    NullValue,
                    listOf("string", "number", "boolean")
                ),
            )
        }
    }
}
