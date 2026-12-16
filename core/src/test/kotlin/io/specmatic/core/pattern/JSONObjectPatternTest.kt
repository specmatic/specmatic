package io.specmatic.core.pattern

import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import io.specmatic.GENERATION
import io.specmatic.conversions.OpenApiSpecification
import io.specmatic.core.*
import io.specmatic.core.substitution.SubstitutionImpl
import io.specmatic.core.pattern.config.NegativePatternConfiguration
import io.specmatic.core.utilities.Flags.Companion.ALL_PATTERNS_MANDATORY
import io.specmatic.core.utilities.Flags.Companion.EXTENSIBLE_QUERY_PARAMS
import io.specmatic.core.utilities.Flags.Companion.EXTENSIBLE_SCHEMA
import io.specmatic.core.utilities.Flags.Companion.IGNORE_INLINE_EXAMPLES
import io.specmatic.core.utilities.Flags.Companion.IGNORE_INLINE_EXAMPLE_WARNINGS
import io.specmatic.core.utilities.exceptionCauseMessage
import io.specmatic.core.value.*
import io.specmatic.core.StandardRuleViolation
import io.specmatic.toViolationReportString
import io.specmatic.shouldNotMatch
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.*
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import org.junit.jupiter.params.provider.MethodSource
import java.util.function.Consumer
import java.util.stream.Stream

internal class JSONObjectPatternTest {

    @Test
    fun `should retain valid numeric discriminator mapping when another mapping cannot be parsed`() {
        val pattern = JSONObjectPattern(mapOf("petType" to NumberPattern()), typeAlias = "(Pet)")
        val discriminator = Discriminator(
            property = "petType",
            values = setOf("1", "Pet"),
            mapping = mapOf("1" to "#/components/schemas/Pet", "Pet" to "#/components/schemas/Pet")
        )

        val alternatives = discriminator.updatePatternsWithDiscriminator(listOf(pattern), Resolver())

        assertThat(alternatives).hasSize(1)
        assertThat(alternatives.single()).isInstanceOf(HasValue::class.java)
        assertThat(alternatives.single().value.matches(parsedJSONObject("""{"petType": 1}"""), Resolver()).isSuccess()).isTrue()
    }

    @Test
    fun `should retain only mapping values matching an already fixed discriminator`() {
        val pattern = JSONObjectPattern(
            mapOf("petType" to ExactValuePattern(StringValue("CAT"), discriminator = true)),
            typeAlias = "(Cat)"
        )
        val discriminator = Discriminator(
            property = "petType",
            values = setOf("CAT", "TIGER"),
            mapping = mapOf("CAT" to "#/components/schemas/Cat", "TIGER" to "#/components/schemas/Cat")
        )

        val alternatives = discriminator.updatePatternsWithDiscriminator(listOf(pattern), Resolver())

        assertThat(alternatives).hasSize(1)
        assertThat(alternatives.single()).isInstanceOf(HasValue::class.java)
        assertThat(alternatives.single().value).isEqualTo(pattern)
    }

    @ParameterizedTest
    @CsvSource(
        "true",
        "false"
    )
    fun `should generate the negative patterns for a pattern where one of the optional keys has a reference to the parent object leading to a recursive cycle`(withDataTypeNegatives: Boolean) {
        val pattern = JSONObjectPattern(
            mapOf(
                "children?" to DeferredPattern("(Recursive)")
            )
        )

        val resolver = Resolver(
            newPatterns = mapOf(
                "(Recursive)" to pattern
            ),
            isNegative = true,
            generation = GenerativeTestsEnabled(positiveOnly = false)
        )

        val patterns = pattern.negativeBasedOn(
            Row(),
            resolver,
            NegativePatternConfiguration(withDataTypeNegatives = withDataTypeNegatives)
        ).toList()

        assertThat(patterns.size).isEqualTo(3)
        assertDoesNotThrow { patterns.first().value.generate(resolver) }
    }

    @ParameterizedTest
    @CsvSource(
        "true",
        "false"
    )
    fun `should throw exception while generating the negative patterns for a pattern where one of the mandatory keys has a reference to the parent object leading to a recursive cycle`(withDataTypeNegatives: Boolean) {
        val pattern = JSONObjectPattern(
            mapOf(
                "children" to DeferredPattern("(Recursive)")
            )
        )

        val resolver = Resolver(
            newPatterns = mapOf(
                "(Recursive)" to pattern
            ),
            isNegative = true,
            generation = GenerativeTestsEnabled(positiveOnly = false)
        )

        val exception = assertThrows<ContractException> {
            pattern.negativeBasedOn(
                Row(),
                resolver,
                NegativePatternConfiguration(withDataTypeNegatives = withDataTypeNegatives)
            ).toList()
        }

        assertThat(exception.message).contains("Invalid pattern cycle")
    }

    @Test
    fun `should filter out optional and extended keys from object and sub-objects`() {
        val pattern = parsedPattern("""{
            "topLevelMandatoryKey": "(number)",
            "topLevelOptionalKey?": "(string)",
            "subMandatoryObject": {
                "subMandatoryKey": "(string)",
                "subOptionalKey?": "(number)"
            },
            "subOptionalObject?": {
                "subMandatoryKey": "(string)",
                "subOptionalKey": "(number)"
            }
        }
        """.trimIndent())
        val matchingValue = parsedValue("""{
            "topLevelMandatoryKey": 10,
            "topLevelOptionalKey": "value",
            "topLevelExtendedKey": "value",
            "subMandatoryObject": {
                "subObjectExtendedKey": "value",
                "subMandatoryKey": "value",
                "subOptionalKey": 10
            },
            "subOptionalObject": {
                "subObjectExtendedKey": "value",
                "subMandatoryKey": "value",
                "subOptionalKey": 10
            }
        }
        """.trimIndent())

        val valueWithoutOptionals = pattern.eliminateOptionalKey(matchingValue, Resolver())
        val expectedValue = parsedValue("""{
            "topLevelMandatoryKey": 10,
            "subMandatoryObject": {
                "subMandatoryKey": "value"
            }
        }        
        """.trimIndent())

        assertThat(valueWithoutOptionals).isEqualTo(expectedValue)
    }

    @Test
    fun `Given an optional key, the generated object should contain the key without the question mark`() {
        when (val result = parsedPattern("""{"id?": "(number)"}""", null).generate(Resolver())) {
            is JSONObjectValue -> assertTrue("id" in result.jsonObject)
            else -> throw Exception("Wrong type, got ${result.javaClass}, expected JSONObjectValue")
        }
    }

    @Test
    fun `should not ignore extra keys by default`() {
        val value = parsedValue("""{"expected": 10, "unexpected": 20}""")
        val pattern = parsedPattern("""{"expected": "(number)"}""")

        value shouldNotMatch pattern
    }

    @Test
    fun `should fail to match nulls gracefully`() {
        NullValue shouldNotMatch toJSONObjectPattern(mapOf("name" to StringPattern()))
    }

    @Test
    fun `it should encompass itself`() {
        val type = parsedPattern("""{"name": "(string)"}""")
        assertThat(type.encompasses(type, Resolver(), Resolver())).isInstanceOf(Result.Success::class.java)
    }

    @Test
    fun `json type should encompass tabular`() {
        val json = parsedPattern("""{"name": "(string)"}""") as JSONObjectPattern
        val tabular = TabularPattern(json.pattern)

        assertThat(json.encompasses(tabular, Resolver(), Resolver())).isInstanceOf(Result.Success::class.java)
    }

    @Test
    fun `it should encompass itself with a nullable value`() {
        val type = parsedPattern("""{"number": "(number?)"}""")
        assertThat(type.encompasses(type, Resolver(), Resolver())).isInstanceOf(Result.Success::class.java)
    }

    @Test
    fun `having a non-null value it should NOT encompass another with a nullable value of the same type`() {
        val bigger = parsedPattern("""{"number": "(number?)"}""")
        val smallerWithNumber = parsedPattern("""{"number": "(number)"}""")
        val smallerWithNull = parsedPattern("""{"number": "(null)"}""")

        assertThat(smallerWithNumber.encompasses(bigger, Resolver(), Resolver())).isInstanceOf(Result.Failure::class.java)
        assertThat(smallerWithNull.encompasses(bigger, Resolver(), Resolver())).isInstanceOf(Result.Failure::class.java)
    }

    @Test
    fun `having a nullable value it should encompass another with a non null value of the same type`() {
        val bigger = parsedPattern("""{"number": "(number?)"}""")
        val smallerWithNumber = parsedPattern("""{"number": "(number)"}""")
        val smallerWithNull = parsedPattern("""{"number": "(null)"}""")

        assertThat(bigger.encompasses(smallerWithNumber, Resolver(), Resolver())).isInstanceOf(Result.Success::class.java)
        assertThat(bigger.encompasses(smallerWithNull, Resolver(), Resolver())).isInstanceOf(Result.Success::class.java)
    }

    @Test
    fun `it should encompass with an optional key`() {
        val type = parsedPattern("""{"number?": "(number)"}""")
        assertThat(type.encompasses(type, Resolver(), Resolver())).isInstanceOf(Result.Success::class.java)
    }

    @Test
    fun `addToFirstString should update nested string and preserve top level keys`() {
        val errorReport = "boom"
        val pattern = JSONObjectPattern(
            mapOf(
                "id" to NumberPattern(),
                "details" to JSONObjectPattern(
                    mapOf(
                        "message" to StringPattern(),
                        "code" to NumberPattern()
                    )
                ),
                "other" to StringPattern()
            )
        )

        val updated = pattern.addToFirstString(errorReport, Resolver())

        assertThat(updated.pattern.keys).containsExactly("id", "details", "other")
        val details = updated.pattern.getValue("details") as JSONObjectPattern
        assertThat(details.pattern.getValue("message"))
            .isEqualTo(ExactValuePattern(StringValue(errorReport)))
        assertThat(details.pattern.getValue("code")).isEqualTo(NumberPattern())
        assertThat(updated.pattern.getValue("other")).isEqualTo(StringPattern())
    }

    @Test
    fun `addToFirstString should update deep nested string and preserve keys`() {
        val errorReport = "boom"
        val pattern = JSONObjectPattern(
            mapOf(
                "meta" to JSONObjectPattern(
                    mapOf(
                        "details" to JSONObjectPattern(
                            mapOf(
                                "message" to StringPattern(),
                                "code" to NumberPattern()
                            )
                        ),
                        "note" to StringPattern()
                    )
                ),
                "status" to NumberPattern()
            )
        )

        val updated = pattern.addToFirstString(errorReport, Resolver())

        assertThat(updated.pattern.keys).containsExactly("meta", "status")
        val meta = updated.pattern.getValue("meta") as JSONObjectPattern
        assertThat(meta.pattern.keys).containsExactly("details", "note")
        val details = meta.pattern.getValue("details") as JSONObjectPattern
        assertThat(details.pattern.getValue("message"))
            .isEqualTo(ExactValuePattern(StringValue(errorReport)))
        assertThat(details.pattern.getValue("code")).isEqualTo(NumberPattern())
        assertThat(meta.pattern.getValue("note")).isEqualTo(StringPattern())
        assertThat(updated.pattern.getValue("status")).isEqualTo(NumberPattern())
    }

    @Test
    fun `it should encompass another with the optional key missing`() {
        val bigger = parsedPattern("""{"required": "(number)", "optional?": "(number)"}""")
        val smaller = parsedPattern("""{"required": "(number)"}""")
        assertThat(bigger.encompasses(smaller, Resolver(), Resolver())).isInstanceOf(Result.Success::class.java)
    }

    @Test
    fun `it should encompass another with an unheard of key`() {
        val bigger = parsedPattern("""{"required": "(number)"}""")
        val smaller = parsedPattern("""{"required": "(number)", "extra": "(number)"}""")
        assertThat(bigger.encompasses(smaller, Resolver(), Resolver())).isInstanceOf(Result.Success::class.java)
    }


    @Test
    fun `it should encompass itself when ellipsis is present`() {
        val bigger = toJSONObjectPattern(mapOf<String, Pattern>("data" to NumberPattern(), "..." to StringPattern()))
        assertThat(bigger.encompasses(bigger, Resolver(), Resolver())).isInstanceOf(Result.Success::class.java)
    }

    @Test
    fun `type with ellipsis is equivalent to a type with the same keys except the ellipsis`() {
        val theOne = toJSONObjectPattern(mapOf<String, Pattern>("data" to NumberPattern()))
        val theOther = toJSONObjectPattern(mapOf<String, Pattern>("data" to NumberPattern(), "..." to StringPattern()))

        assertThat(theOne.encompasses(theOther, Resolver(), Resolver())).isInstanceOf(Result.Success::class.java)
        assertThat(theOther.encompasses(theOne, Resolver(), Resolver())).isInstanceOf(Result.Success::class.java)
    }

    @Test
    fun `returns as many errors as contract-invalid values in a JSON object`() {
        val type = JSONObjectPattern(mapOf("id" to NumberPattern(), "height" to NumberPattern()))
        val json = parsedJSON("""{"id": "abc123", "height": "5 feet 7"}""")

        assertThat(type.matches(json, Resolver())).satisfies(Consumer {
            it as Result.Failure
            assertThat(it.causes).hasSize(2)

            println(it)
        })
    }

    @Test
    fun `backward compatibility errors should all be returned together`() {
        val older = JSONObjectPattern(mapOf("id" to NumberPattern()))
        val newer = JSONObjectPattern(mapOf("id" to StringPattern(), "address" to JSONObjectPattern(mapOf("flat" to NumberPattern()))))

        val resultText = newer.encompasses(older, Resolver(), Resolver()).reportString()

        assertThat(resultText).contains("id")
        assertThat(resultText).contains("address")
    }

    @Test
    fun `an error for failure n levels deep should have a path with all the levels`() {
        val type = JSONObjectPattern(mapOf("id" to NumberPattern(), "address" to JSONObjectPattern(mapOf("flat" to NumberPattern()))))
        val json = parsedJSON("""{"id": "abc123", "address": {"flat": "10"}}""")

        assertThat(type.matches(json, Resolver())).satisfies(Consumer {
            it as Result.Failure
            assertThat(it.causes).hasSize(2)

            assertThat(it.toFailureReport().toText()).isEqualToIgnoringWhitespace("""
            ${
                toViolationReportString(
                    breadCrumb = "id",
                    details = DefaultMismatchMessages.typeMismatch("number", "\"abc123\"", "string"),
                    StandardRuleViolation.TYPE_MISMATCH
                )
            }
            ${
                toViolationReportString(
                    breadCrumb = "address.flat",
                    details = DefaultMismatchMessages.typeMismatch("number", "\"10\"", "string"),
                    StandardRuleViolation.TYPE_MISMATCH
                )
            }
            """.trimIndent())
        })
    }

