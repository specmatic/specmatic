package io.specmatic.core.pattern

import io.specmatic.*
import io.specmatic.core.*
import io.specmatic.core.substitution.SubstitutionImpl
import io.specmatic.core.utilities.withNullPattern
import io.specmatic.core.value.*
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Named
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.fail
import org.junit.jupiter.api.Nested
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertDoesNotThrow
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import org.junit.jupiter.params.provider.Arguments
import org.junit.jupiter.params.provider.MethodSource
import java.util.stream.Stream
import io.specmatic.conversions.OpenApiSpecification
import org.junit.jupiter.params.provider.ValueSource

internal class AnyPatternTest {
    @Nested
    inner class DiscriminatorAliases {
        private val resolver = Resolver()
        private val cat = JSONObjectPattern(mapOf("type" to StringPattern(), "lives" to NumberPattern()), typeAlias = "(Cat)")
        private val dog = JSONObjectPattern(mapOf("type" to StringPattern(), "bark" to BooleanPattern()), typeAlias = "(Dog)")
        private val pattern = AnyPattern(
            listOf(cat, dog),
            discriminator = Discriminator(
                property = "type",
                values = setOf("CAT", "TIGER", "DOG"),
                mapping = mapOf(
                    "CAT" to "#/components/schemas/Cat",
                    "TIGER" to "#/components/schemas/Cat",
                    "DOG" to "#/components/schemas/Dog"
                ),
            ),
        )

        @Test
        fun `recursive examples retain each discriminator alias`() {
            val cat = JSONObjectPattern(
                typeAlias = "(Cat)",
                pattern = mapOf("petType" to StringPattern(), "name" to StringPattern(), "child?" to DeferredPattern("(Cat)")),
            )

            val pattern = AnyPattern(
                pattern = listOf(cat),
                discriminator = Discriminator(
                    property = "petType",
                    values = setOf("CAT", "TIGER"),
                    mapping = mapOf("CAT" to "#/components/schemas/Cat", "TIGER" to "#/components/schemas/Cat")
                )
            )

            val example = parsedJSONObject("""
            {
              "petType": "CAT",
              "name": "Misty",
              "child": {
                "petType": "CAT",
                "name": "Kitten",
                "child": {"petType": "TIGER", "name": "Stripes"}
              }
            }
            """.trimIndent())

            val resolver = Resolver(newPatterns = mapOf("(Cat)" to cat))
            val result = pattern.fillInTheBlanks(example, resolver)

            assertThat(result).isInstanceOf(HasValue::class.java)
            assertThat(result.value).isEqualTo(example)
        }

        @Test
        fun `negativeBasedOn mutates each schema once even when it has multiple aliases`() {
            val expected = listOf(cat, dog).flatMap { it.negativeBasedOn(Row(), resolver).toList() }
                .map { it.value }
            val actual = pattern.negativeBasedOn(Row(), resolver).map { it.value }.toList()

            assertThat(expected).isNotEmpty
            assertThat(actual).containsExactlyElementsOf(expected)
            assertThat(actual.map { it.typeAlias }.distinct()).containsExactly("(Cat)", "(Dog)")
        }

        @ParameterizedTest
        @ValueSource(strings = ["CAT", "TIGER"])
        fun `negative examples retain their selected alias and other fields`(alias: String) {
            val catWithName = JSONObjectPattern(
                pattern = mapOf("type" to StringPattern(), "name" to StringPattern(), "lives" to NumberPattern()),
                typeAlias = "(Cat)",
            )

            val catAliases = mapOf("CAT" to "#/components/schemas/Cat", "TIGER" to "#/components/schemas/Cat")
            val pattern = AnyPattern(
                pattern = listOf(catWithName),
                discriminator = Discriminator("type", catAliases.keys, catAliases),
            )

            val row = Row(
                requestBodyJSONExample = JSONExample(
                    jsonObject = parsedJSONObject("""{"type":"$alias","name":"Stripes","lives":9}"""),
                    originalRow = Row(),
                ),
            )

            val invalidLivesCases = pattern.negativeBasedOn(row, resolver)
                .filterIsInstance<HasValue<Pattern>>()
                .map { it.value.generate(resolver) as JSONObjectValue }
                .filter { it.jsonObject["lives"] !is NumberValue && "lives" in it.jsonObject }
                .toList()

            assertThat(invalidLivesCases).isNotEmpty
            assertThat(invalidLivesCases).allSatisfy { value ->
                assertThat(value.jsonObject["type"]).isEqualTo(StringValue(alias))
                assertThat(value.jsonObject["name"]).isEqualTo(StringValue("Stripes"))
            }
        }

        @Test
        fun `patterns without a discriminator retain their alternatives`() {
            val plain = AnyPattern(listOf(StringPattern(), NumberPattern()), discriminator = null)
            assertThat(plain.newBasedOn(resolver).toList()).containsExactly(StringPattern(), NumberPattern())
            assertThat(plain.patternSet(resolver)).containsExactly(StringPattern(), NumberPattern())
        }
    }

    companion object {
        internal enum class OneOfVariantSelection {
            DISCRIMINATOR_ENUM,
            DISCRIMINATOR_STRING,
            PATTERN_MATCHING_ENUM,
            PATTERN_MATCHING_CONST,
            PATTERN_MATCHING_STRING,
        }

        @JvmStatic
        fun jsonObjectAlternativeCases(): Stream<Arguments> = Stream.of(
            Arguments.of(
                Named.of(
                    "alternatives with distinct keys",
                    JSONObjectPattern(mapOf("string" to StringPattern())),
                )
            ),
            Arguments.of(
                Named.of(
                    "first alternative containing all keys from the second",
                    JSONObjectPattern(mapOf("string" to StringPattern(), "number" to NumberPattern())),
                )
            ),
            Arguments.of(
                Named.of(
                    "first alternative containing all keys from the second",
                    JSONObjectPattern(mapOf("string" to StringPattern(), "number" to StringPattern())),
                )
            ),
        )
    }

    @Test
    fun `should be able to generate for a discriminator value when it's nested inside another AnyPattern`() {
        val discriminator = Discriminator(
            property = "type",
            values = setOf("simple", "complex"),
            mapping = mapOf("simple" to "#/components/schemas/Simple", "complex" to "#/components/schemas/Complex")
        )

        val otherPattern =  AnyPattern(pattern = listOf(
                JSONObjectPattern(mapOf("type" to "simple".toDiscriminator(), "prop1" to StringPattern()), typeAlias = "(Simple)"),
                JSONObjectPattern(mapOf("type" to "complex".toDiscriminator(), "prop2" to NumberPattern()), typeAlias = "(Complex)"),
            ), discriminator = discriminator)
        val pattern = AnyPattern(pattern = listOf(otherPattern), discriminator = discriminator)

        val simpleObject = pattern.generateValue(Resolver(), "simple")
        val complexObject = pattern.generateValue(Resolver(), "complex")

        println(simpleObject)
        assertThat(simpleObject).isInstanceOf(JSONObjectValue::class.java)
        simpleObject as JSONObjectValue
        assertThat(simpleObject.keys()).containsExactlyInAnyOrder("type", "prop1")
        assertThat(simpleObject.getString("type")).isEqualTo("simple")

        println(complexObject)
        assertThat(complexObject).isInstanceOf(JSONObjectValue::class.java)
        complexObject as JSONObjectValue
        assertThat(complexObject.keys()).containsExactlyInAnyOrder("type", "prop2")
        assertThat(complexObject.getString("type")).isEqualTo("complex")
    }

    @Test
    fun `should be able to generate for a discriminator value when the discriminator key is optional in the pattern`() {
        val discriminator = Discriminator(
            property = "type",
            values = setOf("simple", "complex"),
            mapping = mapOf("simple" to "#/components/schemas/Simple", "complex" to "#/components/schemas/Complex")
        )

        val otherPattern =  AnyPattern(pattern = listOf(
            JSONObjectPattern(mapOf("type?" to "simple".toDiscriminator(), "prop1" to StringPattern()), typeAlias = "(Simple)"),
            JSONObjectPattern(mapOf("type?" to "complex".toDiscriminator(), "prop2" to NumberPattern()), typeAlias = "(Complex)"),
        ), discriminator = discriminator)
        val pattern = AnyPattern(pattern = listOf(otherPattern), discriminator = discriminator)

        val simpleObject = pattern.generateValue(Resolver(), "simple")
        val complexObject = pattern.generateValue(Resolver(), "complex")

        println(simpleObject)
        assertThat(simpleObject).isInstanceOf(JSONObjectValue::class.java)
        simpleObject as JSONObjectValue
        assertThat(simpleObject.keys()).containsExactlyInAnyOrder("type", "prop1")
        assertThat(simpleObject.getString("type")).isEqualTo("simple")

        println(complexObject)
        assertThat(complexObject).isInstanceOf(JSONObjectValue::class.java)
        complexObject as JSONObjectValue
        assertThat(complexObject.keys()).containsExactlyInAnyOrder("type", "prop2")
        assertThat(complexObject.getString("type")).isEqualTo("complex")
    }

    @Test
    fun `should match multiple patterns`() {
        val pattern = AnyPattern(listOf(NumberPattern(), StringPattern()), extensions = emptyMap())
        val string = StringValue("hello")
        val number = NumberValue(10)

        string shouldMatch pattern
        number shouldMatch pattern
    }

    @Test
    fun `should match the correct pattern and filter optional keys from value`() {
        val objectPattern = parsedPattern("""{
            "topLevelMandatoryKey": "(number)",
            "topLevelOptionalKey?": "(string)",
            "subMandatoryObject": {
                "subMandatoryKey": "(string)",
                "subOptionalKey?": "(number)"
            }
        }
        """.trimIndent())
        val listPattern = ListPattern(objectPattern)
        val pattern = AnyPattern(listOf(objectPattern, listPattern), extensions = emptyMap())

        val objectValue = parsedValue("""{
            "topLevelMandatoryKey": 10,
            "topLevelOptionalKey": "hello",
            "subMandatoryObject": {
                "subMandatoryKey": "hello",
                "subOptionalKey": 10
            }
        }
        """.trimIndent())
        val expectedObjectValue = parsedValue("""{
            "topLevelMandatoryKey": 10,
            "subMandatoryObject": {
                "subMandatoryKey": "hello"
            }
        }   
        """.trimIndent())

        val filteredObjectValue = pattern.eliminateOptionalKey(objectValue, Resolver())
        assertEquals(expectedObjectValue, filteredObjectValue)

        val filteredListValue = pattern.eliminateOptionalKey(JSONArrayValue(listOf(objectValue, objectValue)), Resolver())
        assertEquals(JSONArrayValue(listOf(expectedObjectValue, expectedObjectValue)), filteredListValue)
    }

    @Test
    fun `error message when a json object does not match nullable primitive such as string in the contract`() {
        val pattern1 = AnyPattern(listOf(NullPattern, StringPattern()), extensions = emptyMap())
        val pattern2 = AnyPattern(listOf(DeferredPattern("(empty)"), StringPattern()), extensions = emptyMap())

        val value = parsedValue("""{"firstname": "Jane", "lastname": "Doe"}""")

        val resolver = withNullPattern(Resolver())

        val result1 = pattern1.matches(value, resolver)
        val result2 = pattern2.matches(value, resolver)

        assertThat(result2.toReport().toText().trimIndent()).isEqualToIgnoringWhitespace(
            toViolationReportString(
                breadCrumb = null,
                details = DefaultMismatchMessages.typeMismatch(expectedType = "string", actualType = "json object", actualValue = """{
                    "firstname": "Jane",
                    "lastname": "Doe"
                }""".trimMargin()),
                StandardRuleViolation.TYPE_MISMATCH
            )
        )

        assertThat(result1.toReport().toText().trimIndent()).isEqualToIgnoringWhitespace(
            toViolationReportString(
                breadCrumb = null,
                details = DefaultMismatchMessages.typeMismatch(expectedType = "string", actualType = "json object", actualValue = """{
                    "firstname": "Jane",
                    "lastname": "Doe"
                }"""),
                StandardRuleViolation.TYPE_MISMATCH
            )
        )
    }

