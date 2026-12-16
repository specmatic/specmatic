package io.specmatic.core.pattern

import io.specmatic.core.FailureReason
import io.specmatic.core.Resolver
import io.specmatic.core.Result
import io.specmatic.core.value.StringValue
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Nested
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource

internal class DiscriminatorTest {
    private val resolver = Resolver()
    private val cat = JSONObjectPattern(mapOf("type" to StringPattern(), "lives" to NumberPattern()), typeAlias = "(Cat)")
    private val dog = JSONObjectPattern(mapOf("type" to StringPattern(), "bark" to BooleanPattern()), typeAlias = "(Dog)")
    private val discriminator = Discriminator(
        property = "type",
        values = setOf("CAT", "TIGER", "DOG"),
        mapping = mapOf(
            "CAT" to "#/components/schemas/Cat",
            "TIGER" to "#/components/schemas/Cat",
            "DOG" to "#/components/schemas/Dog",
        ),
    )

    @Nested
    inner class Binding {
        @Test
        fun `binds each mapped value to the same schema`() {
            val patterns = discriminator.updatePatternsWithDiscriminator(listOf(cat), resolver)
                .map { it.value as JSONObjectPattern }

            assertThat(patterns.map { (it.patternForKey("type") as ExactValuePattern).pattern })
                .containsExactly(StringValue("CAT"), StringValue("TIGER"))
            assertThat(patterns.map { it.patternForKey("lives") })
                .containsExactly(NumberPattern(), NumberPattern())
        }

        @Test
        fun `keeps already bound cases without duplicating aliases`() {
            val bound = cat.updateWithDiscriminatorValue(
                resolver = resolver,
                discriminatorValue = "TIGER",
                discriminatorPropertyName = "type",
            ).value

            val patterns = discriminator.updatePatternsWithDiscriminator(listOf(bound), resolver)
            assertThat(patterns).hasSize(1)
            assertThat(patterns.single().value).isSameAs(bound)
            assertThat(((patterns.single().value as JSONObjectPattern).patternForKey("type") as ExactValuePattern).pattern)
                .isEqualTo(StringValue("TIGER"))
        }

        @Test
        fun `expands unbound schemas alongside already bound cases`() {
            val bound = cat.updateWithDiscriminatorValue(
                resolver = resolver,
                discriminatorValue = "TIGER",
                discriminatorPropertyName = "type",
            ).value

            val patterns = discriminator.updatePatternsWithDiscriminator(listOf(bound, dog), resolver)
                .map { it.value as JSONObjectPattern }

            assertThat(patterns.map { (it.patternForKey("type") as ExactValuePattern).pattern })
                .containsExactly(StringValue("TIGER"), StringValue("DOG"))
        }

        @Test
        fun `preserves optional discriminator keys when binding aliases`() {
            val optional = cat.copy(pattern = mapOf("type?" to StringPattern(), "lives" to NumberPattern()))
            val patterns = discriminator.updatePatternsWithDiscriminator(listOf(optional), resolver)
                .map { it.value as JSONObjectPattern }

            assertThat(patterns.map { it.pattern.keys })
                .containsExactly(setOf("type?", "lives"), setOf("type?", "lives"))
            assertThat(patterns.map { (it.patternForKey("type") as ExactValuePattern).pattern })
                .containsExactly(StringValue("CAT"), StringValue("TIGER"))
        }

        @Test
        fun `resolves schema references before binding aliases`() {
            val resolver = Resolver(newPatterns = mapOf("(Cat)" to cat))
            val patterns = discriminator.updatePatternsWithDiscriminator(listOf(DeferredPattern("(Cat)")), resolver)
                .map { it.value as JSONObjectPattern }

            assertThat(patterns.map { (it.patternForKey("type") as ExactValuePattern).pattern })
                .containsExactly(StringValue("CAT"), StringValue("TIGER"))
        }

        @Test
        fun `leaves unmapped and non object patterns unchanged`() {
            val unmapped = JSONObjectPattern(mapOf("type" to StringPattern()), typeAlias = "(Bird)")
            val scalar = StringPattern()

            val patterns = discriminator.updatePatternsWithDiscriminator(listOf(unmapped, scalar), resolver)
            assertThat(patterns.map { it.value }).containsExactly(unmapped, scalar)
        }

        @Test
        fun `reports a conflicting alias without replacing the target constraint`() {
            val constrained = cat.copy(pattern = cat.pattern + ("type" to ExactValuePattern(StringValue("CAT"))))
            val results = discriminator.updatePatternsWithDiscriminator(listOf(constrained), resolver)

            assertThat(results).hasSize(2)
            assertThat(results[0]).isInstanceOf(HasValue::class.java)
            assertThat(results[1]).isInstanceOf(HasFailure::class.java)
        }
    }

    @Nested
    inner class Matching {
        @ParameterizedTest
        @ValueSource(strings = ["CAT", "TIGER"])
        fun `matches each alias against the target payload`(alias: String) {
            val sample = parsedJSONObject("""{"type":"$alias","lives":9}""")
            val result = discriminator.matches(sample, listOf(dog, cat), null, resolver)
            assertThat(result).isInstanceOf(Result.Success::class.java)
        }

        @Test
        fun `matches a different mapped schema`() {
            val sample = parsedJSONObject("""{"type":"DOG","bark":true}""")
            val result = discriminator.matches(sample, listOf(cat, dog), null, resolver)
            assertThat(result).isInstanceOf(Result.Success::class.java)
        }

        @Test
        fun `rejects a payload belonging to another target`() {
            val sample = parsedJSONObject("""{"type":"TIGER","bark":true}""")
            val result = discriminator.matches(sample, listOf(dog, cat), null, resolver)
            assertThat(result).isInstanceOf(Result.Failure::class.java)
        }

        @Test
        fun `rejects an unknown discriminator value`() {
            val sample = parsedJSONObject("""{"type":"BIRD","lives":9}""")
            val result = discriminator.matches(sample, listOf(dog, cat), null, resolver) as Result.Failure
            assertThat(result.failureReason).isEqualTo(FailureReason.DiscriminatorMismatch)
        }

        @Test
        fun `requires the discriminator for a complete match`() {
            val sample = parsedJSONObject("""{"lives":9}""")
            val result = discriminator.matches(sample, listOf(dog, cat), null, resolver)
            assertThat(result).isInstanceOf(Result.Failure::class.java)
        }

        @Test
        fun `allows a missing discriminator for a partial match`() {
            val sample = parsedJSONObject("""{"lives":9}""")
            val result = discriminator.matches(sample, listOf(dog, cat), null, resolver.partializeKeyCheck())
            assertThat(result).isInstanceOf(Result.Success::class.java)
        }
    }
}
