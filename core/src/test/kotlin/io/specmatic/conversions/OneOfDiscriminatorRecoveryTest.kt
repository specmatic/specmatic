package io.specmatic.conversions

import io.specmatic.conversions.lenient.CollectorContext
import io.specmatic.core.IssueSeverity
import io.specmatic.core.Resolver
import io.specmatic.core.pattern.AdditionalProperties
import io.specmatic.core.pattern.DeferredPattern
import io.specmatic.core.pattern.Discriminator
import io.specmatic.core.pattern.EnumPattern
import io.specmatic.core.pattern.ExactValuePattern
import io.specmatic.core.pattern.JSONObjectPattern
import io.specmatic.core.pattern.Pattern
import io.specmatic.core.pattern.StringPattern
import io.specmatic.core.pattern.parsedJSONObject
import io.specmatic.core.value.StringValue
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Nested
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.Arguments
import org.junit.jupiter.params.provider.MethodSource
import org.junit.jupiter.params.provider.NullSource
import org.junit.jupiter.params.provider.ValueSource

class OneOfDiscriminatorRecoveryTest {
    private val context = CollectorContext().at("components").at("schemas").at("Pet")
    private val originalTag = ExactValuePattern(StringValue("Dog"), discriminator = true)
    private val branchContext = context.at("oneOf").at(1)
    private val dog = JSONObjectPattern(
        typeAlias = "(Dog)",
        pattern = mapOf("petType" to originalTag, "name" to StringPattern(), "nickname?" to StringPattern()),
    )

    companion object {
        @JvmStatic
        fun mappedAliases() = listOf(
            Arguments.of(listOf("DOG"), listOf("DOG")),
            Arguments.of(listOf("DOG", "HOUND"), listOf("DOG", "HOUND")),
            Arguments.of(listOf("Dog", "DOG"), listOf("DOG")),
        )
    }