    @Test
    fun `should return error message when object type matches but there is another mismatch and no ambiguous pattern in AnyPattern list`() {
        val jsonPattern = JSONObjectPattern(
            mapOf(
                "firstname" to StringPattern(),
                "lastname" to NumberPattern()
            )
        )
        val pattern = AnyPattern(listOf(NullPattern, DeferredPattern(pattern = "(Person)")), extensions = emptyMap())
        val value = parsedValue("""{"firstname": "Jane", "lastname": "Doe"}""")
        val resolver = withNullPattern(Resolver(
            newPatterns = mapOf("(Person)" to jsonPattern)
        ))

        val result = pattern.matches(value, resolver)

        assertThat(result.toReport().toText().trimIndent()).doesNotContain("when Person object")
    }

    @Test
    fun `typename of a nullable type`() {
        val pattern1 = AnyPattern(listOf(NullPattern, StringPattern()), extensions = emptyMap())
        val pattern2 = AnyPattern(listOf(DeferredPattern("(empty)"), StringPattern()), extensions = emptyMap())

        assertThat(pattern1.typeName).isEqualTo("(string?)")
        assertThat(pattern2.typeName).isEqualTo("(string?)")
    }

    @Test
    @Tag(GENERATION)
    fun `should generate new patterns for all available types`() {
        AnyPattern(
            listOf(
                NumberPattern(),
                EnumPattern(listOf(StringValue("one"), StringValue("two")))
            ),
            extensions = emptyMap()
        ).newBasedOn(Row(), Resolver()).map { it.value }.toList().let { patterns ->
            patterns.map { it.typeName } shouldContainInAnyOrder listOf("number", "\"one\"", "\"two\"")
        }
    }

    @Test
    @Tag(GENERATION)
    fun `should create a new pattern based on the given row`() {
        val pattern = AnyPattern(listOf(parsedPattern("""{"id": "(number)"}""")), extensions = emptyMap())
        val row = Row(listOf("id"), listOf("10"))

        val value = pattern.newBasedOn(row, Resolver()).map { it.value }.first().generate(Resolver())

        if(value is JSONObjectValue) {
            val id = value.jsonObject.getValue("id")

            if(id is NumberValue)
                assertEquals(10, id.number)
            else fail("Expected NumberValue")
        } else fail("Expected JSONObjectValue")
    }

    @Test
    @Tag(GENERATION)
    fun `should create new patterns when the row has no values`() {
        val pattern = AnyPattern(listOf(parsedPattern("""{"id": "(number)"}""")), extensions = emptyMap())
        val value = pattern.newBasedOn(Row(), Resolver()).map { it.value }.first().generate(Resolver())

        value as JSONObjectValue

        val id = value.jsonObject.getValue("id")

        assertThat(id).isInstanceOf(NumberValue::class.java)
    }

    @Test
    @Tag(GENERATION)
    fun `newBasedOn should preserve value details and comments from child patterns`() {
        val pattern = AnyPattern(listOf(parsedPattern("""{"id": "(number)", "name": "(string)"}""")), extensions = emptyMap())
        val generatedPattern = pattern.newBasedOn(Row(), Resolver()).toList()
        assertThat(generatedPattern.filterIsInstance<HasValue<Pattern>>()).isNotEmpty.allSatisfy {
            assertThat(it.valueDetails).isNotEmpty
            assertThat(it.comments()).isNotBlank
        }
    }

    @Test
    fun `should generate a value based on the pattern given`() {
        NumberValue(10) shouldMatch AnyPattern(listOf(parsedPattern("(number)")), extensions = emptyMap())
    }

    @Test
    fun `AnyPattern of null and string patterns should encompass null pattern`() {
        assertThat(
            AnyPattern(listOf(NullPattern, StringPattern()), extensions = emptyMap()).encompasses(
                NullPattern,
                Resolver(),
                Resolver()
            )
        ).isInstanceOf(
            Result.Success::class.java
        )
    }

    @Test
    fun `should encompass any of the specified types`() {
        val bigger = parsedPattern("""(string?)""")
        val smallerString = StringPattern()
        val smallerNull = emptyPattern()

        assertThat(bigger.encompasses(smallerString, Resolver(), Resolver())).isInstanceOf(Result.Success::class.java)
        assertThat(bigger.encompasses(smallerNull, Resolver(), Resolver())).isInstanceOf(Result.Success::class.java)
    }

    @Test
    fun `should encompass itself`() {
        val bigger = parsedPattern("""(string?)""")
        assertThat(bigger.encompasses(bigger, Resolver(), Resolver())).isInstanceOf(Result.Success::class.java)
    }

    @Test
    fun `should encompass another any with fewer types`() {
        val bigger = parsedPattern("""(string?)""")
        val anyOfString = AnyPattern(listOf(StringPattern()), extensions = emptyMap())

        assertThat(bigger.encompasses(anyOfString, Resolver(), Resolver())).isInstanceOf(Result.Success::class.java)
    }

    @Test
    fun `should encompass itself with a list type`() {
        val bigger = parsedPattern("""(string*?)""")
        assertThat(bigger.encompasses(bigger, Resolver(), Resolver())).isInstanceOf(Result.Success::class.java)
    }

    @Test
    fun `should encompass a matching string list type`() {
        val bigger = parsedPattern("""(string*?)""")
        val smallerStringList = parsedPattern("(string*)")
        assertThat(bigger.encompasses(smallerStringList, Resolver(), Resolver())).isInstanceOf(Result.Success::class.java)
    }

    @Test
    fun `should encompass a matching null type`() {
        val bigger = parsedPattern("""(string*?)""")
        val smallerNull = emptyPattern()
        assertThat(bigger.encompasses(smallerNull, Resolver(), Resolver())).isInstanceOf(Result.Success::class.java)
    }

    @Test
    fun `typeName should show nullable when one of the types is null`() {
        val type = AnyPattern(pattern = listOf(NullPattern, NumberPattern()), extensions = emptyMap())
        assertThat(type.typeName).isEqualTo("(number?)")
    }

    private fun toEnum(items: List<Value>): AnyPattern {
        return AnyPattern(items.map { ExactValuePattern(it) }, extensions = emptyMap())
    }

    private fun toStringEnum(vararg items: String): AnyPattern {
        return toEnum(items.map { StringValue(it) })
    }

    @Nested
    inner class EnumBackwardCompatibility {
        private val enum = toStringEnum("sold", "available")

        @Test
        fun `enums with more are backward compatible than enums with less`() {
            val enumWithMore = toStringEnum("sold", "available", "reserved")
            assertThat(enum.encompasses(enumWithMore, Resolver(), Resolver())).isInstanceOf(Result.Failure::class.java)
        }

        @Test
        fun `enums with less are not backward compatible than enums with more`() {
            val enumWithLess = toStringEnum("sold")
            assertThat(enum.encompasses(enumWithLess, Resolver(), Resolver())).isInstanceOf(Result.Success::class.java)
        }
    }

    @Nested
    inner class EnumErrorMessage {
        @Test
        fun `enum error message should feature the expected values`() {
            val result: Result = AnyPattern(
                listOf(
                    ExactValuePattern(StringValue("01")),
                    ExactValuePattern(StringValue("02"))
                ),
                extensions = emptyMap()
            ).encompasses(
                StringPattern(), Resolver(), Resolver()
            )

            val resultText = result.reportString()

            println(resultText)

            assertThat(resultText).contains("01")
            assertThat(resultText).contains("02")
        }
    }

    @Test
    fun `parse operation of Nullable type implemented with AnyPattern should return a string`() {
        val type = AnyPattern(listOf(NullPattern, StringPattern()), extensions = emptyMap())
        val parsedValue = type.parse("22B Baker Street", Resolver(isNegative = true))
        assertThat(parsedValue.toStringLiteral()).isEqualTo("22B Baker Street")
    }

    @Test
    @Tag(GENERATION)
    fun `values for negative tests`() {
        val negativeTypes =
            AnyPattern(listOf(NullPattern, StringPattern()), extensions = emptyMap()).negativeBasedOn(Row(), Resolver()).map { it.value }
                .toList()

        assertThat(negativeTypes).containsExactlyInAnyOrder(
            NumberPattern(),
            BooleanPattern()
        )
    }

    @Test
    @Tag(GENERATION)
    fun `negativeBasedOn should preserve value details and comments from child patterns`() {
        val pattern = AnyPattern(listOf(EnumPattern(listOf(StringValue("red"), StringValue("blue")))), extensions = emptyMap())
        val results = pattern.negativeBasedOn(Row(), Resolver()).toList()
        assertThat(results.filterIsInstance<HasValue<Pattern>>()).isNotEmpty.allSatisfy {
            assertThat(it.valueDetails).isNotEmpty
            assertThat(it.comments()).isNotBlank
        }
    }

