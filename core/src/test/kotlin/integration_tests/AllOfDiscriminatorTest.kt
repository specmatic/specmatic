package integration_tests

import io.specmatic.core.Feature
import io.specmatic.core.Resolver
import io.specmatic.core.SpecmaticConfig
import io.specmatic.core.examples.module.ExampleValidationModule
import io.specmatic.core.pattern.JSONExample
import io.specmatic.core.pattern.Row
import io.specmatic.core.pattern.ContractException
import io.specmatic.stub.captureStandardOutput
import io.specmatic.core.substitution.SubstitutionImpl
import io.swagger.v3.oas.models.media.Discriminator as OpenApiDiscriminator
import io.specmatic.testPort
import io.specmatic.conversions.OpenApiSpecification
import io.specmatic.core.HttpRequest
import io.specmatic.core.HttpResponse
import io.specmatic.core.StandardRuleViolation
import io.specmatic.core.pattern.parsedJSON
import io.specmatic.core.pattern.parsedJSONObject
import io.specmatic.core.utilities.exceptionCauseMessage
import io.specmatic.core.value.JSONObjectValue
import io.specmatic.core.value.StringValue
import io.specmatic.core.value.Value
import io.specmatic.mock.NoMatchingScenario
import io.specmatic.stub.HttpStub
import io.specmatic.test.TestExecutor
import io.specmatic.toViolationReportString
import org.assertj.core.api.Assertions.*
import org.junit.jupiter.api.Disabled
import org.junit.jupiter.api.Nested
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import java.util.function.Consumer

