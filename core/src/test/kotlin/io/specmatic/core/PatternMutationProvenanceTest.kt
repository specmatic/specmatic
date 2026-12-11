package io.specmatic.core

import io.specmatic.core.pattern.ExactValuePattern
import io.specmatic.core.pattern.HasValue
import io.specmatic.core.pattern.JSONObjectPattern
import io.specmatic.core.pattern.Pattern
import io.specmatic.core.pattern.Row
import io.specmatic.core.pattern.StringPattern
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test

internal class PatternMutationProvenanceTest {
    private val resolver = Resolver(generation = GenerativeTestsEnabled(positiveOnly = false))
    private val boundedIdentifier = StringPattern(minLength = 2, maxLength = 3)

    @Test
    fun `mutation provenance survives body pattern composition`() {
        val body = JSONObjectPattern(mapOf("id" to boundedIdentifier))
        val generatedBodies = body.newBasedOn(Row(mapOf("id" to "abc")), resolver)
            .mapNotNull { (it as? HasValue)?.value as? JSONObjectPattern }

        assertThat(generatedBodies.flatMap { it.pattern["id"]?.exactValues().orEmpty() }.toList())
            .anySatisfy { assertThat(it.isMutation()).isTrue() }
    }

    @Test
    fun `mutation provenance survives path pattern composition`() {
        val generatedSegments = URLPathSegmentPattern(boundedIdentifier, key = "id")
            .newBasedOn(Row(), resolver)
            .mapNotNull { (it as? HasValue)?.value as? URLPathSegmentPattern }

        assertThat(generatedSegments.flatMap { it.pattern.exactValues() }.toList())
            .anySatisfy { assertThat(it.isMutation()).isTrue() }
    }

    @Test
    fun `mutation provenance survives query pattern composition`() {
        val query = HttpQueryParamPattern(mapOf("id" to boundedIdentifier))
        val generatedQueries = query.newBasedOn(Row(mapOf("id" to "abc")), resolver)
            .mapNotNull { (it as? HasValue)?.value }

        assertThat(generatedQueries.flatMap { it.queryPatterns.getValue("id").exactValues() }.toList())
            .anySatisfy { assertThat(it.isMutation()).isTrue() }
    }

    @Test
    fun `mutation provenance survives header pattern composition`() {
        val headers = HttpHeadersPattern(mapOf("X-Id" to boundedIdentifier))
        val generatedHeaders = headers.newBasedOn(Row(mapOf("X-Id" to "abc")), resolver)
            .mapNotNull { (it as? HasValue)?.value }

        assertThat(generatedHeaders.flatMap { it.pattern.getValue("X-Id").exactValues() }.toList())
            .anySatisfy { assertThat(it.isMutation()).isTrue() }
    }

    @Test
    fun `mutation on another body field does not mark the identifier pattern`() {
        val body = JSONObjectPattern(
            mapOf(
                "id" to StringPattern(),
                "name" to boundedIdentifier,
            )
        )

        val generatedBodies = body.newBasedOn(Row(mapOf("id" to "id-1", "name" to "abc")), resolver)
            .mapNotNull { (it as? HasValue)?.value as? JSONObjectPattern }

        val generatedMutation = generatedBodies.first { candidate ->
            candidate.pattern["name"]?.exactValues()?.any(ExactValuePattern::isMutation) == true
        }

        assertThat(generatedMutation.pattern["id"]?.exactValues()?.single()?.isMutation()).isFalse()
        assertThat(generatedMutation.pattern["name"]?.exactValues()?.single(ExactValuePattern::isMutation)?.isMutation()).isTrue()
    }

    @Test
    fun `selected discriminator values are not marked as mutations`() {
        val objectPattern = JSONObjectPattern(mapOf("kind" to StringPattern()))
        val generatedPattern = objectPattern.updateWithDiscriminatorValue("kind", "specific", resolver)
            .let { (it as HasValue).value as JSONObjectPattern }

        val discriminatorPattern = generatedPattern.pattern.getValue("kind").exactValues().single()
        assertThat(discriminatorPattern.discriminator).isTrue()
        assertThat(discriminatorPattern.isMutation()).isFalse()
    }

    private fun Pattern.exactValues(): List<ExactValuePattern> = when (this) {
        is JSONObjectPattern -> pattern.values.flatMap { it.exactValues() }
        is ExactValuePattern -> listOf(this)
        else -> emptyList()
    }
}