    @Nested
    internal inner class RowBasedOneOfMutations {
        @ParameterizedTest(name = "{0}")
        @EnumSource(OneOfVariantSelection::class)
        fun `newBasedOn routes the example only to the matching oneOf branch`(variantSelection: OneOfVariantSelection) {
            val results = oneOfPattern(variantSelection).newBasedOn(exampleRow(), Resolver()).toList()
            assertThat(results).hasSize(2).allSatisfy { assertThat(it).isInstanceOf(HasValue::class.java) }
            assertThat(results.map { it.value.typeAlias })
                .containsExactlyInAnyOrder("(CardPaymentRequest)", "(BankTransferPaymentRequest)")
        }

        @Test
        fun `newBasedOn prioritises the discriminator when every branch otherwise matches the example`() {
            val pattern = oneOfPattern(OneOfVariantSelection.DISCRIMINATOR_STRING)
            val example = parsedJSONObject("""{"paymentType":"card","orderId":123}""")
            assertThat(pattern.pattern).allSatisfy { branch ->
                assertThat(branch.matches(example, Resolver()).isSuccess()).isTrue()
            }

            val resultsByAlias = pattern.newBasedOn(exampleRow(), Resolver())
                .map { it.value as JSONObjectPattern }
                .associateBy { it.typeAlias }

            assertThat(resultsByAlias.keys)
                .containsExactlyInAnyOrder("(CardPaymentRequest)", "(BankTransferPaymentRequest)")
            assertThat(resultsByAlias.getValue("(CardPaymentRequest)").pattern.getValue("orderId"))
                .isEqualTo(ExactValuePattern(NumberValue(123)))
            assertThat(resultsByAlias.getValue("(BankTransferPaymentRequest)").pattern.getValue("orderId"))
                .isEqualTo(NumberPattern())
        }

        @ParameterizedTest(name = "{0}")
        @EnumSource(OneOfVariantSelection::class)
        fun `negativeBasedOn processes every oneOf branch`(variantSelection: OneOfVariantSelection) {
            val results = oneOfPattern(variantSelection).negativeBasedOn(exampleRow(), Resolver()).toList()
            assertThat(results).hasSize(expectedNegativeMutationCount(variantSelection))
                .allSatisfy { assertThat(it).isInstanceOf(HasValue::class.java) }
        }

        @ParameterizedTest(name = "{0}")
        @EnumSource(value = OneOfVariantSelection::class, names = ["DISCRIMINATOR_STRING"])
        fun `negativeBasedOn should not mutate discriminator values`(variantSelection: OneOfVariantSelection) {
            val results = oneOfPattern(variantSelection).negativeBasedOn(exampleRow(), Resolver()).toList()
            val exactDiscriminatorValues = results.mapNotNull { result ->
                val branch = (result as HasValue).value as JSONObjectPattern
                (branch.pattern.getValue("paymentType") as? ExactValuePattern)?.pattern?.toStringLiteral()
            }

            assertThat(results).hasSize(12)
            assertThat(exactDiscriminatorValues)
                .withFailMessage { "Expected discriminator key mutations to not contain 'card_' or 'bank_transfer_', but found: ${exactDiscriminatorValues.distinct()}" }
                .doesNotContain("card_", "bank_transfer_")
        }

        @ParameterizedTest(name = "{0}")
        @EnumSource(OneOfVariantSelection::class)
        fun `newBasedOn routes a structured example to a nested oneOf`(variantSelection: OneOfVariantSelection) {
            val pattern = JSONObjectPattern(mapOf("payment" to oneOfPattern(variantSelection)))
            val results = pattern.newBasedOn(exampleRow(nested = true), Resolver()).toList()

            assertThat(results).hasSize(2).allSatisfy { assertThat(it).isInstanceOf(HasValue::class.java) }
            assertThat(results.map {
                ((it.value as JSONObjectPattern).pattern.getValue("payment") as JSONObjectPattern).typeAlias
            }).containsExactlyInAnyOrder("(CardPaymentRequest)", "(BankTransferPaymentRequest)")
        }

        @ParameterizedTest(name = "{0}")
        @EnumSource(OneOfVariantSelection::class)
        fun `negativeBasedOn processes every branch in a nested oneOf`(variantSelection: OneOfVariantSelection) {
            val pattern = JSONObjectPattern(mapOf("payment" to oneOfPattern(variantSelection)))
            val results = pattern.negativeBasedOn(exampleRow(nested = true), Resolver()).toList()
            assertThat(results).hasSize(expectedNegativeMutationCount(variantSelection))
                .allSatisfy { assertThat(it).isInstanceOf(HasValue::class.java) }
        }

        @Test
        fun `newBasedOn routes a filled-in non-discriminator oneOf example`() {
            val pattern = AnyPattern(
                extensions = emptyMap(),
                pattern = listOf(
                    JSONObjectPattern(
                        typeAlias = "(CardPaymentRequest)",
                        pattern = mapOf(
                            "orderId" to NumberPattern(),
                            "cardNumber" to StringPattern(),
                            "paymentType" to ExactValuePattern(StringValue("card")),
                        ),
                    ),
                    JSONObjectPattern(
                        typeAlias = "(BankTransferPaymentRequest)",
                        pattern = mapOf(
                            "orderId" to NumberPattern(),
                            "accountNumber" to StringPattern(),
                            "paymentType" to ExactValuePattern(StringValue("bank_transfer")),
                        ),
                    ),
                ),
            )

            val filledInRow = Row(
                requestBodyJSONExample = JSONExample(
                    originalRow = Row(),
                    jsonObject = parsedJSONObject("""{"paymentType":"card","orderId":123,"cardNumber":"4111"}"""),
                ),
            )

            val resultsByAlias = pattern.newBasedOn(filledInRow, Resolver())
                .map { it.value as JSONObjectPattern }
                .associateBy { it.typeAlias }

            assertThat(resultsByAlias.getValue("(CardPaymentRequest)").pattern.getValue("orderId"))
                .isEqualTo(ExactValuePattern(NumberValue(123)))
            assertThat(resultsByAlias.getValue("(CardPaymentRequest)").pattern.getValue("cardNumber"))
                .isEqualTo(ExactValuePattern(StringValue("4111")))
        }

        private fun oneOfPattern(variantSelection: OneOfVariantSelection): AnyPattern {
            val cardPaymentType = paymentTypePattern("card", variantSelection)
            val bankTransferPaymentType = paymentTypePattern("bank_transfer", variantSelection)
            val discriminator = if (variantSelection.usesDiscriminator()) {
                Discriminator(
                    property = "paymentType",
                    values = setOf("card", "bank_transfer"),
                    mapping = mapOf(
                        "card" to "#/components/schemas/CardPaymentRequest",
                        "bank_transfer" to "#/components/schemas/BankTransferPaymentRequest",
                    ),
                )
            } else null

            return AnyPattern(
                pattern = listOf(
                    JSONObjectPattern(
                        mapOf("paymentType" to cardPaymentType, "orderId" to NumberPattern()),
                        typeAlias = "(CardPaymentRequest)",
                    ),
                    JSONObjectPattern(
                        mapOf("paymentType" to bankTransferPaymentType, "orderId" to NumberPattern()),
                        typeAlias = "(BankTransferPaymentRequest)",
                    ),
                ),
                extensions = emptyMap(),
                discriminator = discriminator,
            )
        }

        private fun paymentTypePattern(value: String, variantSelection: OneOfVariantSelection): Pattern {
            return when (variantSelection) {
                OneOfVariantSelection.PATTERN_MATCHING_CONST -> ExactValuePattern(StringValue(value))
                OneOfVariantSelection.DISCRIMINATOR_STRING, OneOfVariantSelection.PATTERN_MATCHING_STRING -> StringPattern()
                OneOfVariantSelection.DISCRIMINATOR_ENUM, OneOfVariantSelection.PATTERN_MATCHING_ENUM -> EnumPattern(listOf(StringValue(value)))
            }
        }

        private fun OneOfVariantSelection.usesDiscriminator(): Boolean {
            return this == OneOfVariantSelection.DISCRIMINATOR_STRING || this == OneOfVariantSelection.DISCRIMINATOR_ENUM
        }

        private fun expectedNegativeMutationCount(variantSelection: OneOfVariantSelection) = when (variantSelection) {
            OneOfVariantSelection.DISCRIMINATOR_STRING,
            OneOfVariantSelection.PATTERN_MATCHING_STRING -> 12
            else -> 14
        }

        private fun exampleRow(nested: Boolean = false): Row {
            val example = if (nested) {
                """{"payment":{"paymentType":"card","orderId":123}}"""
            } else {
                """{"paymentType":"card","orderId":123}"""
            }

            return if (nested) {
                Row(
                    values = listOf(example),
                    columnNames = listOf(REQUEST_BODY_FIELD),
                    requestBodyJSONExample = JSONExample(parsedJSONObject(example), Row()),
                )
            } else {
                Row(
                    requestBodyJSONExample = JSONExample(
                        originalRow = Row(),
                        jsonObject = parsedJSONObject(example),
                    )
                )
            }
        }
    }

    @Test
    fun `we should get deep errors errors with breadcrumbs for each possible type in a oneOf list`() {
        val customerType = JSONObjectPattern(mapOf("name" to StringPattern()), typeAlias = "(Customer)")
        val employeeType = JSONObjectPattern(mapOf("name" to StringPattern(), "manager" to StringPattern()), typeAlias = "(Employee)")
        val oneOfCustomerOrEmployeeType = AnyPattern(listOf(customerType, employeeType), extensions = emptyMap())

        val personType = JSONObjectPattern(mapOf("personInfo" to oneOfCustomerOrEmployeeType))

        val personData = parsedJSONObject("""{ "personInfo": { "name": "Sherlock Holmes", "salutation": "Mr" } }""")

        val personMatchResult = personType.matches(personData, Resolver()).reportString()

        assertThat(personMatchResult.trimmedLinesString()).isEqualToIgnoringWhitespace("""
        ${
            toViolationReportString(
                breadCrumb = "personInfo (when Customer object).salutation",
                details = DefaultMismatchMessages.unexpectedKey("property", "salutation"),
                StandardRuleViolation.UNKNOWN_PROPERTY
            )
        }
        ${
            toViolationReportString(
                breadCrumb = "personInfo (when Employee object).manager",
                details = DefaultMismatchMessages.expectedKeyWasMissing("property", "manager"),
                StandardRuleViolation.REQUIRED_PROPERTY_MISSING
            )
        }
        ${
            toViolationReportString(
                breadCrumb = "personInfo (when Employee object).salutation",
                details = DefaultMismatchMessages.unexpectedKey("property", "salutation"),
                StandardRuleViolation.UNKNOWN_PROPERTY
            )
        }
        """.trimIndent())
    }

    @Test
    fun `should wrap values in the relevant list type`() {
        val type = AnyPattern(listOf(NullPattern, StringPattern()), extensions = emptyMap())
        val wrappedList = type.listOf(listOf(StringValue("It's me"), StringValue("Hi"), StringValue("I'm the problem it's me")), Resolver()) as JSONArrayValue

        val wrappedValues = wrappedList.list.map { it.toStringLiteral() }
        val expectedValues = listOf("It's me", "Hi", "I'm the problem it's me")

        assertThat(wrappedValues).isEqualTo(expectedValues)
    }

    @Test
    fun `should wrap values in the relevant list type when the AnyPattern object represents an enum with 3 options`() {
        val type = AnyPattern(
            listOf(
                ExactValuePattern(StringValue("one")),
                ExactValuePattern(StringValue("two")),
                ExactValuePattern(StringValue("three"))
            ),
            extensions = emptyMap()
        )
        val listOf = type.listOf(listOf(StringValue("one"), StringValue("two"), StringValue("three")), Resolver())

        assertEquals(3, (listOf as JSONArrayValue).list.size)
    }

    @Test
    fun `error when a discriminator exists and the value is not a json object`() {
        val pattern = AnyPattern(emptyList(), discriminatorProperty = "type", discriminatorValues = setOf("current", "savings"))
        val result = pattern.matches(StringValue(""), Resolver())

        assertThat(result.reportString()).contains("Expected json object")
    }

    @Test
    fun `should include info breadcrumbs when value does not match any discriminator patterns and key check is partial`() {
        val pattern = AnyPattern(
            listOf(
                JSONObjectPattern(mapOf("type" to "sub1".toDiscriminator(), "prop" to StringPattern(), "extra" to StringPattern()), typeAlias = "(Sub1)"),
                JSONObjectPattern(mapOf("type" to "sub2".toDiscriminator(), "prop" to NumberPattern()), typeAlias = "(Sub2)")
            ), typeAlias = "(Base)",
            discriminator = Discriminator(
                property = "type",
                values = setOf("sub1", "sub2"),
                mapping = mapOf("sub1" to "#/components/schemas/Sub1", "sub2" to "#/components/schemas/Sub2")
            )
        )
        val invalidValue = JSONObjectValue(mapOf("newKey" to StringValue("value"), "prop" to BooleanValue(true)))
        val result = pattern.matches(invalidValue, Resolver().partializeKeyCheck())

        assertThat(result).isInstanceOf(Result.Failure::class.java)
        assertThat(result.reportString()).isEqualToIgnoringWhitespace("""
        ${
            toViolationReportString(
                breadCrumb = "(when Sub1 object).newKey",
                details = DefaultMismatchMessages.unexpectedKey("property", "newKey"),
                StandardRuleViolation.UNKNOWN_PROPERTY
            )
        }
        ${
            toViolationReportString(
                breadCrumb = "(when Sub1 object).prop",
                details = DefaultMismatchMessages.typeMismatch("string", "true", "boolean"),
                StandardRuleViolation.TYPE_MISMATCH
            )
        }
        ${
            toViolationReportString(
                breadCrumb = "(when Sub2 object).newKey",
                details = DefaultMismatchMessages.unexpectedKey("property", "newKey"),
                StandardRuleViolation.UNKNOWN_PROPERTY
            )
        }
        ${
            toViolationReportString(
                breadCrumb = "(when Sub2 object).prop",
                details = DefaultMismatchMessages.typeMismatch("number", "true", "boolean"),
                StandardRuleViolation.TYPE_MISMATCH
            )
        }
        """.trimIndent())
    }

    @Test
    fun `matches should allow missing discriminator key when keyCheck is partial`() {
        val pattern = AnyPattern(
            listOf(
                JSONObjectPattern(mapOf("type" to "sub1".toDiscriminator(), "prop" to StringPattern(), "extra" to StringPattern()), typeAlias = "(Sub1)"),
                JSONObjectPattern(mapOf("type" to "sub2".toDiscriminator(), "prop" to NumberPattern()), typeAlias = "(Sub2)")
            ), typeAlias = "(Base)",
            discriminator = Discriminator(
                property = "type",
                values = setOf("sub1", "sub2"),
                mapping = mapOf("sub1" to "#/components/schemas/Sub1", "sub2" to "#/components/schemas/Sub2")
            )
        )

        val partialResolvers = listOf(
            Resolver().partializeKeyCheck(),
            Resolver(findKeyErrorCheck = DefaultKeyCheckImpl(noPatternKeyCheck, IgnoreUnexpectedKeys)),
            Resolver(findKeyErrorCheck = DefaultKeyCheckImpl(noPatternKeyCheck, ValidateUnexpectedKeys)),
        )

        assertThat(partialResolvers).allSatisfy {
            val result = pattern.matches(JSONObjectValue(mapOf("prop" to StringValue("value"))), it)
            assertThat(result).isInstanceOf(Result.Success::class.java)
        }
    }