class AllOfDiscriminatorTest {
    @Nested
    inner class ConflictingDiscriminatorDeclarations {
        private val implicit = "propertyName: petType"
        private val dogMapping = """
            propertyName: petType
            mapping:
              DOG: '#/components/schemas/Dog'
        """.trimIndent()
        private val catMapping = """
            propertyName: petType
            mapping:
              CAT: '#/components/schemas/Cat'
        """.trimIndent()
        private val conflictingDogMapping = """
            propertyName: petType
            mapping:
              DOG: '#/components/schemas/Cat'
        """.trimIndent()

        @Test
        fun `strict conversion rejects an explicit discriminator combined with an inherited implicit discriminator`() {
            val spec = composedSpec(root = dogMapping, first = implicit)

            val failure = catchThrowable { parse(spec) }

            assertThat(failure).isInstanceOf(ContractException::class.java)
            assertThat(failure.message).contains("discriminator", "Pet", "FirstBase")
        }

        @Test
        fun `strict conversion rejects explicit and implicit declarations even when the explicit value equals its target schema name`() {
            val sameValueMapping = dogMapping.replace("DOG:", "Dog:")
            val spec = composedSpec(root = sameValueMapping, first = implicit)

            val failure = catchThrowable { parse(spec) }

            assertThat(failure).isInstanceOf(ContractException::class.java)
            assertThat(failure.message).contains("discriminator", "Pet", "FirstBase")
        }

        @Test
        fun `lenient conversion logs both conflicting declarations and the explicit declaration it selects`() {
            val spec = composedSpec(root = dogMapping, first = implicit)

            val (output, feature) = parseLenientWithReport(spec)

            assertThat(output.lowercase()).containsAnyOf("ambigu", "conflict")
            assertThat(output).contains("Pet", "FirstBase", "petType", "DOG")
            assertThat(output.lowercase()).containsAnyOf("select", "using", "chosen")
            assertAcceptsOnlyDog(feature)
        }

        @Test
        fun `lenient conversion prefers an inherited explicit declaration over the enclosing implicit declaration`() {
            val spec = composedSpec(root = implicit, first = dogMapping)

            val (output, feature) = parseLenientWithReport(spec)

            assertThat(output.lowercase()).containsAnyOf("ambigu", "conflict")
            assertThat(output).contains("Pet", "FirstBase", "DOG")
            assertAcceptsOnlyDog(feature)
        }

        @Test
        fun `strict conversion rejects two explicit declarations mapping the same value to different schemas`() {
            val spec = composedSpec(first = dogMapping, second = conflictingDogMapping)

            val failure = catchThrowable { parse(spec) }

            assertThat(failure).isInstanceOf(ContractException::class.java)
            assertThat(failure.message).contains("FirstBase", "SecondBase", "DOG", "Dog", "Cat")
        }

        @Test
        fun `lenient conversion keeps the first explicit declaration in allOf order when mapping targets conflict`() {
            val spec = composedSpec(first = dogMapping, second = conflictingDogMapping)

            val (output, feature) = parseLenientWithReport(spec)

            assertThat(output.lowercase()).containsAnyOf("ambigu", "conflict")
            assertThat(output).contains("FirstBase", "SecondBase", "DOG", "Dog", "Cat")
            val body = responsePattern(feature).generate(resolver(feature)) as JSONObjectValue
            assertThat(body.jsonObject).containsKey("breed").doesNotContainKey("furColour")
        }

        @Test
        fun `strict conversion treats disjoint explicit declarations as ambiguous instead of merging them`() {
            val spec = composedSpec(first = dogMapping, second = catMapping)

            val failure = catchThrowable { parse(spec) }

            assertThat(failure).isInstanceOf(ContractException::class.java)
            assertThat(failure.message).contains("FirstBase", "SecondBase", "DOG", "CAT")
        }

        @Test
        fun `lenient conversion keeps the first explicit declaration in full instead of merging disjoint mappings`() {
            val spec = composedSpec(first = dogMapping, second = catMapping)

            val (output, feature) = parseLenientWithReport(spec)

            assertThat(output.lowercase()).containsAnyOf("ambigu", "conflict")
            assertAcceptsOnlyDog(feature)
        }

        @Test
        fun `lenient conversion considers the enclosing explicit declaration before inherited explicit declarations`() {
            val spec = composedSpec(root = dogMapping, first = catMapping)

            val (_, feature) = parseLenientWithReport(spec)

            assertAcceptsOnlyDog(feature)
        }

        @Test
        fun `strict conversion rejects declarations using different properties on the same object`() {
            val spec = composedSpec(first = dogMapping, second = catMapping.replace("petType", "animalKind"))

            val failure = catchThrowable { parse(spec) }

            assertThat(failure).isInstanceOf(ContractException::class.java)
            assertThat(failure.message).contains("petType", "animalKind", "FirstBase", "SecondBase")
        }

        @Test
        fun `lenient conversion prefers explicit over implicit even when their property names differ`() {
            val spec = composedSpec(root = "propertyName: animalKind", first = dogMapping)

            val (output, feature) = parseLenientWithReport(spec)

            assertThat(output).contains("animalKind", "petType", "DOG")
            assertAcceptsOnlyDog(feature)
        }

        @Test
        fun `strict conversion accepts identical explicit declarations without ambiguity diagnostics`() {
            val spec = composedSpec(root = dogMapping, first = dogMapping)

            val (output, feature) = captureStandardOutput { parse(spec) }

            assertThat(output.lowercase()).doesNotContain("ambigu", "conflict")
            assertAcceptsOnlyDog(feature)
        }

        @Test
        fun `strict conversion accepts identical implicit declarations without ambiguity diagnostics`() {
            val spec = composedSpec(root = implicit, first = implicit)

            val (output, feature) = captureStandardOutput { parse(spec) }

            assertThat(output.lowercase()).doesNotContain("ambigu", "conflict")
            assertThat(feature.scenarios).hasSize(1)
        }

        @Test
        fun `lenient selection preserves ordinary required fields from the discarded declaration`() {
            val spec = composedSpec(root = dogMapping, first = implicit)
            val (_, feature) = parseLenientWithReport(spec)
            val missingInheritedField = parsedJSONObject("""{"petType":"DOG","breed":"Beagle"}""")

            val result = responsePattern(feature).matches(missingInheritedField, resolver(feature))

            assertThat(result.isSuccess()).isFalse()
            assertThat(result.reportString()).contains("id")
        }

        @Test
        fun `example validation uses the selected explicit declaration instead of an inherited implicit discriminator`() {
            val feature = selectedDogFeature()
            val example = io.specmatic.mock.ScenarioStub(
                request = HttpRequest("GET", "/pets"), response = HttpResponse(200, body = validDog())
            )

            val result = ExampleValidationModule(specmaticConfig = SpecmaticConfig())
                .validateExampleReturningResults(feature, example).toResultIfAny()

            assertThat(result.isSuccess()).withFailMessage(result.reportString()).isTrue()
        }

        @Test
        fun `provider tests accept responses matching the selected explicit discriminator`() {
            val feature = selectedDogFeature()

            val result = feature.executeTests(object : TestExecutor {
                override fun execute(request: HttpRequest) = HttpResponse(200, body = validDog())
            })

            assertThat(result.success()).withFailMessage(result.report()).isTrue()
        }

        @Test
        fun `mock responses use the selected explicit discriminator and preserve inherited fields`() {
            val feature = selectedDogFeature()

            HttpStub(feature, port = testPort()).use { stub ->
                val response = stub.client.execute(HttpRequest("GET", "/pets"))

                assertThat(response.status).isEqualTo(200)
                assertThat(responsePattern(feature).matches(response.body, resolver(feature)).isSuccess()).isTrue()
                assertThat((response.body as JSONObjectValue).jsonObject)
                    .containsEntry("petType", StringValue("DOG")).containsKey("id")
            }
        }

        @Test
        fun `response generation uses the selected explicit discriminator instead of the inherited schema name`() {
            val feature = selectedDogFeature()
            val pattern = responsePattern(feature)

            val generated = pattern.generate(resolver(feature))

            assertThat(pattern.matches(generated, resolver(feature)).isSuccess()).isTrue()
            assertThat((generated as JSONObjectValue).jsonObject["petType"]).isEqualTo(StringValue("DOG"))
        }

        @Test
        fun `filling a valid example preserves the selected explicit discriminator`() {
            val feature = selectedDogFeature()
            val example = validDog()

            val filled = responsePattern(feature).fillInTheBlanks(example, resolver(feature))

            assertThat(filled.value).isEqualTo(example)
        }

        @Test
        fun `fixing a valid response preserves the selected explicit discriminator`() {
            val feature = selectedDogFeature()
            val example = validDog()

            val fixed = responsePattern(feature).fixValue(example, resolver(feature))

            assertThat(fixed).isEqualTo(example)
        }

        @Test
        fun `substitution preserves a response matching the selected explicit discriminator`() {
            val feature = selectedDogFeature()
            val example = validDog()

            val substituted = responsePattern(feature).resolveSubstitutions(SubstitutionImpl.empty(), example, resolver(feature))

            assertThat(substituted.value).isEqualTo(example)
        }

        @Test
        fun `negative generation preserves the selected explicit discriminator when another field is invalidated`() {
            val feature = selectedDogFeature()
            val row = Row(requestBodyJSONExample = JSONExample(jsonObject = validDog(), originalRow = Row()))

            val invalidBreedResponses = responsePattern(feature).negativeBasedOn(row, resolver(feature))
                .map { it.value.generate(resolver(feature)) as JSONObjectValue }
                .filter { it.jsonObject.containsKey("breed") && it.jsonObject["breed"] !is StringValue }
                .toList()

            assertThat(invalidBreedResponses).isNotEmpty
            assertThat(invalidBreedResponses).allSatisfy { response ->
                assertThat(response.jsonObject).containsEntry("petType", StringValue("DOG"))
                    .containsEntry("id", StringValue("P-001"))
            }
        }

        private fun validDog() = parsedJSONObject("""{"petType":"DOG","id":"P-001","breed":"Beagle"}""")

        private fun selectedDogFeature(): Feature {
            val spec = composedSpec(root = dogMapping, first = implicit)
            return parseLenientWithReport(spec).second
        }

        @Test
        fun `lenient conversion follows reversed allOf order when both explicit declarations conflict`() {
            val spec = composedSpec(first = dogMapping, second = catMapping).replace(
                "- ${'$'}ref: '#/components/schemas/FirstBase'\n        - ${'$'}ref: '#/components/schemas/SecondBase'",
                "- ${'$'}ref: '#/components/schemas/SecondBase'\n        - ${'$'}ref: '#/components/schemas/FirstBase'"
            )

            val (_, feature) = parseLenientWithReport(spec)

            val pattern = responsePattern(feature)
            assertThat(pattern.matches(parsedJSONObject("""{"petType":"CAT","id":"P-001","furColour":"Grey"}"""), resolver(feature)).isSuccess()).isTrue()
            assertThat(pattern.matches(parsedJSONObject("""{"petType":"DOG","id":"P-001","breed":"Beagle"}"""), resolver(feature)).isSuccess()).isFalse()
        }

        @Test
        fun `lenient conversion keeps the first explicit property when applicable discriminator properties differ`() {
            val spec = composedSpec(first = dogMapping, second = catMapping.replace("petType", "animalKind"))

            val (output, feature) = parseLenientWithReport(spec)

            assertThat(output).contains("petType", "animalKind", "FirstBase", "SecondBase")
            assertAcceptsOnlyDog(feature)
        }

        @ParameterizedTest
        @CsvSource("oneOf", "anyOf")
        fun `strict conversion accepts independent discriminators in separate alternative branches`(composition: String) {
            val spec = composedSpec(first = dogMapping, second = catMapping)
                .replaceFirst("allOf:", "$composition:")

            val (output, feature) = captureStandardOutput { parse(spec) }

            assertThat(output.lowercase()).doesNotContain("ambigu", "conflict")
            val pattern = responsePattern(feature)
            assertThat(pattern.matches(parsedJSONObject("""{"petType":"DOG","id":"P-001","breed":"Beagle"}"""), resolver(feature)).isSuccess()).isTrue()
            assertThat(pattern.matches(parsedJSONObject("""{"petType":"CAT","furColour":"Grey"}"""), resolver(feature)).isSuccess()).isTrue()
        }

        @Test
        fun `strict conversion accepts independent discriminators on separate nested objects`() {
            val originalPet = """
                Pet:
                  allOf:
                    - ${'$'}ref: '#/components/schemas/FirstBase'
                    - ${'$'}ref: '#/components/schemas/SecondBase'
            """.trimIndent().prependIndent("    ")
            val container = """
                Pet:
                  type: object
                  required: [first, second]
                  properties:
                    first:
                      ${'$'}ref: '#/components/schemas/FirstBase'
                    second:
                      ${'$'}ref: '#/components/schemas/SecondBase'
            """.trimIndent().prependIndent("    ")
            val spec = composedSpec(first = dogMapping, second = catMapping).replace(originalPet, container)
            val value = parsedJSONObject("""
                {
                  "first": {"petType": "DOG", "id": "P-001", "breed": "Beagle"},
                  "second": {"petType": "CAT", "furColour": "Grey"}
                }
            """.trimIndent())

            val (output, feature) = captureStandardOutput { parse(spec) }

            assertThat(output.lowercase()).doesNotContain("ambigu", "conflict")
            assertThat(responsePattern(feature).matches(value, resolver(feature)).isSuccess()).isTrue()
        }

        @ParameterizedTest
        @CsvSource("oneOf", "anyOf")
        fun `a single partial explicit mapping retains implicit values only for schemas without explicit targets`(composition: String) {
            val spec = alternativeSpec(composition, dogMapping)

            val feature = parse(spec)
            val pattern = responsePattern(feature)
            val resolver = resolver(feature)
            val generated = pattern.newBasedOn(Row(), resolver).map { it.value.generate(resolver) as JSONObjectValue }.toList()

            assertThat(pattern.matches(parsedJSONObject("""{"petType":"DOG","breed":"Beagle"}"""), resolver).isSuccess()).isTrue()
            assertThat(pattern.matches(parsedJSONObject("""{"petType":"Dog","breed":"Beagle"}"""), resolver).isSuccess()).isFalse()
            assertThat(pattern.matches(parsedJSONObject("""{"petType":"Cat","furColour":"Grey"}"""), resolver).isSuccess()).isTrue()
            assertThat(generated.map { it.jsonObject.getValue("petType").toStringLiteral() }).containsExactlyInAnyOrder("DOG", "Cat")
        }

        @ParameterizedTest
        @CsvSource("oneOf", "anyOf")
        fun `a single explicit declaration retains every explicit alias targeting the same schema`(composition: String) {
            val mapping = dogMapping + "\n  CANINE: '#/components/schemas/Dog'"
            val spec = alternativeSpec(composition, mapping)

            val feature = parse(spec)
            val pattern = responsePattern(feature)
            val resolver = resolver(feature)
            val generated = pattern.newBasedOn(Row(), resolver).map { it.value.generate(resolver) as JSONObjectValue }.toList()

            assertThat(generated.map { it.jsonObject.getValue("petType").toStringLiteral() }).containsExactlyInAnyOrder("DOG", "CANINE", "Cat")
            assertThat(generated).allSatisfy { assertThat(pattern.matches(it, resolver).isSuccess()).isTrue() }
        }

        @ParameterizedTest
        @CsvSource("oneOf", "anyOf")
        fun `a single implicit declaration retains schema names for all referenced alternatives`(composition: String) {
            val spec = alternativeSpec(composition, implicit)

            val feature = parse(spec)
            val pattern = responsePattern(feature)
            val resolver = resolver(feature)
            val generated = pattern.newBasedOn(Row(), resolver).map { it.value.generate(resolver) as JSONObjectValue }.toList()

            assertThat(generated.map { it.jsonObject.getValue("petType").toStringLiteral() }).containsExactlyInAnyOrder("Dog", "Cat")
            assertThat(generated).allSatisfy { assertThat(pattern.matches(it, resolver).isSuccess()).isTrue() }
        }

        private fun alternativeSpec(composition: String, declaration: String): String =
            composedSpec(root = declaration).replaceFirst("allOf:", "$composition:")
                .replace("#/components/schemas/FirstBase", "#/components/schemas/Dog")
                .replace("#/components/schemas/SecondBase", "#/components/schemas/Cat")

        @ParameterizedTest(name = "first converted path: {0}")
        @CsvSource("/pets", "/cats", "/base")
        fun `shared base discriminator stays independent of enclosing declarations regardless of conversion order`(firstPath: String) {
            val spec = OpenApiSpecification.fromFile(
                "src/test/resources/openapi/discriminator_inline_examples/shared_base_independent_declarations.yaml",
                lenientMode = true
            )
            val orderedPaths = spec.parsedOpenApi.paths.entries.sortedBy { it.key != firstPath }
                .associate { it.key to it.value }
            spec.parsedOpenApi.paths.clear()
            spec.parsedOpenApi.paths.putAll(orderedPaths)

            val (_, feature) = spec.toLenientFeatureWithReport()

            val expectedValues = mapOf("/pets" to "DOG", "/cats" to "CAT", "/base" to "FirstBase")
            assertThat(feature.scenarios).hasSize(3)
            feature.scenarios.forEach { scenario ->
                val resolver = Resolver(newPatterns = scenario.patterns)
                val generated = scenario.httpResponsePattern.body.generate(resolver) as JSONObjectValue
                val path = scenario.generateHttpRequest().path.orEmpty()
                assertThat(generated.jsonObject["petType"]).isEqualTo(StringValue(expectedValues.getValue(path)))
                assertThat(generated.jsonObject).containsKey("id")
            }
        }

        @Test
        fun `allOf preserves independent discriminator narrowing in its nested oneOf branches`() {
            val spec = OpenApiSpecification.fromFile(
                "src/test/resources/openapi/discriminator_inline_examples/allof_with_independent_oneof_discriminators.yaml"
            )

            val feature = spec.toFeature()
            val pattern = responsePattern(feature)
            val resolver = resolver(feature)
            val generated = pattern.newBasedOn(Row(), resolver).map { it.value.generate(resolver) as JSONObjectValue }.toList()

            assertThat(generated.map { it.jsonObject.getValue("petType").toStringLiteral() })
                .containsExactlyInAnyOrder("Dog", "Cat")
            assertThat(generated).allSatisfy { value ->
                assertThat(value.jsonObject).containsKey("id")
                assertThat(pattern.matches(value, resolver).isSuccess()).isTrue()
            }
            assertThat(pattern.matches(parsedJSONObject("""{"petType":"Bird","id":"P-001","name":"Robin"}"""), resolver).isSuccess()).isFalse()
        }

        @Test
        fun `allOf applies its selected explicit discriminator without restoring discarded implicit narrowing in nested oneOf`() {
            val spec = OpenApiSpecification.fromFile(
                "src/test/resources/openapi/discriminator_inline_examples/allof_with_independent_oneof_discriminators.yaml",
                lenientMode = true
            )
            spec.parsedOpenApi.components.schemas.getValue("MixedPet").discriminator = OpenApiDiscriminator()
                .propertyName("petType").mapping(mapOf("DOG" to "#/components/schemas/Dog"))
            spec.parsedOpenApi.components.schemas.getValue("Common").discriminator = OpenApiDiscriminator()
                .propertyName("petType")

            val (output, feature) = spec.toLenientFeatureWithReport()
            val pattern = responsePattern(feature)
            val resolver = resolver(feature)
            val generated = pattern.newBasedOn(Row(), resolver).map { it.value.generate(resolver) as JSONObjectValue }.toList()

            assertThat(output).contains("Conflicting discriminator", "MixedPet", "Common", "Fallback applied: Using declaration")
            assertThat(generated.map { it.jsonObject.getValue("petType").toStringLiteral() })
                .containsExactlyInAnyOrder("DOG", "Cat")
            assertThat(generated).isNotEmpty.allSatisfy { value ->
                assertThat(value.jsonObject).containsKey("id")
                assertThat(pattern.matches(value, resolver).isSuccess()).isTrue()
            }
            assertThat(pattern.matches(parsedJSONObject("""{"petType":"Dog","id":"P-001","name":"Spot"}"""), resolver).isSuccess()).isFalse()
        }

        @Test
        fun `strict mixed composition reports ambiguity between enclosing explicit and branch implicit discriminators`() {
            val spec = OpenApiSpecification.fromFile(
                "src/test/resources/openapi/discriminator_inline_examples/allof_with_independent_oneof_discriminators.yaml"
            )
            spec.parsedOpenApi.components.schemas.getValue("MixedPet").discriminator = OpenApiDiscriminator()
                .propertyName("petType").mapping(mapOf("DOG" to "#/components/schemas/Dog"))

            val failure = catchThrowable { spec.toFeature() }

            assertThat(failure).isInstanceOf(ContractException::class.java)
            assertThat(failure.message).contains("Conflicting discriminator", "MixedPet", "Dog", "Cat", "DOG")
        }

        @Test
        fun `lenient mixed composition logs enclosing and branch declarations while retaining partial mapping fallback`() {
            val spec = OpenApiSpecification.fromFile(
                "src/test/resources/openapi/discriminator_inline_examples/allof_with_independent_oneof_discriminators.yaml",
                lenientMode = true
            )
            spec.parsedOpenApi.components.schemas.getValue("MixedPet").discriminator = OpenApiDiscriminator()
                .propertyName("petType").mapping(mapOf("DOG" to "#/components/schemas/Dog"))

            val (output, feature) = spec.toLenientFeatureWithReport()
            val pattern = responsePattern(feature)
            val resolver = resolver(feature)
            val generated = pattern.newBasedOn(Row(), resolver).map { it.value.generate(resolver) as JSONObjectValue }.toList()

            assertThat(output).contains("Conflicting discriminator", "MixedPet", "Dog", "Cat", "Fallback applied: Using declaration")
            assertThat(generated.map { it.jsonObject.getValue("petType").toStringLiteral() })
                .containsExactlyInAnyOrder("DOG", "Cat")
            assertThat(generated).allSatisfy { assertThat(pattern.matches(it, resolver).isSuccess()).isTrue() }
        }

        @Test
        fun `lenient mixed composition selects branch explicit over enclosing implicit without affecting sibling selection`() {
            val spec = OpenApiSpecification.fromFile(
                "src/test/resources/openapi/discriminator_inline_examples/allof_with_independent_oneof_discriminators.yaml",
                lenientMode = true
            )
            spec.parsedOpenApi.components.schemas.getValue("MixedPet").discriminator = OpenApiDiscriminator().propertyName("petType")
            spec.parsedOpenApi.components.schemas.getValue("Dog").discriminator = OpenApiDiscriminator()
                .propertyName("petType").mapping(mapOf("DOG" to "#/components/schemas/Dog"))

            val (output, feature) = spec.toLenientFeatureWithReport()
            val pattern = responsePattern(feature)
            val resolver = resolver(feature)
            val generated = pattern.newBasedOn(Row(), resolver).map { it.value.generate(resolver) as JSONObjectValue }.toList()

            assertThat(output).contains("Conflicting discriminator", "MixedPet", "Dog", "Fallback applied: Using declaration")
            assertThat(generated.map { it.jsonObject.getValue("petType").toStringLiteral() })
                .containsExactlyInAnyOrder("DOG", "Cat")
            assertThat(generated).allSatisfy { assertThat(pattern.matches(it, resolver).isSuccess()).isTrue() }
        }

        @Test
        fun `lenient explicit response mappings report the ignored parent discriminator without reporting schema names as invalid values`() {
            val spec = OpenApiSpecification.fromFile(
                "src/test/resources/openapi/discriminator_inline_examples/pet_discriminators.yaml",
                lenientMode = true
            )

            val (output, feature) = spec.toLenientFeatureWithReport()
            val pattern = responsePattern(feature)
            val resolver = resolver(feature)

            assertThat(output)
                .contains(
                    "Conflicting discriminator declarations",
                    "components.schemas.PetBase",
                    "paths./pets/{id}",
                    "with implicit mappings",
                    "with mappings {",
                    "first declaration with explicit mappings"
                )
                .doesNotContain("Discriminator value", "Keeping the declared schema for property", "with mappings {}")
            val examples = listOf(
                """{"petType":"DOG","id":"P-001","breed":"Beagle"}""",
                """{"petType":"CAT","id":"P-002","furColour":"Grey"}""",
                """{"petType":"TIGER","id":"P-003","furColour":"Orange"}""",
                """{"petType":"BIRD","id":"P-004","wingSpanCm":20}"""
            )
            for (example in examples) {
                val value = parsedJSONObject(example)
                assertThat(pattern.matches(value, resolver).isSuccess()).describedAs(example).isTrue()
            }
        }

        @Test
        fun `mixed composition preserves enclosing property constraints when a branch declares a broader type`() {
            val spec = OpenApiSpecification.fromFile(
                "src/test/resources/openapi/discriminator_inline_examples/allof_with_independent_oneof_discriminators.yaml"
            )
            spec.parsedOpenApi.components.schemas.getValue("Common").properties["name"] =
                io.swagger.v3.oas.models.media.StringSchema().apply { enum = listOf("Inherited") }

            val feature = spec.toFeature()
            val pattern = responsePattern(feature)
            val resolver = resolver(feature)
            val generated = pattern.newBasedOn(Row(), resolver).map { it.value.generate(resolver) as JSONObjectValue }.toList()

            assertThat(generated).isNotEmpty.allSatisfy { value ->
                assertThat(value.jsonObject).containsEntry("name", StringValue("Inherited"))
                assertThat(pattern.matches(value, resolver).isSuccess()).isTrue()
            }
        }

        @Test
        fun `strict conversion rejects discriminator mappings that violate the branch property schema`() {
            val spec = specWithDogDiscriminatorValueOutsideItsEnum(lenient = false)

            val failure = catchThrowable { spec.toFeature() }

            assertThat(failure).isInstanceOf(ContractException::class.java)
            assertThat(failure.message).contains("DOG", "petType", "Discriminator")
        }

        @Test
        fun `strict conversion reports an implicit schema name that violates the branch property schema`() {
            val spec = OpenApiSpecification.fromYAML(alternativeSpec("oneOf", implicit), "")
            spec.parsedOpenApi.components.schemas.getValue("Dog").properties["petType"] =
                io.swagger.v3.oas.models.media.StringSchema().apply { enum = listOf("HOUND") }

            val failure = catchThrowable { spec.toFeature() }

            assertThat(failure).isInstanceOf(ContractException::class.java)
            assertThat(failure.message).contains("Discriminator mapping value \"Dog\" violates", "petType")
        }

        @Test
        fun `lenient conversion logs discriminator value conflicts and preserves the original property constraint`() {
            val spec = specWithDogDiscriminatorValueOutsideItsEnum(lenient = true)

            val (output, feature) = spec.toLenientFeatureWithReport()
            val pattern = responsePattern(feature)
            val resolver = resolver(feature)

            assertThat(output).contains("DOG", "petType", "Discriminator", """Keeping the declared schema for property "petType" instead of forcing discriminator value "DOG".""")
            assertThat(pattern.matches(parsedJSONObject("""{"petType":"CAT","id":"P-001","name":"Spot"}"""), resolver).isSuccess()).isTrue()
            assertThat(pattern.matches(parsedJSONObject("""{"petType":"DOG","id":"P-001","name":"Spot"}"""), resolver).isSuccess()).isFalse()
        }

        @ParameterizedTest
        @CsvSource("oneOf", "anyOf")
        fun `strict conversion reports an invalid outer alias even when another alias for the same schema is valid`(composition: String) {
            val declaration = catMapping + "\n  TIGER: '#/components/schemas/Cat'"
            val spec = OpenApiSpecification.fromYAML(alternativeSpec(composition, declaration), "")
            spec.parsedOpenApi.components.schemas.getValue("Cat").properties["petType"] =
                io.swagger.v3.oas.models.media.StringSchema().apply { enum = listOf("CAT") }

            val failure = catchThrowable { spec.toFeature() }

            assertThat(failure).isInstanceOf(ContractException::class.java)
            assertThat(failure.message).contains("TIGER", "petType")
        }

        @ParameterizedTest
        @CsvSource("oneOf", "anyOf")
        fun `lenient conversion logs an invalid outer alias and retains its valid sibling alias`(composition: String) {
            val declaration = catMapping + "\n  TIGER: '#/components/schemas/Cat'"
            val spec = OpenApiSpecification.fromYAML(alternativeSpec(composition, declaration), "", lenientMode = true)
            spec.parsedOpenApi.components.schemas.getValue("Cat").properties["petType"] =
                io.swagger.v3.oas.models.media.StringSchema().apply { enum = listOf("CAT") }

            val (output, feature) = spec.toLenientFeatureWithReport()
            val pattern = responsePattern(feature)

            assertThat(output).contains("TIGER", "petType")
            assertThat(pattern.matches(parsedJSONObject("""{"petType":"CAT","furColour":"Grey"}"""), resolver(feature)).isSuccess()).isTrue()
            assertThat(pattern.matches(parsedJSONObject("""{"petType":"TIGER","furColour":"Orange"}"""), resolver(feature)).isSuccess()).isFalse()
            val resolver = resolver(feature)
            val generatedItems = (io.specmatic.core.pattern.resolvedHop(pattern, resolver) as io.specmatic.core.pattern.SubSchemaCompositePattern)
                .generateForEveryDiscriminatorValue(resolver)
            assertThat(generatedItems.map { it.discriminatorValue })
                .containsExactlyInAnyOrder("Dog", "CAT")
                .doesNotContain("TIGER")
        }

        @ParameterizedTest
        @CsvSource("oneOf", "anyOf")
        fun `lenient validation accepts a valid sibling when every alias for another branch violates its property schema`(composition: String) {
            val declaration = dogMapping + "\n  CANINE: '#/components/schemas/Dog'\n  CAT: '#/components/schemas/Cat'"
            val spec = OpenApiSpecification.fromYAML(alternativeSpec(composition, declaration), "", lenientMode = true)
            spec.parsedOpenApi.components.schemas.getValue("Dog").properties["petType"] =
                io.swagger.v3.oas.models.media.StringSchema().apply { enum = listOf("HOUND") }

            val (output, feature) = spec.toLenientFeatureWithReport()
            val result = responsePattern(feature).matches(
                parsedJSONObject("""{"petType":"CAT","furColour":"Grey"}"""), resolver(feature)
            )

            assertThat(output).contains("DOG", "CANINE", "petType")
            assertThat(result.isSuccess()).describedAs(result.reportString()).isTrue()
        }

        @ParameterizedTest
        @CsvSource("oneOf", "anyOf")
        fun `strict conversion accepts a mapped schema inheriting its discriminator property through allOf`(composition: String) {
            val spec = OpenApiSpecification.fromYAML(alternativeSpec(composition, dogMapping), "")
            val dog = spec.parsedOpenApi.components.schemas.getValue("Dog")
            dog.properties.remove("petType")
            dog.required = listOf("breed")
            spec.parsedOpenApi.components.schemas["Dog"] = io.swagger.v3.oas.models.media.ComposedSchema().apply {
                allOf = listOf(
                    io.swagger.v3.oas.models.media.Schema<Any>().apply { `$ref` = "#/components/schemas/FirstBase" },
                    dog
                )
            }

            val (output, feature) = spec.toLenientFeatureWithReport()
            val pattern = responsePattern(feature)
            val resolver = resolver(feature)

            assertThat(output).doesNotContain("""Discriminator property "petType" is missing""")
            assertThat(pattern.matches(parsedJSONObject("""{"petType":"DOG","id":"P-001","breed":"Beagle"}"""), resolver).isSuccess()).isTrue()
            assertThat(pattern.matches(parsedJSONObject("""{"petType":"Dog","id":"P-001","breed":"Beagle"}"""), resolver).isSuccess()).isFalse()
        }

        @ParameterizedTest
        @CsvSource("oneOf", "anyOf")
        fun `strict conversion rejects a mapped schema missing its discriminator property`(composition: String) {
            val spec = OpenApiSpecification.fromYAML(alternativeSpec(composition, dogMapping), "")
            spec.parsedOpenApi.components.schemas.getValue("Dog").properties.remove("petType")
            spec.parsedOpenApi.components.schemas.getValue("Dog").required = listOf("breed")

            val failure = catchThrowable { spec.toFeature() }

            assertThat(failure).isInstanceOf(ContractException::class.java)
            assertThat(failure.message).contains("petType", "Dog", "missing")
        }

        @ParameterizedTest
        @CsvSource("oneOf", "anyOf")
        fun `lenient conversion logs a missing discriminator property and continues converting valid alternatives`(composition: String) {
            val spec = OpenApiSpecification.fromYAML(alternativeSpec(composition, dogMapping), "", lenientMode = true)
            spec.parsedOpenApi.components.schemas.getValue("Dog").properties.remove("petType")
            spec.parsedOpenApi.components.schemas.getValue("Dog").required = listOf("breed")

            val (output, feature) = spec.toLenientFeatureWithReport()

            assertThat(output).contains("petType", "Dog", "missing", """Leaving schema "Dog" without the "petType" discriminator constraint.""")
            assertThat(responsePattern(feature).matches(
                parsedJSONObject("""{"petType":"Cat","furColour":"Grey"}"""), resolver(feature)
            ).isSuccess()).isTrue()
        }

        @ParameterizedTest
        @CsvSource("oneOf", "anyOf")
        fun `strict direct union conversion reports conflicting enclosing explicit and branch implicit discriminators`(composition: String) {
            val spec = OpenApiSpecification.fromYAML(alternativeSpec(composition, dogMapping), "")
            spec.parsedOpenApi.components.schemas.getValue("Dog").discriminator = OpenApiDiscriminator().propertyName("petType")

            val failure = catchThrowable { spec.toFeature() }

            assertThat(failure).isInstanceOf(ContractException::class.java)
            assertThat(failure.message).contains("Conflicting discriminator", "Pet", "Dog")
        }

        @ParameterizedTest
        @CsvSource("oneOf", "anyOf")
        fun `lenient direct union conversion logs conflicting enclosing and branch declarations and continues`(composition: String) {
            val spec = OpenApiSpecification.fromYAML(alternativeSpec(composition, dogMapping), "", lenientMode = true)
            spec.parsedOpenApi.components.schemas.getValue("Dog").discriminator = OpenApiDiscriminator().propertyName("petType")

            val (output, feature) = spec.toLenientFeatureWithReport()

            assertThat(output).contains("Conflicting discriminator", "Pet", "Dog", "Fallback applied: Using declaration")
            assertThat(feature.scenarios).hasSize(1)
        }

        @ParameterizedTest
        @CsvSource("oneOf", "anyOf")
        fun `lenient union recovery accepts outer aliases without changing the shared branch pattern`(composition: String) {
            val declaration = dogMapping + "\n  CANINE: '#/components/schemas/Dog'"
            val spec = OpenApiSpecification.fromYAML(alternativeSpec(composition, declaration), "", lenientMode = true)
            spec.parsedOpenApi.components.schemas.getValue("Dog").discriminator = OpenApiDiscriminator().propertyName("petType")

            val (output, feature) = spec.toLenientFeatureWithReport()
            val pattern = responsePattern(feature)
            val resolver = resolver(feature)

            assertThat(output).contains("Conflicting discriminator", "Pet", "Dog")
            for (alias in listOf("DOG", "CANINE")) {
                assertThat(pattern.matches(parsedJSONObject("""{"petType":"$alias","breed":"Beagle"}"""), resolver).isSuccess()).isTrue()
            }
            assertThat(pattern.matches(parsedJSONObject("""{"petType":"Dog","breed":"Beagle"}"""), resolver).isSuccess()).isFalse()
            val sharedDog = spec.patterns.getValue("(Dog)").generate(resolver) as JSONObjectValue
            assertThat(sharedDog.jsonObject["petType"]).isEqualTo(StringValue("Dog"))
        }

        @ParameterizedTest
        @CsvSource("oneOf", "anyOf")
        fun `lenient union recovery preserves the original discriminator enum constraint`(composition: String) {
            val spec = OpenApiSpecification.fromYAML(alternativeSpec(composition, dogMapping), "", lenientMode = true)
            val dog = spec.parsedOpenApi.components.schemas.getValue("Dog")
            dog.discriminator = OpenApiDiscriminator().propertyName("petType")
            dog.properties["petType"] = io.swagger.v3.oas.models.media.StringSchema().apply { enum = listOf("Dog") }

            val (output, feature) = spec.toLenientFeatureWithReport()
            val result = responsePattern(feature).matches(parsedJSONObject("""{"petType":"DOG","breed":"Beagle"}"""), resolver(feature))

            assertThat(output).contains("DOG", "petType")
            assertThat(result.isSuccess()).isFalse()
        }

        @ParameterizedTest
        @CsvSource("oneOf,", "oneOf,(FirstBase)", "anyOf,", "anyOf,(FirstBase)")
        fun `lenient alias recovery uses mapped component identity when the cached branch alias differs`(composition: String, cachedAlias: String?) {
            val declaration = dogMapping + "\n  CANINE: '#/components/schemas/Dog'"
            val spec = OpenApiSpecification.fromYAML(alternativeSpec(composition, declaration), "", lenientMode = true)
            spec.parsedOpenApi.components.schemas.getValue("Dog").discriminator = OpenApiDiscriminator().propertyName("petType")
            spec.toFeatureLenient()
            val sharedDog = (spec.patterns.getValue("(Dog)") as io.specmatic.core.pattern.JSONObjectPattern).copy(typeAlias = cachedAlias)
            spec.patterns["(Dog)"] = sharedDog
            spec.patterns.remove("(Pet)")

            val (output, feature) = spec.toLenientFeatureWithReport()
            val pattern = responsePattern(feature)

            assertThat(output).contains("OAS0045", "Conflicting discriminator")
            for (alias in listOf("DOG", "CANINE")) {
                assertThat(pattern.matches(parsedJSONObject("""{"petType":"$alias","breed":"Beagle"}"""), resolver(feature)).isSuccess()).isTrue()
            }
            assertThat(spec.patterns.getValue("(Dog)")).isSameAs(sharedDog)
        }

        @ParameterizedTest
        @CsvSource("oneOf", "anyOf")
        fun `lenient direct union conversion reports that enclosing implicit declaration is retained over unsupported branch explicit mapping`(composition: String) {
            val spec = OpenApiSpecification.fromYAML(alternativeSpec(composition, implicit), "", lenientMode = true)
            spec.parsedOpenApi.components.schemas.getValue("Dog").discriminator = OpenApiDiscriminator()
                .propertyName("petType").mapping(mapOf("DOG" to "#/components/schemas/Dog"))

            val (output, feature) = spec.toLenientFeatureWithReport()
            val pattern = responsePattern(feature)

            assertThat(output).contains("OAS0045", "Pet", "Dog", "DOG", "Using the parent discriminator declaration", "ignoring the explicit branch mappings")
                .doesNotContain("explicit mappings take precedence")
            assertThat(pattern.matches(parsedJSONObject("""{"petType":"Dog","breed":"Beagle"}"""), resolver(feature)).isSuccess()).isTrue()
            assertThat(pattern.matches(parsedJSONObject("""{"petType":"DOG","breed":"Beagle"}"""), resolver(feature)).isSuccess()).isFalse()
        }

        @ParameterizedTest
        @CsvSource("oneOf", "anyOf")
        fun `lenient direct union diagnostics identify every inherited explicit branch declaration ignored by the enclosing implicit discriminator`(composition: String) {
            val spec = OpenApiSpecification.fromYAML(alternativeSpec(composition, implicit), "", lenientMode = true)
            val schemas = spec.parsedOpenApi.components.schemas
            schemas.getValue("FirstBase").discriminator = OpenApiDiscriminator()
                .propertyName("petType").mapping(mapOf("DOG" to "#/components/schemas/Dog"))
            schemas.getValue("SecondBase").discriminator = OpenApiDiscriminator()
                .propertyName("petType").mapping(mapOf("CANINE" to "#/components/schemas/Dog"))
            val dog = schemas.getValue("Dog")
            schemas["Dog"] = io.swagger.v3.oas.models.media.ComposedSchema().apply {
                allOf = listOf(
                    io.swagger.v3.oas.models.media.Schema<Any>().apply { `$ref` = "#/components/schemas/FirstBase" },
                    io.swagger.v3.oas.models.media.Schema<Any>().apply { `$ref` = "#/components/schemas/SecondBase" },
                    dog
                )
            }

            val (output, _) = spec.toLenientFeatureWithReport()
            val enclosingConflicts = output.lines().filter { it.contains("enclosing declaration at components.schemas.Pet") }

            assertThat(enclosingConflicts).hasSize(2)
            assertThat(enclosingConflicts).anySatisfy { assertThat(it).contains("FirstBase", "DOG") }
            assertThat(enclosingConflicts).anySatisfy { assertThat(it).contains("SecondBase", "CANINE") }
            assertThat(output).contains("Fallback applied: Using the parent discriminator declaration and ignoring the explicit branch mappings.")
        }

        @ParameterizedTest
        @CsvSource("oneOf", "anyOf")
        fun `direct lenient conversion recovers outer discriminator aliases without the constructor lenient flag`(composition: String) {
            val declaration = dogMapping + "\n  CANINE: '#/components/schemas/Dog'"
            val spec = OpenApiSpecification.fromYAML(alternativeSpec(composition, declaration), "")
            spec.parsedOpenApi.components.schemas.getValue("Dog").discriminator = OpenApiDiscriminator().propertyName("petType")

            val (feature, diagnostics) = spec.toFeatureLenient()
            val pattern = responsePattern(feature)

            assertThat(diagnostics.isSuccess()).isFalse()
            assertThat(diagnostics.reportString()).contains("OAS0045", "Conflicting discriminator", "Pet", "Dog")
            for (alias in listOf("DOG", "CANINE")) {
                assertThat(pattern.matches(parsedJSONObject("""{"petType":"$alias","breed":"Beagle"}"""), resolver(feature)).isSuccess()).isTrue()
            }
        }

        private fun specWithDogDiscriminatorValueOutsideItsEnum(lenient: Boolean): OpenApiSpecification {
            val spec = OpenApiSpecification.fromFile(
                "src/test/resources/openapi/discriminator_inline_examples/allof_with_independent_oneof_discriminators.yaml",
                lenientMode = lenient
            )
            spec.parsedOpenApi.components.schemas.getValue("MixedPet").discriminator = OpenApiDiscriminator()
                .propertyName("petType")
                .mapping(mapOf(
                    "DOG" to "#/components/schemas/Dog",
                    "CAT" to "#/components/schemas/Cat"
                ))
            spec.parsedOpenApi.components.schemas.getValue("Dog").discriminator = null
            spec.parsedOpenApi.components.schemas.getValue("Cat").discriminator = null
            spec.parsedOpenApi.components.schemas.getValue("Dog").properties["petType"] =
                io.swagger.v3.oas.models.media.StringSchema().apply { enum = listOf("CAT") }
            return spec
        }

        private fun parse(spec: String, lenient: Boolean = false): Feature {
            val openApiSpec = OpenApiSpecification.fromYAML(spec, "discriminator_declarations.yaml")
            return if (lenient) openApiSpec.toFeatureLenient().first else openApiSpec.toFeature()
        }

        private fun parseLenientWithReport(spec: String): Pair<String, Feature> {
            val (feature, diagnostics) = OpenApiSpecification.fromYAML(spec, "discriminator_declarations.yaml", lenientMode = true).toFeatureWithDiagnostics()
            return diagnostics.toResultWithFallbackHints().reportString() to feature
        }

        private fun OpenApiSpecification.toLenientFeatureWithReport(): Pair<String, Feature> {
            val (feature, diagnostics) = toFeatureWithDiagnostics()
            return diagnostics.toResultWithFallbackHints().reportString() to feature
        }

        private fun responsePattern(feature: Feature) = feature.scenarios.single().httpResponsePattern.body
        private fun resolver(feature: Feature) = Resolver(newPatterns = feature.scenarios.single().patterns)

        private fun assertAcceptsOnlyDog(feature: Feature) {
            val pattern = responsePattern(feature)
            val resolver = resolver(feature)
            assertThat(pattern.matches(parsedJSONObject("""{"petType":"DOG","id":"P-001","breed":"Beagle"}"""), resolver).isSuccess()).isTrue()
            assertThat(pattern.matches(parsedJSONObject("""{"petType":"CAT","id":"P-001","furColour":"Grey"}"""), resolver).isSuccess()).isFalse()
        }

        private fun composedSpec(root: String? = null, first: String? = null, second: String? = null): String {
            fun declaration(value: String?) = value?.let { "discriminator:\n" + it.prependIndent("  ") } ?: ""
            // Bases declare ordinary constraints too: discarding their discriminator must not discard those fields.
            val schemas = listOf(
                """
                Pet:
                  allOf:
                    - ${'$'}ref: '#/components/schemas/FirstBase'
                    - ${'$'}ref: '#/components/schemas/SecondBase'
                """.trimIndent() + "\n" + declaration(root).prependIndent("  "),
                """
                FirstBase:
                  allOf:
                    - type: object
                      required: [id]
                      properties:
                        id: {type: string}
                        petType: {type: string}
                        animalKind: {type: string}
                """.trimIndent() + "\n" + declaration(first).prependIndent("  "),
                """
                SecondBase:
                  allOf:
                    - type: object
                """.trimIndent() + "\n" + declaration(second).prependIndent("  "),
                """
                Dog:
                  type: object
                  required: [petType, breed]
                  properties:
                    petType: {type: string}
                    breed: {type: string}
                Cat:
                  type: object
                  required: [petType, furColour]
                  properties:
                    petType: {type: string}
                    furColour: {type: string}
                """.trimIndent()
            ).joinToString("\n")
            return """
                openapi: 3.0.3
                info: {title: Conflicting discriminator declarations, version: 1.0.0}
                paths:
                  /pets:
                    get:
                      responses:
                        '200':
                          description: Pet
                          content:
                            application/json:
                              schema:
                                ${'$'}ref: '#/components/schemas/Pet'
                components:
                  schemas:
            """.trimIndent() + "\n" + schemas.prependIndent("    ")
        }
    }