    @Nested
    inner class MatchReturnsAllKeyErrors {
        val type = JSONObjectPattern(mapOf("id" to NumberPattern(), "address" to StringPattern()))
        val json = parsedJSON("""{"id": "10", "person_address": "abc123"}""")
        val error: Result.Failure = type.matches(json, Resolver()) as Result.Failure
        private val reportText = error.toFailureReport().toText()

        @Test
        fun `return as many errors as the number of key errors`() {
            error

            assertThat(error.toMatchFailureDetailList()).hasSize(3)
        }

        @Test
        fun `errors should refer to the missing keys`() {
            println(reportText)

            assertThat(reportText).contains(">> id")
            assertThat(reportText).contains(">> address")
            assertThat(reportText).contains(">> person_address")
        }

        @Test
        fun `key errors appear before value errors`() {
            assertThat(reportText.indexOf(">> person_address")).isLessThan(reportText.indexOf(">> id"))
            assertThat(reportText.indexOf(">> address")).isLessThan(reportText.indexOf(">> id"))
        }
    }

    @Nested
    inner class MinAndMaxProperties {
        @Nested
        inner class MatchingValuesToPatterns {
            private val basePattern = JSONObjectPattern(
                mapOf(
                    "id" to NumberPattern(),
                    "name?" to StringPattern(),
                    "address?" to StringPattern(),
                    "department?" to StringPattern(),
                )
            )

            @ParameterizedTest
            @CsvSource(
                value = [
                    """result | min | max | obj """,
                    """fail   | 2   |     | {"id": 10}""",
                    """pass   | 2   |     | {"id": 10, "name": "Jill"}""",
                    """pass   | 2   |     | {"id": 10, "name": "Jill", "address": "Baker street"}""",
                    """pass   |     | 2   | {"id": 10, "name": "Jill"}""",
                    """fail   |     | 2   | {"id": 10, "name": "Jill", "address": "Baker street"}""",
                    """pass   | 2   | 3   | {"id": 10, "name": "Jill", "address": "Baker street"}""",
                    """fail   | 2   | 3   | {"id": 10, "name": "Jill", "address": "Baker street", "department": "HR"}""",
                    """fail   | 2   | 3   | {"id": 10}""",
                ],
                delimiter = '|',
                useHeadersInDisplayName = true,
                ignoreLeadingAndTrailingWhitespace = true
            )
            fun cases(result: String, minProperties: String?, maxProperties: String?, obj: String) {
                val json = parsedJSONObject(obj)

                val pattern = (
                        minProperties?.let { basePattern.copy(minProperties = it.toInt()) } ?: basePattern
                        ).let { withMin ->
                        maxProperties?.let { withMin.copy(maxProperties = it.toInt()) } ?: withMin
                    }

                when (result) {
                    "fail" -> assertThat(pattern.matches(json, Resolver())).isInstanceOf(Result.Failure::class.java)
                    "pass" -> assertThat(pattern.matches(json, Resolver())).isInstanceOf(Result.Success::class.java)
                    else -> throw Exception("Unknown result $result")
                }
            }

            @ParameterizedTest
            @CsvSource(
                value = [
                    """min | 2 | {"id": 10} | This is an object with at least 2 properties in the new specification, but an object with 1 property in the old specification""",
                    """max | 2 | {"id": 10, "name": "Jill", "address": "Baker street"} | This is an object with at most 2 properties in the new specification, but an object with 3 properties in the old specification"""
                ],
                delimiter = '|',
                ignoreLeadingAndTrailingWhitespace = true
            )
            fun `property count constraint failures should use resolver mismatch messages`(
                bound: String,
                limit: Int,
                json: String,
                expectedMessage: String
            ) {
                val pattern = when (bound) {
                    "min" -> basePattern.copy(minProperties = limit)
                    "max" -> basePattern.copy(maxProperties = limit)
                    else -> throw IllegalArgumentException("Unknown bound $bound")
                }

                val resolver = Resolver(mismatchMessages = NewAndOldSpecificationRequestMismatches)
                val result = pattern.matches(parsedJSONObject(json), resolver) as Result.Failure
                assertThat(result.toMatchFailureDetailList()).isEqualTo(
                    listOf(
                        MatchFailureDetails(
                            errorMessages = listOf(expectedMessage),
                            ruleViolationReport = RuleViolationReport.from(StandardRuleViolation.CONSTRAINT_VIOLATION)
                        )
                    )
                )
            }
        }

        @Nested
        inner class GeneratingValues {
            @Test
            fun `should generate a value with at least the minimum number of properties`() {
                val pattern = JSONObjectPattern(
                    mapOf(
                        "id" to NumberPattern(),
                        "name?" to StringPattern(),
                        "address?" to StringPattern(),
                        "department?" to StringPattern(),
                    ),
                    minProperties = 2
                )

                val value: JSONObjectValue = pattern.generate(Resolver())

                assertThat(value.jsonObject.keys).hasSizeGreaterThanOrEqualTo(2)
            }

            @Test
            fun `construction should fail when available properties are less than minimum`() {
                assertThatThrownBy {
                    JSONObjectPattern(
                        mapOf(
                            "id" to NumberPattern(),
                            "name?" to StringPattern()
                        ),
                        minProperties = 3
                    )
                }.isInstanceOf(IllegalArgumentException::class.java)
            }

            @Test
            fun `should generate a value with at most the maximum number of properties`() {
                val pattern = JSONObjectPattern(
                    mapOf(
                        "id" to NumberPattern(),
                        "name?" to StringPattern(),
                        "address?" to StringPattern(),
                        "department?" to StringPattern(),
                    ),
                    maxProperties = 2
                )

                val value: JSONObjectValue = pattern.generate(Resolver())

                assertThat(value.jsonObject.keys).hasSizeLessThanOrEqualTo(2)
            }

            @Test
            fun `construction should fail when the count of mandatory properties is greater than maxProperties`() {
                assertThatThrownBy {
                    JSONObjectPattern(
                        mapOf(
                            "id" to NumberPattern(),
                            "name" to StringPattern(),
                            "address" to StringPattern(),
                        ),
                        maxProperties = 2
                    )
                }.isInstanceOf(IllegalArgumentException::class.java)
            }
        }

        @Nested
        inner class NewBasedOnAndEncompasses {
            @Nested
            inner class NewBasedOn {
                @ParameterizedTest
                @CsvSource(
                    value = [
                        """bound | old | new | compatible""",
                        """min   | 3   | 2   | true""",
                        """min   | 3   | 4   | false""",
                        """max   | 3   | 2   | false""",
                        """max   | 3   | 4   | true"""
                    ],
                    delimiter = '|',
                    useHeadersInDisplayName = true,
                    ignoreLeadingAndTrailingWhitespace = true
                )
                fun `generated old requests should match the new pattern as in backward compatibility checks`(
                    bound: String,
                    oldValue: Int,
                    newValue: Int,
                    requestCompatible: Boolean
                ) {
                    val properties = mapOf(
                        "id" to NumberPattern(),
                        "name?" to StringPattern(),
                        "address?" to StringPattern(),
                        "active?" to BooleanPattern()
                    )

                    val additionalProperties = AdditionalProperties.PatternConstrained(StringPattern())
                    val older = JSONObjectPattern(
                        pattern = properties,
                        minProperties = oldValue.takeIf { bound == "min" },
                        maxProperties = oldValue.takeIf { bound == "max" },
                        additionalProperties = additionalProperties
                    )

                    val newer = JSONObjectPattern(
                        pattern = properties,
                        minProperties = newValue.takeIf { bound == "min" },
                        maxProperties = newValue.takeIf { bound == "max" },
                        additionalProperties = additionalProperties
                    )

                    val resolver = Resolver()
                    val generatedRequests = older.newBasedOn(resolver).map { it.generate(resolver) }.toList()
                    val generatedPropertyCounts = generatedRequests.map { it.jsonObject.size }.sorted()
                    val expectedPropertyCounts = when (bound) {
                        "min" -> listOf(oldValue, properties.size)
                        "max" -> listOf(1, oldValue)
                        else -> throw IllegalArgumentException("Unknown bound $bound")
                    }.sorted()

                    assertThat(generatedPropertyCounts).isEqualTo(expectedPropertyCounts)
                    assertThat(generatedRequests.all { older.matches(it, resolver).isSuccess() }).isTrue()
                    assertThat(generatedRequests.all { newer.matches(it, resolver).isSuccess() })
                        .isEqualTo(requestCompatible)
                }

                @Test
                fun `should honor min and max properties with typed properties and constrained additional properties`() {
                    val expectedPropertyPatterns = mapOf(
                        "id" to NumberPattern(),
                        "age?" to NumberPattern(),
                        "name?" to StringPattern(),
                        "adopted?" to BooleanPattern(),
                    )

                    val pattern = JSONObjectPattern(
                        pattern = expectedPropertyPatterns,
                        minProperties = 2,
                        maxProperties = 3,
                        additionalProperties = AdditionalProperties.PatternConstrained(StringPattern())
                    )

                    val generatedPatterns = pattern.newBasedOn(Resolver()).toList()
                    assertThat(generatedPatterns.map { it.pattern.size }).containsExactlyInAnyOrder(2, 3)
                    assertThat(generatedPatterns).allSatisfy { generated ->
                        assertThat(generated.pattern).isEqualTo(
                            expectedPropertyPatterns.filterKeys { it in generated.pattern }
                        )
                    }

                    val resolver = Resolver()
                    assertThat(
                        pattern.matches(
                            parsedValue("""{"id": 42, "name": "Rex", "note": "foster"}"""),
                            resolver
                        ).isSuccess()
                    ).isTrue()
                    assertThat(
                        pattern.matches(
                            parsedValue("""{"id": 42, "name": "Rex", "note": 7}"""),
                            resolver
                        ).isSuccess()
                    ).isFalse()
                    assertThat(
                        pattern.matches(
                            parsedValue("""{"id": 42, "name": "Rex", "adopted": true, "age": 3}"""),
                            resolver
                        ).isSuccess()
                    ).isFalse()
                    assertThat(
                        pattern.matches(parsedValue("""{"id": 42}"""), resolver).isSuccess()
                    ).isFalse()
                }
            }

            @Nested
            inner class Encompasses {
                @ParameterizedTest
                @CsvSource(
                    value = [
                        """bound | old | new | compatible""",
                        """min   | 3   | 2   | false""",
                        """min   | 3   | 4   | true""",
                        """max   | 3   | 2   | true""",
                        """max   | 3   | 4   | false"""
                    ],
                    delimiter = '|',
                    useHeadersInDisplayName = true,
                    ignoreLeadingAndTrailingWhitespace = true
                )
                fun `should evaluate property-bound changes with typed and constrained additional properties`(
                    bound: String,
                    oldValue: Int,
                    newValue: Int,
                    compatible: Boolean
                ) {
                    val properties = mapOf(
                        "id" to NumberPattern(),
                        "name?" to StringPattern(),
                        "address?" to StringPattern(),
                        "active?" to BooleanPattern()
                    )

                    val additionalProperties = AdditionalProperties.PatternConstrained(StringPattern())
                    val older = JSONObjectPattern(
                        pattern = properties,
                        minProperties = oldValue.takeIf { bound == "min" },
                        maxProperties = oldValue.takeIf { bound == "max" },
                        additionalProperties = additionalProperties
                    )

                    val newer = JSONObjectPattern(
                        pattern = properties,
                        minProperties = newValue.takeIf { bound == "min" },
                        maxProperties = newValue.takeIf { bound == "max" },
                        additionalProperties = additionalProperties
                    )

                    assertThat(older.encompasses(newer, Resolver(), Resolver()).isSuccess())
                        .isEqualTo(compatible)
                }

                @Test
                fun `should detect when a new constrained additional property pattern narrows the schema`() {
                    val properties = mapOf("id" to NumberPattern(), "name?" to StringPattern())
                    val older = JSONObjectPattern(
                        pattern = properties,
                        minProperties = 1,
                        maxProperties = 2,
                        additionalProperties = AdditionalProperties.FreeForm
                    )

                    val newer = older.copy(additionalProperties = AdditionalProperties.PatternConstrained(StringPattern()))
                    assertThat(newer.encompasses(older, Resolver(), Resolver()).isSuccess()).isFalse()
                }
            }
        }
    }