    @Test
    fun `should prioritise non-null pattern generation when its a nullable pattern`() {
        val nullableScalarPatterns = listOf(
            AnyPattern(listOf(NullPattern, StringPattern(), NullPattern), extensions = emptyMap()),
            AnyPattern(listOf(StringPattern(), NullPattern), extensions = emptyMap()),
            AnyPattern(listOf(NullPattern, StringPattern()), extensions = emptyMap())
        )

        assertThat(nullableScalarPatterns).allSatisfy {
            val generatedValue = it.generate(Resolver())
            assertThat(generatedValue).isInstanceOf(StringValue::class.java)
        }
    }

    @Test
    fun `should be able to determine if pattern is scalar based correctly`() {
        val scalarBasedPatterns = listOf(
            AnyPattern(listOf(StringPattern(), NullPattern), extensions = emptyMap()),
            AnyPattern(listOf(NullPattern, StringPattern()), extensions = emptyMap())
        )

        assertThat(scalarBasedPatterns).allSatisfy {
            assertThat(it.isNullableScalarPattern()).isTrue()
        }
    }

    @Test
    fun `toNullable should return self with no modifications if already nullable`() {
        val patterns = listOf(
            AnyPattern(pattern = listOf(StringPattern(), NullPattern), extensions = emptyMap()),
            AnyPattern(pattern = listOf(StringPattern(), ExactValuePattern(NullValue)), extensions = emptyMap())
        )

        assertThat(patterns).allSatisfy { pattern ->
            assertThat(pattern.toNullable(null)).isEqualTo(pattern)
        }
    }

    @Test
    fun `toNullable should add NullPattern if pattern wasn't already nullable`() {
        val pattern = AnyPattern(pattern = listOf(StringPattern()), extensions = emptyMap())
        val nullablePattern = pattern.toNullable(null)
        assertThat(nullablePattern.pattern).contains(NullPattern)
    }

    @Test
    fun `should throw exceptions with all sub-schema parse failures if parse fails for all cases`() {
        val pattern = AnyPattern(pattern = listOf(NumberPattern(), BooleanPattern()), extensions = emptyMap())
        val exception = assertThrows<ContractException> { pattern.parse("123False", Resolver()) }

        assertThat(exception.report()).isEqualToIgnoringWhitespace("""
        ${
            toViolationReportString(
                breadCrumb = null,
                details = """
                ${DefaultMismatchMessages.typeMismatch("number", "\"123False\"", "string")}
                Expected number, actual was "123False"
                """.trimIndent(),
                StandardRuleViolation.TYPE_MISMATCH
            )
        }
        ${
            toViolationReportString(
                breadCrumb = null,
                details = """
                ${DefaultMismatchMessages.typeMismatch("boolean", "\"123False\"", "string")}
                Must be true or false
                """.trimIndent(),
                StandardRuleViolation.TYPE_MISMATCH
            )
        }
        """.trimIndent())
    }

    @Nested
    inner class GenerateForEveryDiscriminatorDetailsValueTests {
        @Test
        fun `should generate discriminator based values for every discriminator`() {
            val savingsAccountPattern = JSONObjectPattern(
                pattern = mapOf(
                    "@type" to ExactValuePattern(StringValue("savings"), discriminator = true),
                    "accountId" to StringPattern(),
                    "accountHolderName" to StringPattern(),
                    "balance" to NumberPattern(),
                    "minimumBalance" to NumberPattern()
                )
            )

            val currentAccountPattern = JSONObjectPattern(
                pattern = mapOf(
                    "@type" to ExactValuePattern(StringValue("current"), discriminator = true),
                    "accountId" to StringPattern(),
                    "accountHolderName" to StringPattern(),
                    "balance" to NumberPattern(),
                    "overdraftLimit" to NumberPattern()
                )
            )

            val pattern = AnyPattern(
                pattern = listOf(
                    savingsAccountPattern, currentAccountPattern
                ),
                discriminatorProperty = "@type",
                discriminatorValues =  setOf("current", "savings")
            )

            val discriminatorToValues = pattern.generateForEveryDiscriminatorValue(Resolver())

            val commonKeys = setOf("@type", "accountId", "accountHolderName", "balance")
            val currentAccount = discriminatorToValues.first { it.discriminatorValue == "current" }.value as JSONObjectValue
            val savingsAccount = discriminatorToValues.first { it.discriminatorValue == "savings" }.value as JSONObjectValue

            assertThat(currentAccount.jsonObject["@type"]?.toStringLiteral()).isEqualTo("current")
            assertThat(currentAccount.jsonObject.keys).isEqualTo(commonKeys.plus("overdraftLimit"))
            assertThat(savingsAccount.jsonObject["@type"]?.toStringLiteral()).isEqualTo("savings")
            assertThat(savingsAccount.jsonObject.keys).isEqualTo(commonKeys.plus("minimumBalance"))
        }

        @Test
        fun `should generate scalar value for scalar-based pattern`() {
            val pattern = AnyPattern(
                pattern = listOf(StringPattern()),
                discriminatorProperty = "@type",
                discriminatorValues = setOf("current", "savings")
            )

            val values = pattern.generateForEveryDiscriminatorValue(Resolver())
            assertThat(values).isNotEmpty
            assertThat(values.map { it.discriminatorValue }).containsExactlyInAnyOrder("current", "savings")
            assertThat(values.map { it.value }.first()).isInstanceOf(Value::class.java)
            assertThat(values.map { it.value }.last()).isInstanceOf(Value::class.java)
        }

        @Test
        fun `should randomly select a pattern when discriminator does not match any`() {
            val fallbackPattern = JSONObjectPattern(
                pattern = mapOf(
                    "fallbackField" to StringPattern()
                )
            )

            val pattern = AnyPattern(
                pattern = listOf(fallbackPattern),
                discriminatorProperty = "@type",
                discriminatorValues = setOf("nonexistent")
            )

            val values = (pattern.generateForEveryDiscriminatorValue(Resolver()).single().value) as JSONObjectValue

            assertThat(values.jsonObject.size).isEqualTo(1)
            assertThat(values.jsonObject.keys.single()).isEqualTo("fallbackField")
        }

        // TODO - discuss with Joel
        @Test
        fun `should return empty map when no discriminator values provided`() {
            val pattern = AnyPattern(
                pattern = listOf(),
                discriminatorProperty = "@type",
                discriminatorValues = emptySet()
            )

            val values = pattern.generateForEveryDiscriminatorValue(Resolver())
            assertThat(values).isEmpty()
        }

        @Test
        fun `should handle null patterns gracefully`() {
            val pattern = AnyPattern(
                pattern = listOf(NullPattern),
                discriminatorProperty = "@type",
                discriminatorValues = setOf("current", "savings")
            )

            val values = pattern.generateForEveryDiscriminatorValue(Resolver())
            assertThat(values).isNotEmpty
        }
    }

    @Nested
    inner class AllPatternsMandatory {
        @Test
        fun `should call out when optional parameters are missing`() {
            val pattern = AnyPattern(
                listOf(
                    JSONObjectPattern(mapOf("type" to ExactValuePattern(StringValue("sub1")), "address?" to StringPattern()), typeAlias = "(Sub1)"),
                    JSONObjectPattern(mapOf("type" to ExactValuePattern(StringValue("sub2")), "age?" to NumberPattern()), typeAlias = "(Sub2)")
                ), typeAlias = "(Base)",
                discriminator = Discriminator(
                    property = "type",
                    values = setOf("sub1", "sub2"),
                    mapping = mapOf("sub1" to "#/components/schemas/Sub1", "sub2" to "#/components/schemas/Sub2")
                )
            )

            val invalidSub1Value = JSONObjectValue(mapOf("type" to StringValue("sub1")))
            val resultSub1 = pattern.matches(invalidSub1Value, Resolver().withAllPatternsAsMandatory())

            val invalidSub2Value = JSONObjectValue(mapOf("type" to StringValue("sub2")))
            val resultSub2 = pattern.matches(invalidSub2Value, Resolver().withAllPatternsAsMandatory())

            assertThat(resultSub1.reportString()).isEqualToIgnoringWhitespace(toViolationReportString(
                breadCrumb = "address",
                details = DefaultMismatchMessages.optionalKeyMissing("property", "address"),
                StandardRuleViolation.OPTIONAL_PROPERTY_MISSING
            ))

            assertThat(resultSub2.reportString()).isEqualToIgnoringWhitespace(toViolationReportString(
                breadCrumb = "age",
                details = DefaultMismatchMessages.optionalKeyMissing("property", "age"),
                StandardRuleViolation.OPTIONAL_PROPERTY_MISSING
            ))
        }

        @Test
        fun `should not complain about missing keys when pattern is cycling`() {
            val pattern = AnyPattern(
                listOf(
                    JSONObjectPattern(mapOf(
                        "type" to ExactValuePattern(StringValue("sub1")),
                        "details?" to DeferredPattern("(Base)")
                    ), typeAlias = "(Sub1)"),
                    JSONObjectPattern(mapOf(
                        "type" to ExactValuePattern(StringValue("sub2")),
                        "details?" to DeferredPattern("(Base)")
                    ), typeAlias = "(Sub2)"),
                ), typeAlias = "(Base)",
                discriminator = Discriminator(
                    property = "type",
                    values = setOf("sub1", "sub2"),
                    mapping = mapOf("sub1" to "#/components/schemas/Sub1", "sub2" to "#/components/schemas/Sub2")
                )
            )

            val validValue = JSONObjectValue(mapOf(
                "type" to StringValue("sub1"),
                "details" to JSONObjectValue(mapOf("type" to StringValue("sub2")))
            ))
            val result = pattern.matches(validValue, Resolver(
                newPatterns = mapOf("(Base)" to pattern)
            ).withAllPatternsAsMandatory())

            assertThat(result).withFailMessage(result.reportString()).isInstanceOf(Result.Success::class.java)
        }

        @Test
        fun `should complain the first time when optional keys are missing even if pattern is cycling`() {
            val pattern = AnyPattern(
                listOf(
                    JSONObjectPattern(mapOf(
                        "type" to ExactValuePattern(StringValue("sub1")),
                        "details?" to DeferredPattern("(Base)")
                    ), typeAlias = "(Sub1)"),
                    JSONObjectPattern(mapOf(
                        "type" to ExactValuePattern(StringValue("sub2")),
                        "details?" to DeferredPattern("(Base)")
                    ), typeAlias = "(Sub2)"),
                ), typeAlias = "(Base)",
                discriminator = Discriminator(
                    property = "type",
                    values = setOf("sub1", "sub2"),
                    mapping = mapOf("sub1" to "#/components/schemas/Sub1", "sub2" to "#/components/schemas/Sub2")
                )
            )

            val validValue = JSONObjectValue(mapOf("type" to StringValue("sub1")))
            val result = pattern.matches(validValue, Resolver(
                newPatterns = mapOf("(Base)" to pattern)
            ).withAllPatternsAsMandatory())

            print(result.reportString())
            assertThat(result).isInstanceOf(Result.Failure::class.java)
            assertThat(result.reportString()).isEqualToIgnoringWhitespace(
                toViolationReportString(
                    breadCrumb = "details",
                    details = DefaultMismatchMessages.optionalKeyMissing("property", "details"),
                    StandardRuleViolation.OPTIONAL_PROPERTY_MISSING
                )
            )
        }

        @Test
        fun `should not add itself as seen as the discriminator mappings can ref back to itself`() {
            val pattern = AnyPattern(
                listOf(
                    JSONObjectPattern(mapOf("type" to ExactValuePattern(StringValue("sub")), "address?" to StringPattern()), typeAlias = "(Sub)"),
                ), typeAlias = "(Sub)",
                discriminator = Discriminator(
                    property = "type",
                    values = setOf("sub"),
                    mapping = mapOf("sub" to "#/components/schemas/Sub")
                ),
            )
            val invalidValue = JSONObjectValue(mapOf("type" to StringValue("sub")))
            val result = pattern.matches(invalidValue, Resolver().withAllPatternsAsMandatory())

            println(result.reportString())
            assertThat(result).isInstanceOf(Result.Failure::class.java)
            assertThat(result.reportString()).isEqualToIgnoringWhitespace(
                toViolationReportString(
                    breadCrumb = "address",
                    details = DefaultMismatchMessages.optionalKeyMissing("property", "address"),
                    StandardRuleViolation.OPTIONAL_PROPERTY_MISSING
                )
            )
        }
    }