    @Nested
    inner class ConflictingValues {
        @ParameterizedTest
        @MethodSource("io.specmatic.conversions.OneOfDiscriminatorRecoveryTest#mappedAliases")
        fun `recovery keeps every mapped alias and diagnoses only conflicts`(aliases: List<String>, conflicting: List<String>) {
            val recovery = recovery(aliases.associateWith { "Dog" })
            val recovered = recovery.recover("Dog", dog, branchContext) as JSONObjectPattern

            assertThat(recovered.typeAlias).isEqualTo(dog.typeAlias)
            assertThat(recovered.pattern)
                .containsExactlyEntriesOf(dog.pattern + ("petType" to EnumPattern(values = aliases.map(::StringValue))))
            assertDiagnostics(*conflicting
                .map { "components.schemas.Pet.discriminator.mapping.$it" to it }.toTypedArray())
        }

        @Test
        fun `implicit aliases report against the original oneOf branch`() {
            val recovered = recovery(mapOf("Canine" to "Canine"), explicitAliases = emptySet())
                .recover("Canine", dog, branchContext) as JSONObjectPattern

            assertThat(recovered.typeAlias).isEqualTo("(Canine)")
            assertDiagnostics("components.schemas.Pet.oneOf[1]" to "Canine", target = "Canine")
            assertThat(recovered.patternForKey("petType"))
                .isEqualTo(EnumPattern(values = listOf(StringValue("Canine"))))
        }

        @ParameterizedTest
        @NullSource
        @ValueSource(strings = ["(Dog)", "(PetBase)"])
        fun `the recovered candidate binds using its mapped component identity`(resolvedAlias: String?) {
            val candidate = dog.copy(typeAlias = resolvedAlias)
            val recovered = recovery(mapOf("DOG" to "Dog")).recover("Dog", candidate, branchContext) as JSONObjectPattern

            val discriminator = Discriminator("petType", setOf("DOG"), mapOf("DOG" to "#/components/schemas/Dog"))
            val bound = discriminator.updatePatternsWithDiscriminator(listOf(recovered), Resolver()).single().value as JSONObjectPattern

            assertThat(bound.typeAlias).isEqualTo("(Dog)")
            assertThat(candidate.typeAlias).isEqualTo(resolvedAlias)
            assertThat(bound.patternForKey("petType")).isEqualTo(ExactValuePattern(StringValue("DOG"), discriminator = true))
            assertDiagnostics("components.schemas.Pet.discriminator.mapping.DOG" to "DOG")
        }

        @Test
        fun `optional discriminator keys and object metadata survive recovery`() {
            val candidate = dog.copy(
                minProperties = 1,
                maxProperties = 3,
                extensions = mapOf("x-example" to "pet"),
                schemaPointer = "/components/schemas/Dog",
                additionalProperties = AdditionalProperties.FreeForm,
                pattern = dog.pattern - "petType" + ("petType?" to originalTag),
                propertyPointers = mapOf("petType" to "/components/schemas/Dog/properties/petType"),
            )

            val recovered = recovery(mapOf("DOG" to "Dog")).recover("Dog", candidate, branchContext) as JSONObjectPattern
            assertThat(recovered.pattern)
                .containsExactlyEntriesOf(candidate.pattern + ("petType?" to EnumPattern(values = listOf(StringValue("DOG")))))

            assertThat(recovered.minProperties).isEqualTo(candidate.minProperties)
            assertThat(recovered.maxProperties).isEqualTo(candidate.maxProperties)
            assertThat(recovered.additionalProperties).isSameAs(candidate.additionalProperties)
            assertThat(recovered.extensions).isEqualTo(candidate.extensions)
            assertThat(recovered.propertyPointers).isEqualTo(candidate.propertyPointers)
            assertThat(recovered.schemaPointer).isEqualTo(candidate.schemaPointer)
            val discriminator = Discriminator("petType", setOf("DOG"), mapOf("DOG" to "#/components/schemas/Dog"))
            val bound = discriminator.updatePatternsWithDiscriminator(listOf(recovered), Resolver()).single().value as JSONObjectPattern

            assertThat(bound.pattern)
                .containsExactlyEntriesOf(candidate.pattern + ("petType?" to ExactValuePattern(StringValue("DOG"), discriminator = true)))
            assertThat(bound.matches(parsedJSONObject("""{"name":"Rex"}"""), Resolver()).isSuccess()).isTrue()
            assertThat(bound.matches(parsedJSONObject("""{"name":"Rex","petType":"DOG"}"""), Resolver()).isSuccess()).isTrue()
            assertThat(bound.matches(parsedJSONObject("""{"petType":"DOG"}"""), Resolver()).isSuccess()).isFalse()
            assertDiagnostics("components.schemas.Pet.discriminator.mapping.DOG" to "DOG")
        }
    }

    @Nested
    inner class UnchangedCandidates {
        @Test
        fun `an already matching discriminator returns the original candidate`() {
            assertUnchanged(dog, mappings = mapOf("Dog" to "Dog"))
        }

        @Test
        fun `an ordinary exact value returns the original candidate`() {
            assertUnchanged(dog.copy(pattern = dog.pattern + ("petType" to ExactValuePattern(StringValue("Dog")))))
        }

        @Test
        fun `a candidate without the discriminator property is returned unchanged`() {
            assertUnchanged(dog.copy(pattern = dog.pattern - "petType"))
        }

        @Test
        fun `a candidate without a corresponding mapping is returned unchanged`() {
            assertUnchanged(dog, mappings = mapOf("CAT" to "Cat"))
        }

        @Test
        fun `an unnamed candidate is returned unchanged`() {
            assertUnchanged(dog, target = null)
        }

        @Test
        fun `an unresolved reference is returned unchanged`() {
            assertUnchanged(DeferredPattern("(Dog)"))
        }

        @Test
        fun `a reference whose target points to a missing component is returned unchanged`() {
            assertUnchanged(DeferredPattern("(Dog)"), componentPatterns = mapOf("(Dog)" to DeferredPattern("(Missing)")))
        }

        @Test
        fun `a non-object candidate is returned unchanged`() {
            assertUnchanged(StringPattern())
        }

        @Test
        fun `a reference to a non-object is returned unchanged`() {
            assertUnchanged(DeferredPattern("(Dog)"), componentPatterns = mapOf("(Dog)" to StringPattern()))
        }

        private fun assertUnchanged(
            candidate: Pattern,
            target: String? = "Dog",
            mappings: Map<String, String> = mapOf("DOG" to "Dog"),
            componentPatterns: Map<String, Pattern> = emptyMap(),
        ) {
            val result = recovery(mappings, componentPatterns = componentPatterns).recover(target, candidate, branchContext)
            assertThat(result).isSameAs(candidate)
            assertThat(context.toCollector().getEntries()).isEmpty()
        }
    }