    @Test
    fun `when the discriminator property is missing from the spec the issue should be mentioned explicitly`() {
        val feature = OpenApiSpecification.fromYAML("""
            ---
            openapi: 3.0.3
            info:
              title: Vehicle API
              version: 1.0.0
            paths:
              /vehicle:
                post:
                  summary: Add a new vehicle
                  requestBody:
                    required: true
                    content:
                      application/json:
                        schema:
                          ${'$'}ref: '#/components/schemas/Vehicle'
                  responses:
                    '201':
                      description: Vehicle created successfully
                      content:
                        text/plain:
                          schema:
                            type: string

            components:
              schemas:
                VehicleType:
                  type: object

                Vehicle:
                  allOf:
                    - ${'$'}ref: '#/components/schemas/VehicleType'
                    - type: object
                      properties:
                        seatingCapacity:
                          type: integer
                  discriminator:
                    propertyName: "type"
                    mapping:
                      "car": "#/components/schemas/Car"
                      "bike": "#/components/schemas/Bike"

                Car:
                  allOf:
                    - ${'$'}ref: '#/components/schemas/Vehicle'
                    - type: object
                      requried:
                        - gearType
                      properties:
                        gearType:
                          type: string
                Bike:
                  allOf:
                    - ${'$'}ref: '#/components/schemas/Vehicle'
                    - type: object
                      requried:
                        - headlampStyle
                      properties:
                        headlampStyle:
                          type: string
        """.trimIndent(), "").toFeature()

        val result = feature.matchResult(
            HttpRequest("POST", "/vehicle", body = parsedJSONObject("""{"type": "car", "seatingCapacity": 4, "gearType": "MT"}""")),
            HttpResponse(201, body = StringValue("success"))
        )

        assertThat(result.reportString()).doesNotContain("car, bike")
        assertThat(result.reportString()).isEqualToNormalizingWhitespace(toViolationReportString(
            breadCrumb = "REQUEST.BODY.type",
            details = "Discriminator property type is missing from the spec",
            StandardRuleViolation.INVALID_DISCRIMINATOR_SETUP
        ))
    }