    @Nested
    inner class FixValueTests {
        @Test
        fun `should pick the correct discriminator pattern when fixing an invalid value`() {
            val pattern = AnyPattern(
                listOf(
                    JSONObjectPattern(mapOf("type" to ExactValuePattern(StringValue("sub1")), "prop" to StringPattern()), typeAlias = "(Sub1)"),
                    JSONObjectPattern(mapOf("type" to ExactValuePattern(StringValue("sub2")), "prop" to NumberPattern()), typeAlias = "(Sub2)")
                ), typeAlias = "(Base)",
                discriminator = Discriminator(
                    property = "type",
                    values = setOf("sub1", "sub2"),
                    mapping = mapOf("sub1" to "#/components/schemas/Sub1", "sub2" to "#/components/schemas/Sub2")
                )
            )

            val dictionary = "{ Sub1: { prop: TODO }, Sub2: { prop: 999 } }".let(Dictionary::fromYaml)
            val invalidSub1Value = JSONObjectValue(mapOf("type" to StringValue("sub1")))
            val validSub1Value = pattern.fixValue(invalidSub1Value, Resolver(dictionary = dictionary))
            println(validSub1Value.toStringLiteral())

            assertThat(validSub1Value).isEqualTo(
                JSONObjectValue(mapOf(
                    "type" to StringValue("sub1"),
                    "prop" to StringValue("TODO")
                ))
            )
        }

        @Test
        fun `should pick the pattern with least failures on wrong or invalid discriminator value`() {
            val pattern = AnyPattern(
                listOf(
                    JSONObjectPattern(mapOf("type" to ExactValuePattern(StringValue("sub1")), "prop" to StringPattern(), "extra" to StringPattern()), typeAlias = "(Sub1)"),
                    JSONObjectPattern(mapOf("type" to ExactValuePattern(StringValue("sub2")), "prop" to NumberPattern()), typeAlias = "(Sub2)")
                ), typeAlias = "(Base)",
                discriminator = Discriminator(
                    property = "type",
                    values = setOf("sub1", "sub2"),
                    mapping = mapOf("sub1" to "#/components/schemas/Sub1", "sub2" to "#/components/schemas/Sub2")
                )
            )

            val dictionary = "{ Sub1: { prop: TODO }, Sub2: { prop: 999 } }".let(Dictionary::fromYaml)
            val invalidSub1Value = JSONObjectValue(mapOf("type" to StringValue("notExists")))
            val validSub1Value = pattern.fixValue(invalidSub1Value, Resolver(dictionary = dictionary))
            println(validSub1Value.toStringLiteral())

            assertThat(validSub1Value).isEqualTo(
                JSONObjectValue(mapOf(
                    "type" to StringValue("sub2"),
                    "prop" to NumberValue(999)
                ))
            )
        }

        @Test
        fun `should pick the pattern with least failures when discriminator key is missing from value`() {
            val pattern = AnyPattern(
                listOf(
                    JSONObjectPattern(mapOf("type" to ExactValuePattern(StringValue("sub1")), "prop" to StringPattern(), "extra" to StringPattern()), typeAlias = "(Sub1)"),
                    JSONObjectPattern(mapOf("type" to ExactValuePattern(StringValue("sub2")), "prop" to NumberPattern()), typeAlias = "(Sub2)")
                ), typeAlias = "(Base)",
                discriminator = Discriminator(
                    property = "type",
                    values = setOf("sub1", "sub2"),
                    mapping = mapOf("sub1" to "#/components/schemas/Sub1", "sub2" to "#/components/schemas/Sub2")
                )
            )

            val dictionary = "{ Sub1: { prop: TODO }, Sub2: { prop: 999 } }".let(Dictionary::fromYaml)
            val invalidSub1Value = JSONObjectValue(emptyMap())
            val validSub1Value = pattern.fixValue(invalidSub1Value, Resolver(dictionary = dictionary))
            println(validSub1Value.toStringLiteral())

            assertThat(validSub1Value).isEqualTo(
                JSONObjectValue(mapOf(
                    "type" to StringValue("sub2"),
                    "prop" to NumberValue(999)
                ))
            )
        }

        @Test
        fun `should pick the pattern with least failures when no discriminator is present in the pattern`() {
            val pattern = AnyPattern(
                listOf(
                    JSONObjectPattern(mapOf("type" to ExactValuePattern(StringValue("sub1")), "prop" to StringPattern(), "extra" to StringPattern()), typeAlias = "(Sub1)"),
                    JSONObjectPattern(mapOf("type" to ExactValuePattern(StringValue("sub2")), "prop" to NumberPattern()), typeAlias = "(Sub2)")
                ), typeAlias = "(Base)",
                discriminator = null
            )

            val dictionary = "{ Sub1: { prop: TODO }, Sub2: { prop: 999 } }".let(Dictionary::fromYaml)
            val invalidSub1Value = JSONObjectValue(emptyMap())
            val validSub1Value = pattern.fixValue(invalidSub1Value, Resolver(dictionary = dictionary))
            println(validSub1Value.toStringLiteral())

            assertThat(validSub1Value).isEqualTo(
                JSONObjectValue(mapOf(
                    "type" to StringValue("sub2"),
                    "prop" to NumberValue(999)
                ))
            )
        }

        @Test
        fun `should retain pattern token if it matches when resolver is in mock mode`() {
            val objectPattern = JSONObjectPattern(mapOf("type" to "object".toDiscriminator(), "number" to NumberPattern(), "string" to StringPattern()), typeAlias = "(Object)")
            val pattern = AnyPattern(
                pattern = listOf(objectPattern), typeAlias = "(AnyPattern)",
                discriminatorValues = setOf("object"), discriminatorProperty = "type"
            )
            val resolver = Resolver(newPatterns = mapOf("(Object)" to objectPattern, "(AnyPattern)" to pattern), mockMode = true)
            val validValues = listOf(StringValue("(Object)"), StringValue("(AnyPattern)"))

            assertThat(validValues).allSatisfy {
                val fixedValue = pattern.fixValue(it, resolver)
                println(fixedValue.toStringLiteral())
                assertThat(fixedValue).isEqualTo(it)
            }
        }

        @Test
        fun `should generate value when pattern token does not match when resolver is in mock mode`() {
            val objectPattern = JSONObjectPattern(mapOf("type" to "object".toDiscriminator(), "number" to NumberPattern(), "string" to StringPattern()), typeAlias = "(Object)")
            val pattern = AnyPattern(
                pattern = listOf(objectPattern), typeAlias = "(AnyPattern)",
                discriminatorValues = setOf("object"), discriminatorProperty = "type"
            )
            val resolver = Resolver(newPatterns = mapOf("(Object)" to objectPattern, "(AnyPattern)" to pattern), mockMode = true)
            val invalidValues = listOf(StringValue("(string)"), StringValue("(number)"))

            assertThat(invalidValues).allSatisfy {
                val fixedValue = pattern.fixValue(it, resolver)
                println(fixedValue.toStringLiteral())
                assertThat(fixedValue).isNotEqualTo(it).isInstanceOf(JSONObjectValue::class.java)
            }
        }

        @Test
        fun `should generate values even if pattern token matches but resolver is not in mock mode`() {
            val objectPattern = JSONObjectPattern(mapOf("type" to "object".toDiscriminator(), "number" to NumberPattern(), "string" to StringPattern()), typeAlias = "(Object)")
            val pattern = AnyPattern(
                pattern = listOf(objectPattern), typeAlias = "(AnyPattern)",
                discriminatorValues = setOf("object"), discriminatorProperty = "type"
            )
            val resolver = Resolver(newPatterns = mapOf("(Object)" to objectPattern, "(AnyPattern)" to pattern), mockMode = false)
            val values = listOf(StringValue("(Object)"), StringValue("(AnyPattern)"))

            assertThat(values).allSatisfy {
                val fixedValue = pattern.fixValue(it, resolver)
                println(fixedValue.toStringLiteral())
                assertThat(fixedValue).isNotEqualTo(it).isInstanceOf(JSONObjectValue::class.java)
            }
        }

        @Test
        fun `should work when pattern is scalar based of nullable type`() {
            val pattern = AnyPattern(listOf(NullPattern, NumberPattern()), extensions = emptyMap())
            val dictionary = "(number): 999".let(Dictionary::fromYaml)
            val resolver = Resolver(dictionary = dictionary)
            val invalidValue = StringValue("999")
            val fixedValue = pattern.fixValue(invalidValue, resolver)

            assertThat(fixedValue).isInstanceOf(NumberValue::class.java); fixedValue as NumberValue
            assertThat(fixedValue.nativeValue).isEqualTo(999)
        }

        @Test
        fun `scalar value should be picked from dictionary when pattern has typeAlias and matching key in dictionary`() {
            val pattern = AnyPattern(listOf(NullPattern, NumberPattern()), typeAlias = "(NumberOrEmpty)", extensions = emptyMap())
            val dictionary = "NumberOrEmpty: 999".let(Dictionary::fromYaml)
            val resolver = Resolver(dictionary = dictionary)
            val invalidValue = StringValue("999")
            val fixedValue = pattern.fixValue(invalidValue, resolver)

            assertThat(fixedValue).isInstanceOf(NumberValue::class.java); fixedValue as NumberValue
            assertThat(fixedValue.nativeValue).isEqualTo(999)
        }

        @Test
        fun `nullable pattern dictionary lookup should not throw an exception`() {
            val pattern = AnyPattern(listOf(NullPattern, NumberPattern()), extensions = emptyMap())
            val jsonObjPattern = JSONObjectPattern(mapOf("id" to pattern), typeAlias = "(Test)")

            val dictionary = "Test: { id: 999 }".let(Dictionary::fromYaml)
            val resolver = Resolver(dictionary = dictionary)

            val invalidValue = JSONObjectValue(mapOf("id" to StringValue("INVALID")))
            val fixedValue = assertDoesNotThrow { jsonObjPattern.fixValue(invalidValue, resolver) }

            assertThat(fixedValue).isInstanceOf(JSONObjectValue::class.java); fixedValue as JSONObjectValue
            assertThat(fixedValue.jsonObject).isEqualTo(mapOf("id" to NumberValue(999)))
        }

        @Test
        fun `should be able to fix invalid values with a partial resolver`() {
            val pattern = AnyPattern(
                listOf(
                    JSONObjectPattern(mapOf("type" to "sub1".toDiscriminator(), "prop" to StringPattern(), "extra" to NumberPattern()), typeAlias = "(Sub1)"),
                    JSONObjectPattern(mapOf("type" to "sub2".toDiscriminator(), "prop" to NumberPattern()), typeAlias = "(Sub2)")
                ), typeAlias = "(Base)",
                discriminator = Discriminator(
                    property = "type",
                    values = setOf("sub1", "sub2"),
                    mapping = mapOf("sub1" to "#/components/schemas/Sub1", "sub2" to "#/components/schemas/Sub2")
                )
            )
            val dictionary = "(number): 999".let(Dictionary::fromYaml)
            val resolver = Resolver(dictionary = dictionary).partializeKeyCheck()
            val partialValue = JSONObjectValue(mapOf("extra" to StringValue("(string)")))
            val fixedValue = pattern.fixValue(partialValue, resolver)

            assertThat(fixedValue).isEqualTo(JSONObjectValue(mapOf("extra" to NumberValue(999))))
        }
    }