    @Nested
    @Tag(GENERATION)
    inner class TestGeneration {
        @Test
        fun `Given an optional key, the unsuffixed key should be looked up in the row when generating a pattern`() {
            val row = Row(listOf("id"), listOf("12345"))
            val patterns = parsedPattern("""{"id?": "(number)"}""", null).newBasedOn(row, Resolver()).map { it.value }

            val value = patterns.map { it.generate(Resolver()) }.map {
                if (it !is JSONObjectValue)
                    throw Exception("Expected JSONObjectValue2, got ${it.javaClass}")

                it.jsonObject.getOrDefault("id", NumberValue(0))
            }.find {
                it is NumberValue && it.number == 12345
            }

            assertEquals(12345, (value as NumberValue).number)
        }

        @Test
        fun `Given a column name in the examples, a json key must be replaced by the example`() {
            val row = Row(listOf("id"), listOf("10"))
            val pattern =
                parsedPattern("""{"id": "(number)"}""", null).newBasedOn(row, Resolver()).map { it.value }.first()

            if (pattern !is JSONObjectPattern)
                throw Exception("Expected JSONObjectPattern, got ${pattern.javaClass}")

            val id = pattern.generate(Resolver()).jsonObject["id"] as NumberValue
            assertEquals(10, id.number)
        }

        @Test
        fun `Given a column name in the examples, a json key in a lazily looked up pattern must be replaced by the example`() {
            val row = Row(listOf("id"), listOf("10"))
            val actualPattern =
                parsedPattern("""{"id": "(number)"}""", null).newBasedOn(row, Resolver()).map { it.value }.first()

            val resolver = Resolver(newPatterns = mapOf("(Id)" to actualPattern))

            val lazyPattern = parsedPattern("(Id)")
            val value = lazyPattern.generate(resolver)

            if (value !is JSONObjectValue)
                throw Exception("Expected JSONObjectValue, got ${value.javaClass}")

            val id = value.jsonObject["id"] as NumberValue
            assertEquals(10, id.number)
        }

        @Test
        fun `When generating a new pattern based on a row, a json value multiple 1+ lazy levels down must be replaced by the example value`() {
            val resolver = Resolver(newPatterns = mapOf("(Address)" to parsedPattern("""{"city": "(string)"}""")))

            val personPattern = parsedPattern("""{"name": "(string)", "address": "(Address)"}""")

            val row = Row(listOf("city"), listOf("Mumbai"))

            val newPattern = personPattern.newBasedOn(row, resolver).map { it.value }.first()
            if (newPattern !is JSONObjectPattern)
                throw AssertionError("Expected JSONObjectPattern, got ${newPattern.javaClass.name}")

            assertTrue(newPattern.pattern["name"] is StringPattern)

            val addressPattern = newPattern.pattern["address"]
            if (addressPattern !is JSONObjectPattern)
                throw AssertionError("Expected JSONObjectPattern, got ${addressPattern?.javaClass?.name}")

            val cityPattern = addressPattern.pattern["city"]
            if (cityPattern !is ExactValuePattern)
                throw AssertionError("Expected ExactMatchPattern, got ${cityPattern?.javaClass?.name}")

            val cityValue = cityPattern.pattern
            if (cityValue !is StringValue)
                throw AssertionError("Expected StringValue, got ${cityValue.javaClass.name}")

            assertEquals("Mumbai", cityValue.string)
        }

        @Test
        fun `Should avoid combinatorial explosion when many request properties with many possible values`() {
            val resolver = Resolver(
                maxTestRequestCombinations = 64,
                newPatterns = (1..6).associate { paramIndex ->
                    "(enum${paramIndex})" to AnyPattern((0..9).map { possibleValueIndex ->
                        ExactValuePattern(StringValue("${paramIndex}${possibleValueIndex}"))
                    }.toList(), extensions = emptyMap())
                }
            )

            val objPattern = parsedPattern("""{"p1": "(enum1)", "p2": "(enum2)", "p3": "(enum3)", "p4": "(enum4)", "p5": "(enum5)", "p6": "(enum6)"}""")

            val newPatterns = objPattern.newBasedOn(Row(), resolver).map { it.value }.toList()
            assertThat(newPatterns).hasSize(64)
        }

        @Test
        fun `When generating a new pattern based on a row, a concrete pattern value in the object should not become a concrete value`() {
            val resolver = Resolver()

            val personPattern = parsedPattern("""{"name": "(string)"}""")

            val newPattern = personPattern.newBasedOn(Row(), resolver).map { it.value }.first()

            if (newPattern !is JSONObjectPattern)
                throw AssertionError("Expected JSONObjectPattern, got ${newPattern.javaClass.name}")

            assertTrue(newPattern.pattern["name"] is StringPattern)
        }

        @Test
        fun `should return errors with id field`() {
            val patterns =
                parsedPattern("""{"id?": "(number)"}""", null).newBasedOn(Row(), Resolver()).map { it.value }

            assertThat(patterns.find { pattern ->
                val result = pattern.matches(JSONObjectValue(mapOf("id" to StringValue("abc"))), Resolver())
                result is Result.Failure && result.toMatchFailureDetails() == MatchFailureDetails(
                    listOf("id"),
                    listOf(DefaultMismatchMessages.typeMismatch("number", "\"abc\"", "string"))
                )
            }).isNotNull()
        }

        @Test
        fun `creates three combinations per optional field with optional children`() {
            val resolver = Resolver(newPatterns = mapOf("(Address)" to parsedPattern("""{"number": "(string)", "street?": "(string)"}""")))

            val personPattern = parsedPattern("""{"name": "(string)", "address?": "(Address)"}""")

            val combinations = personPattern.newBasedOn(resolver).toList()

            assertThat(combinations.size).isEqualTo(3)

            val addressPatternWithStreet = toJSONObjectPattern(mapOf("number" to StringPattern(), "street?" to StringPattern()))
            val addressPatternWithoutStreet = toJSONObjectPattern(mapOf("number" to StringPattern()))
            val personWithAddressWithStreet = toJSONObjectPattern(mapOf("name" to StringPattern(), "address?" to addressPatternWithStreet))
            val personWithAddressWithoutStreet = toJSONObjectPattern(mapOf("name" to StringPattern(), "address?" to addressPatternWithoutStreet))
            val personWithoutAddress = toJSONObjectPattern(mapOf("name" to StringPattern()))

            assertThat(combinations).contains(personWithAddressWithStreet)
            assertThat(combinations).contains(personWithAddressWithoutStreet)
            assertThat(combinations).contains(personWithoutAddress)
        }

        @Test
        fun `creates four combinations per optional field with optional children with optional value`() {
            val resolver = Resolver(newPatterns = mapOf("(Address)" to parsedPattern("""{"number": "(string)", "street?": "(string?)"}""")))

            val personPattern = parsedPattern("""{"name": "(string)", "address?": "(Address)"}""")

            val combinations = personPattern.newBasedOn(resolver).toList()

            assertThat(combinations.size).isEqualTo(4)

            val addressPatternWithStreet = toJSONObjectPattern(mapOf("number" to StringPattern(), "street?" to StringPattern()))
            val addressPatternWithStreetSetToNull = toJSONObjectPattern(mapOf("number" to StringPattern(), "street?" to NullPattern))
            val addressPatternWithoutStreet = toJSONObjectPattern(mapOf("number" to StringPattern()))
            val personWithAddressWithStreet = toJSONObjectPattern(mapOf("name" to StringPattern(), "address?" to addressPatternWithStreet))
            val personWithAddressWithStreetSetToNull = toJSONObjectPattern(mapOf("name" to StringPattern(), "address?" to addressPatternWithStreetSetToNull))
            val personWithAddressWithoutStreet = toJSONObjectPattern(mapOf("name" to StringPattern(), "address?" to addressPatternWithoutStreet))
            val personWithoutAddress = toJSONObjectPattern(mapOf("name" to StringPattern()))

            assertThat(combinations).contains(personWithAddressWithStreet)
            assertThat(combinations).contains(personWithAddressWithStreetSetToNull)
            assertThat(combinations).contains(personWithAddressWithoutStreet)
            assertThat(combinations).contains(personWithoutAddress)
        }

        @Test
        fun `creates five combinations per optional field with optional value with optional children`() {
            val resolver = Resolver(newPatterns = mapOf("(Address)" to parsedPattern("""{"number": "(string)", "street?": "(string?)"}""")))

            val personPattern = parsedPattern("""{"name": "(string)", "address?": "(Address?)"}""")

            val combinations = personPattern.newBasedOn(resolver).toList()

            assertThat(combinations.size).isEqualTo(5)

            val addressPatternWithStreet = toJSONObjectPattern(mapOf("number" to StringPattern(), "street?" to StringPattern()))
            val addressPatternWithStreetSetToNull = toJSONObjectPattern(mapOf("number" to StringPattern(), "street?" to NullPattern))
            val addressPatternWithoutStreet = toJSONObjectPattern(mapOf("number" to StringPattern()))
            val personWithAddressWithStreet = toJSONObjectPattern(mapOf("name" to StringPattern(), "address?" to addressPatternWithStreet))
            val personWithAddressWithStreetSetToNull = toJSONObjectPattern(mapOf("name" to StringPattern(), "address?" to addressPatternWithStreetSetToNull))
            val personWithAddressWithoutStreet = toJSONObjectPattern(mapOf("name" to StringPattern(), "address?" to addressPatternWithoutStreet))
            val personWithAddressSetToNull = toJSONObjectPattern(mapOf("name" to StringPattern(), "address?" to NullPattern))
            val personWithoutAddress = toJSONObjectPattern(mapOf("name" to StringPattern()))

            assertThat(combinations).contains(personWithAddressWithStreet)
            assertThat(combinations).contains(personWithAddressWithStreetSetToNull)
            assertThat(combinations).contains(personWithAddressWithoutStreet)
            assertThat(combinations).contains(personWithAddressSetToNull)
            assertThat(combinations).contains(personWithoutAddress)
        }

        @Test
        fun `objects generated for tests should have a min of minProperties keys and a max of maxProperties keys`() {
            val pattern = JSONObjectPattern(
                mapOf(
                    "id" to NumberPattern(),
                    "name?" to StringPattern(),
                    "address?" to StringPattern(),
                    "department?" to StringPattern(),
                ),
                minProperties = 2,
                maxProperties = 3
            )

            val newPatterns: List<JSONObjectPattern> = pattern.newBasedOn(Row(), Resolver()).toList().map { it.value as JSONObjectPattern }

            assertThat(newPatterns).allSatisfy {
                assertThat(it.pattern.keys).hasSizeGreaterThanOrEqualTo(2)
                assertThat(it.pattern.keys).hasSizeLessThanOrEqualTo(3)
            }
        }

        @Nested
        inner class BackwardCompatibility {
            @ParameterizedTest
            @CsvSource(
                value = [
                    """old | new | compatible""",
                    """3   | 2   | false""",
                    """3   | 4   | true""",
                ],
                delimiter = '|',
                useHeadersInDisplayName = true,
                ignoreLeadingAndTrailingWhitespace = true
            )
            fun `min cases`(old: Int, new: Int, compatible: Boolean) {
                val older = JSONObjectPattern(
                    mapOf(
                        "id" to NumberPattern(),
                        "name?" to StringPattern(),
                        "address?" to StringPattern(),
                        "department?" to StringPattern(),
                    ),
                    minProperties = old
                )
                val newer = JSONObjectPattern(
                    mapOf(
                        "id" to NumberPattern(),
                        "name?" to StringPattern(),
                        "address?" to StringPattern(),
                        "department?" to StringPattern(),
                    ),
                    minProperties = new
                )

                val result = older.encompasses(newer, Resolver(), Resolver())

                when(compatible) {
                    true -> assertThat(result).isInstanceOf(Result.Success::class.java)
                    false -> assertThat(result).isInstanceOf(Result.Failure::class.java)
                }
            }

            @ParameterizedTest
            @CsvSource(
                value = [
                    """old | new | compatible""",
                    """3   | 2   | true""",
                    """3   | 4   | false""",
                ],
                delimiter = '|',
                useHeadersInDisplayName = true,
                ignoreLeadingAndTrailingWhitespace = true
            )
            fun `max cases`(old: Int, new: Int, compatible: Boolean) {
                val older = JSONObjectPattern(
                    mapOf(
                        "id" to NumberPattern(),
                        "name?" to StringPattern(),
                        "address?" to StringPattern(),
                        "department?" to StringPattern(),
                    ),
                    maxProperties = old
                )
                val newer = JSONObjectPattern(
                    mapOf(
                        "id" to NumberPattern(),
                        "name?" to StringPattern(),
                        "address?" to StringPattern(),
                        "department?" to StringPattern(),
                    ),
                    maxProperties = new
                )

                val result = older.encompasses(newer, Resolver(), Resolver())

                when(compatible) {
                    true -> assertThat(result).isInstanceOf(Result.Success::class.java)
                    false -> assertThat(result).isInstanceOf(Result.Failure::class.java)
                }
            }
        }

        @Test
        fun `should generative negative patterns based on negative patterns of the values`() {
            val pattern = JSONObjectPattern(
                mapOf(
                    "address?" to StringPattern(),
                )
            )

            val negativePatterns: List<Pattern> = pattern.negativeBasedOn(Row(), Resolver()).map { it.value }.toList()

            val jsonInternalPatterns = negativePatterns.filterIsInstance<JSONObjectPattern>().map { it.pattern }

            assertThat(jsonInternalPatterns).containsExactlyInAnyOrder(
                emptyMap(),
                mapOf("address?" to NullPattern),
                mapOf("address?" to NumberPattern()),
                mapOf("address?" to BooleanPattern())
            )
        }

        @Test
        fun `basedOn methods should generate with typeAlias copied from original pattern`() {
            val pattern = JSONObjectPattern(mapOf(
                "name" to StringPattern(), "address?" to StringPattern(), "age?" to NumberPattern()
            ), typeAlias = "(Person)")

            val resolver = Resolver()
            val row = Row()
            val config = NegativePatternConfiguration()
            val methodToPatterns = mapOf(
                "newBasedOn(resolver)" to pattern.newBasedOn(resolver).map { HasValue(it as Pattern) },
                "newBasedOn(row, resolver)" to pattern.newBasedOn(row, resolver),
                "negativeBasedOn(row, resolver, config)" to pattern.negativeBasedOn(row, resolver, config)
            )

            assertThat(methodToPatterns).allSatisfy { method, patternSequence->
                assertThat(patternSequence.toList()).allSatisfy {
                    assertThat(it.value.typeAlias)
                        .withFailMessage("Failed for method $method, expected ${pattern.typeAlias}, but was ${it.value.typeAlias}")
                        .isEqualTo(pattern.typeAlias)
                }
            }
        }
    }

    @Test
    fun `generate should return value from dictionary if present`() {
        val addressTypeAlias = "(Address)"

        val addressPattern = JSONObjectPattern(
            mapOf(
                "address" to StringPattern()
            ),
            typeAlias = addressTypeAlias
        )

        val address = StringValue("22B Baker Street")

        val dictionary ="Address: { address: $address }".let(Dictionary::fromYaml)

        val resolver = Resolver(
            newPatterns = mapOf(addressTypeAlias to addressPattern),
            dictionary = dictionary
        )

        val value = resolver.generate(addressPattern)
        assertThat(value).isEqualTo(JSONObjectValue(mapOf("address" to address)))
    }

    @Test
    fun `generate should return value for array from dictionary if present`() {
        val addressTypeAlias = "(Address)"

        val addressPattern = JSONObjectPattern(
            mapOf(
                "addresses" to ListPattern(StringPattern())
            ),
            typeAlias = addressTypeAlias
        )

        val expectedAddress = JSONArrayValue(listOf(StringValue("22B Baker Street")))
        val dictionary = "Address: { 'addresses': $expectedAddress }".let(Dictionary::fromYaml)

        val resolver = Resolver(
            newPatterns = mapOf(addressTypeAlias to addressPattern),
            dictionary = dictionary
        )

        val value = resolver.generate(addressPattern) as JSONObjectValue

        val addresses = value.findFirstChildByPath("addresses")!! as JSONArrayValue
        assertThat(addresses.list).allSatisfy {
            assertThat(it).isEqualTo(StringValue("22B Baker Street"))
        }
    }

    @Test
    fun `generate should return value from dictionary for key when typeAlias is missing`() {
        val addressPattern = JSONObjectPattern(
            mapOf(
                "address" to StringPattern()
            )
        )

        val expectedAddress = StringValue("22B Baker Street")

        val dictionary = "'*': { address: $expectedAddress }".let(Dictionary::fromYaml)
        val resolver = Resolver(dictionary = dictionary)
        val value = resolver.generate(addressPattern) as JSONObjectValue

        val address = value.findFirstChildByPath("address") as StringValue
        assertThat(address).isEqualTo(expectedAddress)
    }

    @Test
    fun `should generate objects in an array with the dictionary-provided values`() {
        val personTypeAlias = "(Person)"

        val personPattern = JSONObjectPattern(
            mapOf(
                "addresses" to ListPattern(DeferredPattern("(Address)"))
            ),
            typeAlias = personTypeAlias
        )

        val addressTypeAlias = "(Address)"

        val addressPattern = JSONObjectPattern(
            mapOf(
                "street" to StringPattern()
            ),
            typeAlias = addressTypeAlias
        )

        val expectedStreet = StringValue("Baker Street")

        val dictionary = "Address: { street: $expectedStreet }".let(Dictionary::fromYaml)
        val resolver = Resolver(
            newPatterns = mapOf(personTypeAlias to personPattern, addressTypeAlias to addressPattern),
            dictionary = dictionary
        )

        val value = resolver.generate(DeferredPattern("(Person)")) as JSONObjectValue

        val addresses = value.findFirstChildByPath("addresses") as JSONArrayValue

        assertThat(addresses.list).allSatisfy {
            val address = it as JSONObjectValue
            assertThat(address.findFirstChildByPath("street")).isEqualTo(expectedStreet)
        }
    }