    @Test
    fun `when the discriminator property is missing from the object the issue should be mentioned explicitly`() {
        val feature = OpenApiSpecification.fromYAML("""
            ---
            openapi: 3.0.3
            info:
              title: Vehicle API
              version: 1.0.0
            paths:
              /vehicle:
                post:
                  summary: Add a new vehicle
                  requestBody:
                    required: true
                    content:
                      application/json:
                        schema:
                          ${'$'}ref: '#/components/schemas/Vehicle'
                  responses:
                    '201':
                      description: Vehicle created successfully
                      content:
                        text/plain:
                          schema:
                            type: string

            components:
              schemas:
                VehicleType:
                  type: object
                  required:
                    - type
                  properties:
                    type:
                      type: string
                Vehicle:
                  allOf:
                    - ${'$'}ref: '#/components/schemas/VehicleType'
                    - type: object
                      properties:
                        seatingCapacity:
                          type: integer
                  discriminator:
                    propertyName: "type"
                    mapping:
                      "car": "#/components/schemas/Car"
                      "bike": "#/components/schemas/Bike"

                Car:
                  allOf:
                    - ${'$'}ref: '#/components/schemas/Vehicle'
                    - type: object
                      requried:
                        - gearType
                      properties:
                        gearType:
                          type: string
                Bike:
                  allOf:
                    - ${'$'}ref: '#/components/schemas/Vehicle'
                    - type: object
                      requried:
                        - headlampStyle
                      properties:
                        headlampStyle:
                          type: string
        """.trimIndent(), "").toFeature()

        val result = feature.matchResult(
            HttpRequest("POST", "/vehicle", body = parsedJSONObject("""{"seatingCapacity": 4, "gearType": "MT"}""")),
            HttpResponse(201, body = StringValue("success"))
        )

        val discriminatorProperty = "type"
        assertThat(result.reportString()).contains("Discriminator property $discriminatorProperty is missing from the object")
    }