    @Nested
    inner class FillInTheBlanksTests {
        @Test
        fun `should be able to fill in the blanks using correct pattern when discriminator is present`() {
            val pattern = AnyPattern(
                listOf(
                    JSONObjectPattern(mapOf("type" to "sub1".toDiscriminator(), "prop" to StringPattern(), "extra" to StringPattern()), typeAlias = "(Sub1)"),
                    JSONObjectPattern(mapOf("type" to "sub2".toDiscriminator(), "prop" to NumberPattern()), typeAlias = "(Sub2)")
                ), typeAlias = "(Base)",
                discriminator = Discriminator(
                    property = "type",
                    values = setOf("sub1", "sub2"),
                    mapping = mapOf("sub1" to "#/components/schemas/Sub1", "sub2" to "#/components/schemas/Sub2")
                )
            )
            val dictionary = "Sub2: { prop: 999 }".let(Dictionary::fromYaml)
            val resolver = Resolver(dictionary = dictionary)
            val partialValue = JSONObjectValue(mapOf("type" to StringValue("sub2")))
            val filledInValue = pattern.fillInTheBlanks(partialValue, resolver).value

            assertThat(filledInValue).isEqualTo(JSONObjectValue(mapOf("type" to StringValue("sub2"), "prop" to NumberValue(999))))
        }

        @Test
        fun `should be able to fill in the blanks when there is only pattern token`() {
            val patternSub1 = JSONObjectPattern(mapOf("type" to "sub1".toDiscriminator(), "prop" to StringPattern(), "extra" to StringPattern()), typeAlias = "(Sub1)")
            val patternSub2 = JSONObjectPattern(mapOf("type" to "sub2".toDiscriminator(), "prop" to NumberPattern()), typeAlias = "(Sub2)")
            val pattern = AnyPattern(
                listOf(patternSub1, patternSub2), typeAlias = "(Base)",
                discriminator = Discriminator(
                    property = "type",
                    values = setOf("sub1", "sub2"),
                    mapping = mapOf("sub1" to "#/components/schemas/Sub1", "sub2" to "#/components/schemas/Sub2")
                )
            )

            val dictionary = "Sub2: { prop: 999 }".let(Dictionary::fromYaml)
            val resolver = Resolver(dictionary = dictionary, newPatterns = mapOf("(Sub1)" to patternSub1, "(Sub2)" to patternSub2))
            val partialValue = StringValue("(Sub2)")
            val filledInValue = pattern.fillInTheBlanks(partialValue, resolver).value

            assertThat(filledInValue).isEqualTo(JSONObjectValue(mapOf("type" to StringValue("sub2"), "prop" to NumberValue(999))))
        }

        @Test
        fun `should be able to fill in when discriminator is missing from the partial value`() {
            val pattern = AnyPattern(
                listOf(
                    JSONObjectPattern(mapOf("type" to "sub1".toDiscriminator(), "prop" to StringPattern(), "extra" to StringPattern()), typeAlias = "(Sub1)"),
                    JSONObjectPattern(mapOf("type" to "sub2".toDiscriminator(), "prop" to NumberPattern()), typeAlias = "(Sub2)")
                ), typeAlias = "(Base)",
                discriminator = Discriminator(
                    property = "type",
                    values = setOf("sub1", "sub2"),
                    mapping = mapOf("sub1" to "#/components/schemas/Sub1", "sub2" to "#/components/schemas/Sub2")
                )
            )

            val dictionary = "Sub2: { prop: 999 }".let(Dictionary::fromYaml)
            val resolver = Resolver(dictionary = dictionary)
            val partialValue = JSONObjectValue(mapOf("prop" to StringValue("(number)")))
            val filledInValue = pattern.fillInTheBlanks(partialValue, resolver).value

            assertThat(filledInValue).isEqualTo(JSONObjectValue(mapOf("type" to StringValue("sub2"), "prop" to NumberValue(999))))
        }

        @Test
        fun `should be able to fill in when pattern token refers to self`() {
            val pattern = AnyPattern(
                listOf(
                    JSONObjectPattern(mapOf("type" to "sub1".toDiscriminator(), "prop" to StringPattern(), "extra" to StringPattern()), typeAlias = "(Sub1)"),
                    JSONObjectPattern(mapOf("type" to "sub2".toDiscriminator(), "prop" to NumberPattern()), typeAlias = "(Sub2)")
                ), typeAlias = "(Base)",
                discriminator = Discriminator(
                    property = "type",
                    values = setOf("sub1", "sub2"),
                    mapping = mapOf("sub1" to "#/components/schemas/Sub1", "sub2" to "#/components/schemas/Sub2")
                )
            )

            val dictionary = "Sub1: { prop: TODO, extra: TODO }".let(Dictionary::fromYaml)
            val resolver = Resolver(newPatterns = mapOf("(Base)" to pattern), dictionary = dictionary)
            val partialValue = StringValue("(Base)")
            val filledInValue = pattern.fillInTheBlanks(partialValue, resolver).value

            assertThat(filledInValue).isEqualTo(JSONObjectValue(mapOf(
                "type" to StringValue("sub1"), "prop" to StringValue("TODO"), "extra" to StringValue("TODO")
            )))
        }

        @Test
        fun `should work for negative test for invalid values or pattern tokens`() {
            val pattern = AnyPattern(
                listOf(
                    JSONObjectPattern(mapOf("type" to "sub1".toDiscriminator(), "prop" to StringPattern(), "extra" to StringPattern()), typeAlias = "(Sub1)"),
                    JSONObjectPattern(mapOf("type" to "sub2".toDiscriminator(), "prop" to NumberPattern()), typeAlias = "(Sub2)")
                ), typeAlias = "(Base)",
                discriminator = Discriminator(
                    property = "type",
                    values = setOf("sub1", "sub2"),
                    mapping = mapOf("sub1" to "#/components/schemas/Sub1", "sub2" to "#/components/schemas/Sub2")
                )
            )

            val dictionary = "(number): 999".let(Dictionary::fromYaml)
            val resolver = Resolver(newPatterns = mapOf("(Base)" to pattern), isNegative = true, dictionary = dictionary)
            val partialValue = JSONObjectValue(mapOf(
                "type" to StringValue("sub1"), "prop" to BooleanValue(false), "extra" to StringValue("(number)")
            ))
            val filledInValue = pattern.fillInTheBlanks(partialValue, resolver).value

            assertThat(filledInValue).isEqualTo(JSONObjectValue(mapOf(
                "type" to StringValue("sub1"), "prop" to BooleanValue(false), "extra" to NumberValue(999)
            )))
        }

        @Test
        fun `should work for negative test when partial is a pattern token`() {
            val pattern = AnyPattern(
                listOf(
                    JSONObjectPattern(mapOf("type" to "sub1".toDiscriminator(), "prop" to StringPattern(), "extra" to StringPattern()), typeAlias = "(Sub1)"),
                    JSONObjectPattern(mapOf("type" to "sub2".toDiscriminator(), "prop" to NumberPattern()), typeAlias = "(Sub2)")
                ), typeAlias = "(Base)",
                discriminator = Discriminator(
                    property = "type",
                    values = setOf("sub1", "sub2"),
                    mapping = mapOf("sub1" to "#/components/schemas/Sub1", "sub2" to "#/components/schemas/Sub2")
                )
            )
            val resolver = Resolver(newPatterns = mapOf("(Base)" to pattern), isNegative = true)
            val partialValue = StringValue("(boolean)")
            val filledInValue = pattern.fillInTheBlanks(partialValue, resolver).value

            assertThat(filledInValue).isInstanceOf(BooleanValue::class.java)
        }
    }

    @Nested
    inner class ResolveSubstitutionsTests {
        private fun substitution(variableName: String, pattern: Pattern, value: Value): Substitution =
            SubstitutionImpl.empty().upsertStoreUsing(
                StringValue("($variableName:${pattern.typeName})"),
                value,
                Resolver(),
            )

        @Test
        fun `should resolve nested substitutions in nullable arrays`() {
            val itemPattern = JSONObjectPattern(mapOf("id" to StringPattern()))
            val pattern = ListPattern(itemPattern).toNullable(null)
            val value = parsedJSONArray("""[{"id":"$(id)"}]""")
            val substitution = substitution("id", StringPattern(), StringValue("ECHO-ME"))

            val resolvedValue = pattern.resolveSubstitutions(substitution, value, Resolver()).value

            assertThat(resolvedValue).isEqualTo(parsedJSONArray("""[{"id":"ECHO-ME"}]"""))
        }

        @Test
        fun `should resolve nested substitutions in nullable objects`() {
            val pattern = JSONObjectPattern(mapOf("id" to StringPattern())).toNullable(null)
            val value = parsedJSONObject("""{"id":"$(id)"}""")
            val substitution = substitution("id", StringPattern(), StringValue("ECHO-ME"))

            val resolvedValue = pattern.resolveSubstitutions(substitution, value, Resolver()).value

            assertThat(resolvedValue).isEqualTo(parsedJSONObject("""{"id":"ECHO-ME"}"""))
        }

        @Test
        fun `should select nullable scalar branch using typed captured value`() {
            val numberPattern = NumberPattern()
            val pattern = numberPattern.toNullable(null)
            val substitution = substitution("id", numberPattern, NumberValue(10))

            val resolvedValue = pattern.resolveSubstitutions(substitution, StringValue("$(id)"), Resolver()).value

            assertThat(resolvedValue).isEqualTo(NumberValue(10))
        }

        @Test
        fun `should resolve substitution in nullable string`() {
            val stringPattern = StringPattern()
            val pattern = stringPattern.toNullable(null)
            val substitution = substitution("id", stringPattern, StringValue("ECHO-ME"))

            val resolvedValue = pattern.resolveSubstitutions(substitution, StringValue("$(id)"), Resolver()).value

            assertThat(resolvedValue).isEqualTo(StringValue("ECHO-ME"))
        }

        @Test
        fun `should select scalar oneOf alternative using typed captured value regardless of order`() {
            val numberPattern = NumberPattern()
            val substitution = substitution("id", numberPattern, NumberValue(10))
            val patterns = listOf(
                AnyPattern(listOf(StringPattern(), numberPattern), extensions = emptyMap()),
                AnyPattern(listOf(numberPattern, StringPattern()), extensions = emptyMap()),
            )

            assertThat(patterns.map { it.resolveSubstitutions(substitution, StringValue("$(id)"), Resolver()).value })
                .containsExactly(NumberValue(10), NumberValue(10))
        }

        @Test
        fun `should select scalar anyOf alternative using typed captured value regardless of order`() {
            val numberPattern = NumberPattern()
            val substitution = substitution("id", numberPattern, NumberValue(10))
            val patterns = listOf(
                AnyOfPattern(listOf(StringPattern(), numberPattern), extensions = emptyMap()),
                AnyOfPattern(listOf(numberPattern, StringPattern()), extensions = emptyMap()),
            )

            assertThat(patterns.map { it.resolveSubstitutions(substitution, StringValue("$(id)"), Resolver()).value })
                .containsExactly(NumberValue(10), NumberValue(10))
        }

        @Test
        fun `should select string alternative for interpolated substitutions regardless of order`() {
            val stringPattern = StringPattern()
            val substitution = substitution("id", stringPattern, StringValue("ECHO-ME"))
            val patterns = listOf(
                AnyPattern(listOf(NumberPattern(), stringPattern), extensions = emptyMap()),
                AnyPattern(listOf(stringPattern, NumberPattern()), extensions = emptyMap()),
            )

            assertThat(patterns.map { it.resolveSubstitutions(substitution, StringValue("id-$(id)"), Resolver()).value })
                .containsExactly(StringValue("id-ECHO-ME"), StringValue("id-ECHO-ME"))
        }

        @Test
        fun `should select same-type constrained alternative using captured value`() {
            val pattern = AnyPattern(
                listOf(ExactValuePattern(StringValue("first")), ExactValuePattern(StringValue("second"))),
                extensions = emptyMap(),
            )
            val substitution = substitution("id", StringPattern(), StringValue("second"))

            val resolvedValue = pattern.resolveSubstitutions(substitution, StringValue("$(id)"), Resolver()).value

            assertThat(resolvedValue).isEqualTo(StringValue("second"))
        }

        @ParameterizedTest(name = "{0}")
        @MethodSource("io.specmatic.core.pattern.AnyPatternTest#jsonObjectAlternativeCases")
        fun `should select correct alternative between two json objects`(stringAlternative: JSONObjectPattern) {
            val numberAlternative = JSONObjectPattern(mapOf("number" to NumberPattern()))

            val pattern = AnyPattern(
                listOf(stringAlternative, numberAlternative),
                extensions = emptyMap(),
            )
            val substitution = SubstitutionImpl.empty()

            val resolvedValue = pattern.resolveSubstitutions(substitution, JSONObjectValue(mapOf("number" to StringValue("$(id)"))), Resolver()).value

            assertThat(numberAlternative.matches(resolvedValue, Resolver())).isInstanceOf(Result.Success::class.java)
        }

        @Test
        fun `should use selected branch lenient fallback when lookup is missing`() {
            val pattern = AnyPattern(
                listOf(NumberPattern(example = "10"), StringPattern(example = "fallback")),
                extensions = emptyMap(),
            )

            val resolvedValue = pattern.resolveSubstitutions(
                SubstitutionImpl.empty(),
                StringValue("$(missing)"),
                Resolver(),
            ).value

            assertThat(resolvedValue).isInstanceOf(NumberValue::class.java)
        }

        @Test
        fun `should use dictionary backed generation with discriminator`() {
            val pattern = AnyPattern(
                pattern = listOf(
                    JSONObjectPattern(mapOf("type" to "sub1".toDiscriminator(), "text" to StringPattern()), typeAlias = "(Sub1)"),
                    JSONObjectPattern(mapOf("type" to "sub2".toDiscriminator(), "amount" to NumberPattern()), typeAlias = "(Sub2)")
                ),
                typeAlias = "(Base)",
                discriminator = Discriminator(
                    property = "type",
                    values = setOf("sub1", "sub2"),
                    mapping = mapOf("sub1" to "#/components/schemas/Sub1", "sub2" to "#/components/schemas/Sub2")
                )
            )

            val resolver = Resolver(dictionary = Dictionary.fromYaml("Sub2: { amount: 999 }"))
            val valueToBeResolved = JSONObjectValue(mapOf("type" to StringValue("sub2"), "amount" to StringValue("$(missing-amount)")))

            val resolvedValue = pattern.resolveSubstitutions(SubstitutionImpl.empty(), valueToBeResolved, resolver).value
            assertThat(resolvedValue).isEqualTo(
                JSONObjectValue(
                    mapOf(
                        "type" to StringValue("sub2"),
                        "amount" to NumberValue(999)
                    )
                )
            )
        }

        @Test
        fun `should use dictionary backed generation without discriminator`() {
            val numberObjectPattern = JSONObjectPattern(mapOf("prop" to NumberPattern()))
            val textObjectPattern = JSONObjectPattern(mapOf("prop" to StringPattern()))
            val pattern = AnyPattern(
                extensions = emptyMap(),
                pattern = listOf(numberObjectPattern, textObjectPattern),
            )

            val resolver = Resolver(dictionary = Dictionary.fromYaml("'*': { prop: 999 }"))
            val valueToBeResolved = JSONObjectValue(mapOf("prop" to StringValue("$(missing-prop)")))
            val resolvedValue = pattern.resolveSubstitutions(SubstitutionImpl.empty(), valueToBeResolved, resolver).value
            assertThat(resolvedValue).isEqualTo(JSONObjectValue(mapOf("prop" to NumberValue(999))))
        }
    }