    @Test
    fun `should throw an exception when dictionary values in an array do not match with strict mode`() {
        val personTypeAlias = "(Person)"

        val personPattern = JSONObjectPattern(
            mapOf(
                "addresses" to ListPattern(StringPattern())
            ),
            typeAlias = personTypeAlias
        )

        val streetAsNumber = JSONArrayValue(listOf(NumberValue(10)))
        val dictionary = "Person: { 'addresses': $streetAsNumber }".let(Dictionary::fromYaml)

        val resolver = Resolver(
            newPatterns = mapOf(personTypeAlias to personPattern),
            dictionary = dictionary.copy(strictMode = true)
        )

        val exception = assertThrows<ContractException> {
            resolver.generate(DeferredPattern("(Person)"))
        }

        assertThat(exception.report()).isEqualToNormalizingWhitespace("""
        >> addresses
        None of the dictionary values matched the schema.
        This could happen due to conflicts in the dictionary at the same json path, due to conflicting dataTypes at the same json path between multiple payloads
        strictMode enforces the presence of matching values in the dictionary if the json-path is present
        Either ensure that a matching value exists in the dictionary or disable strictMode
        """.trimIndent())
    }

    @Test
    fun `generate should return value for optional keys from dictionary if present`() {
        val addressTypeAlias = "(Address)"

        val addressPattern = JSONObjectPattern(
            mapOf(
                "address?" to StringPattern()
            ),
            typeAlias = addressTypeAlias
        )

        val expectedAddress = StringValue("22B Baker Street")

        val dictionary = "Address: { address: $expectedAddress }".let(Dictionary::fromYaml)
        val resolver = Resolver(
            newPatterns = mapOf(addressTypeAlias to addressPattern),
            dictionary = dictionary
        )

        var value: JSONObjectValue

        while(true) {
            value = resolver.generate(addressPattern) as JSONObjectValue
            if("address" in value.jsonObject)
                break
        }

        assertThat(value).isEqualTo(JSONObjectValue(mapOf("address" to expectedAddress)))
    }

    @Test
    fun `generate should return value from dictionary two levels down if present`() {
        val typeAlias = "(Person)"

        val personPattern = JSONObjectPattern(
            mapOf(
                "name" to JSONObjectPattern(
                    mapOf(
                        "last_name" to StringPattern()
                    )
                )
            ),
            typeAlias = typeAlias
        )

        val name = StringValue("Stark")

        val dictionary = "Person: { name: { last_name: $name } }".let(Dictionary::fromYaml)
        val resolver = Resolver(
            newPatterns = mapOf(typeAlias to personPattern),
            dictionary = dictionary
        )

        val value = resolver.generate(personPattern)

        val expectedPersonDetails = JSONObjectValue(
            mapOf(
                "name" to JSONObjectValue(
                    mapOf("last_name" to name)
                )
            )
        )

        assertThat(value).isEqualTo(expectedPersonDetails)
    }

    @Test
    fun `reffed pattern alias should restart the path when calculating the lookup`() {
        val personTypeAlias = "(Person)"

        val personPattern = JSONObjectPattern(
            mapOf(
                "name" to StringPattern(),
                "address" to DeferredPattern("(Address)")
            ),
            typeAlias = personTypeAlias
        )

        val addressTypeAlias = "(Address)"

        val addressPattern = JSONObjectPattern(
            mapOf(
                "street" to StringPattern()
            ),
            typeAlias = addressTypeAlias
        )

        val name = StringValue("Stark")
        val street = StringValue("Baker Street")

        val dictionary = """
        Person: { name: $name }
        Address: { street: $street }
        """.let(Dictionary::fromYaml)
        val resolver = Resolver(
            newPatterns = mapOf(personTypeAlias to personPattern, addressTypeAlias to addressPattern),
            dictionary = dictionary
        )

        val value = resolver.generate(DeferredPattern("(Person)"))

        val expectedPersonDetails = JSONObjectValue(
            mapOf(
                "name" to StringValue("Stark"),
                "address" to JSONObjectValue(
                    mapOf("street" to street)
                )
            )
        )

        assertThat(value).isEqualTo(expectedPersonDetails)
    }

    @Test
    fun `multi-level example in dictionary`() {
        val personTypeAlias = "(Person)"

        val personPattern = JSONObjectPattern(
            mapOf(
                "address" to DeferredPattern("(Address)")
            ),
            typeAlias = personTypeAlias
        )

        val addressTypeAlias = "(Address)"

        val addressPattern = JSONObjectPattern(
            mapOf(
                "street" to StringPattern()
            ),
            typeAlias = addressTypeAlias
        )

        val street = StringValue("Baker Street")

        val dictionary = """
        Address:
            street: $street
        """.let(Dictionary::fromYaml)
        val resolver = Resolver(
            newPatterns = mapOf(personTypeAlias to personPattern, addressTypeAlias to addressPattern),
            dictionary = dictionary
        )

        val value = resolver.generate(DeferredPattern("(Person)"))

        val expectedPersonDetails = JSONObjectValue(
            mapOf(
                "address" to JSONObjectValue(
                    mapOf("street" to street)
                )
            )
        )

        assertThat(value).isEqualTo(expectedPersonDetails)
    }

    @Test
    fun `throw exception when example is found but invalid with strict mode`() {
        val personTypeAlias = "(Person)"

        val personPattern = JSONObjectPattern(
            mapOf(
                "id" to NumberPattern(),
            ),
            typeAlias = personTypeAlias
        )

        val id = StringValue("abc123")

        val dictionary = "Person: { id: $id }".let(Dictionary::fromYaml)
        val resolver = Resolver(
            newPatterns = mapOf(personTypeAlias to personPattern),
            dictionary = dictionary.copy(strictMode = true)
        )

        assertThatThrownBy {
            resolver.generate(DeferredPattern("(Person)"))
        }.satisfies(Consumer {
            assertThat(exceptionCauseMessage(it))
                .withFailMessage(exceptionCauseMessage(it))
                .contains("number")
                .contains("abc123")
        })
    }

    @Nested
    inner class CyclicalGeneration {
        @BeforeEach
        fun setup() {
            System.setProperty(ALL_PATTERNS_MANDATORY, "true")
            System.setProperty(IGNORE_INLINE_EXAMPLES, "true")
            System.setProperty(IGNORE_INLINE_EXAMPLE_WARNINGS, "true")
            System.setProperty(ATTRIBUTE_SELECTION_QUERY_PARAM_KEY, "fields")
            System.setProperty(EXTENSIBLE_QUERY_PARAMS, "fields")
            System.setProperty(EXTENSIBLE_SCHEMA, "fields")
        }

        @AfterEach
        fun teardown() {
            System.clearProperty(ALL_PATTERNS_MANDATORY)
            System.clearProperty(IGNORE_INLINE_EXAMPLES)
            System.clearProperty(IGNORE_INLINE_EXAMPLE_WARNINGS)
            System.clearProperty(ATTRIBUTE_SELECTION_QUERY_PARAM_KEY)
            System.clearProperty(EXTENSIBLE_QUERY_PARAMS)
            System.clearProperty(EXTENSIBLE_SCHEMA)
        }

        @Test
        fun `should result in failure when optional keys are missing and resolver is set to allPatternsAsMandatory`() {
            val pattern = parsedPattern("""{
            "topLevelMandatoryKey": "(number)",
            "topLevelOptionalKey?": "(string)",
            "subMandatoryObject": {
                "subMandatoryKey": "(string)",
                "subOptionalKey?": "(number)"
            },
            "subOptionalObject?": {
                "subMandatoryKey": "(string)",
                "subOptionalKey?": "(number)"
            }
        }
        """.trimIndent())
            val matchingValue = parsedValue("""{
            "topLevelMandatoryKey": 10,
            "subMandatoryObject": {
                "subMandatoryKey": "value"
            },
            "subOptionalObject": {
                "subMandatoryKey": "value"
            }
        }
        """.trimIndent())
            val result = pattern.matches(matchingValue, Resolver().withAllPatternsAsMandatory())
            println(result.reportString())

            assertThat(result).isInstanceOf(Result.Failure::class.java)
            assertThat(result.reportString()).isEqualToNormalizingWhitespace("""
            ${
                toViolationReportString(
                    breadCrumb = "topLevelOptionalKey",
                    details = DefaultMismatchMessages.optionalKeyMissing("property", "topLevelOptionalKey"),
                    StandardRuleViolation.OPTIONAL_PROPERTY_MISSING
                )
            }
            ${
                toViolationReportString(
                    breadCrumb = "subMandatoryObject.subOptionalKey",
                    details = DefaultMismatchMessages.optionalKeyMissing("property", "subOptionalKey"),
                    StandardRuleViolation.OPTIONAL_PROPERTY_MISSING
                )
            }
            ${
                toViolationReportString(
                    breadCrumb = "subOptionalObject.subOptionalKey",
                    details = DefaultMismatchMessages.optionalKeyMissing("property", "subOptionalKey"),
                    StandardRuleViolation.OPTIONAL_PROPERTY_MISSING
                )
            }
            """.trimIndent())
        }

        @Test
        fun `should not result in failure for missing keys when pattern is cycling with resolver set to allPatternsAsMandatory`() {
            val basePattern = parsedPattern("""{
                "mandatoryKey": "(number)",
                "optionalKey?": "(string)"
            }""".trimIndent()) as JSONObjectPattern

            val thirdPattern = JSONObjectPattern(
                basePattern.pattern + mapOf("firstObject?" to DeferredPattern("(firstPattern)")),
                typeAlias = "(thirdPattern)"
            )
            val secondPattern = JSONObjectPattern(
                basePattern.pattern + mapOf("thirdObject?" to thirdPattern),
                typeAlias = "(secondPattern)"
            )
            val firstPattern = JSONObjectPattern(
                basePattern.pattern + mapOf("secondObject?" to secondPattern),
                typeAlias = "(firstPattern)"
            )
            val newPatterns = mapOf("(firstPattern)" to firstPattern, "(secondPattern)" to secondPattern, "(thirdPattern)" to thirdPattern)

            val matchingValue = parsedValue("""{
                "mandatoryKey": 10,
                "optionalKey": "abc",
                "secondObject": {
                    "mandatoryKey": 10,
                    "optionalKey": "abc",
                    "thirdObject": {
                        "mandatoryKey": 10,
                        "optionalKey": "abc",
                        "firstObject": {
                            "mandatoryKey": 10
                        }
                    }
                }
            }""".trimIndent())
            val matchingResult = firstPattern.matches(matchingValue, Resolver(newPatterns = newPatterns).withAllPatternsAsMandatory())
            println(matchingResult.reportString())
            assertThat(matchingResult).isInstanceOf(Result.Success::class.java)
        }

        @Test
        fun `should not result in failure for missing keys when pattern is cycling with an allOf schema`() {
            val spec = """
        openapi: 3.0.0
        info:
          title: Sample API
          description: Sample API
          version: 0.1.9
        paths:
          /hello:
            get:
              responses:
                '200':
                  description: Says hello
                  content:
                    application/json:
                      schema:
                        ${"$"}ref: '#/components/schemas/MainMessage'
        components:
          schemas:
            MainMessage:
              allOf:
                - ${"$"}ref: '#/components/schemas/Message'
            Message:
              type: object
              properties:
                message:
                  type: string
                details:
                  ${"$"}ref: '#/components/schemas/Details'
            Details:
              oneOf:
                - ${"$"}ref: '#/components/schemas/Message'
        """.trimIndent()
            val feature = OpenApiSpecification.fromYAML(spec, "").toFeature()

            val scenario = feature.scenarios.first()
            val resolver = scenario.resolver.copy(allPatternsAreMandatory = true)

            val responsePattern = scenario.httpResponsePattern.body
            val value = responsePattern.generate(resolver)
            println(value.toStringLiteral())

            val matchResult = responsePattern.matches(value, resolver)
            println(matchResult.reportString())

            assertThat(matchResult).isInstanceOf(Result.Success::class.java)
        }

        @Test
        fun `should not result in failure for missing keys with array ref when pattern is cycling with an allOf schema`() {
            val spec = """
        openapi: 3.0.0
        info:
          title: Sample API
          description: Sample API
          version: 0.1.9
        paths:
          /hello:
            get:
              responses:
                '200':
                  description: Says hello
                  content:
                    application/json:
                      schema:
                        ${"$"}ref: '#/components/schemas/MainMessage'
        components:
          schemas:
            MainMessage:
              allOf:
                - ${"$"}ref: '#/components/schemas/MessageType'
                - ${"$"}ref: '#/components/schemas/Message'
              discriminator:
                propertyName: type
                mapping:
                  Message: '#/components/schemas/Message'
            Message:
              allOf:
                - ${"$"}ref: '#/components/schemas/MessageType'
                - type: object
                  properties:
                    msgRefOrValue:
                      type: array
                      items:
                        ${"$"}ref: '#/components/schemas/MessageRefOrValue'
              discriminator:
                propertyName: type
                mapping:
                  Message: '#/components/schemas/Message'
            MessageType:
              type: object
              properties:
                type:
                  type: string
            MessageRefOrValue:
              oneOf:
                - ${"$"}ref: '#/components/schemas/MessageRef'
                - ${"$"}ref: '#/components/schemas/Message'
              discriminator:
                propertyName: type
                mapping:
                  Message: '#/components/schemas/Message'
                  MessageRef: '#/components/schemas/MessageRef'
            MessageRef:
              type: object
              properties:
                id:
                  type: string
                type:
                  type: string
        """.trimIndent()

            val feature = OpenApiSpecification.fromYAML(spec, "").toFeature()

            val scenario = feature.scenarios.first()
            val resolver = scenario.resolver.copy(allPatternsAreMandatory = true)

            val responsePattern = scenario.httpResponsePattern.body
            val value = responsePattern.generate(resolver)
            println(value.toStringLiteral())

            val matchResult = responsePattern.matches(value, resolver)
            println(matchResult.reportString())

            assertThat(matchResult).isInstanceOf(Result.Success::class.java)
        }

        @Test
        fun `recursion with cross property conflict handled correctly when generating values`() {
            val spec = """
openapi: 3.0.0
info:
  title: Sample API
  description: Sample API
  version: 0.1.9
paths:
  /hello:
    get:
      responses:
        '200':
          description: Has data
          content:
            application/json:
              schema:
                ${"$"}ref: '#/components/schemas/Data'
components:
  schemas:
    Data:
      type: object
      properties:
        directSelfRef:
          ${"$"}ref: '#/components/schemas/DataRef'
        indirectSelfRef:
          ${"$"}ref: '#/components/schemas/DataRefToRef'
    DataRefToRef:
      type: object
      required:
        - messageRefToRef
      properties:
        messageRefToRef:
          ${"$"}ref: '#/components/schemas/DataRef'
    DataRef:
      type: object
      required:
        - messageRef
      properties:
        messageRef:
          ${"$"}ref: '#/components/schemas/Data'
    """.trimIndent()

            val feature = OpenApiSpecification.fromYAML(spec, "").toFeature()

            val scenario = feature.scenarios.first()
            val resolver = scenario.resolver.copy(allPatternsAreMandatory = true)

            val responsePattern = scenario.httpResponsePattern.body
            val value = responsePattern.generate(resolver)
            println(value.toStringLiteral())

            val matchResult = responsePattern.matches(value, resolver)
            println(matchResult.reportString())

            assertThat(matchResult).isInstanceOf(Result.Success::class.java)
        }

        @Test
        fun `recursion with cross property conflict across arrays handled correctly when generating values`() {
            val spec = """
openapi: 3.0.0
info:
  title: Sample API
  description: Sample API
  version: 0.1.9
paths:
  /hello:
    get:
      responses:
        '200':
          description: Has data
          content:
            application/json:
              schema:
                ${"$"}ref: '#/components/schemas/Data'
components:
  schemas:
    Data:
      type: object
      properties:
        directSelfRef:
          type: array
          items:
            ${"$"}ref: '#/components/schemas/DataRef'
        indirectSelfRef:
          type: array
          items:
            ${"$"}ref: '#/components/schemas/DataRefToRef'
    DataRefToRef:
      type: object
      required:
        - messageRefToRef
      properties:
        messageRefToRef:
          ${"$"}ref: '#/components/schemas/DataRef'
    DataRef:
      type: object
      required:
        - messageRef
      properties:
        messageRef:
          ${"$"}ref: '#/components/schemas/Data'
    """.trimIndent()

            val feature = OpenApiSpecification.fromYAML(spec, "").toFeature()

            val scenario = feature.scenarios.first()
            val resolver = scenario.resolver.copy(allPatternsAreMandatory = true)

            val responsePattern = scenario.httpResponsePattern.body
            val value = responsePattern.generate(resolver)
            println(value.toStringLiteral())

            val matchResult = responsePattern.matches(value, resolver)
            println(matchResult.reportString())

            assertThat(matchResult).isInstanceOf(Result.Success::class.java)
        }

        @Test
        fun `simple unavoidable recursion when all properties should appear`() {
            val spec = """
openapi: 3.0.0
info:
  title: Sample API
  description: Sample API
  version: 0.1.9
paths:
  /hello:
    get:
      responses:
        '200':
          description: Has data
          content:
            application/json:
              schema:
                ${"$"}ref: '#/components/schemas/Data'
components:
  schemas:
    Data:
      type: object
      required:
      - directSelfRef
      properties:
        directSelfRef:
          ${"$"}ref: '#/components/schemas/Data'
    """.trimIndent()

            val feature = OpenApiSpecification.fromYAML(spec, "").toFeature()

            val scenario = feature.scenarios.first()
            val resolver = scenario.resolver.copy(allPatternsAreMandatory = true)

            val responsePattern = scenario.httpResponsePattern.body
            assertThatThrownBy {
                responsePattern.generate(resolver)
            }.satisfies(Consumer {
                assertThat(exceptionCauseMessage(it)).contains("Invalid pattern cycle: Data.directSelfRef")
            })

        }

        @Test
        fun `simple avoidable recursion when all properties should appear`() {
            val spec = """
openapi: 3.0.0
info:
  title: Sample API
  description: Sample API
  version: 0.1.9
paths:
  /hello:
    get:
      responses:
        '200':
          description: Has data
          content:
            application/json:
              schema:
                ${"$"}ref: '#/components/schemas/Data'
components:
  schemas:
    Data:
      type: object
      properties:
        directSelfRef:
          ${"$"}ref: '#/components/schemas/Data'
    """.trimIndent()

            val feature = OpenApiSpecification.fromYAML(spec, "").toFeature()

            val scenario = feature.scenarios.first()
            val resolver = scenario.resolver.copy(allPatternsAreMandatory = true)

            val responsePattern = scenario.httpResponsePattern.body
            val value = responsePattern.generate(resolver)

            assertThat(value).isEqualTo(JSONObjectValue(mapOf("directSelfRef" to JSONObjectValue())))
        }

        @Test
        fun `simple unavoidable recursion across arrays`() {
            val spec = """
openapi: 3.0.0
info:
  title: Sample API
  description: Sample API
  version: 0.1.9
paths:
  /hello:
    get:
      responses:
        '200':
          description: Has data
          content:
            application/json:
              schema:
                ${"$"}ref: '#/components/schemas/Data'
components:
  schemas:
    Data:
      type: object
      required:
      - directSelfRef
      properties:
        directSelfRef:
          type: array
          items:
            ${"$"}ref: '#/components/schemas/Data'
    """.trimIndent()

            val feature = OpenApiSpecification.fromYAML(spec, "").toFeature()

            val scenario = feature.scenarios.first()
            val resolver = scenario.resolver.copy(allPatternsAreMandatory = true)

            val responsePattern = scenario.httpResponsePattern.body
            assertThatThrownBy {
                responsePattern.generate(resolver)
            }.satisfies(Consumer {
                assertThat(exceptionCauseMessage(it)).contains("Invalid pattern cycle: Data.directSelfRef")
            })

        }

        @Test
        fun `simple avoidable recursion across arrays`() {
            val spec = """
openapi: 3.0.0
info:
  title: Sample API
  description: Sample API
  version: 0.1.9
paths:
  /hello:
    get:
      responses:
        '200':
          description: Has data
          content:
            application/json:
              schema:
                ${"$"}ref: '#/components/schemas/Data'
components:
  schemas:
    Data:
      type: object
      properties:
        directSelfRef:
          type: array
          items:
            ${"$"}ref: '#/components/schemas/Data'
    """.trimIndent()

            val feature = OpenApiSpecification.fromYAML(spec, "").toFeature()

            val scenario = feature.scenarios.first()
            val resolver = scenario.resolver.copy(allPatternsAreMandatory = true)

            val responsePattern = scenario.httpResponsePattern.body
            val value = responsePattern.generate(resolver) as JSONObjectValue

            assertThat(value.findFirstChildByPath("directSelfRef")).isNotNull()

            val listPropertyValue = value.findFirstChildByPath("directSelfRef") as JSONArrayValue

            assertThat(listPropertyValue.list).allSatisfy {
                assertThat(it).isEqualTo(JSONObjectValue())
            }

        }

    }