    @Test
    fun `discriminator property with incorrect value should be caught as an error`() {
        val feature = OpenApiSpecification.fromYAML("""
            ---
            openapi: 3.0.3
            info:
              title: Vehicle API
              version: 1.0.0
            paths:
              /vehicle:
                post:
                  summary: Add a new vehicle
                  requestBody:
                    required: true
                    content:
                      application/json:
                        schema:
                          ${'$'}ref: '#/components/schemas/Vehicle'
                  responses:
                    '201':
                      description: Vehicle created successfully
                      content:
                        text/plain:
                          schema:
                            type: string

            components:
              schemas:
                VehicleType:
                  type: object
                  required:
                    - type
                  properties:
                    type:
                      type: string
                Vehicle:
                  allOf:
                    - ${'$'}ref: '#/components/schemas/VehicleType'
                    - type: object
                      properties:
                        seatingCapacity:
                          type: integer
                  discriminator:
                    propertyName: "type"
                    mapping:
                      "car": "#/components/schemas/Car"
                      "bike": "#/components/schemas/Bike"

                Car:
                  allOf:
                    - ${'$'}ref: '#/components/schemas/Vehicle'
                    - type: object
                      requried:
                        - gearType
                      properties:
                        gearType:
                          type: string
                Bike:
                  allOf:
                    - ${'$'}ref: '#/components/schemas/Vehicle'
                    - type: object
                      requried:
                        - headlampStyle
                      properties:
                        headlampStyle:
                          type: string
        """.trimIndent(), "").toFeature()

        val result = feature.matchResult(
            HttpRequest("POST", "/vehicle", body = parsedJSONObject("""{"type": "airplane", "seatingCapacity": 4, "gearType": "MT"}""")),
            HttpResponse(201, body = StringValue("success"))
        )

        assertThat(result.reportString()).contains("car, bike")
    }