    @Nested
    inner class CalculatePathTests {
        @Test
        fun `calculatePath should return empty set when pattern list is empty`() {
            val pattern = AnyPattern(emptyList(), extensions = emptyMap())
            val value = StringValue("test")
            val resolver = Resolver()

            val paths = pattern.calculatePath(value, resolver)

            assertThat(paths).isEmpty()
        }

        @Test
        fun `calculatePath should return empty set when no patterns match`() {
            val pattern = AnyPattern(listOf(NumberPattern()), extensions = emptyMap())
            val value = StringValue("test")
            val resolver = Resolver()

            val paths = pattern.calculatePath(value, resolver)

            assertThat(paths).isEmpty()
        }

        @Test
        fun `calculatePath should return scalar type name for matching scalar pattern`() {
            val pattern = AnyPattern(listOf(StringPattern(), NumberPattern()), extensions = emptyMap())
            val value = StringValue("test")
            val resolver = Resolver()

            val paths = pattern.calculatePath(value, resolver)

            assertThat(paths).containsExactly("string")
        }

        @Test
        fun `calculatePath should return number type name for matching number pattern`() {
            val pattern = AnyPattern(listOf(StringPattern(), NumberPattern()), extensions = emptyMap())
            val value = NumberValue(42)
            val resolver = Resolver()

            val paths = pattern.calculatePath(value, resolver)

            assertThat(paths).containsExactly("number")
        }

        @Test
        fun `calculatePath should return boolean type name for matching boolean pattern`() {
            val pattern = AnyPattern(listOf(StringPattern(), BooleanPattern()), extensions = emptyMap())
            val value = BooleanValue(true)
            val resolver = Resolver()

            val paths = pattern.calculatePath(value, resolver)

            assertThat(paths).containsExactly("boolean")
        }

        @Test
        fun `calculatePath should extract typeAlias from DeferredPattern`() {
            val pattern = AnyPattern(listOf(DeferredPattern("(TestType)")), extensions = emptyMap())
            val deferredResolver = Resolver(newPatterns = mapOf("(TestType)" to StringPattern()))
            val value = StringValue("test")

            val paths = pattern.calculatePath(value, deferredResolver)

            assertThat(paths).containsExactly("{TestType}")
        }

        @Test
        fun `calculatePath should use typeAlias from pattern when available`() {
            val patternWithAlias = StringPattern(typeAlias = "(CustomString)")
            val pattern = AnyPattern(listOf(patternWithAlias), extensions = emptyMap())
            val value = StringValue("test")
            val resolver = Resolver()

            val paths = pattern.calculatePath(value, resolver)

            assertThat(paths).containsExactly("{CustomString}")
        }

        @Test
        fun `calculatePath should recurse into JSONObjectPattern with nested AnyPatterns`() {
            val nestedPattern = JSONObjectPattern(
                pattern = mapOf("nested" to AnyPattern(listOf(StringPattern()), extensions = emptyMap())),
                typeAlias = "(NestedObject)"
            )
            val pattern = AnyPattern(listOf(nestedPattern), extensions = emptyMap())
            val value = JSONObjectValue(mapOf("nested" to StringValue("test")))
            val resolver = Resolver()

            val paths = pattern.calculatePath(value, resolver)

            assertThat(paths).containsExactly("{NestedObject}.nested{string}")
        }

        @Test
        fun `calculatePath should return typeAlias for JSONObjectPattern without nested AnyPatterns`() {
            val nestedPattern = JSONObjectPattern(
                pattern = mapOf("field" to StringPattern()),
                typeAlias = "(SimpleObject)"
            )
            val pattern = AnyPattern(listOf(nestedPattern), extensions = emptyMap())
            val value = JSONObjectValue(mapOf("field" to StringValue("test")))
            val resolver = Resolver()

            val paths = pattern.calculatePath(value, resolver)

            assertThat(paths).containsExactly("{SimpleObject}")
        }

        @Test
        fun `calculatePath should return index notation for patterns without typeAlias`() {
            val patternWithoutAlias = JSONObjectPattern(pattern = mapOf("field" to StringPattern()))
            val pattern = AnyPattern(listOf(StringPattern(), patternWithoutAlias), extensions = emptyMap())
            val value = JSONObjectValue(mapOf("field" to StringValue("test")))
            val resolver = Resolver()

            val paths = pattern.calculatePath(value, resolver)

            assertThat(paths).containsExactly("{[1]}")
        }

        @Test
        fun `calculatePath should handle pattern with discriminator`() {
            val discriminator = Discriminator(
                property = "type",
                values = setOf("string_type"),
                mapping = mapOf("string_type" to "#/components/schemas/StringType")
            )
            val pattern = AnyPattern(
                listOf(
                    JSONObjectPattern(
                        mapOf("type" to ExactValuePattern(StringValue("string_type")), "value" to StringPattern()),
                        typeAlias = "(StringType)"
                    )
                ),
                discriminator = discriminator
            )
            val value = JSONObjectValue(mapOf(
                "type" to StringValue("string_type"),
                "value" to StringValue("test")
            ))
            val resolver = Resolver()

            val paths = pattern.calculatePath(value, resolver)

            assertThat(paths).containsExactly("{StringType}")
        }
    }