    @Test
    fun `simple unavoidable recursion`() {
        val spec = """
openapi: 3.0.0
info:
  title: Sample API
  description: Sample API
  version: 0.1.9
paths:
  /hello:
    get:
      responses:
        '200':
          description: Has data
          content:
            application/json:
              schema:
                ${"$"}ref: '#/components/schemas/Data'
components:
  schemas:
    Data:
      type: object
      required:
      - directSelfRef
      properties:
        directSelfRef:
          ${"$"}ref: '#/components/schemas/Data'
    """.trimIndent()

        val feature = OpenApiSpecification.fromYAML(spec, "").toFeature()

        val scenario = feature.scenarios.first()
        val resolver = scenario.resolver

        val responsePattern = scenario.httpResponsePattern.body
        assertThatThrownBy {
            responsePattern.generate(resolver)
        }.satisfies(Consumer {
            assertThat(exceptionCauseMessage(it)).contains("Invalid pattern cycle: Data")
        })

    }

    @Test
    fun `simple avoidable recursion`() {
        val spec = """
openapi: 3.0.0
info:
  title: Sample API
  description: Sample API
  version: 0.1.9
paths:
  /hello:
    get:
      responses:
        '200':
          description: Has data
          content:
            application/json:
              schema:
                ${"$"}ref: '#/components/schemas/Data'
components:
  schemas:
    Data:
      type: object
      properties:
        directSelfRef:
          ${"$"}ref: '#/components/schemas/Data'
    """.trimIndent()

        val feature = OpenApiSpecification.fromYAML(spec, "").toFeature()

        val scenario = feature.scenarios.first()
        val resolver = scenario.resolver

        val responsePattern = scenario.httpResponsePattern.body
        val value = responsePattern.generate(resolver)

        assertThat(value).isEqualTo(JSONObjectValue())
    }

    @Test
    fun `simple unavoidable recursion across arrays`() {
        val spec = """
openapi: 3.0.0
info:
  title: Sample API
  description: Sample API
  version: 0.1.9
paths:
  /hello:
    get:
      responses:
        '200':
          description: Has data
          content:
            application/json:
              schema:
                ${"$"}ref: '#/components/schemas/Data'
components:
  schemas:
    Data:
      type: object
      required:
      - directSelfRef
      properties:
        directSelfRef:
          type: array
          items:
            ${"$"}ref: '#/components/schemas/Data'
    """.trimIndent()

        val feature = OpenApiSpecification.fromYAML(spec, "").toFeature()

        val scenario = feature.scenarios.first()
        val resolver = scenario.resolver

        val responsePattern = scenario.httpResponsePattern.body
        assertThatThrownBy {
            responsePattern.generate(resolver)
        }.satisfies(Consumer {
            assertThat(exceptionCauseMessage(it)).contains("Invalid pattern cycle: Data")
        })

    }

    @Test
    fun `simple avoidable recursion across arrays`() {
        val spec = """
openapi: 3.0.0
info:
  title: Sample API
  description: Sample API
  version: 0.1.9
paths:
  /hello:
    get:
      responses:
        '200':
          description: Has data
          content:
            application/json:
              schema:
                ${"$"}ref: '#/components/schemas/Data'
components:
  schemas:
    Data:
      type: object
      properties:
        directSelfRef:
          type: array
          items:
            ${"$"}ref: '#/components/schemas/Data'
    """.trimIndent()

        val feature = OpenApiSpecification.fromYAML(spec, "").toFeature()

        val scenario = feature.scenarios.first()
        val resolver = scenario.resolver

        val responsePattern = scenario.httpResponsePattern.body
        val value = responsePattern.generate(resolver) as JSONObjectValue

        assertThat(value).isEqualTo(JSONObjectValue())
    }