    @Nested
    inner class DiscriminatorDetails {
        private val openAPIText = """
            ---
            openapi: 3.0.3
            info:
              title: Vehicle API
              version: 1.0.0
            paths:
              /car:
                post:
                  summary: Add a new vehicle
                  requestBody:
                    required: true
                    content:
                      application/json:
                        schema:
                          ${'$'}ref: '#/components/schemas/Car'
                  responses:
                    '201':
                      description: Vehicle created successfully
                      content:
                        application/json:
                          schema:
                            type: object
                            properties:
                              id:
                                type: string
                                description: Unique identifier for the newly created vehicle
                              type:
                                type: string
                                description: Type of the vehicle (car or bike)
              /bike:
                post:
                  summary: Add a new vehicle
                  requestBody:
                    required: true
                    content:
                      application/json:
                        schema:
                          ${'$'}ref: '#/components/schemas/Bike'
                  responses:
                    '201':
                      description: Vehicle created successfully
                      content:
                        application/json:
                          schema:
                            type: object
                            properties:
                              id:
                                type: string
                                description: Unique identifier for the newly created vehicle
                              type:
                                type: string
                                description: Type of the vehicle (car or bike)

            components:
              schemas:
                VehicleType:
                  type: object
                  properties:
                    type:
                      type: string
            
                Car:
                  allOf:
                    - ${'$'}ref: '#/components/schemas/VehicleType'
                    - type: object
                      properties:
                        type:
                          type: string
                        seatingCapacity:
                          type: integer
                        trunkSize:
                          type: string
                  discriminator:
                    propertyName: "type"
                    mapping:
                      "car": "#/components/schemas/Car"
            
                Bike:
                  allOf:
                    - ${'$'}ref: '#/components/schemas/VehicleType'
                    - type: object
                      properties:
                        type:
                          type: string
                        hasCarrier:
                          type: boolean
                  discriminator:
                    propertyName: "type"
                    mapping:
                      "bike": "#/components/schemas/Bike"
        """.trimIndent()
        val feature = OpenApiSpecification.fromYAML(openAPIText, "").toFeature()

        @ParameterizedTest
        @CsvSource(
            value = [
                "path, type",
                "/car, plane",
                "/bike, plane",
                "/car, bike",
                "/bike, car"
            ],
            useHeadersInDisplayName = true,
        )
        fun `discriminator mismatch`(path: String, type: String) {
            val body = requestBody(path, type)

            assertThatThrownBy {
                feature.matchingStub(
                    HttpRequest(
                        "POST",
                        path,
                        body = body
                    ),
                    HttpResponse(
                        201,
                        headers = mapOf("Content-Type" to "application/json"),
                        parsedJSONObject("""{"id": "abc123", "type": "$type"}""")
                    )
                )
            }.isInstanceOf(NoMatchingScenario::class.java)
        }

        @Test
        fun `error when discriminator key is missing from a value`() {
            assertThatThrownBy {
                feature.matchingStub(
                    HttpRequest(
                        "POST",
                        "/car",
                        body = parsedJSON("""{"seatingCapacity": 4, "trunkSize": "large"}""")
                    ),
                    HttpResponse(
                        201,
                        headers = mapOf("Content-Type" to "application/json"),
                        parsedJSONObject("""{"id": "abc123", "type": "car"}""")
                    )
                )
            }.satisfies(Consumer {
                assertThat(exceptionCauseMessage(it)).contains("property type is missing from the object")
            })
        }

        @Test
        fun `error when discriminator key has the wrong value`() {
            assertThatThrownBy {
                feature.matchingStub(
                    HttpRequest(
                        "POST",
                        "/car",
                        body = parsedJSON("""{"type": "airplane", "seatingCapacity": 4, "trunkSize": "large"}""")
                    ),
                    HttpResponse(
                        201,
                        headers = mapOf("Content-Type" to "application/json"),
                        parsedJSONObject("""{"id": "abc123", "type": "car"}""")
                    )
                )
            }.satisfies(Consumer {
                assertThat(exceptionCauseMessage(it)).contains("discriminator property to be car")
            })
        }

        @Test
        fun `error when discriminator key matches but there is some other mismatch`() {
            assertThatThrownBy {
                feature.matchingStub(
                    HttpRequest(
                        "POST",
                        "/car",
                        body = parsedJSON("""{"type": "car", "seatingCapacity": "four", "trunkSize": "large"}""")
                    ),
                    HttpResponse(
                        201,
                        headers = mapOf("Content-Type" to "application/json"),
                        parsedJSONObject("""{"id": "abc123", "type": "car"}""")
                    )
                )
            }.satisfies(Consumer {
                assertThat(exceptionCauseMessage(it)).contains("REQUEST.BODY.seatingCapacity")
            })
        }

        private fun requestBody(path: String, type: String): Value {
            val body = when (path) {
                "/car" -> parsedJSON("""{"type": "$type", "seatingCapacity": 4, "trunkSize": "large"}""")
                "/bike" -> parsedJSON("""{"type": "$type", "hasCarrier": false}""")
                else -> fail("Path $path not recognized in this test")
            }
            return body
        }

        @ParameterizedTest
        @CsvSource(
            value = [
                "path, type",
                "/car, car",
                "/bike, bike"
            ],
            useHeadersInDisplayName = true,
        )
        fun `happy path tests using discriminator as enum`(path: String, type: String) {
            val body = requestBody(path, type)

            assertThat(
                feature.matchingStub(
                    HttpRequest(
                        "POST",
                        path,
                        body = body
                    ),
                    HttpResponse(
                        201,
                        headers = mapOf("Content-Type" to "application/json"),
                        parsedJSONObject("""{"id": "abc123", "type": "$type"}""")
                    )
                ).response.headers["X-Specmatic-Result"]
            ).isEqualTo("success")
        }
    }