    @Nested
    inner class PatternFromTest {
        @Test
        fun `patternFrom should resolve pattern tokens using the matching AnyPattern option`() {
            val pattern = AnyPattern(listOf(StringPattern(), NumberPattern()), extensions = emptyMap())

            val result = pattern.patternFrom(StringValue("(number)"), Resolver())

            assertThat(result).isEqualTo(DeferredPattern("(number)"))
        }

        @Test
        fun `patternFrom should return the discriminator based pattern when exactMatchElseType parser is overridden`() {
            val pattern = AnyPattern(
                listOf(
                    JSONObjectPattern(
                        mapOf("type" to ExactValuePattern(StringValue("sub1")), "prop" to StringPattern()),
                        typeAlias = "(Sub1)"
                    ),
                    JSONObjectPattern(mapOf("type" to ExactValuePattern(StringValue("sub2")), "prop" to NumberPattern()), typeAlias = "(Sub2)")
                ), typeAlias = "(Base)",
                discriminator = Discriminator(
                    property = "type",
                    values = setOf("sub1", "sub2"),
                    mapping = mapOf("sub1" to "#/components/schemas/Sub1", "sub2" to "#/components/schemas/Sub2")
                )
            )

            val result = pattern.patternFrom(
                JSONObjectValue(
                    mapOf(
                        "type" to StringValue("sub1"),
                        "prop" to StringValue("prop")
                    )
                ),
                Resolver()
            ) { it.exactMatchElseType() }

            assertThat(result).isInstanceOf(JSONObjectPattern::class.java)

            assertThat(result).isEqualTo(
                JSONObjectPattern(
                    mapOf(
                        "type" to ExactValuePattern(StringValue("sub1")),
                        "prop" to ExactValuePattern(StringValue("prop"))
                    ), typeAlias = "(Sub1)"
                )
            )
        }

        @Test
        fun `patternFrom should return the correct discriminator pattern on wrong or invalid discriminator value when exactMatchElseType parser is overridden`() {
            val pattern = AnyPattern(
                listOf(
                    JSONObjectPattern(mapOf("type" to ExactValuePattern(StringValue("sub1")), "prop" to StringPattern(), "extra" to StringPattern()), typeAlias = "(Sub1)"),
                    JSONObjectPattern(mapOf("type" to ExactValuePattern(StringValue("sub2")), "prop" to NumberPattern()), typeAlias = "(Sub2)")
                ), typeAlias = "(Base)",
                discriminator = Discriminator(
                    property = "type",
                    values = setOf("sub1", "sub2"),
                    mapping = mapOf("sub1" to "#/components/schemas/Sub1", "sub2" to "#/components/schemas/Sub2")
                )
            )

            val invalidValue = JSONObjectValue(mapOf("type" to StringValue("notExists"), "prop" to NumberValue(999)))
            val result = pattern.patternFrom(invalidValue, Resolver()) { it.exactMatchElseType() }

            assertThat(result).isInstanceOf(JSONObjectPattern::class.java)

            assertThat(result).isEqualTo(
                JSONObjectPattern(
                    mapOf(
                        "type" to ExactValuePattern(StringValue("notExists")),
                        "prop" to ExactValuePattern(NumberValue(999))
                    ), typeAlias = "(Sub1)"
                )
            )
        }

        @Test
        fun `patternFrom should return the pattern with least failures when discriminator key is missing from value and exactMatchElseType parser is overridden`() {
            val pattern = AnyPattern(
                listOf(
                    JSONObjectPattern(mapOf("type" to ExactValuePattern(StringValue("sub1")), "prop" to StringPattern(), "extra" to StringPattern()), typeAlias = "(Sub1)"),
                    JSONObjectPattern(mapOf("type" to ExactValuePattern(StringValue("sub2")), "prop" to NumberPattern()), typeAlias = "(Sub2)")
                ), typeAlias = "(Base)",
                discriminator = Discriminator(
                    property = "type",
                    values = setOf("sub1", "sub2"),
                    mapping = mapOf("sub1" to "#/components/schemas/Sub1", "sub2" to "#/components/schemas/Sub2")
                )
            )

            val valueWithoutDiscriminator = JSONObjectValue(mapOf("prop" to NumberValue(999)))
            val result = pattern.patternFrom(valueWithoutDiscriminator, Resolver()) { it.exactMatchElseType() }

            assertThat(result).isInstanceOf(JSONObjectPattern::class.java)
            assertThat(result).isEqualTo(
                JSONObjectPattern(
                    mapOf(
                        "prop" to ExactValuePattern(NumberValue(999))
                    )
                )
            )
        }

        @Test
        fun `patternFrom should return the pattern with least failures when no discriminator is present in the pattern and exactMatchElseType parser is overridden`() {
            val pattern = AnyPattern(
                listOf(
                    JSONObjectPattern(mapOf("type" to ExactValuePattern(StringValue("sub1")), "prop" to StringPattern(), "extra" to StringPattern()), typeAlias = "(Sub1)"),
                    JSONObjectPattern(mapOf("type" to ExactValuePattern(StringValue("sub2")), "prop" to NumberPattern()), typeAlias = "(Sub2)")
                ), typeAlias = "(Base)",
                discriminator = null
            )

            val value = JSONObjectValue(mapOf("prop" to NumberValue(999)))
            val result = pattern.patternFrom(value, Resolver()) { it.exactMatchElseType() }

            assertThat(result).isInstanceOf(JSONObjectPattern::class.java)
            assertThat(result).isEqualTo(
                JSONObjectPattern(
                    mapOf(
                        "prop" to ExactValuePattern(NumberValue(999))
                    )
                )
            )
        }

        @Test
        fun `patternFrom should retain pattern token if it matches when resolver is in mock mode and exactMatchElseType parser is overridden`() {
            val objectPattern = JSONObjectPattern(mapOf("type" to "object".toDiscriminator(), "number" to NumberPattern(), "string" to StringPattern()), typeAlias = "(Object)")
            val pattern = AnyPattern(
                pattern = listOf(objectPattern), typeAlias = "(AnyPattern)",
                discriminatorValues = setOf("object"), discriminatorProperty = "type"
            )
            val resolver = Resolver(newPatterns = mapOf("(Object)" to objectPattern, "(AnyPattern)" to pattern), mockMode = true)
            val validValues = listOf(StringValue("(Object)"), StringValue("(AnyPattern)"))

            assertThat(validValues).allSatisfy {
                val result = pattern.patternFrom(it, resolver) { value -> value.exactMatchElseType() }
                assertThat(result).isEqualTo(DeferredPattern(it.string))
            }
        }

        @Test
        fun `patternFrom should generate pattern when pattern token does not match when resolver is in mock mode and exactMatchElseType parser is overridden`() {
            val objectPattern = JSONObjectPattern(mapOf("type" to "object".toDiscriminator(), "number" to NumberPattern(), "string" to StringPattern()), typeAlias = "(Object)")
            val pattern = AnyPattern(
                pattern = listOf(objectPattern), typeAlias = "(AnyPattern)",
                discriminatorValues = setOf("object"), discriminatorProperty = "type"
            )
            val resolver = Resolver(newPatterns = mapOf("(Object)" to objectPattern, "(AnyPattern)" to pattern), mockMode = true)
            val invalidValues = listOf(StringValue("(string)"), StringValue("(number)"))

            assertThat(invalidValues).allSatisfy {
                val result = pattern.patternFrom(it, resolver) { value -> value.exactMatchElseType() }
                assertThat(result).isEqualTo(DeferredPattern(it.string))
            }
        }

        @Test
        fun `patternFrom should generate pattern even if pattern token matches but resolver is not in mock mode and exactMatchElseType parser is overridden`() {
            val objectPattern = JSONObjectPattern(mapOf("type" to "object".toDiscriminator(), "number" to NumberPattern(), "string" to StringPattern()), typeAlias = "(Object)")
            val pattern = AnyPattern(
                pattern = listOf(objectPattern), typeAlias = "(AnyPattern)",
                discriminatorValues = setOf("object"), discriminatorProperty = "type"
            )
            val resolver = Resolver(newPatterns = mapOf("(Object)" to objectPattern, "(AnyPattern)" to pattern), mockMode = false)
            val values = listOf(StringValue("(Object)"), StringValue("(AnyPattern)"))

            assertThat(values).allSatisfy {
                val result = pattern.patternFrom(it, resolver) { value -> value.exactMatchElseType() }
                assertThat(result).isEqualTo(DeferredPattern(it.string))
            }
        }

        @Test
        fun `patternFrom should work when pattern is scalar based of nullable type and exactMatchElseType parser is overridden`() {
            val pattern = AnyPattern(listOf(NullPattern, NumberPattern()), extensions = emptyMap())
            val resolver = Resolver()
            val value = NumberValue(999)
            val result = pattern.patternFrom(value, resolver) { it.exactMatchElseType() }

            assertThat(result).isEqualTo(ExactValuePattern(NumberValue(999)))
        }

        @Test
        fun `patternFrom scalar pattern should be created when pattern has typeAlias and exactMatchElseType parser is overridden`() {
            val pattern = AnyPattern(listOf(NullPattern, NumberPattern()), typeAlias = "(NumberOrEmpty)", extensions = emptyMap())
            val resolver = Resolver()
            val value = NumberValue(999)
            val result = pattern.patternFrom(value, resolver) { it.exactMatchElseType() }

            assertThat(result).isEqualTo(ExactValuePattern(NumberValue(999)))
        }

        @Test
        fun `patternFrom should not throw an exception for a nullable pattern when exactMatchElseType parser is overridden`() {
            val pattern = AnyPattern(listOf(NullPattern, NumberPattern()), extensions = emptyMap())
            val resolver = Resolver()

            val value = NumberValue(999)
            val result = assertDoesNotThrow { pattern.patternFrom(value, resolver) { it.exactMatchElseType() } }

            assertThat(result).isEqualTo(ExactValuePattern(NumberValue(999)))
        }

        @Test
        fun `patternFrom should be able to create pattern from values with a partial resolver when exactMatchElseType parser is overridden`() {
            val pattern = AnyPattern(
                listOf(
                    JSONObjectPattern(mapOf("type" to "sub1".toDiscriminator(), "prop" to StringPattern(), "extra" to NumberPattern()), typeAlias = "(Sub1)"),
                    JSONObjectPattern(mapOf("type" to "sub2".toDiscriminator(), "prop" to NumberPattern()), typeAlias = "(Sub2)")
                ), typeAlias = "(Base)",
                discriminator = Discriminator(
                    property = "type",
                    values = setOf("sub1", "sub2"),
                    mapping = mapOf("sub1" to "#/components/schemas/Sub1", "sub2" to "#/components/schemas/Sub2")
                )
            )
            val resolver = Resolver().partializeKeyCheck()
            val partialValue = JSONObjectValue(mapOf("extra" to NumberValue(999)))
            val result = pattern.patternFrom(partialValue, resolver) { it.exactMatchElseType() }

            assertThat(result).isEqualTo(
                JSONObjectPattern(
                    mapOf(
                        "extra" to ExactValuePattern(NumberValue(999))
                    )
                )
            )
        }

        @Test
        fun `patternFrom should fallback to deepPattern when no discriminator is present in the pattern by default`() {
            val pattern = AnyPattern(
                listOf(
                    JSONObjectPattern(mapOf("type" to ExactValuePattern(StringValue("sub1")), "prop" to StringPattern(), "extra" to StringPattern()), typeAlias = "(Sub1)"),
                    JSONObjectPattern(mapOf("type" to ExactValuePattern(StringValue("sub2")), "prop" to NumberPattern()), typeAlias = "(Sub2)")
                ),
                typeAlias = "(Base)",
                discriminator = null
            )

            val value = JSONObjectValue(mapOf("prop" to NumberValue(999)))
            val result = pattern.patternFrom(value, Resolver())

            assertThat(result).isEqualTo(
                JSONObjectPattern(
                    mapOf("prop" to NumberPattern()),
                    typeAlias = "(Sub2)"
                )
            )
        }

        @Test
        fun `patternFrom should fallback to deepPattern for scalar nullable AnyPattern by default`() {
            val pattern = AnyPattern(listOf(NullPattern, NumberPattern()), extensions = emptyMap())
            val resolver = Resolver()
            val value = NumberValue(999)

            val result = pattern.patternFrom(value, resolver)

            assertThat(result).isEqualTo(NumberPattern())
        }
    }

    private fun String.toDiscriminator(): ExactValuePattern {
        return ExactValuePattern(StringValue(this))
    }

    @Test
    fun `positive derivation retains each valid alias`() {
        val scenario = OpenApiSpecification.fromYAML(
            yamlContent = Utils.readTextResource("openapi/discriminator_aliases_oneOf.yaml"), openApiFilePath = "",
            overlayContent = Utils.readTextResource("openapi/discriminator_aliases_constraints_overlay.yaml"),
        ).toFeature().scenarios.single()

        val resolver = scenario.resolver
        val body = resolvedHop(scenario.httpRequestPattern.body, resolver)
        val variants = body.newBasedOn(Row(), resolver).toList()

        val generated = variants.filterIsInstance<HasValue<Pattern>>().map { (pattern, _) ->
            pattern.generate(resolver).let { (it as JSONObjectValue).getString("type") }
        }

        assertThat(variants.filterIsInstance<HasFailure<Pattern>>()).isEmpty()
        assertThat(generated).containsExactlyInAnyOrder("CAT", "TIGER", "Dog")
        assertThat(body.matches(parsedJSONObject("""{"lives":9}"""), resolver.partializeKeyCheck()).isSuccess()).isTrue()
    }

    @ParameterizedTest
    @ValueSource(strings = ["oneOf", "allOf"])
    fun `repair fills target fields without changing the selected alias`(composition: String) {
        val scenario = OpenApiSpecification.fromFile("src/test/resources/openapi/discriminator_aliases_$composition.yaml").toFeature().scenarios.single()
        val body = resolvedHop(scenario.httpRequestPattern.body, scenario.resolver)
        val repaired = body.fixValue(parsedJSONObject("""{"type":"TIGER"}"""), scenario.resolver)
        assertThat(repaired.let { (it as JSONObjectValue).getString("type") }).isEqualTo("TIGER")
        assertThat((repaired as JSONObjectValue).jsonObject["lives"]).isInstanceOf(NumberValue::class.java)
    }

    @ParameterizedTest
    @ValueSource(strings = ["oneOf", "allOf"])
    fun `positive variants retain aliases and negative variants mutate the target payload`(composition: String) {
        val scenario = OpenApiSpecification.fromFile("src/test/resources/openapi/discriminator_aliases_$composition.yaml").toFeature().scenarios.single()

        val body = resolvedHop(scenario.httpRequestPattern.body, scenario.resolver)
        val positive = body.newBasedOn(Row(), scenario.resolver).filterIsInstance<HasValue<Pattern>>().map { (pattern) ->
            pattern.generate(scenario.resolver).let {
                (it as JSONObjectValue).getString("type")
            }
        }.toList()

        assertThat(positive).contains("CAT", "TIGER")
        val negative = body.negativeBasedOn(Row(), scenario.resolver).filterIsInstance<HasValue<Pattern>>().toList()
        val variantsWithInvalidLives = negative.map { it.value.generate(scenario.resolver) }
            .filterIsInstance<JSONObjectValue>()
            .filter { it.jsonObject["lives"] !is NumberValue && "lives" in it.jsonObject }

        assertThat(variantsWithInvalidLives).isNotEmpty()
    }
}