    @Test
    fun `recovery resolves newly cached components without updating the cache`() {
        val components = mutableMapOf<String, Pattern>()
        val recovery = recovery(mapOf("DOG" to "Dog"), componentPatterns = components)
        val candidate = DeferredPattern("(Dog)")
        assertThat(recovery.recover("Dog", candidate, branchContext)).isSameAs(candidate)
        assertThat(context.toCollector().getEntries()).isEmpty()

        components["(Dog)"] = dog
        val recovered = recovery.recover("Dog", candidate, branchContext) as JSONObjectPattern

        assertThat(recovered.patternForKey("petType")).isEqualTo(EnumPattern(values = listOf(StringValue("DOG"))))
        assertThat(recovered.typeAlias).isEqualTo("(Dog)")
        assertThat(components).containsOnlyKeys("(Dog)")
        assertThat(components.getValue("(Dog)")).isSameAs(dog)
        assertThat(dog.patternForKey("petType")).isSameAs(originalTag)
        assertDiagnostics("components.schemas.Pet.discriminator.mapping.DOG" to "DOG")
    }

    @Test
    fun `recoveries using the same cached component keep their mappings independent`() {
        val components = mapOf("(Dog)" to dog)
        val candidate = DeferredPattern("(Dog)")

        val first = recovery(mapOf("DOG" to "Dog"), componentPatterns = components)
            .recover("Dog", candidate, branchContext) as JSONObjectPattern
        val second = recovery(mapOf("HOUND" to "Dog"), componentPatterns = components)
            .recover("Dog", candidate, branchContext) as JSONObjectPattern

        assertThat(first.patternForKey("petType")).isEqualTo(EnumPattern(values = listOf(StringValue("DOG"))))
        assertThat(second.patternForKey("petType")).isEqualTo(EnumPattern(values = listOf(StringValue("HOUND"))))
        assertThat(components.getValue("(Dog)")).isSameAs(dog)
        assertThat(dog.patternForKey("petType")).isSameAs(originalTag)
        assertDiagnostics(
            "components.schemas.Pet.discriminator.mapping.DOG" to "DOG",
            "components.schemas.Pet.discriminator.mapping.HOUND" to "HOUND",
        )
    }

    private fun recovery(
        mappings: Map<String, String>,
        explicitAliases: Set<String> = mappings.keys,
        componentPatterns: Map<String, Pattern> = emptyMap(),
    ): OneOfDiscriminatorRecovery {
        return OneOfDiscriminatorRecovery(
            property = "petType",
            targetsByAlias = mappings,
            collectorContext = context,
            explicitAliases = explicitAliases,
            componentPatterns = componentPatterns
        )
    }

    private fun assertDiagnostics(vararg expected: Pair<String, String>, target: String = "Dog") {
        val issues = context.toCollector().toResult().toIssues()
        assertThat(issues.map { it.breadCrumb }).containsExactlyElementsOf(expected.map { it.first })
        assertThat(issues.zip(expected.toList())).allSatisfy { (issue, expectation) ->
            val alias = expectation.second
            assertThat(issue.severity).isEqualTo(IssueSeverity.ERROR)
            assertThat(issue.ruleViolations.map { it.id }).containsExactly(OpenApiLintViolations.CONFLICTING_DISCRIMINATOR_MAPPING.id)
            assertThat(issue.details).contains("Discriminator 'petType' maps '$alias' to '$target' schema, but '$target' schema already uses 'Dog' as its discriminator value")
        }
    }
}