    @Test
    fun `discriminator can extend an allOf`() {
        val feature = OpenApiSpecification.fromYAML("""
            ---
            openapi: 3.0.3
            info:
              title: Vehicle API
              version: 1.0.0
            paths:
              /vehicle:
                post:
                  summary: Add a new vehicle
                  requestBody:
                    required: true
                    content:
                      application/json:
                        schema:
                          ${'$'}ref: '#/components/schemas/Vehicle'
                  responses:
                    '201':
                      description: Vehicle created successfully
                      content:
                        text/plain:
                          schema:
                            type: string

            components:
              schemas:
                VehicleType:
                  type: object
                  properties:
                    type:
                      type: string

                Vehicle:
                  allOf:
                    - ${'$'}ref: '#/components/schemas/VehicleType'
                    - type: object
                      properties:
                        seatingCapacity:
                          type: integer
                  discriminator:
                    propertyName: "type"
                    mapping:
                      "car": "#/components/schemas/Transmission"
                      "bike": "#/components/schemas/SideCar"

                Transmission:
                  allOf:
                    - ${'$'}ref: '#/components/schemas/Vehicle'
                    - type: object
                      requried:
                        - gearType
                      properties:
                        gearType:
                          type: string

                SideCar:
                  allOf:
                    - ${'$'}ref: '#/components/schemas/Vehicle'
                    - type: object
                      requried:
                        - sidecarAvailable
                      properties:
                        sidecarAvailable:
                          type: boolean
        """.trimIndent(), "").toFeature()

        HttpStub(feature, port = testPort()).use { stub ->
            stub.client.execute(HttpRequest("POST", "/vehicle", body = parsedJSONObject("""{"type": "car", "seatingCapacity": 4, "gearType": "MT"}"""))).let {
                assertThat(it.status).isEqualTo(201)
            }

            stub.client.execute(HttpRequest("POST", "/vehicle", body = parsedJSONObject("""{"type": "bike", "seatingCapacity": 2, "sidecarAvailable": true}"""))).let {
                assertThat(it.status).isEqualTo(201)
            }

            stub.client.execute(HttpRequest("POST", "/vehicle", body = parsedJSONObject("""{"type": "car", "seatingCapacity": 2, "sidecarAvailable": true}"""))).let {
                assertThat(it.status).isEqualTo(400)
            }

            stub.client.execute(HttpRequest("POST", "/vehicle", body = parsedJSONObject("""{"type": "bike", "seatingCapacity": 4, "gearType": "MT"}"""))).let {
                assertThat(it.status).isEqualTo(400)
            }
        }
    }

    @Test
    fun `lenient mode supports child discriminator mappings that differ from the inherited parent declaration`() {
        val feature = OpenApiSpecification.fromYAML("""
            ---
            openapi: 3.0.3
            info:
              title: Vehicle API
              version: 1.0.0
            paths:
              /vehicle:
                post:
                  summary: Add a new vehicle
                  requestBody:
                    required: true
                    content:
                      application/json:
                        schema:
                          ${'$'}ref: '#/components/schemas/Vehicle'
                  responses:
                    '201':
                      description: Vehicle created successfully
                      content:
                        text/plain:
                          schema:
                            type: string

            components:
              schemas:
                VehicleType:
                  type: object
                  properties:
                    type:
                      type: string

                Vehicle:
                  allOf:
                    - ${'$'}ref: '#/components/schemas/VehicleType'
                    - type: object
                      properties:
                        seatingCapacity:
                          type: integer
                  discriminator:
                    propertyName: "type"
                    mapping:
                      "car": "#/components/schemas/Transmission"
                      "bike": "#/components/schemas/SideCar"

                Transmission:
                  allOf:
                    - ${'$'}ref: '#/components/schemas/Vehicle'
                    - type: object
                      requried:
                        - gearType
                      properties:
                        gearType:
                          type: string
                  discriminator:
                    propertyName: "type"
                    mapping:
                      "car": "#/components/schemas/Transmission"

                SideCar:
                  allOf:
                    - ${'$'}ref: '#/components/schemas/Vehicle'
                    - type: object
                      requried:
                        - sidecarAvailable
                      properties:
                        sidecarAvailable:
                          type: boolean
                  discriminator:
                    propertyName: "type"
                    mapping:
                      "bike": "#/components/schemas/SideCar"
        """.trimIndent(), "").toFeatureLenient().first

        HttpStub(feature, port = testPort()).use { stub ->
            stub.client.execute(HttpRequest("POST", "/vehicle", body = parsedJSONObject("""{"type": "car", "seatingCapacity": 4, "gearType": "MT"}"""))).let {
                assertThat(it.status).isEqualTo(201)
            }

            stub.client.execute(HttpRequest("POST", "/vehicle", body = parsedJSONObject("""{"type": "bike", "seatingCapacity": 2, "sidecarAvailable": true}"""))).let {
                assertThat(it.status).isEqualTo(201)
            }

            stub.client.execute(HttpRequest("POST", "/vehicle", body = parsedJSONObject("""{"type": "car", "seatingCapacity": 2, "sidecarAvailable": true}"""))).let {
                assertThat(it.status).isEqualTo(400)
            }

            stub.client.execute(HttpRequest("POST", "/vehicle", body = parsedJSONObject("""{"type": "bike", "seatingCapacity": 4, "gearType": "MT"}"""))).let {
                assertThat(it.status).isEqualTo(400)
            }
        }
    }