    @Nested
    inner class AdditionalPropertiesTests {
        @Test
        fun `should return success when matching with additional keys if additionalProperties is FreeForm`() {
            val pattern = JSONObjectPattern(mapOf("name" to StringPattern()), additionalProperties = AdditionalProperties.FreeForm)
            val value = JSONObjectValue(mapOf("name" to StringValue("John"), "extraKey" to StringValue("extraValue")))
            val result = pattern.matches(value, Resolver().withUnexpectedKeyCheck(ValidateUnexpectedKeys))

            assertThat(result).isInstanceOf(Result.Success::class.java)
        }

        @Test
        fun `should complain if keys are missing or extra when additionalProperties is NoAdditionalProperties`() {
            val pattern = JSONObjectPattern(mapOf("name" to StringPattern()), additionalProperties = AdditionalProperties.NoAdditionalProperties)
            val value = JSONObjectValue(mapOf("extraKey" to StringValue("extraValue")))
            val result = pattern.matches(value, Resolver().withUnexpectedKeyCheck(ValidateUnexpectedKeys))

            assertThat(result).isInstanceOf(Result.Failure::class.java)
            assertThat(result.reportString()).isEqualToNormalizingWhitespace("""
            ${
                toViolationReportString(
                    breadCrumb = "name",
                    details = DefaultMismatchMessages.expectedKeyWasMissing("property", "name"),
                    StandardRuleViolation.REQUIRED_PROPERTY_MISSING
                )
            }
            ${
                toViolationReportString(
                    breadCrumb = "extraKey",
                    details = DefaultMismatchMessages.unexpectedKey("property", "extraKey"),
                    StandardRuleViolation.UNKNOWN_PROPERTY
                )
            }
            """.trimIndent())
        }

        @Test
        fun `should validate against pattern when additionalProperties is PatternConstrained with scalar`() {
            val additionalProperties = AdditionalProperties.PatternConstrained(StringPattern())
            val pattern = JSONObjectPattern(mapOf("name" to StringPattern()), additionalProperties = additionalProperties)
            val value = JSONObjectValue(mapOf("name" to StringValue("John"), "extraKey" to NumberValue(999)))
            val result = pattern.matches(value, Resolver().withUnexpectedKeyCheck(ValidateUnexpectedKeys))

            assertThat(result).isInstanceOf(Result.Failure::class.java)
            assertThat(result.reportString()).isEqualToNormalizingWhitespace("""
            ${
                toViolationReportString(
                    breadCrumb = "extraKey",
                    details = DefaultMismatchMessages.typeMismatch("string", "999", "number"),
                    StandardRuleViolation.TYPE_MISMATCH
                )
            }
            """.trimIndent())
        }

        @Test
        fun `should validate against pattern when additionalProperties is PatternConstrained with complex`() {
            val additionalProperties = AdditionalProperties.PatternConstrained(
                AnyPattern(
                    pattern = listOf(
                        JSONObjectPattern(mapOf("values" to StringPattern())),
                        ListPattern(StringPattern())
                    ), extensions = emptyMap()
                )
            )
            val pattern = JSONObjectPattern(mapOf("name" to StringPattern()), additionalProperties = additionalProperties)
            val validValues = listOf(
                parsedJSONObject("""
                {
                    "name": "John",
                    "extra": {
                        "values": "value"
                    }
                }
                """.trimIndent()),
                parsedJSONObject("""
                {
                    "name": "John",
                    "extra": [ "value1", "value2" ]
                }
                """.trimIndent())
            )

            assertThat(validValues).allSatisfy {
                assertThat(pattern.matches(it, Resolver())).isInstanceOf(Result.Success::class.java)
            }
        }

        @ParameterizedTest
        @MethodSource("io.specmatic.core.pattern.JSONObjectPatternTest#additionalPropertiesProvider")
        fun `should encompasses itself`(additionalProperties: AdditionalProperties) {
            val result = additionalProperties.encompasses(additionalProperties, Resolver(), Resolver(), emptySet())
            assertThat(result).isInstanceOf(Result.Success::class.java)
        }

        @ParameterizedTest
        @MethodSource("io.specmatic.core.pattern.JSONObjectPatternTest#additionalPropertiesProvider")
        fun `free form additional properties should encompass all other additional properties`(other: AdditionalProperties) {
            val result = AdditionalProperties.FreeForm.encompasses(other, Resolver(), Resolver(), emptySet())
            assertThat(result).isInstanceOf(Result.Success::class.java)
        }

        @ParameterizedTest
        @MethodSource("io.specmatic.core.pattern.JSONObjectPatternTest#additionalPropertiesProvider")
        fun `no additional properties should only encompass itself`(other: AdditionalProperties) {
            val result = AdditionalProperties.NoAdditionalProperties.encompasses(other, Resolver(), Resolver(), emptySet())
            if (other != AdditionalProperties.NoAdditionalProperties) {
                assertThat(result).isInstanceOf(Result.Failure::class.java)
            } else assertThat(result).isInstanceOf(Result.Success::class.java)
        }

        @ParameterizedTest
        @MethodSource("io.specmatic.core.pattern.JSONObjectPatternTest#additionalPropertiesProvider")
        fun `pattern constrained encompasses no additional properties but not free form`(other: AdditionalProperties) {
            val result = AdditionalProperties.PatternConstrained(StringPattern()).encompasses(other, Resolver(), Resolver(), emptySet())
            when (other) {
                is AdditionalProperties.FreeForm -> assertThat(result).isInstanceOf(Result.Failure::class.java)
                else -> assertThat(result).isInstanceOf(Result.Success::class.java)
            }
        }

        @Test
        fun `pattern constrained encompasses should delegate check to pattern`() {
            val pattern = mockk<Pattern> {
                every { encompasses(any<Pattern>(), any(), any(), any()) } returns Result.Failure(message = "")
            }

            val additionalProperties = AdditionalProperties.PatternConstrained(pattern)
            val other = AdditionalProperties.PatternConstrained(pattern)
            val result = additionalProperties.encompasses(other, Resolver(), Resolver(), emptySet())

            assertThat(result).isInstanceOf(Result.Failure::class.java)
            verify(exactly = 1) { pattern.encompasses(any<Pattern>(), any(), any(), any()) }
        }

        @Test
        fun `should be able to resolve substitutions with pattern and additionalProperty keys in the value`() {
            val additionalProperties = AdditionalProperties.PatternConstrained(StringPattern())
            val pattern = JSONObjectPattern(mapOf("name" to StringPattern()), additionalProperties = additionalProperties)
            val substitutionData = parsedJSONObject("""{ "data": { "User": { "*": { "name": "JohnDoe", "extraKey": "extraValue" } } } }""")
            val substitution = substitutionWithData(substitutionData.jsonObject)
            val valueToBeResolved = JSONObjectValue(mapOf("name" to StringValue("$(data.User[NON_EXISTENT].name)"), "extraKey" to StringValue("$(data.User[NON_EXISTENT].extraKey)")))
            val resolvedValue = pattern.resolveSubstitutions(substitution, valueToBeResolved, Resolver()).value
            assertThat(resolvedValue).isEqualTo(JSONObjectValue(mapOf("name" to StringValue("JohnDoe"), "extraKey" to StringValue("extraValue"))))
        }

        @Test
        fun `should be able to resolve substitutions with complex additionalProperties`() {
            val additionalProperties = AdditionalProperties.PatternConstrained(JSONObjectPattern(mapOf("alias" to StringPattern())))
            val pattern = JSONObjectPattern(mapOf("name" to StringPattern()), additionalProperties = additionalProperties)
            val substitutionData = parsedJSONObject("""{ "data": { "User": { "*": { "name": "JohnDoe", "alias": "extraValue" } } } }""")
            val substitution = substitutionWithData(substitutionData.jsonObject)
            val valueToBeResolved = JSONObjectValue(mapOf("name" to StringValue("$(data.User[NON_EXISTENT].name)"), "extraKey" to JSONObjectValue(mapOf("alias" to StringValue("$(data.User[NON_EXISTENT].alias)")))))
            val resolvedValue = pattern.resolveSubstitutions(substitution, valueToBeResolved, Resolver()).value
            assertThat(resolvedValue).isEqualTo(JSONObjectValue(mapOf("name" to StringValue("JohnDoe"), "extraKey" to JSONObjectValue(mapOf("alias" to StringValue("extraValue"))))))
        }

        @Test
        fun `should be able to resolve substitutions with free-form additionalProperties`() {
            val additionalProperties = AdditionalProperties.FreeForm
            val pattern = JSONObjectPattern(mapOf("name" to StringPattern()), additionalProperties = additionalProperties)
            val substitutionData = parsedJSONObject("""{ "data": { "User": { "*": { "name": "JohnDoe", "alias": "extraValue" } } } }""")
            val substitution = substitutionWithData(substitutionData.jsonObject)
            val valueToBeResolved = JSONObjectValue(mapOf("name" to StringValue("$(data.User[NON_EXISTENT].name)"), "extraKey" to JSONObjectValue(mapOf("alias" to StringValue("$(data.User[NON_EXISTENT].alias)")))))
            val resolvedValue = pattern.resolveSubstitutions(substitution, valueToBeResolved, Resolver()).value
            assertThat(resolvedValue).isEqualTo(JSONObjectValue(mapOf("name" to StringValue("JohnDoe"), "extraKey" to JSONObjectValue(mapOf("alias" to StringValue("extraValue"))))))
        }

        @Test
        fun `should resolve extra keys even when they are not declared in pattern`() {
            val pattern = JSONObjectPattern(mapOf("name" to StringPattern()))
            val substitutionData = parsedJSONObject("""{ "data": { "User": { "*": { "name": "JohnDoe", "extraKey": "extraValue" } } } }""")
            val substitution = substitutionWithData(substitutionData.jsonObject)
            val valueToBeResolved = JSONObjectValue(mapOf("name" to StringValue("$(data.User[NON_EXISTENT].name)"), "extraKey" to StringValue("$(data.User[NON_EXISTENT].extraKey)")))

            val resolvedValue = pattern.resolveSubstitutions(substitution, valueToBeResolved, Resolver()).value
            assertThat(resolvedValue).isEqualTo(JSONObjectValue(mapOf("name" to StringValue("JohnDoe"), "extraKey" to StringValue("extraValue"))))
        }

        private fun substitutionWithData(valueMap: Map<String, Value>): Substitution {
            return SubstitutionImpl.from(
                HttpRequest(path = "/"),
                HttpRequest(path = "/"),
                JSONObjectValue(valueMap),
                Resolver()
            )
        }
    }

    @Nested
    inner class FixValueTests {
        @Test
        fun `should generate if the value does not match the type expected json-object`() {
            val pattern = parsedPattern("""
            {
                "topLevelKey": "(string)",
                "topLevelOptionalKey?": "(number)",
                "nested": {
                    "nestedKey": "(date)",
                    "nestedOptionalKey?": "(boolean)"
                }
            }
            """.trimIndent(), typeAlias = "(Test)")
            val patternDictionary = """
            Test:
                topLevelKey: Fixed
                nested:
                    nestedKey: 2025-01-01
            """.trimIndent().let(Dictionary::fromYaml)

            val invalidValue = JSONArrayValue(emptyList())
            val fixedValue = pattern.fixValue(invalidValue, Resolver(dictionary = patternDictionary))
            println(fixedValue.toStringLiteral())

            assertThat(fixedValue.toStringLiteral()).isEqualTo("""
            {
                "topLevelKey": "Fixed",
                "nested": {
                    "nestedKey": "2025-01-01"
                }
            }
            """.trimIndent())
        }

        @Test
        fun `should be able to fix simple invalid values in an json object`() {
            val pattern = parsedPattern("""
            {
                "topLevelKey": "(email)",
                "topLevelOptionalKey?": "(number)",
                "nested": {
                    "nestedKey": "(date)",
                    "nestedOptionalKey?": "(boolean)"
                }
            }
            """.trimIndent(), typeAlias = "(Test)")
            val patternDictionary = """
            Test:
                topLevelKey: fixed@specmatic.io
                nested:
                    nestedOptionalKey: true
            """.trimIndent().let(Dictionary::fromYaml)

            val invalidValue = parsedValue("""
            {
                "topLevelKey": 10,
                "topLevelOptionalKey": 10,
                "nested": {
                    "nestedKey": "2025-01-01",
                    "nestedOptionalKey": "no"
                }
            }
            """.trimIndent())
            val fixedValue = pattern.fixValue(invalidValue, Resolver(dictionary = patternDictionary))
            println(fixedValue.toStringLiteral())

            assertThat(fixedValue).isEqualTo(parsedValue("""
            {
                "topLevelKey": "fixed@specmatic.io",
                "topLevelOptionalKey": 10,
                "nested": {
                    "nestedKey": "2025-01-01",
                    "nestedOptionalKey": true
                }
            }
            """.trimIndent()))
        }

        @Test
        fun `should be able to fix invalid values with missing mandatory keys`() {
            val pattern = parsedPattern("""
            {
                "topLevelKey": "(string)",
                "topLevelOptionalKey?": "(number)",
                "nested": {
                    "nestedKey": "(date)",
                    "nestedOptionalKey?": "(boolean)"
                }
            }
            """.trimIndent(), typeAlias = "(Test)")
            val patternDictionary = """
            Test:
                topLevelKey: Fixed
                nested:
                    nestedKey: 2025-01-01
                    nestedOptionalKey: true
            """.trimIndent().let(Dictionary::fromYaml)

            val invalidValue = parsedValue("""
            {
                "topLevelOptionalKey": 10,
                "nested": {
                    "nestedOptionalKey": "no"
                }
            }
            """.trimIndent())
            val fixedValue = pattern.fixValue(invalidValue, Resolver(dictionary = patternDictionary))
            println(fixedValue.toStringLiteral())

            assertThat(fixedValue).isEqualTo(parsedValue("""
            {
                "topLevelKey": "Fixed",
                "topLevelOptionalKey": 10,
                "nested": {
                    "nestedKey": "2025-01-01",
                    "nestedOptionalKey": true
                }
            }
            """.trimIndent()))
        }

        @Test
        fun `should not add missing optional keys`() {
            val pattern = parsedPattern("""
            {
                "topLevelKey": "(string)",
                "topLevelOptionalKey?": "(number)",
                "nested": {
                    "nestedKey": "(date)",
                    "nestedOptionalKey?": "(boolean)"
                }
            }
            """.trimIndent(), typeAlias = "(Test)")

            val validValue = parsedValue("""
            {
                "topLevelKey": "Fixed",
                "nested": {
                    "nestedKey": "2025-01-01"
                }
            }
            """.trimIndent())
            val fixedValue = pattern.fixValue(validValue, Resolver())
            println(fixedValue.toStringLiteral())

            assertThat(fixedValue).isEqualTo(parsedValue("""
            {
                "topLevelKey": "Fixed",
                "nested": {
                    "nestedKey": "2025-01-01"
                }
            }
            """.trimIndent()))
        }

        @Test
        fun `should not add keys again when the pattern is cycling with avoidable recursion when allPatternsMandatory is set`() {
            val pattern = parsedPattern("""
            {
                "topLevelKey": "(string)",
                "topLevelOptionalKey?": "(number)",
                "nested?": "(Test)"
            }
            """.trimIndent(), typeAlias = "(Test)")
            val patternDictionary = """
            Test:
                topLevelKey: Fixed
                topLevelOptionalKey: 999
            """.trimIndent().let(Dictionary::fromYaml)

            val value = parsedValue("""
            {
                "topLevelOptionalKey": 999
            }
            """.trimIndent())
            val fixedValue = pattern.fixValue(
                value,
                Resolver(newPatterns = mapOf("(Test)" to pattern), dictionary = patternDictionary).withAllPatternsAsMandatory()
            )
            println(fixedValue.toStringLiteral())

            assertThat(fixedValue).isEqualTo(parsedValue("""
            {
                "topLevelKey": "Fixed",
                "topLevelOptionalKey": 999,
                "nested": {
                    "topLevelKey": "Fixed",
                    "topLevelOptionalKey": 999
                }
            }
            """.trimIndent()))
        }

        @Test
        fun `should throw an exception when there is an unavoidable cyclic reference`() {
            val pattern = parsedPattern("""
            {
                "topLevelKey": "(string)",
                "topLevelOptionalKey?": "(number)",
                "nested": "(Test)"
            }
            """.trimIndent(), typeAlias = "(Test)")
            val patternDictionary = """
            Test:
                topLevelKey: Fixed
                topLevelOptionalKey: 999
            """.trimIndent().let(Dictionary::fromYaml)
            val value = parsedValue("""
            {
                "topLevelOptionalKey": 999
            }
            """.trimIndent())

            val resolver = Resolver(newPatterns = mapOf("(Test)" to pattern), dictionary = patternDictionary)
            val exception = assertThrows<ContractException> { pattern.fixValue(value, resolver) }

            println(exception.report())
            assertThat(exception.failure().reportString()).isEqualToNormalizingWhitespace("""
            >> nested.nested.topLevelKey
            Invalid pattern cycle: Test, Test, Test
            """.trimIndent())
        }

        @Test
        fun `should throw an exception when there is an unavoidable two-level cyclic reference`() {
            val testPattern = parsedPattern("""
            {
                "toTest2": "(Test2)"
            }
            """.trimIndent(), typeAlias = "(Test)")

            val test2Pattern = parsedPattern("""
            {
                "toTest": "(Test)"
            }
            """.trimIndent(), typeAlias = "(Test2)")

            val value = parsedValue("""
            {
                "topLevelOptionalKey": 999
            }
            """.trimIndent())

            val resolver = Resolver(newPatterns = mapOf("(Test)" to testPattern, "(Test2)" to test2Pattern))
            val exception = assertThrows<ContractException> { testPattern.fixValue(value, resolver) }

            println(exception.report())
            assertThat(exception.failure().reportString()).isEqualToNormalizingWhitespace("""
            >> toTest2.toTest.toTest2.toTest.toTest2
            Invalid pattern cycle: Test, Test2, Test, Test2, Test
            """.trimIndent())
        }

        @Test
        fun `should allow extra key-value pairs when unexpectedKeyCheck is IgnoreUnexpectedKeys`() {
            val pattern = parsedPattern("""
            {
                "topLevelKey": "(string)",
                "topLevelOptionalKey?": "(number)"
            }
            """.trimIndent(), typeAlias = "(Test)")
            val value = parsedValue("""
            {
                "topLevelKey": "TODO",
                "topLevelOptionalKey": 999,
                "extraKey": "extraValue"
            }
            """.trimIndent())

            val fixedValue = pattern.fixValue(value, Resolver().withUnexpectedKeyCheck(IgnoreUnexpectedKeys))
            println(fixedValue)

            assertThat(fixedValue).isNotNull
            assertThat(fixedValue).isEqualTo(value)
        }

        @Test
        fun `should not allow extra key-value pairs when unexpectedKeyCheck is ValidateUnexpectedKeys`() {
            val pattern = parsedPattern("""
            {
                "topLevelKey": "(string)",
                "topLevelOptionalKey?": "(number)"
            }
            """.trimIndent(), typeAlias = "(Test)")
            val value = parsedValue("""
            {
                "topLevelKey": "TODO",
                "topLevelOptionalKey": 999,
                "extraKey": "extraValue"
            }
            """.trimIndent())

            val fixedValue = pattern.fixValue(value, Resolver().withUnexpectedKeyCheck(ValidateUnexpectedKeys))
            println(fixedValue)

            assertThat(fixedValue).isNotNull
            assertThat(fixedValue).isEqualTo(JSONObjectValue(mapOf(
                "topLevelKey" to StringValue("TODO"),
                "topLevelOptionalKey" to NumberValue(999)
            )))
        }

        @Test
        fun `the value generated by fix value should be the same of generate when cycling patterns are involved`() {
            val patternA = JSONObjectPattern(mapOf(
                "patternB" to DeferredPattern("(B)"),
                "prop" to StringPattern()
            ), typeAlias = "(A)")
            val patternB = JSONObjectPattern(mapOf(
                "patternA?" to DeferredPattern("(A)"),
                "prop" to StringPattern()
            ), typeAlias = "(B)")

            val resolver = Resolver(
                newPatterns = mapOf("(A)" to patternA, "(B)" to patternB),
                dictionary = "(string): TODO".let(Dictionary::fromYaml)
            ).withAllPatternsAsMandatory()

            val generatedValue = patternA.generate(resolver)
            println(generatedValue.toStringLiteral())

            val fixedValue = patternA.fixValue(JSONObjectValue(), resolver)
            println(fixedValue.toStringLiteral())

            assertThat(fixedValue).isEqualTo(generatedValue)
        }

        @Test
        fun `should retain pattern token if it matches when resolver is in mock mode`() {
            val pattern = JSONObjectPattern(mapOf("number" to NumberPattern(), "string" to StringPattern()), typeAlias = "(Test)")
            val resolver = Resolver(newPatterns = mapOf("(Test)" to pattern), mockMode = true)
            val validValues = listOf(
                StringValue("(Test)"),
                JSONObjectValue(mapOf("number" to StringValue("(number)"), "string" to StringValue("(string)")))
            )

            assertThat(validValues).allSatisfy {
                val fixedValue = pattern.fixValue(it, resolver)
                println(fixedValue.toStringLiteral())
                assertThat(fixedValue).isEqualTo(it)
            }
        }

        @Test
        fun `should generate value when pattern token does not match when resolver is in mock mode`() {
            val pattern = JSONObjectPattern(mapOf("number" to NumberPattern(), "email" to EmailPattern()))
            val resolver = Resolver(
                mockMode = true, newPatterns = mapOf("(Test)" to pattern),
                dictionary = "{ (number): 999, (email): fixed@specmatic.io }".let(Dictionary::fromYaml)
            )
            val invalidValues = listOf(
                StringValue("(string)"),
                JSONObjectValue(mapOf("number" to StringValue("(string)"), "email" to NumberValue(999)))
            )

            assertThat(invalidValues).allSatisfy {
                val fixedValue = pattern.fixValue(it, resolver)
                println(fixedValue.toStringLiteral())
                assertThat(fixedValue).isEqualTo(JSONObjectValue(mapOf(
                    "number" to NumberValue(999), "email" to StringValue("fixed@specmatic.io"))
                ))
            }
        }

        @Test
        fun `should generate values even if pattern token matches but resolver is not in mock mode`() {
            val pattern = JSONObjectPattern(mapOf("number" to NumberPattern(), "email" to EmailPattern()), typeAlias = "(Test)")
            val resolver = Resolver(
                newPatterns = mapOf("(Test)" to pattern),
                dictionary = "{ (number): 999, (email): fixed@specmatic.io }".let(Dictionary::fromYaml)
            )
            val values = listOf(
                StringValue("(Test)"),
                JSONObjectValue(mapOf("number" to StringValue("(number)"), "email" to NumberValue(999)))
            )

            assertThat(values).allSatisfy {
                val fixedValue = pattern.fixValue(it, resolver)
                println(fixedValue.toStringLiteral())
                assertThat(fixedValue).isEqualTo(JSONObjectValue(mapOf(
                    "number" to NumberValue(999), "email" to StringValue("fixed@specmatic.io"))
                ))
            }
        }

        @Test
        fun `should not remove extra keys when additionalProperties is FreeForm`() {
            val pattern = JSONObjectPattern(
                mapOf("name" to StringPattern(), "age" to NumberPattern()),
                additionalProperties = AdditionalProperties.FreeForm
            )
            val value = JSONObjectValue(mapOf(
                "name" to StringValue("John"),
                "age" to StringValue("Ten"),
                "extraKey" to StringValue("extraValue")
            ))
            val fixedValue = pattern.fixValue(value, Resolver(dictionary = "(number): 999".let(Dictionary::fromYaml)))

            assertThat(fixedValue).isInstanceOf(JSONObjectValue::class.java)
            fixedValue as JSONObjectValue
            assertThat(fixedValue.jsonObject).isEqualTo(mapOf(
                "name" to StringValue("John"),
                "age" to NumberValue(999),
                "extraKey" to StringValue("extraValue")
            ))
        }

        @Test
        fun `should fix invalid values of extra keys when additionalProperties is patternConstrained with scalar`() {
            val pattern = JSONObjectPattern(
                mapOf("name" to StringPattern(), "age" to NumberPattern()),
                additionalProperties = AdditionalProperties.PatternConstrained(NumberPattern())
            )
            val value = JSONObjectValue(mapOf(
                "name" to StringValue("John"),
                "age" to StringValue("Ten"),
                "extraKey" to StringValue("extraValue")
            ))
            val dictionary = "(number): 999".let(Dictionary::fromYaml)
            val fixedValue = pattern.fixValue(value, Resolver(dictionary = dictionary))

            assertThat(fixedValue).isInstanceOf(JSONObjectValue::class.java)
            fixedValue as JSONObjectValue
            assertThat(fixedValue.jsonObject).isEqualTo(mapOf(
                "name" to StringValue("John"),
                "age" to NumberValue(999),
                "extraKey" to NumberValue(999)
            ))
        }

        @Test
        fun `should fix invalid values of extra keys when additionalProperties is patternConstrained with complex`() {
            val additionalProperties = AdditionalProperties.PatternConstrained(
                AnyPattern(pattern = listOf(
                    JSONObjectPattern(mapOf("values" to NumberPattern())),
                    ListPattern(NumberPattern())
                ), extensions = emptyMap()
                )
            )
            val pattern = JSONObjectPattern(
                mapOf("name" to StringPattern(), "age" to NumberPattern()),
                additionalProperties = additionalProperties
            )
            val value = JSONObjectValue(mapOf(
                "name" to StringValue("John"),
                "age" to StringValue("Ten"),
                "extraKey" to StringValue("extraValue")
            ))
            val dictionary = "(number): 999".let(Dictionary::fromYaml)
            val fixedValue = pattern.fixValue(value, Resolver(dictionary = dictionary))
            println(fixedValue.toStringLiteral())

            assertThat(fixedValue).isInstanceOf(JSONObjectValue::class.java)
            fixedValue as JSONObjectValue
            assertThat(fixedValue.jsonObject["name"]).isEqualTo(StringValue("John"))
            assertThat(fixedValue.jsonObject["age"]).isEqualTo(NumberValue(999))
            assertThat(fixedValue.jsonObject["extraKey"]).satisfiesAnyOf(
                {
                    assertThat(it).isInstanceOf(JSONObjectValue::class.java); it as JSONObjectValue
                    assertThat(it.jsonObject).isEqualTo(mapOf("values" to NumberValue(999)))
                },
                {
                    assertThat(it).isInstanceOf(JSONArrayValue::class.java); it as JSONArrayValue
                    assertThat(it.list).containsOnly(NumberValue(999))
                }
            )
        }

        @Test
        fun `should not add missing mandatory keys when resolver is set to partial`() {
            val pattern = JSONObjectPattern(mapOf("number" to NumberPattern(), "string" to StringPattern()), typeAlias = "(Test)")
            val resolver = Resolver(
                dictionary = "{ (number): 999, (string): TODO }".let(Dictionary::fromYaml)
            ).partializeKeyCheck()
            val partialInvalidValue = JSONObjectValue(mapOf("number" to StringValue("(string)")))
            val fixedValue = pattern.fixValue(partialInvalidValue, resolver)

            assertThat(fixedValue).isEqualTo(JSONObjectValue(mapOf("number" to NumberValue(999))))
        }

        @Test
        fun `should fix with nearest matching key if fuzzyMatching is enabled instead of new-value`() {
            val pattern = parsedPattern("""
            {
                "topLevelKey": "(string)",
                "topLevelOptionalKey?": "(number)",
                "nested": {
                    "nestedKey": "(date)",
                    "nestedOptionalKey?": "(boolean)"
                }
            }
            """.trimIndent(), typeAlias = "(Test)")

            val invalidValue = parsedValue("""
            {
                "topLvelKey": "Value",
                "topLvelOptionKey": 10,
                "nested": {
                    "nstedKey": "2025-01-01",
                    "nestdOptonalKey": false
                }
            }
            """.trimIndent())
            val keyErrorCheck = FuzzyKeyCheck(unexpectedKeyCheck = ValidateUnexpectedKeys)
            val fixedValue = pattern.fixValue(invalidValue, Resolver(findKeyErrorCheck = keyErrorCheck))

            assertThat(fixedValue).isEqualTo(parsedValue("""
            {
                "topLevelKey": "Value",
                "topLevelOptionalKey": 10,
                "nested": {
                    "nestedKey": "2025-01-01",
                    "nestedOptionalKey": false
                }
            }
            """.trimIndent()))
        }

        @Test
        fun `should not fix with nearest matching key if fuzzyMatching is disabled`() {
            val pattern = parsedPattern("""
            {
                "topLevelKey": "(string)",
                "topLevelOptionalKey?": "(number)",
                "nested": {
                    "nestedKey": "(date)",
                    "nestedOptionalKey?": "(boolean)"
                }
            }
            """.trimIndent(), typeAlias = "(Test)")

            val invalidValue = parsedValue("""
            {
                "topLvelKey": "Value",
                "topLvelOptionKey": 10,
                "nested": {
                    "nstedKey": "2025-01-01",
                    "nestdOptonalKey": false
                }
            }
            """.trimIndent())
            val keyErrorCheck = DefaultKeyCheckImpl(unexpectedKeyCheck = ValidateUnexpectedKeys)
            val fixedValue = pattern.fixValue(invalidValue, Resolver(findKeyErrorCheck = keyErrorCheck))

            assertThat(fixedValue).isNotEqualTo(parsedValue("""
            {
                "topLevelKey": "Value",
                "topLevelOptionalKey": 10,
                "nested": {
                    "nestedKey": "2025-01-01",
                    "nestedOptionalKey": false
                }
            }
            """.trimIndent()))
        }
    }

    @Test
    fun `should be able to resolve substitutions for an object with no properties`() {
        val pattern = JSONObjectPattern(emptyMap())
        val request = HttpRequest("GET", "/")
        val substitution = SubstitutionImpl.from(request, request, JSONObjectValue(emptyMap()), Resolver())

        val originalJson = parsedJSONObject("""{"Hello": "world"}""")
        val jsonAfterSubstitutions = pattern.resolveSubstitutions(substitution, originalJson, Resolver()).value

        assertThat(jsonAfterSubstitutions).isEqualTo(originalJson)

    }