    @Test
    @Disabled
    fun `two discriminator at different levels can extend an allOf`() {
        val feature = OpenApiSpecification.fromYAML("""
            ---
            openapi: 3.0.3
            info:
              title: Vehicle API
              version: 1.0.0
            paths:
              /vehicle:
                post:
                  summary: Add a new vehicle
                  requestBody:
                    required: true
                    content:
                      application/json:
                        schema:
                          ${'$'}ref: '#/components/schemas/Vehicle'
                  responses:
                    '201':
                      description: Vehicle created successfully
                      content:
                        text/plain:
                          schema:
                            type: string

            components:
              schemas:
                VehicleType:
                  type: object
                  properties:
                    type:
                      type: string

                Vehicle:
                  allOf:
                    - ${'$'}ref: '#/components/schemas/VehicleType'
                    - type: object
                      properties:
                        seatingCapacity:
                          type: integer
                  discriminator:
                    propertyName: "type"
                    mapping:
                      "car": "#/components/schemas/Transmission"
                      "bike": "#/components/schemas/SideCar"

                Transmission:
                  allOf:
                    - ${'$'}ref: '#/components/schemas/Vehicle'
                    - type: object
                      required:
                        - gearType
                      properties:
                        gearType:
                          type: string
                  discriminator:
                    propertyName: "gearType"
                    mapping:
                      "MT": '#/components/schemas/ManualTransmission'
                      "AT": '#/components/schemas/AutomaticTransmission'

                ManualTransmission:
                  allOf:
                    - ${'$'}ref: '#/components/schemas/Transmission'
                    - type: object
                      required:
                        - gearCount
                      properties:
                        gearCount:
                          type: integer

                AutomaticTransmission:
                  allOf:
                    - ${'$'}ref: '#/components/schemas/Transmission'
                    - type: object
                      required:
                        - hasSportsMode
                      properties:
                        hasSportsMode:
                          type: boolean

                SideCar:
                  allOf:
                    - ${'$'}ref: '#/components/schemas/Vehicle'
                    - type: object
                      requried:
                        - sidecarAvailable
                      properties:
                        sidecarAvailable:
                          type: boolean
        """.trimIndent(), "").toFeature()

        HttpStub(feature, port = testPort()).use { stub ->
            stub.client.execute(HttpRequest("POST", "/vehicle", body = parsedJSONObject("""{"type": "car", "seatingCapacity": 4, "gearType": "MT", "gearCount": 4}"""))).let {
                assertThat(it.status).withFailMessage(it.toLogString()).isEqualTo(201)
            }

            stub.client.execute(HttpRequest("POST", "/vehicle", body = parsedJSONObject("""{"type": "car", "seatingCapacity": 4, "gearType": "AT", "hasSportsMode": true}"""))).let {
                assertThat(it.status).withFailMessage(it.toLogString()).isEqualTo(201)
            }

            stub.client.execute(HttpRequest("POST", "/vehicle", body = parsedJSONObject("""{"type": "bike", "seatingCapacity": 2, "sidecarAvailable": true}"""))).let {
                assertThat(it.status).withFailMessage(it.toLogString()).isEqualTo(201)
            }

            stub.client.execute(HttpRequest("POST", "/vehicle", body = parsedJSONObject("""{"type": "car", "seatingCapacity": 2, "sidecarAvailable": true}"""))).let {
                assertThat(it.status).withFailMessage(it.toLogString()).isEqualTo(400)
            }

            stub.client.execute(HttpRequest("POST", "/vehicle", body = parsedJSONObject("""{"type": "bike", "seatingCapacity": 4, "gearType": "MT", "gearCount": 4}"""))).let {
                assertThat(it.status).withFailMessage(it.toLogString()).isEqualTo(400)
            }

            stub.client.execute(HttpRequest("POST", "/vehicle", body = parsedJSONObject("""{"type": "car", "seatingCapacity": 4, "gearType": "AT", "gearCount": 4}"""))).let {
                assertThat(it.status).withFailMessage(it.toLogString()).isEqualTo(400)
            }
        }
    }

    @Test
    fun `test generation with allOf discriminator and no examples`() {
        val feature = OpenApiSpecification.fromYAML("""
            ---
            openapi: 3.0.3
            info:
              title: Vehicle API
              version: 1.0.0
            paths:
              /vehicle:
                post:
                  summary: Add a new vehicle
                  requestBody:
                    required: true
                    content:
                      application/json:
                        schema:
                          ${'$'}ref: '#/components/schemas/Vehicle'
                  responses:
                    '201':
                      description: Vehicle created successfully
                      content:
                        text/plain:
                          schema:
                            type: string

            components:
              schemas:
                VehicleType:
                  type: object
                  required:
                  - type
                  properties:
                    type:
                      type: string

                Vehicle:
                  allOf:
                    - ${'$'}ref: '#/components/schemas/VehicleType'
                    - type: object
                      required:
                      - seatingCapacity
                      properties:
                        seatingCapacity:
                          type: integer
                  discriminator:
                    propertyName: "type"
                    mapping:
                      "car": "#/components/schemas/Transmission"
                      "bike": "#/components/schemas/SideCar"

                Transmission:
                  allOf:
                    - ${'$'}ref: '#/components/schemas/Vehicle'
                    - type: object
                      required:
                        - gearType
                      properties:
                        gearType:
                          type: string

                SideCar:
                  allOf:
                    - ${'$'}ref: '#/components/schemas/Vehicle'
                    - type: object
                      required:
                        - sidecarAvailable
                      properties:
                        sidecarAvailable:
                          type: boolean
        """.trimIndent(), "").toFeature()

        val vehicleTypes = mutableSetOf<String>()

        val results = feature.executeTests(object : TestExecutor {
            override fun execute(request: HttpRequest): HttpResponse {
                println(request.toLogString())
                val vehicleType = request.body.let { (it as JSONObjectValue).findFirstChildByPath("type")?.toStringLiteral() ?: "" }

                vehicleTypes.add(vehicleType)

                return HttpResponse.ok("success")
            }
        })

        assertThat(vehicleTypes).containsAll(listOf("car", "bike"))
        assertThat(results.testCount).isEqualTo(2)
    }

    @Test
    fun `test execution with allOf discriminator and one example`() {
        val feature = OpenApiSpecification.fromYAML("""
            ---
            openapi: 3.0.3
            info:
              title: Vehicle API
              version: 1.0.0
            paths:
              /vehicle:
                post:
                  summary: Add a new vehicle
                  requestBody:
                    required: true
                    content:
                      application/json:
                        schema:
                          ${'$'}ref: '#/components/schemas/Vehicle'
                        examples:
                          car:
                            value:
                              type: "car"
                              seatingCapacity: 4
                              gearType: "MT"
                  responses:
                    '201':
                      description: Vehicle created successfully
                      content:
                        text/plain:
                          schema:
                            type: string
                          examples:
                            car:
                              value: "success"

            components:
              schemas:
                VehicleType:
                  type: object
                  required:
                  - type
                  properties:
                    type:
                      type: string

                Vehicle:
                  allOf:
                    - ${'$'}ref: '#/components/schemas/VehicleType'
                    - type: object
                      required:
                      - seatingCapacity
                      properties:
                        seatingCapacity:
                          type: integer
                  discriminator:
                    propertyName: "type"
                    mapping:
                      "car": "#/components/schemas/Transmission"
                      "bike": "#/components/schemas/SideCar"

                Transmission:
                  allOf:
                    - ${'$'}ref: '#/components/schemas/Vehicle'
                    - type: object
                      required:
                        - gearType
                      properties:
                        gearType:
                          type: string

                SideCar:
                  allOf:
                    - ${'$'}ref: '#/components/schemas/Vehicle'
                    - type: object
                      required:
                        - sidecarAvailable
                      properties:
                        sidecarAvailable:
                          type: boolean
        """.trimIndent(), "").toFeature()

        val vehicleTypes = mutableSetOf<String>()

        val results = feature.executeTests(object : TestExecutor {
            override fun execute(request: HttpRequest): HttpResponse {
                println(request.toLogString())

                val requestJSON = request.body as JSONObjectValue

                val vehicleType = request.body.let { requestJSON.findFirstChildByPath("type")?.toStringLiteral() ?: "" }

                vehicleTypes.add(vehicleType)

                if(vehicleType == "car") {
                    assertThat(requestJSON.findFirstChildByPath("gearType")?.toStringLiteral()).isEqualTo("MT")
                    assertThat(requestJSON.findFirstChildByPath("seatingCapacity")?.toStringLiteral()).isEqualTo("4")
                }

                return HttpResponse(201, "success")
            }
        })

        assertThat(vehicleTypes).containsOnly("car")
        assertThat(results.testCount).isEqualTo(1)
        assertThat(results.success()).withFailMessage(results.report()).isTrue()
    }

    @Test
    fun `generative tests with allOf discriminator and one example`() {
        val feature = OpenApiSpecification.fromYAML("""
            ---
            openapi: 3.0.3
            info:
              title: Vehicle API
              version: 1.0.0
            paths:
              /vehicle:
                post:
                  summary: Add a new vehicle
                  requestBody:
                    required: true
                    content:
                      application/json:
                        schema:
                          ${'$'}ref: '#/components/schemas/Vehicle'
                        examples:
                          car:
                            value:
                              type: "car"
                              seatingCapacity: 4
                              gearType: "MT"
                  responses:
                    '201':
                      description: Vehicle created successfully
                      content:
                        text/plain:
                          schema:
                            type: string
                          examples:
                            car:
                              value: "success"

            components:
              schemas:
                VehicleType:
                  type: object
                  required:
                  - type
                  properties:
                    type:
                      type: string

                Vehicle:
                  allOf:
                    - ${'$'}ref: '#/components/schemas/VehicleType'
                    - type: object
                      required:
                      - seatingCapacity
                      properties:
                        seatingCapacity:
                          type: integer
                  discriminator:
                    propertyName: "type"
                    mapping:
                      "car": "#/components/schemas/Transmission"
                      "bike": "#/components/schemas/SideCar"

                Transmission:
                  allOf:
                    - ${'$'}ref: '#/components/schemas/Vehicle'
                    - type: object
                      required:
                        - gearType
                      properties:
                        gearType:
                          type: string

                SideCar:
                  allOf:
                    - ${'$'}ref: '#/components/schemas/Vehicle'
                    - type: object
                      required:
                        - sidecarAvailable
                      properties:
                        sidecarAvailable:
                          type: boolean
        """.trimIndent(), "").toFeature().enableGenerativeTesting(onlyPositive = true)

        val vehicleTypes = mutableSetOf<String>()

        val results = feature.executeTests(object : TestExecutor {
            override fun execute(request: HttpRequest): HttpResponse {
                println(request.toLogString())
                val requestJSON = request.body as JSONObjectValue

                val vehicleType = request.body.let {
                    requestJSON.findFirstChildByPath("type")?.toStringLiteral() ?: "" }

                vehicleTypes.add(vehicleType)

                if(vehicleType == "car") {
                    assertThat(requestJSON.findFirstChildByPath("gearType")?.toStringLiteral()).isEqualTo("MT")
                    assertThat(requestJSON.findFirstChildByPath("seatingCapacity")).isNotNull()
                }

                return HttpResponse(201, body = "success")
            }
        })

        assertThat(vehicleTypes).containsAll(listOf("car", "bike"))
        assertThat(results.testCount).isEqualTo(2)
        assertThat(results.success()).withFailMessage(results.report()).isTrue()
    }
}