    @Nested
    inner class ResolveSubstitutionsTests {
        @Test
        fun `should use dictionary value for unresolved top level field`() {
            val pattern = JSONObjectPattern(pattern = mapOf("id" to NumberPattern()), typeAlias = "(Person)")
            val resolver = Resolver(
                newPatterns = mapOf("(Person)" to pattern),
                dictionary = Dictionary.fromYaml("Person: { id: 123 }")
            )

            val valueToBeResolved = JSONObjectValue(mapOf("id" to StringValue("$(missing-id)")))
            val resolvedValue = pattern.resolveSubstitutions(SubstitutionImpl.empty(), valueToBeResolved, resolver).value
            assertThat(resolvedValue).isEqualTo(JSONObjectValue(mapOf("id" to NumberValue(123))))
        }

        @Test
        fun `should use dictionary value from star entry for unresolved top level field when pattern has no typeAlias`() {
            val pattern = JSONObjectPattern(pattern = mapOf("id" to NumberPattern()))
            val resolver = Resolver(dictionary = Dictionary.fromYaml("'*': { id: 321 }"))

            val valueToBeResolved = JSONObjectValue(mapOf("id" to StringValue("$(missing-id)")))
            val resolvedValue = pattern.resolveSubstitutions(SubstitutionImpl.empty(), valueToBeResolved, resolver).value
            assertThat(resolvedValue).isEqualTo(JSONObjectValue(mapOf("id" to NumberValue(321))))
        }

        @Test
        fun `should use dictionary values for unresolved nested fields and sibling keys`() {
            val pattern = JSONObjectPattern(
                typeAlias = "(Person)",
                pattern = mapOf(
                    "status" to StringPattern(),
                    "name" to JSONObjectPattern(mapOf("first_name" to StringPattern(), "last_name" to StringPattern()))
                ),
            )

            val resolver = Resolver(
                newPatterns = mapOf("(Person)" to pattern),
                dictionary = Dictionary.fromYaml("""
                Person:
                  name:
                    first_name: Jane
                    last_name: Doe
                  status: active
                """.trimIndent())
            )

            val valueToBeResolved = parsedJSONObject("""
            {
              "name": {
                "first_name": "$(missing-first-name)",
                "last_name": "$(missing-last-name)"
              },
              "status": "$(missing-status)"
            }
            """.trimIndent())

            val resolvedValue = pattern.resolveSubstitutions(SubstitutionImpl.empty(), valueToBeResolved, resolver).value

            assertThat(resolvedValue).isEqualTo(
                parsedJSONObject("""
                {
                  "name": {
                    "first_name": "Jane",
                    "last_name": "Doe"
                  },
                  "status": "active"
                }
                """.trimIndent())
            )
        }

        @Test
        fun `should use dictionary values for unresolved lookup`() {
            val addressPattern = JSONObjectPattern(
                pattern = mapOf("street" to StringPattern()),
                typeAlias = "(Address)"
            )

            val resolver = Resolver(
                newPatterns = mapOf("(Address)" to addressPattern),
                dictionary = Dictionary.fromYaml("Address: { street: Baker Street }")
            )

            val valueToBeResolved = StringValue(""""$(missing-street)"""")
            val resolvedValue = addressPattern.resolveSubstitutions(SubstitutionImpl.empty(), valueToBeResolved, resolver).value
            assertThat(resolvedValue).isEqualTo(parsedJSONObject("""{"street": "Baker Street"}"""))
        }
    }

    @Nested
    inner class FillInTheBlanksTests {

        @Test
        fun `should fill in missing mandatory keys and pattern tokens using dictionary`() {
            val jsonObjectPattern = JSONObjectPattern(mapOf("id" to NumberPattern(), "name" to StringPattern()), typeAlias="Test")
            val jsonObject = JSONObjectValue(mapOf("name" to StringValue("(string)")))
            val dictionary = "Test: { id: 123, name: John Doe }".let(Dictionary::fromYaml)
            val resolver = Resolver(dictionary = dictionary)

            val filledJsonObject = jsonObjectPattern.fillInTheBlanks(jsonObject, resolver).value as JSONObjectValue
            assertThat(filledJsonObject.jsonObject).isEqualTo(
                mapOf("id" to NumberValue(123), "name" to StringValue("John Doe"))
            )
        }

        @Test
        fun `should complain if pattern token does not match the underlying nested pattern`() {
            val jsonObjectPattern = JSONObjectPattern(mapOf("name" to StringPattern()))
            val jsonObject = JSONObjectValue(mapOf("name" to StringValue("(number)")))
            val resolver = Resolver()

            val result = jsonObjectPattern.fillInTheBlanks(jsonObject, resolver)
            assertThat(result).isInstanceOf(HasFailure::class.java); result as HasFailure
            assertThat(result.failure.reportString()).isEqualToNormalizingWhitespace(toViolationReportString(
                breadCrumb = "name",
                details = "Expected string, actual was number",
                StandardRuleViolation.TYPE_MISMATCH
            ))
        }

        @Test
        fun `should handle any-value pattern token as a special case`() {
            val jsonObjectPattern = JSONObjectPattern(mapOf("name" to StringPattern()), typeAlias="Test")
            val jsonObject = JSONObjectValue(mapOf("name" to StringValue("(anyvalue)")))
            val dictionary = "Test: { name: John Doe }".let(Dictionary::fromYaml)
            val resolver = Resolver(dictionary = dictionary)

            val filledJsonObject = jsonObjectPattern.fillInTheBlanks(jsonObject, resolver).value as JSONObjectValue
            assertThat(filledJsonObject.jsonObject).isEqualTo(mapOf("name" to StringValue("John Doe")))
        }

        @Test
        fun `should generate a new value if supplied value is pattern token`() {
            val jsonObjectPattern = JSONObjectPattern(mapOf("id" to NumberPattern(), "name" to StringPattern()), typeAlias="Test")
            val jsonObject = StringValue("(Test)")
            val dictionary = "Test: { id: 123, name: John Doe }".let(Dictionary::fromYaml)
            val resolver = Resolver(dictionary = dictionary, newPatterns = mapOf("(Test)" to jsonObjectPattern))

            val filledJsonObject = jsonObjectPattern.fillInTheBlanks(jsonObject, resolver).value as JSONObjectValue
            assertThat(filledJsonObject.jsonObject).isEqualTo(
                mapOf("id" to NumberValue(123), "name" to StringValue("John Doe"))
            )
        }

        @Test
        fun `should result in failure when pattern token does not match pattern itself`() {
            val jsonObjectPattern = JSONObjectPattern(mapOf("id" to NumberPattern(), "name" to StringPattern()), typeAlias="Test")
            val invalidPatterns = listOf(
                ListPattern(StringPattern(), typeAlias = "(Test)"),
                JSONObjectPattern(mapOf("id" to NumberPattern()), typeAlias = "(Test)"),
                StringPattern()
            )

            assertThat(invalidPatterns).allSatisfy {
                val resolver = Resolver(newPatterns = mapOf("(Test)" to it))
                val value = StringValue("(Test)")
                val result = jsonObjectPattern.fillInTheBlanks(value, resolver)

                assertThat(result).isInstanceOf(HasFailure::class.java); result as HasFailure
                assertThat(result.failure.reportString()).satisfiesAnyOf(
                    { report -> assertThat(report).containsIgnoringWhitespaces("Expected json type") },
                    { report -> assertThat(report).containsIgnoringWhitespaces("Expected property \"name\" was missing") },
                )
            }
        }

        @Test
        fun `should generate missing optional keys when allPatternsMandatory is set`() {
            val jsonObjectPattern = JSONObjectPattern(mapOf("id" to NumberPattern(), "name?" to StringPattern()), typeAlias="Test")
            val jsonObject = JSONObjectValue(mapOf("id" to NumberValue(123)))
            val dictionary = "Test: { name: John Doe }".let(Dictionary::fromYaml)
            val resolver = Resolver(dictionary = dictionary).withAllPatternsAsMandatory()

            val filledJsonObject = jsonObjectPattern.fillInTheBlanks(jsonObject, resolver).value as JSONObjectValue
            assertThat(filledJsonObject.jsonObject).isEqualTo(
                mapOf("id" to NumberValue(123), "name" to StringValue("John Doe"))
            )
        }

        @Test
        fun `should not generate missing mandatory keys when resolver is set to negative`() {
            val jsonObjectPattern = JSONObjectPattern(mapOf("id" to NumberPattern(), "name?" to StringPattern()), typeAlias="Test")
            val jsonObject = JSONObjectValue(mapOf("name" to StringValue("John Doe")))
            val resolver = Resolver(isNegative = true)

            val filledJsonObject = jsonObjectPattern.fillInTheBlanks(jsonObject, resolver).value as JSONObjectValue
            assertThat(filledJsonObject.jsonObject).isEqualTo(mapOf("name" to StringValue("John Doe")))
        }

        @Test
        fun `should fill in the blanks if value is any-value of json-object when resolver is negative`() {
            val jsonObjectPattern = JSONObjectPattern(mapOf("id" to NumberPattern(), "name" to StringPattern()), typeAlias="Test")
            val dictionary = "Test: { id: 123, name: John Doe }".let(Dictionary::fromYaml)
            val resolver = Resolver(dictionary = dictionary, newPatterns = mapOf("(Test)" to jsonObjectPattern), isNegative = true)
            val values = listOf(
                StringValue("(anyvalue)"),
                StringValue("(Test)"),
                JSONObjectValue(mapOf("id" to StringValue("(number)"))),
                JSONObjectValue(mapOf("name" to StringValue("(anyvalue)"))),
            )

            assertThat(values).allSatisfy {
                val filledJsonObject = jsonObjectPattern.fillInTheBlanks(it, resolver).value as JSONObjectValue
                assertThat(filledJsonObject.jsonObject).satisfiesAnyOf(
                    { jsonObject -> assertThat(jsonObject).isEqualTo(mapOf("id" to NumberValue(123), "name" to StringValue("John Doe"))) },
                    { jsonObject -> assertThat(jsonObject).isEqualTo(mapOf("id" to NumberValue(123))) },
                    { jsonObject -> assertThat(jsonObject).isEqualTo(mapOf("name" to StringValue("John Doe"))) },
                )
            }
        }

        @Test
        fun `should allow extra keys when extensible-schema or resolver is negative`() {
            val jsonObjectPattern = JSONObjectPattern(mapOf("id" to NumberPattern()), typeAlias="Test")
            val dictionary = "{ Test: { id: 123 }, (string): ExtraValue }".let(Dictionary::fromYaml)

            val jsonObject = JSONObjectValue(mapOf("id" to StringValue("(number)"), "extraKey" to StringValue("(string)")))
            val resolvers = listOf(
                Resolver(dictionary = dictionary, isNegative = true),
                Resolver(dictionary = dictionary).withUnexpectedKeyCheck(IgnoreUnexpectedKeys)
            )

            assertThat(resolvers).allSatisfy {
                val filledJsonObject = jsonObjectPattern.fillInTheBlanks(jsonObject, it).value as JSONObjectValue
                assertThat(filledJsonObject.jsonObject).isEqualTo(
                    mapOf("id" to NumberValue(123), "extraKey" to StringValue("ExtraValue"))
                )
            }
        }

        @Test
        fun `should allow invalid pattern tokens when resolver is negative`() {
            val jsonObjectPattern = JSONObjectPattern(mapOf("id" to NumberPattern(), "name" to StringPattern()), typeAlias="Test")
            val invalidPatterns = listOf(
                ListPattern(StringPattern(), typeAlias = "(Test)"),
                JSONObjectPattern(mapOf("id" to NumberPattern()), typeAlias = "(Test)"),
                StringPattern()
            )

            assertThat(invalidPatterns).allSatisfy {
                val resolver = Resolver(newPatterns = mapOf("(Test)" to it), isNegative = true)
                val value = StringValue("(Test)")
                val result = jsonObjectPattern.fillInTheBlanks(value, resolver)

                assertThat(result).isInstanceOf(HasValue::class.java); result as HasValue
                println(result.value)
            }
        }

        @Test
        fun `should work with additional patterns`() {
            val jsonObjectPattern = JSONObjectPattern(
                pattern = mapOf("key-in-pattern" to ExactValuePattern(StringValue("some string value"))),
                additionalProperties = AdditionalProperties.FreeForm,
                typeAlias = "(Test)"
            )
            val validValue = parsedJSONObject("""{
            "field1": "foo",
            "field2": 123,
            "field3": true,
            "field4": null,
            "field5": [1, 2, 3],
            "field6": {
                "field7": "bar"
            }
            }""".trimIndent())
            val actualFilledInValue =
                jsonObjectPattern.fillInTheBlanks(validValue, Resolver()).value as JSONObjectValue

            val expectedFilledInValue = validValue.addEntry("key-in-pattern", "some string value")

            assertThat(actualFilledInValue).isEqualTo(expectedFilledInValue)
        }
    }

    companion object {
        @JvmStatic
        fun additionalPropertiesProvider(): Stream<AdditionalProperties> {
            return Stream.of(
                AdditionalProperties.FreeForm,
                AdditionalProperties.PatternConstrained(StringPattern()),
                AdditionalProperties.NoAdditionalProperties
            )
        }
    }

    @Nested
    inner class CalculatePathTests {
        @Test
        fun `calculatePath should return empty set for non-JSONObjectValue input`() {
            val pattern = JSONObjectPattern(mapOf("field" to StringPattern()))
            val value = StringValue("not an object")
            val resolver = Resolver()

            val paths = pattern.calculatePath(value, resolver)

            assertThat(paths).isEmpty()
        }

        @Test
        fun `calculatePath should return empty set for object without AnyPatterns`() {
            val pattern = JSONObjectPattern(mapOf("field" to StringPattern()))
            val value = JSONObjectValue(mapOf("field" to StringValue("test")))
            val resolver = Resolver()

            val paths = pattern.calculatePath(value, resolver)

            assertThat(paths).isEmpty()
        }

        @Test
        fun `calculatePath should find AnyPattern in object field`() {
            val pattern = JSONObjectPattern(
                mapOf("data" to AnyPattern(listOf(StringPattern()), extensions = emptyMap())),
                typeAlias = "(TestObject)"
            )
            val value = JSONObjectValue(mapOf("data" to StringValue("test")))
            val resolver = Resolver()

            val paths = pattern.calculatePath(value, resolver)

            assertThat(paths).containsExactly("{TestObject}.data{string}")
        }

        @Test
        fun `calculatePath should handle nested JSONObjectPattern`() {
            val nestedPattern = JSONObjectPattern(
                mapOf("nested" to AnyPattern(listOf(NumberPattern()), extensions = emptyMap())),
                typeAlias = "(NestedObject)"
            )
            val pattern = JSONObjectPattern(
                mapOf("outer" to nestedPattern),
                typeAlias = "(OuterObject)"
            )
            val value = JSONObjectValue(mapOf(
                "outer" to JSONObjectValue(mapOf("nested" to NumberValue(42)))
            ))
            val resolver = Resolver()

            val paths = pattern.calculatePath(value, resolver)

            assertThat(paths).containsExactly("{OuterObject}.outer{NestedObject}.nested{number}")
        }

        @Test
        fun `calculatePath should handle array patterns`() {
            val pattern = JSONObjectPattern(
                mapOf("items" to ListPattern(AnyPattern(listOf(StringPattern()), extensions = emptyMap()))),
                typeAlias = "(ArrayContainer)"
            )
            val value = JSONObjectValue(mapOf(
                "items" to JSONArrayValue(listOf(StringValue("item1"), StringValue("item2")))
            ))
            val resolver = Resolver()

            val paths = pattern.calculatePath(value, resolver)

            assertThat(paths).containsExactlyInAnyOrder(
                "{ArrayContainer}.items[0]{string}",
                "{ArrayContainer}.items[1]{string}"
            )
        }

        @Test
        fun `calculatePath should handle JSONArrayPattern`() {
            val pattern = JSONObjectPattern(
                mapOf("array" to JSONArrayPattern(listOf(AnyPattern(listOf(NumberPattern()), extensions = emptyMap())))),
                typeAlias = "(JsonArrayContainer)"
            )
            val value = JSONObjectValue(mapOf(
                "array" to JSONArrayValue(listOf(NumberValue(1), NumberValue(2)))
            ))
            val resolver = Resolver()

            val paths = pattern.calculatePath(value, resolver)

            assertThat(paths).containsExactlyInAnyOrder(
                "{JsonArrayContainer}.array[0]{number}",
                "{JsonArrayContainer}.array[1]{number}"
            )
        }

        @Test
        fun `calculatePath should handle object without typeAlias`() {
            val pattern = JSONObjectPattern(mapOf("data" to AnyPattern(listOf(StringPattern()), extensions = emptyMap())))
            val value = JSONObjectValue(mapOf("data" to StringValue("test")))
            val resolver = Resolver()

            val paths = pattern.calculatePath(value, resolver)

            assertThat(paths).containsExactly("data{string}")
        }

        @Test
        fun `calculatePath should handle multiple AnyPattern fields`() {
            val pattern = JSONObjectPattern(
                mapOf(
                    "field1" to AnyPattern(listOf(StringPattern()), extensions = emptyMap()),
                    "field2" to AnyPattern(listOf(NumberPattern()), extensions = emptyMap()),
                    "field3" to StringPattern()
                ),
                typeAlias = "(MultiFieldObject)"
            )
            val value = JSONObjectValue(mapOf(
                "field1" to StringValue("test"),
                "field2" to NumberValue(42),
                "field3" to StringValue("regular")
            ))
            val resolver = Resolver()

            val paths = pattern.calculatePath(value, resolver)

            assertThat(paths).containsExactlyInAnyOrder(
                "{MultiFieldObject}.field1{string}",
                "{MultiFieldObject}.field2{number}"
            )
        }

        @Test
        fun `calculatePath should handle deeply nested structures`() {
            val level3Pattern = JSONObjectPattern(
                mapOf("level3" to AnyPattern(listOf(BooleanPattern()), extensions = emptyMap())),
                typeAlias = "(Level3)"
            )
            val level2Pattern = JSONObjectPattern(
                mapOf("level2" to level3Pattern),
                typeAlias = "(Level2)"
            )
            val level1Pattern = JSONObjectPattern(
                mapOf("level1" to level2Pattern),
                typeAlias = "(Level1)"
            )
            val value = JSONObjectValue(mapOf(
                "level1" to JSONObjectValue(mapOf(
                    "level2" to JSONObjectValue(mapOf(
                        "level3" to BooleanValue(true)
                    ))
                ))
            ))
            val resolver = Resolver()

            val paths = level1Pattern.calculatePath(value, resolver)

            assertThat(paths).containsExactly("{Level1}.level1{Level2}.level2{Level3}.level3{boolean}")
        }

        @Test
        fun `calculatePath should handle empty object`() {
            val pattern =
                JSONObjectPattern(mapOf("data" to AnyPattern(listOf(StringPattern()), extensions = emptyMap())))
            val value = JSONObjectValue(emptyMap())
            val resolver = Resolver()

            val paths = pattern.calculatePath(value, resolver)

            assertThat(paths).isEmpty()
        }
    }
}
