package integration_tests

import integration_tests.PatternTestCase.Companion.multiVersionCase
import integration_tests.PatternTestCase.Companion.singleVersionCase
import integration_tests.CompositePatternTestCase.Companion.multiVersionCompositeCase
import integration_tests.CompositePatternTestCase.Companion.parseAndExtractCompositePatterns
import integration_tests.CompositePatternTestCase.Companion.singleVersionCompositeCase
import integration_tests.PatternTestCase.Companion.parseAndExtractPatterns
import io.specmatic.conversions.OpenApiSpecification
import io.specmatic.core.Resolver
import io.specmatic.core.Result
import io.specmatic.core.log.logger
import io.specmatic.core.pattern.AdditionalProperties
import io.specmatic.core.pattern.Base64StringPattern
import io.specmatic.core.pattern.BinaryPattern
import io.specmatic.core.pattern.BooleanPattern
import io.specmatic.core.pattern.DatePattern
import io.specmatic.core.pattern.DateTimePattern
import io.specmatic.core.pattern.EnumPattern
import io.specmatic.core.pattern.DeferredPattern
import io.specmatic.core.pattern.EmailPattern
import io.specmatic.core.pattern.ExactValuePattern
import io.specmatic.core.pattern.JSONObjectPattern
import io.specmatic.core.pattern.ListPattern
import io.specmatic.core.pattern.NumberPattern
import io.specmatic.core.pattern.Pattern
import io.specmatic.core.pattern.StringPattern
import io.specmatic.core.pattern.UUIDPattern
import io.specmatic.core.pattern.parsedValue
import io.specmatic.core.pattern.resolvedHop
import io.specmatic.core.pattern.withoutPatternDelimiters
import io.specmatic.core.utilities.toValue
import io.specmatic.core.utilities.yamlMapper
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Named
import org.junit.jupiter.api.TestInfo
import org.junit.jupiter.api.fail
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.Arguments
import org.junit.jupiter.params.provider.MethodSource
import java.util.stream.Stream

enum class OpenApiVersion(val value: String) {
    OAS30("3.0.0"),
    OAS31("3.1.0");

    companion object {
        fun allVersions(): Array<OpenApiVersion> = OpenApiVersion.entries.toTypedArray()
    }
}

data class PatternTestCase(val schema: Map<String, Any?>, val validate: (Pattern) -> Unit) {
    companion object {
        fun singleVersionCase(name: String, openApiVersion: OpenApiVersion, block: Builder.() -> Unit): List<Arguments> {
            val builder = Builder()
            builder.block()
            val testCase = builder.build()
            return listOf(Arguments.of(openApiVersion, Named.of(name, testCase)))
        }

        fun multiVersionCase(name: String, vararg versions: OpenApiVersion, block: Builder.() -> Unit): List<Arguments> {
            val builder = Builder()
            builder.block()
            val testCase = builder.build()
            return versions.map { version -> Arguments.of(version, Named.of(name, testCase)) }
        }

        fun parseAndExtractPatterns(openApiVersion: OpenApiVersion, cases: Map<String, PatternTestCase>): Map<String, Pattern> {
            val schemasMap = cases.mapValues { (_, case) -> case.schema }
            val root = mapOf(
                "openapi" to openApiVersion.value,
                "info" to mapOf("title" to "Test API", "version" to "1.0.0"),
                "components" to mapOf(
                    "schemas" to schemasMap
                )
            )

            val openApiYamlString = yamlMapper.writeValueAsString(root)
            logger.log(openApiYamlString)
            logger.boundary()

            val openApiSpecification = OpenApiSpecification.fromYAML(openApiYamlString, "TEST")
            return openApiSpecification.parseUnreferencedSchemas().mapKeys { withoutPatternDelimiters(it.key) }
        }
    }

    class Builder {
        var schema: Map<String, Any?> = emptyMap()
        private var validator: ((Pattern) -> Unit)? = null

        fun schema(init: MutableMap<String, Any?>.() -> Unit) {
            schema = mutableMapOf<String, Any?>().apply(init)
        }

        fun validate(block: (Pattern) -> Unit) {
            validator = block
        }

        fun build(): PatternTestCase {
            return PatternTestCase(schema = schema, validate = validator  ?: {})
        }
    }
}

data class CompositePatternTestCase(val schemas: Map<String, PatternTestCase>, val validate: (Map<String, Pattern>, Resolver) -> Unit) {
    companion object {
        fun singleVersionCompositeCase(name: String, openApiVersion: OpenApiVersion, block: CompositePatternTestCase.Builder.() -> Unit): List<Arguments> {
            val builder = Builder()
            builder.block()
            val testCase = builder.build()
            return listOf(Arguments.of(openApiVersion, Named.of(name, testCase)))
        }

        fun multiVersionCompositeCase(name: String, vararg versions: OpenApiVersion, block: CompositePatternTestCase.Builder.() -> Unit): List<Arguments> {
            val builder = Builder()
            builder.block()
            val testCase = builder.build()
            return versions.map { version -> Arguments.of(version, Named.of(name, testCase)) }
        }

        fun parseAndExtractCompositePatterns(openApiVersion: OpenApiVersion, composite: CompositePatternTestCase): Pair<Map<String, Pattern>, Resolver> {
            val schemasMap = composite.schemas.mapValues { (_, case) -> case.schema }
            val root = mapOf(
                "openapi" to openApiVersion.value,
                "components" to mapOf("schemas" to schemasMap)
            )

            val openApiYamlString = yamlMapper.writeValueAsString(root)
            logger.log(openApiYamlString)
            logger.boundary()

            val openApiSpecification = OpenApiSpecification.fromYAML(openApiYamlString, "TEST")
            val unreferencedSchemas = openApiSpecification.parseUnreferencedSchemas()
            val resolver = Resolver(newPatterns = unreferencedSchemas.plus(openApiSpecification.patterns))
            return Pair(unreferencedSchemas.mapKeys { withoutPatternDelimiters(it.key) }, resolver)
        }
    }

    class Builder {
        private val schemas: MutableMap<String, PatternTestCase> = linkedMapOf()
        private var validate: ((Map<String, Pattern>, Resolver) -> Unit)? = null

        fun schema(name: String, init: PatternTestCase.Builder.() -> Unit) {
            val builder = PatternTestCase.Builder()
            builder.init()
            schemas[name] = builder.build()
        }

        fun validate(block: (Map<String, Pattern>, Resolver) -> Unit) {
            validate = block
        }

        fun containsSchema(name: String): Boolean {
            return schemas.containsKey(name)
        }

        fun build(): CompositePatternTestCase {
            return CompositePatternTestCase(schemas = schemas.toMap(), validate = validate ?: { _, _ -> })
        }
    }
}

class YamlToPatternTests {
    private fun runCase(openApiVersion: OpenApiVersion, case: PatternTestCase, info: TestInfo) {
        val patterns = parseAndExtractPatterns(openApiVersion, mapOf("TestSchema" to case))
        assertThat(patterns).hasSize(1).containsKey("TestSchema")
        val schemaPattern = patterns.getValue("TestSchema")
        case.validate(schemaPattern)
    }

    @ParameterizedTest(name = "{index}: [{0}] {1}")
    @MethodSource("stringScenarios")
    fun string_schema_tests(openApiVersion: OpenApiVersion, case: PatternTestCase, info: TestInfo) = runCase(openApiVersion, case, info)

    @ParameterizedTest(name = "{index}: [{0}] {1}")
    @MethodSource("numberScenarios")
    fun number_schema_tests(openApiVersion: OpenApiVersion, case: PatternTestCase, info: TestInfo) = runCase(openApiVersion, case, info)

    @ParameterizedTest(name = "{index}: [{0}] {1}")
    @MethodSource("integerScenarios")
    fun integer_schema_tests(openApiVersion: OpenApiVersion, case: PatternTestCase, info: TestInfo) = runCase(openApiVersion, case, info)

    @ParameterizedTest(name = "{index}: [{0}] {1}")
    @MethodSource("formatScenarios")
    fun format_schema_tests(openApiVersion: OpenApiVersion, case: PatternTestCase, info: TestInfo) = runCase(openApiVersion, case, info)

    @ParameterizedTest(name = "{index}: [{0}] {1}")
    @MethodSource("booleanScenarios")
    fun boolean_schema_tests(openApiVersion: OpenApiVersion, case: PatternTestCase, info: TestInfo) = runCase(openApiVersion, case, info)

    @ParameterizedTest(name = "{index}: [{0}] {1}")
    @MethodSource("objectScenarios")
    fun object_schema_tests(openApiVersion: OpenApiVersion, case: PatternTestCase, info: TestInfo) = runCase(openApiVersion, case, info)

    @ParameterizedTest(name = "{index}: [{0}] {1}")
    @MethodSource("arrayScenarios")
    fun array_schema_tests(openApiVersion: OpenApiVersion, case: PatternTestCase, info: TestInfo) = runCase(openApiVersion, case, info)

    @ParameterizedTest(name = "{index}: [{0}] {1}")
    @MethodSource("multiTypeScenarios")
    fun multi_type_schema_tests(openApiVersion: OpenApiVersion, case: PatternTestCase, info: TestInfo) = runCase(openApiVersion, case, info)

    @ParameterizedTest(name = "{index}: [{0}] {1}")
    @MethodSource("nullableScenarios")
    fun nullable_schema_tests(openApiVersion: OpenApiVersion, case: PatternTestCase, info: TestInfo) = runCase(openApiVersion, case, info)

    @ParameterizedTest(name = "{index}: [{0}] {1}")
    @MethodSource("enumScenarios")
    fun enum_schema_tests(openApiVersion: OpenApiVersion, case: PatternTestCase, info: TestInfo) = runCase(openApiVersion, case, info)

    @ParameterizedTest(name = "{index}: [{0}] {1}")
    @MethodSource("oneOfScenarios")
    fun one_of_schema_tests(openApiVersion: OpenApiVersion, case: PatternTestCase, info: TestInfo) = runCase(openApiVersion, case, info)

    @ParameterizedTest(name = "{index}: [{0}] {1}")
    @MethodSource("allOfScenarios")
    fun all_of_schema_tests(openApiVersion: OpenApiVersion, case: PatternTestCase, info: TestInfo) = runCase(openApiVersion, case, info)

    @ParameterizedTest(name = "{index}: [{0}] {1}")
    @MethodSource("allOfOneOfScenarios")
    fun all_of_with_one_of_schema_tests(openApiVersion: OpenApiVersion, composite: CompositePatternTestCase, info: TestInfo) {
        val (patterns, resolver) = parseAndExtractCompositePatterns(openApiVersion, composite)
        composite.schemas.forEach { (name, case) -> case.validate(patterns.getValue(name)) }
        composite.validate(patterns, resolver)
    }

    @ParameterizedTest(name = "{index}: [{0}] {1}")
    @MethodSource("anyOfScenarios")
    fun any_of_schema_tests(openApiVersion: OpenApiVersion, case: PatternTestCase, info: TestInfo) = runCase(openApiVersion, case, info)

    @ParameterizedTest(name = "{index}: [{0}] {1}")
    @MethodSource("discriminatorScenarios")
    fun discriminator_schema_tests(openApiVersion: OpenApiVersion, composite: CompositePatternTestCase, info: TestInfo) {
        val (patterns, resolver) = parseAndExtractCompositePatterns(openApiVersion, composite)
        composite.schemas.forEach { (name, case) ->
            val schemaPattern = patterns.getValue(name)
            case.validate(schemaPattern)
        }
        composite.validate(patterns, resolver)
    }

    @ParameterizedTest(name = "{index}: [{0}] {1}")
    @MethodSource("refScenarios")
    fun ref_schema_tests(openApiVersion: OpenApiVersion, composite: CompositePatternTestCase, info: TestInfo) {
        val (patterns, resolver) = parseAndExtractCompositePatterns(openApiVersion, composite)
        composite.schemas.forEach { (name, case) ->
            val schemaPattern = patterns.getValue(name)
            case.validate(schemaPattern)
        }
        composite.validate(patterns, resolver)
    }

    @ParameterizedTest(name = "{index}: [{0}] {1}")
    @MethodSource("constScenarios")
    fun const_schema_tests(openApiVersion: OpenApiVersion, case: PatternTestCase, info: TestInfo) = runCase(openApiVersion, case, info)

    @ParameterizedTest(name = "{index}: [{0}] {1}")
    @MethodSource("xmlSchemaScenarios")
    fun xml_schema_tests(openApiVersion: OpenApiVersion, case: PatternTestCase, info: TestInfo) = runCase(openApiVersion, case, info)

    @ParameterizedTest(name = "{index}: [{0}] {1}")
    @MethodSource("casesInvolvingComponents")
    fun special_components_tests(openApiVersion: OpenApiVersion, composite: CompositePatternTestCase, info: TestInfo) {
        val (patterns, resolver) = parseAndExtractCompositePatterns(openApiVersion, composite)
        composite.schemas.forEach { (name, case) ->
            val schemaPattern = patterns.getValue(name)
            case.validate(schemaPattern)
        }
        composite.validate(patterns, resolver)
    }

    companion object {
        @JvmStatic
        fun stringScenarios(): Stream<Arguments> {
            return listOf(
                multiVersionCase("basic string", OpenApiVersion.OAS30, OpenApiVersion.OAS31) {
                    schema {
                        put("type", "string")
                        put("example", "TEST")
                    }
                    validate { pattern ->
                        assertThat(pattern).isInstanceOf(StringPattern::class.java); pattern as StringPattern
                        assertThat(pattern.example).isEqualTo("TEST")
                    }
                },
                multiVersionCase("string with minLength", OpenApiVersion.OAS30, OpenApiVersion.OAS31) {
                    schema {
                        put("type", "string")
                        put("minLength", 10)
                    }
                    validate { pattern ->
                        assertThat(pattern).isInstanceOf(StringPattern::class.java)
                        assertFailure(pattern.match("123ABC"))
                        assertSuccess(pattern.match("12345ABCDE"))
                    }
                },
                multiVersionCase("string with maxLength", OpenApiVersion.OAS30, OpenApiVersion.OAS31) {
                    schema {
                        put("type", "string")
                        put("maxLength", 5)
                    }
                    validate { pattern ->
                        assertThat(pattern).isInstanceOf(StringPattern::class.java)
                        assertSuccess(pattern.match("ABCDE"))
                        assertFailure(pattern.match("ABCDEF"))
                    }
                },
                multiVersionCase("string with regex", OpenApiVersion.OAS30, OpenApiVersion.OAS31) {
                    schema {
                        put("type", "string")
                        put("pattern", "^[A-Za-z]+$")
                    }
                    validate { pattern ->
                        assertThat(pattern).isInstanceOf(StringPattern::class.java)
                        assertSuccess(pattern.match("HelloWorld"))
                        assertFailure(pattern.match("Hello123"))
                    }
                },
            ).flatten().stream()
        }

        @JvmStatic
        fun numberScenarios(): Stream<Arguments> {
            return listOf(
                multiVersionCase("basic number", OpenApiVersion.OAS30, OpenApiVersion.OAS31) {
                    schema {
                        put("type", "number")
                        put("example", 10.1)
                    }
                    validate { pattern ->
                        assertThat(pattern).isInstanceOf(NumberPattern::class.java); pattern as NumberPattern
                        assertThat(pattern.isDoubleFormat).isTrue
                        assertThat(pattern.example).isEqualTo("10.1")
                    }
                },
                multiVersionCase("number with minimum", OpenApiVersion.OAS30, OpenApiVersion.OAS31) {
                    schema {
                        put("type", "number")
                        put("minimum", 10)
                    }
                    validate { pattern ->
                        assertThat(pattern).isInstanceOf(NumberPattern::class.java); pattern as NumberPattern
                        assertThat(pattern.isDoubleFormat).isTrue
                        assertFailure(pattern.match(9.9))
                        assertSuccess(pattern.match(10))
                    }
                },
                multiVersionCase("number with maximum", OpenApiVersion.OAS30, OpenApiVersion.OAS31) {
                    schema {
                        put("type", "number")
                        put("maximum", 20)
                    }
                    validate { pattern ->
                        assertThat(pattern).isInstanceOf(NumberPattern::class.java); pattern as NumberPattern
                        assertThat(pattern.isDoubleFormat).isTrue
                        assertSuccess(pattern.match(20))
                        assertFailure(pattern.match(20.1))
                    }
                },
                singleVersionCase("number with exclusive minimum (boolean)", OpenApiVersion.OAS30) {
                    schema {
                        put("type", "number")
                        put("minimum", 10)
                        put("exclusiveMinimum", true)
                    }
                    validate { pattern ->
                        assertThat(pattern).isInstanceOf(NumberPattern::class.java); pattern as NumberPattern
                        assertThat(pattern.isDoubleFormat).isTrue
                        assertFailure(pattern.match(10))
                        // assertSuccess(pattern.match(10.1)) // TODO: SmallInc should be 0.1 for doubles
                        assertSuccess(pattern.match(11))
                    }
                },
                singleVersionCase("number with exclusive maximum (boolean)", OpenApiVersion.OAS30) {
                    schema {
                        put("type", "number")
                        put("maximum", 20)
                        put("exclusiveMaximum", true)
                    }
                    validate { pattern ->
                        assertThat(pattern).isInstanceOf(NumberPattern::class.java); pattern as NumberPattern
                        assertThat(pattern.isDoubleFormat).isTrue
                        assertSuccess(pattern.match(19))
                        // assertSuccess(pattern.match(19.9)) // TODO: SmallInc should be 0.1 for doubles
                        assertFailure(pattern.match(20))
                    }
                },
                singleVersionCase("number with exclusive minimum (numeric)", OpenApiVersion.OAS31) {
                    schema {
                        put("type", "number")
                        put("exclusiveMinimum", 10)
                    }
                    validate { pattern ->
                        assertThat(pattern).isInstanceOf(NumberPattern::class.java); pattern as NumberPattern
                        assertThat(pattern.isDoubleFormat).isTrue
                        assertFailure(pattern.match(10))
                        // assertSuccess(pattern.match(10.1)) // TODO: SmallInc should be 0.1 for doubles
                        assertSuccess(pattern.match(11))
                    }
                },
                singleVersionCase("number with exclusive maximum (numeric)", OpenApiVersion.OAS31) {
                    schema {
                        put("type", "number")
                        put("exclusiveMaximum", 20)
                    }
                    validate { pattern ->
                        assertThat(pattern).isInstanceOf(NumberPattern::class.java); pattern as NumberPattern
                        assertThat(pattern.isDoubleFormat).isTrue
                        assertSuccess(pattern.match(19))
                        // assertSuccess(pattern.match(19.9)) // TODO: SmallInc should be 0.1 for doubles
                        assertFailure(pattern.match(20))
                    }
                },
            ).flatten().stream()
        }

        @JvmStatic
        fun integerScenarios(): Stream<Arguments> {
            return listOf(
                multiVersionCase("basic integer", OpenApiVersion.OAS30, OpenApiVersion.OAS31) {
                    schema {
                        put("type", "integer")
                        put("example", 10)
                    }
                    validate { pattern ->
                        assertThat(pattern).isInstanceOf(NumberPattern::class.java); pattern as NumberPattern
                        assertThat(pattern.isDoubleFormat).isFalse
                        assertThat(pattern.example).isEqualTo("10")
                    }
                },
                multiVersionCase("integer with minimum", OpenApiVersion.OAS30, OpenApiVersion.OAS31) {
                    schema {
                        put("type", "integer")
                        put("minimum", 10)
                    }
                    validate { pattern ->
                        assertThat(pattern).isInstanceOf(NumberPattern::class.java); pattern as NumberPattern
                        assertThat(pattern.isDoubleFormat).isFalse
                        assertFailure(pattern.match(9))
                        assertSuccess(pattern.match(10))
                    }
                },
                multiVersionCase("integer with maximum", OpenApiVersion.OAS30, OpenApiVersion.OAS31) {
                    schema {
                        put("type", "integer")
                        put("maximum", 20)
                    }
                    validate { pattern ->
                        assertThat(pattern).isInstanceOf(NumberPattern::class.java); pattern as NumberPattern
                        assertThat(pattern.isDoubleFormat).isFalse
                        assertSuccess(pattern.match(20))
                        assertFailure(pattern.match(21))
                    }
                },
                singleVersionCase("integer with exclusive minimum (boolean)", OpenApiVersion.OAS30) {
                    schema {
                        put("type", "integer")
                        put("minimum", 10)
                        put("exclusiveMinimum", true)
                    }
                    validate { pattern ->
                        assertThat(pattern).isInstanceOf(NumberPattern::class.java); pattern as NumberPattern
                        assertThat(pattern.isDoubleFormat).isFalse
                        assertFailure(pattern.match(10))
                        assertSuccess(pattern.match(11))
                    }
                },
                singleVersionCase("integer with exclusive maximum (boolean)", OpenApiVersion.OAS30) {
                    schema {
                        put("type", "integer")
                        put("maximum", 20)
                        put("exclusiveMaximum", true)
                    }
                    validate { pattern ->
                        assertThat(pattern).isInstanceOf(NumberPattern::class.java); pattern as NumberPattern
                        assertThat(pattern.isDoubleFormat).isFalse
                        assertSuccess(pattern.match(19))
                        assertFailure(pattern.match(20))
                    }
                },
                singleVersionCase("integer with exclusive minimum (numeric)", OpenApiVersion.OAS31) {
                    schema {
                        put("type", "integer")
                        put("exclusiveMinimum", 10)
                    }
                    validate { pattern ->
                        assertThat(pattern).isInstanceOf(NumberPattern::class.java); pattern as NumberPattern
                        assertThat(pattern.isDoubleFormat).isFalse
                        assertFailure(pattern.match(10))
                        assertSuccess(pattern.match(11))
                    }
                },
                singleVersionCase("integer with exclusive maximum (numeric)", OpenApiVersion.OAS31) {
                    schema {
                        put("type", "integer")
                        put("exclusiveMaximum", 20)
                    }
                    validate { pattern ->
                        assertThat(pattern).isInstanceOf(NumberPattern::class.java); pattern as NumberPattern
                        assertThat(pattern.isDoubleFormat).isFalse
                        assertSuccess(pattern.match(19))
                        assertFailure(pattern.match(20))
                    }
                }
            ).flatten().stream()
        }

        @JvmStatic
        fun booleanScenarios(): Stream<Arguments> {
            return listOf(
                multiVersionCase("basic boolean", OpenApiVersion.OAS30, OpenApiVersion.OAS31) {
                    schema {
                        put("type", "boolean")
                        put("example", true)
                    }
                    validate { pattern ->
                        assertThat(pattern).isInstanceOf(BooleanPattern::class.java); pattern as BooleanPattern
                        assertThat(pattern.example).isEqualTo("true")
                    }
                },
            ).flatten().stream()
        }

        @JvmStatic
        fun formatScenarios(): Stream<Arguments> {
            return listOf(
                multiVersionCase("email format", OpenApiVersion.OAS30, OpenApiVersion.OAS31) {
                    schema {
                        put("type", "string")
                        put("format", "email")
                        put("example", "test@example.com")
                    }
                    validate { pattern ->
                        assertThat(pattern).isInstanceOf(EmailPattern::class.java); pattern as EmailPattern
                        assertThat(pattern.example).isEqualTo("test@example.com")
                    }
                },
                multiVersionCase("password format", OpenApiVersion.OAS30, OpenApiVersion.OAS31) {
                    schema {
                        put("type", "string")
                        put("format", "password")
                        put("example", "SECRET")
                    }
                    validate { pattern ->
                        assertThat(pattern).isInstanceOf(StringPattern::class.java); pattern as StringPattern
                        assertThat(pattern.example).isEqualTo("SECRET")
                    }
                },
                multiVersionCase("uuid format", OpenApiVersion.OAS30, OpenApiVersion.OAS31) {
                    schema {
                        put("type", "string")
                        put("format", "uuid")
                    }
                    validate { pattern ->
                        assertThat(pattern).isInstanceOf(UUIDPattern::class.java)
                    }
                },
                multiVersionCase("date format", OpenApiVersion.OAS30, OpenApiVersion.OAS31) {
                    schema {
                        put("type", "string")
                        put("format", "date")
                    }
                    validate { pattern ->
                        assertThat(pattern).isInstanceOf(DatePattern::class.java)
                    }
                },
                multiVersionCase("date-time format", OpenApiVersion.OAS30, OpenApiVersion.OAS31) {
                    schema {
                        put("type", "string")
                        put("format", "date-time")
                    }
                    validate { pattern ->
                        assertThat(pattern).isInstanceOf(DateTimePattern::class.java)
                    }
                },
                multiVersionCase("binary format", OpenApiVersion.OAS30, OpenApiVersion.OAS31) {
                    schema {
                        put("type", "string")
                        put("format", "binary")
                    }
                    validate { pattern ->
                        assertThat(pattern).isInstanceOf(BinaryPattern::class.java)
                    }
                },
                multiVersionCase("byte format", OpenApiVersion.OAS30, OpenApiVersion.OAS31) {
                    schema {
                        put("type", "string")
                        put("format", "byte")
                    }
                    validate { pattern ->
                        assertThat(pattern).isInstanceOf(Base64StringPattern::class.java)
                    }
                }
            ).flatten().stream()
        }

        @JvmStatic
        fun objectScenarios(): Stream<Arguments> {
            return listOf(
                multiVersionCase("basic object no properties", OpenApiVersion.OAS30, OpenApiVersion.OAS31) {
                    schema {
                        put("type", "object")
                    }
                    validate { pattern ->
                        assertThat(pattern).isInstanceOf(JSONObjectPattern::class.java)
                    }
                },
                multiVersionCase("object with required and optional properties", OpenApiVersion.OAS30, OpenApiVersion.OAS31) {
                    schema {
                        put("type", "object")
                        put("properties", mapOf(
                            "name" to mapOf("type" to "string"),
                            "age" to mapOf("type" to "integer")
                        ))
                        put("required", listOf("name"))
                    }
                    validate { pattern ->
                        assertThat(pattern).isInstanceOf(JSONObjectPattern::class.java); pattern as JSONObjectPattern
                        assertSuccess(pattern.match(mapOf("name" to "John", "age" to 30)))
                        assertSuccess(pattern.match(mapOf("name" to "John")))
                        assertFailure(pattern.match(mapOf("age" to 30)))
                        assertFailure(pattern.match(mapOf("name" to "John", "age" to "thirty")))
                    }
                },
                multiVersionCase("object with additionalProperties (none)", OpenApiVersion.OAS30, OpenApiVersion.OAS31) {
                    schema {
                        put("type", "object")
                        put("properties", mapOf("id" to mapOf("type" to "integer")))
                        put("additionalProperties", false)
                    }
                    validate { pattern ->
                        assertThat(pattern).isInstanceOf(JSONObjectPattern::class.java)
                        assertSuccess(pattern.match(mapOf("id" to 10)))
                        assertFailure(pattern.match(mapOf("id" to 10, "extra" to "not-allowed")))
                    }
                },
                multiVersionCase("object with additionalProperties (free-form)", OpenApiVersion.OAS30, OpenApiVersion.OAS31) {
                    schema {
                        put("type", "object")
                        put("additionalProperties", true)
                    }
                    validate { pattern ->
                        assertThat(pattern).isInstanceOf(JSONObjectPattern::class.java)
                        assertSuccess(pattern.match(mapOf("anyKey" to "anyValue")))
                        assertSuccess(pattern.match(emptyMap<String, Any>()))
                    }
                },
                multiVersionCase("object with additionalProperties (typed)", OpenApiVersion.OAS30, OpenApiVersion.OAS31) {
                    schema {
                        put("type", "object")
                        put("properties", mapOf("id" to mapOf("type" to "integer")))
                        put("additionalProperties", mapOf("type" to "string"))
                    }
                    validate { pattern ->
                        assertThat(pattern).isInstanceOf(JSONObjectPattern::class.java)
                        assertSuccess(pattern.match(mapOf("id" to 10)))
                        assertSuccess(pattern.match(mapOf("id" to 10, "tag" to "v1")))
                        assertFailure(pattern.match(mapOf("id" to 10, "isActive" to true)))
                    }
                }
            ).flatten().stream()
        }

        @JvmStatic
        fun arrayScenarios(): Stream<Arguments> {
            return listOf(
                multiVersionCase("array with items (scalar)", OpenApiVersion.OAS30, OpenApiVersion.OAS31) {
                    schema {
                        put("type", "array")
                        put("items", mapOf("type" to "string"))
                    }
                    validate { pattern ->
                        assertThat(pattern).isInstanceOf(ListPattern::class.java)
                        assertSuccess(pattern.match(listOf("hello", "world")))
                        assertFailure(pattern.match(listOf("hello", 123)))
                    }
                },
                multiVersionCase("array with items (object)", OpenApiVersion.OAS30, OpenApiVersion.OAS31) {
                    schema {
                        put("type", "array")
                        put("items", mapOf(
                            "type" to "object",
                            "properties" to mapOf("id" to mapOf("type" to "integer"), "name" to mapOf("type" to "string")),
                            "required" to listOf("id")
                        ))
                    }
                    validate { pattern ->
                        assertThat(pattern).isInstanceOf(io.specmatic.core.pattern.ListPattern::class.java)
                        assertSuccess(pattern.match(listOf(mapOf("id" to 1, "name" to "Alice"), mapOf("id" to 2))))
                        assertFailure(pattern.match(listOf(mapOf("name" to "Bob"))))
                    }
                }
            ).flatten().stream()
        }

        @JvmStatic
        fun nullableScenarios(): Stream<Arguments> {
            return listOf(
                singleVersionCase("nullable scalar using nullable true", OpenApiVersion.OAS30) {
                    schema {
                        put("type", "string")
                        put("nullable", true)
                    }
                    validate { pattern ->
                        assertThat(pattern).isInstanceOf(io.specmatic.core.pattern.AnyPattern::class.java)
                        assertSuccess(pattern.match("hello"))
                        assertSuccess(pattern.match(null))
                        assertFailure(pattern.match(10))
                    }
                },
                singleVersionCase("nullable scalar using type includes null", OpenApiVersion.OAS31) {
                    schema {
                        put("type", listOf("string", "null"))
                    }
                    validate { pattern ->
                        assertThat(pattern).isInstanceOf(io.specmatic.core.pattern.AnyPattern::class.java)
                        assertSuccess(pattern.match("hello"))
                        assertSuccess(pattern.match(null))
                        assertFailure(pattern.match(10))
                    }
                },
                singleVersionCase("nullable complex using nullable true", OpenApiVersion.OAS30) {
                    schema {
                        put("type", "object")
                        put("properties", mapOf(
                            "id" to mapOf("type" to "integer")
                        ))
                        put("required", listOf("id"))
                        put("nullable", true)
                    }
                    validate { pattern ->
                        assertThat(pattern).isInstanceOf(io.specmatic.core.pattern.AnyPattern::class.java)
                        assertSuccess(pattern.match(mapOf("id" to 1)))
                        assertSuccess(pattern.match(null))
                        assertFailure(pattern.match(mapOf("name" to "no-id")))
                    }
                },
                singleVersionCase("nullable complex using type includes null", OpenApiVersion.OAS31) {
                    schema {
                        put("type", listOf("object", "null"))
                        put("properties", mapOf(
                            "id" to mapOf("type" to "integer")
                        ))
                        put("required", listOf("id"))
                    }
                    validate { pattern ->
                        assertThat(pattern).isInstanceOf(io.specmatic.core.pattern.AnyPattern::class.java)
                        assertSuccess(pattern.match(mapOf("id" to 1)))
                        assertSuccess(pattern.match(null))
                        assertFailure(pattern.match(mapOf("name" to "no-id")))
                    }
                },
                singleVersionCase("array of nullable scalar using nullable true", OpenApiVersion.OAS30) {
                    schema {
                        put("type", "array")
                        put("items", mapOf(
                            "type" to "string",
                            "nullable" to true
                        ))
                    }
                    validate { pattern ->
                        assertThat(pattern).isInstanceOf(ListPattern::class.java)
                        assertSuccess(pattern.match(listOf("a", null, "b")))
                        assertFailure(pattern.match(listOf("a", 10)))
                    }
                },
                singleVersionCase("array of nullable scalar using type includes null", OpenApiVersion.OAS31) {
                    schema {
                        put("type", "array")
                        put("items", mapOf(
                            "type" to listOf("string", "null")
                        ))
                    }
                    validate { pattern ->
                        assertThat(pattern).isInstanceOf(ListPattern::class.java)
                        assertSuccess(pattern.match(listOf("a", null, "b")))
                        assertFailure(pattern.match(listOf("a", 10)))
                    }
                },
                singleVersionCase("nullable xml object", OpenApiVersion.OAS30) {
                    schema {
                        put("type", "object")
                        put("properties", mapOf("id" to mapOf("type" to "integer"), "name" to mapOf("type" to "string")))
                        put("required", listOf("id"))
                        put("nullable", true)
                        put("xml", mapOf("name" to "Item"))
                    }
                    validate { pattern ->
                        assertSuccess(pattern.matchParseValue(null))
                        assertSuccess(pattern.matchParseValue(""))
                        assertSuccess(pattern.matchParseValue("<Item><id>1</id><name>Test</name></Item>"))
                        assertFailure(pattern.matchParseValue("<Item><name>NoId</name></Item>"))
                    }
                },
                singleVersionCase("nullable xml object", OpenApiVersion.OAS31) {
                    schema {
                        put("type", listOf("object", "null"))
                        put("properties", mapOf("id" to mapOf("type" to "integer"), "name" to mapOf("type" to "string")))
                        put("required", listOf("id"))
                        put("xml", mapOf("name" to "Item"))
                    }
                    validate { pattern ->
                        assertSuccess(pattern.matchParseValue(null))
                        assertSuccess(pattern.matchParseValue(""))
                        assertSuccess(pattern.matchParseValue("<Item><id>1</id><name>Test</name></Item>"))
                        assertFailure(pattern.matchParseValue("<Item><name>NoId</name></Item>"))
                    }
                },
                singleVersionCase("nullable property in xml object", OpenApiVersion.OAS30) {
                    schema {
                        put("type", "object")
                        put("properties", mapOf("id" to mapOf("type" to "integer"), "name" to mapOf("type" to "string", "nullable" to true)))
                        put("required", listOf("id"))
                        put("xml", mapOf("name" to "Item"))
                    }
                    validate { pattern ->
                        assertThat(pattern).isInstanceOf(io.specmatic.core.pattern.XMLPattern::class.java)
                        assertSuccess(pattern.matchParseValue("<Item><id>1</id><name>Test</name></Item>"))
                        // assertSuccess(pattern.matchParseValue("<Item><id>2</id><name xsi:nil=\"true\" xmlns:xsi=\"http://www.w3.org/2001/XMLSchema-instance\"/></Item>"))
                        // TODO: We don't support "xsi:nil" ?
                        assertSuccess(pattern.matchParseValue("<Item><id>3</id></Item>"))
                    }
                },
                singleVersionCase("nullable property in xml object", OpenApiVersion.OAS31) {
                    schema {
                        put("type", "object")
                        put("properties", mapOf("id" to mapOf("type" to "integer"), "name" to mapOf("type" to listOf("string", "null"))))
                        put("required", listOf("id"))
                        put("xml", mapOf("name" to "Item"))
                    }
                    validate { pattern ->
                        assertThat(pattern).isInstanceOf(io.specmatic.core.pattern.XMLPattern::class.java)
                        assertSuccess(pattern.matchParseValue("<Item><id>1</id><name>Test</name></Item>"))
                        // assertSuccess(pattern.matchParseValue("<Item><id>2</id><name xsi:nil=\"true\" xmlns:xsi=\"http://www.w3.org/2001/XMLSchema-instance\"/></Item>"))
                        // TODO: We don't support "xsi:nil" ?
                        assertSuccess(pattern.matchParseValue("<Item><id>3</id></Item>"))
                    }
                },
                singleVersionCase("nullable array in xml object", OpenApiVersion.OAS30) {
                    schema {
                        put("type", "object")
                        put("properties", mapOf(
                            "id" to mapOf("type" to "integer"),
                            "tags" to mapOf("type" to "array", "items" to mapOf("type" to "string"), "nullable" to true)
                        ))
                        put("required", listOf("id"))
                        put("xml", mapOf("name" to "Product"))
                    }
                    validate { pattern ->
                        assertThat(pattern).isInstanceOf(io.specmatic.core.pattern.XMLPattern::class.java)
                        assertSuccess(pattern.matchParseValue("<Product><id>1</id><tags>tag1</tags><tags>tag2</tags></Product>"))
                        // assertSuccess(pattern.matchParseValue("<Product><id>2</id><tags xsi:nil=\"true\" xmlns:xsi=\"http://www.w3.org/2001/XMLSchema-instance\"/></Product>"))
                        // TODO: We don't support "xsi:nil" ?
                        assertSuccess(pattern.matchParseValue("<Product><id>3</id></Product>"))
                    }
                },
                singleVersionCase("nullable array in xml object", OpenApiVersion.OAS31) {
                    schema {
                        put("type", "object")
                        put("properties", mapOf(
                            "id" to mapOf("type" to "integer"),
                            "tags" to mapOf("type" to listOf("array", "null"), "items" to mapOf("type" to "string"))
                        ))
                        put("required", listOf("id"))
                        put("xml", mapOf("name" to "Product"))
                    }
                    validate { pattern ->
                        assertThat(pattern).isInstanceOf(io.specmatic.core.pattern.XMLPattern::class.java)
                        assertSuccess(pattern.matchParseValue("<Product><id>1</id><tags>tag1</tags><tags>tag2</tags></Product>"))
                        // assertSuccess(pattern.matchParseValue("<Product><id>2</id><tags xsi:nil=\"true\" xmlns:xsi=\"http://www.w3.org/2001/XMLSchema-instance\"/></Product>"))
                        // TODO: We don't support "xsi:nil" ?
                        assertSuccess(pattern.matchParseValue("<Product><id>3</id></Product>"))
                    }
                },
            ).flatten().stream()
        }

        @JvmStatic
        fun multiTypeScenarios(): Stream<Arguments> {
            return listOf(
                singleVersionCase("multi-type scalars string|number", OpenApiVersion.OAS31) {
                    schema {
                        put("type", listOf("string", "number"))
                    }
                    validate { pattern ->
                        assertThat(pattern).isInstanceOf(io.specmatic.core.pattern.AnyOfPattern::class.java)
                        assertSuccess(pattern.match("hello"))
                        assertSuccess(pattern.match(10))
                        assertFailure(pattern.match(true))
                        assertFailure(pattern.match(mapOf("value" to "x")))
                    }
                }
            ).flatten().stream()
        }

        @JvmStatic
        fun enumScenarios(): Stream<Arguments> {
            return listOf(
                multiVersionCase("string enum", OpenApiVersion.OAS30, OpenApiVersion.OAS31) {
                    schema {
                        put("type", "string")
                        put("enum", listOf("RED", "GREEN", "BLUE"))
                    }
                    validate { pattern ->
                        assertThat(pattern).isInstanceOf(io.specmatic.core.pattern.EnumPattern::class.java)
                        assertSuccess(pattern.match("RED"))
                        assertSuccess(pattern.match("BLUE"))
                        assertFailure(pattern.match("YELLOW"))
                    }
                },
                multiVersionCase("number enum", OpenApiVersion.OAS30, OpenApiVersion.OAS31) {
                    schema {
                        put("type", "number")
                        put("enum", listOf(1, 2, 3))
                    }
                    validate { pattern ->
                        assertThat(pattern).isInstanceOf(io.specmatic.core.pattern.EnumPattern::class.java)
                        assertSuccess(pattern.match(1))
                        assertSuccess(pattern.match(3))
                        assertFailure(pattern.match(4))
                        assertFailure(pattern.match("1"))
                    }
                },
                singleVersionCase("mixed enum", OpenApiVersion.OAS31) {
                    schema {
                        put("type", listOf("string", "number"))
                        put("enum", listOf("ONE", 2, 3))
                    }
                    validate { pattern ->
                        assertThat(pattern).isInstanceOf(io.specmatic.core.pattern.EnumPattern::class.java)
                        assertSuccess(pattern.match("ONE"))
                        assertSuccess(pattern.match(2))
                        assertSuccess(pattern.match(3))
                        assertFailure(pattern.match("TWO"))
                        assertFailure(pattern.match(4))
                        assertFailure(pattern.match(true))
                    }
                },
                singleVersionCase("nullable string enum using nullable true", OpenApiVersion.OAS30) {
                    schema {
                        put("type", "string")
                        put("enum", listOf("RED", "GREEN", "BLUE", null))
                        put("nullable", true)
                    }
                    validate { pattern ->
                        assertThat(pattern).isInstanceOf(io.specmatic.core.pattern.EnumPattern::class.java)
                        assertSuccess(pattern.match("RED"))
                        assertSuccess(pattern.match("BLUE"))
                        assertSuccess(pattern.match(null))
                        assertFailure(pattern.match("YELLOW"))
                        assertFailure(pattern.match(1))
                    }
                },
                singleVersionCase("nullable string enum using type includes null", OpenApiVersion.OAS31) {
                    schema {
                        put("type", listOf("string", "null"))
                        put("enum", listOf("RED", "GREEN", "BLUE", null))
                    }
                    validate { pattern ->
                        assertSuccess(pattern.match("RED"))
                        assertSuccess(pattern.match("GREEN"))
                        assertSuccess(pattern.match(null))
                        assertFailure(pattern.match("YELLOW"))
                        assertFailure(pattern.match(1))
                    }
                },
                singleVersionCase("nullable mixed enum", OpenApiVersion.OAS31) {
                    schema {
                        put("type", listOf("string", "number", "null"))
                        put("enum", listOf("ONE", 2, 3, null))
                    }
                    validate { pattern ->
                        assertSuccess(pattern.match("ONE"))
                        assertSuccess(pattern.match(2))
                        assertSuccess(pattern.match(3))
                        assertSuccess(pattern.match(null))
                        assertFailure(pattern.match("TWO"))
                        assertFailure(pattern.match(4))
                        assertFailure(pattern.match(true))
                    }
                },
            ).flatten().stream()
        }

        @JvmStatic
        fun oneOfScenarios(): Stream<Arguments> {
            return listOf(
                multiVersionCase("oneOf scalars", OpenApiVersion.OAS30, OpenApiVersion.OAS31) {
                    schema {
                        put("oneOf", listOf(
                            mapOf("type" to "string"),
                            mapOf("type" to "number")
                        ))
                    }
                    validate { pattern ->
                        assertThat(pattern).isInstanceOf(io.specmatic.core.pattern.AnyPattern::class.java)
                        assertSuccess(pattern.match("hello"))
                        assertSuccess(pattern.match(10))
                        assertFailure(pattern.match(true))
                    }
                },
                multiVersionCase("oneOf complex", OpenApiVersion.OAS30, OpenApiVersion.OAS31) {
                    schema {
                        put("oneOf", listOf(
                            mapOf(
                                "type" to "object",
                                "properties" to mapOf("type" to mapOf("type" to "string")),
                                "required" to listOf("type")
                            ),
                            mapOf("type" to "array", "items" to mapOf("type" to "string"))
                        ))
                    }
                    validate { pattern ->
                        assertThat(pattern).isInstanceOf(io.specmatic.core.pattern.AnyPattern::class.java)
                        assertSuccess(pattern.match(mapOf("type" to "A")))
                        assertSuccess(pattern.match(listOf("a", "b")))
                        assertFailure(pattern.match(mapOf("other" to "x")))
                        assertFailure(pattern.match(listOf(1, 2, 3)))
                        assertFailure(pattern.match("just-a-string"))
                    }
                }
            ).flatten().stream()
        }

        @JvmStatic
        fun allOfScenarios(): Stream<Arguments> {
            return (
                listOf(
                    multiVersionCase("allOf required property may be declared in a separate member", OpenApiVersion.OAS30, OpenApiVersion.OAS31) {
                        schema {
                            put("allOf", listOf(
                                mapOf(
                                    "type" to "object",
                                    "required" to listOf("id")
                                ),
                                mapOf(
                                    "type" to "object",
                                    "properties" to mapOf("id" to mapOf("type" to "string"))
                                )
                            ))
                        }
                        validate { pattern ->
                            val objectPattern = pattern as JSONObjectPattern
                            assertThat(objectPattern.pattern.keys).containsExactly("id")
                            assertSuccess(pattern.match(mapOf("id" to "payment-1")))
                            assertFailure(pattern.match(emptyMap<String, Any>()))
                        }
                    },
                    multiVersionCase("allOf merge objects", OpenApiVersion.OAS30, OpenApiVersion.OAS31) {
                    schema {
                        put("allOf", listOf(
                            mapOf(
                                "type" to "object",
                                "properties" to mapOf("id" to mapOf("type" to "integer")),
                                "required" to listOf("id")
                            ),
                            mapOf(
                                "type" to "object",
                                "properties" to mapOf("name" to mapOf("type" to "string")),
                                "required" to listOf("name")
                            )
                        ))
                    }
                    validate { pattern ->
                        assertThat(pattern).isInstanceOf(JSONObjectPattern::class.java)
                        assertSuccess(pattern.match(mapOf("id" to 1, "name" to "Alice")))
                        assertFailure(pattern.match(mapOf("id" to 1)))
                        assertFailure(pattern.match(mapOf("name" to "Alice")))
                    }
                },
                multiVersionCase("allOf with additional top-level object", OpenApiVersion.OAS30, OpenApiVersion.OAS31) {
                    schema {
                        put("type", "object")
                        put("allOf", listOf(
                            mapOf(
                                "type" to "object",
                                "properties" to mapOf("id" to mapOf("type" to "integer")),
                                "required" to listOf("id")
                            ),
                        ))
                        put("properties", mapOf("name" to mapOf("type" to "string")))
                        put("required", listOf("name"))
                    }
                    validate { pattern ->
                        assertThat(pattern).isInstanceOf(JSONObjectPattern::class.java)
                        assertSuccess(pattern.match(mapOf("id" to 1, "name" to "Alice")))
                        assertFailure(pattern.match(mapOf("id" to 1)))
                        assertFailure(pattern.match(mapOf("name" to "Alice")))
                    }
                },
                ) + listOf(false, true).flatMap { memberRequired ->
                    listOf(false, true).map { mainRequired ->
                        multiVersionCase(
                            "allOf property is required when any schema requires it (main: $mainRequired, member: $memberRequired)",
                            OpenApiVersion.OAS30,
                            OpenApiVersion.OAS31,
                        ) {
                            schema {
                                put("type", "object")
                                put("allOf", listOf(buildMap {
                                    put("type", "object")
                                    put("properties", mapOf("common" to mapOf("type" to "string")))
                                    if (memberRequired) put("required", listOf("common"))
                                }))
                                put("properties", mapOf("common" to mapOf("type" to "string")))
                                if (mainRequired) put("required", listOf("common"))
                            }
                            validate { pattern ->
                                val objectPattern = pattern as JSONObjectPattern
                                val key = if (mainRequired || memberRequired) "common" else "common?"
                                assertThat(objectPattern.pattern).containsOnlyKeys(key)
                            }
                        }
                    }
                }
            ).flatten().stream()
        }

        @JvmStatic
        fun allOfOneOfScenarios(): Stream<Arguments> {
            val allOfRequiredFieldsCase = multiVersionCompositeCase("allOf required fields apply to oneOf option properties", OpenApiVersion.OAS30, OpenApiVersion.OAS31) {
                schema("PaymentRequirements") {
                    schema {
                        put("type", "object")
                        put("required", listOf("id"))
                    }
                }
                schema("CardPayment") {
                    schema {
                        put("type", "object")
                        put("properties", mapOf(
                            "id" to mapOf("type" to "string"),
                            "cardNumber" to mapOf("type" to "string")
                        ))
                    }
                }
                schema("BankPayment") {
                    schema {
                        put("type", "object")
                        put("properties", mapOf(
                            "id" to mapOf("type" to "string"),
                            "accountNumber" to mapOf("type" to "string")
                        ))
                    }
                }
                schema("Payment") {
                    schema {
                        put("allOf", listOf(
                            mapOf($$"$ref" to "#/components/schemas/PaymentRequirements"),
                            mapOf("oneOf" to listOf(
                                mapOf($$"$ref" to "#/components/schemas/CardPayment"),
                                mapOf($$"$ref" to "#/components/schemas/BankPayment")
                            ))
                        ))
                    }
                }
                validate { patterns, resolver ->
                    val paymentPattern = patterns.getValue("Payment")
                    assertSuccess(paymentPattern.match(mapOf("id" to "payment-1", "cardNumber" to "4111"), resolver))
                    assertSuccess(paymentPattern.match(mapOf("id" to "payment-2", "accountNumber" to "acct-2"), resolver))
                    assertFailure(paymentPattern.match(mapOf("cardNumber" to "4111"), resolver))
                    assertFailure(paymentPattern.match(mapOf("accountNumber" to "acct-2"), resolver))
                }
            }

            val branchSpecificRequiredFieldsCase = multiVersionCompositeCase("oneOf branch requirements apply to inherited allOf properties", OpenApiVersion.OAS30, OpenApiVersion.OAS31) {
                schema("Payment") {
                    schema {
                        put("allOf", listOf(
                            mapOf(
                                "type" to "object",
                                "properties" to mapOf("id" to mapOf("type" to "string"))
                            ),
                            mapOf("oneOf" to listOf(
                                mapOf(
                                    "type" to "object",
                                    "required" to listOf("kind", "id"),
                                    "properties" to mapOf("kind" to mapOf("type" to "string", "enum" to listOf("card")))
                                ),
                                mapOf(
                                    "type" to "object",
                                    "required" to listOf("kind"),
                                    "properties" to mapOf("kind" to mapOf("type" to "string", "enum" to listOf("bank")))
                                )
                            ))
                        ))
                    }
                }

                validate { patterns, resolver ->
                    val paymentPattern = patterns.getValue("Payment")
                    assertFailure(paymentPattern.match(mapOf("kind" to "card"), resolver))
                    assertSuccess(paymentPattern.match(mapOf("kind" to "bank"), resolver))
                    assertSuccess(paymentPattern.match(mapOf("kind" to "card", "id" to "123"), resolver))
                    assertSuccess(paymentPattern.match(mapOf("kind" to "bank", "id" to "123"), resolver))
                }
            }

            return (allOfRequiredFieldsCase + branchSpecificRequiredFieldsCase).stream()
        }

        @JvmStatic
        fun anyOfScenarios(): Stream<Arguments> {
            return listOf(
                multiVersionCase("anyOf scalars", OpenApiVersion.OAS30, OpenApiVersion.OAS31) {
                    schema {
                        put("anyOf", listOf(
                            mapOf("type" to "string"),
                            mapOf("type" to "number")
                        ))
                    }
                    validate { pattern ->
                        assertThat(pattern).isInstanceOf(io.specmatic.core.pattern.AnyOfPattern::class.java)
                        assertSuccess(pattern.match("hello"))
                        assertSuccess(pattern.match(10))
                        assertFailure(pattern.match(true))
                    }
                },
                multiVersionCase("anyOf complex", OpenApiVersion.OAS30, OpenApiVersion.OAS31) {
                    schema {
                        put("anyOf", listOf(
                            mapOf(
                                "type" to "object",
                                "properties" to mapOf("name" to mapOf("type" to "string"))
                            ),
                            mapOf("type" to "array", "items" to mapOf("type" to "string"))
                        ))
                    }
                    validate { pattern ->
                        assertThat(pattern).isInstanceOf(io.specmatic.core.pattern.AnyOfPattern::class.java)
                        assertSuccess(pattern.match(mapOf("name" to "Alice")))
                        assertSuccess(pattern.match(listOf("a", "b")))
                        assertFailure(pattern.match(mapOf("age" to 30)))
                        assertFailure(pattern.match(10))
                    }
                }

            ).flatten().stream()
        }

        @JvmStatic
        fun discriminatorScenarios(): Stream<Arguments> {
            return listOf(
                multiVersionCompositeCase(name = "required type remains required when narrowed by allOf enum", OpenApiVersion.OAS30, OpenApiVersion.OAS31) {
                    schema("PetDetails") {
                        schema {
                            put("type", "object")
                            put("required", listOf("weightKg", "type"))
                            put("properties", mapOf("weightKg" to mapOf("type" to "number"), "type" to mapOf("type" to "string")))
                        }
                    }
                    schema("Dog") {
                        schema {
                            put("allOf", listOf(
                                mapOf($$"$ref" to "#/components/schemas/PetDetails"),
                                mapOf(
                                    "type" to "object",
                                    "properties" to mapOf("type" to mapOf("type" to "string", "enum" to listOf("Dog")))
                                )
                            ))
                        }
                    }
                    schema("Pet") {
                        schema {
                            put("oneOf", listOf(mapOf($$"$ref" to "#/components/schemas/Dog")))
                            put("discriminator", mapOf(
                                "propertyName" to "type",
                                "mapping" to mapOf("Dog" to "#/components/schemas/Dog")
                            ))
                        }
                    }
                    validate { patterns, resolver ->
                        val dogPattern = resolvedHop(patterns.getValue("Dog"), resolver) as JSONObjectPattern
                        assertThat(dogPattern.pattern).containsOnlyKeys("weightKg", "type").doesNotContainKey("type?")
                        assertSuccess(dogPattern.match(mapOf("weightKg" to 18.5, "type" to "Dog"), resolver))
                        assertFailure(dogPattern.match(mapOf("weightKg" to 18.5), resolver))
                        assertFailure(dogPattern.match(mapOf("weightKg" to 18.5, "type" to "Cat"), resolver))

                        val petPattern = patterns.getValue("Pet")
                        assertSuccess(petPattern.match(mapOf("weightKg" to 18.5, "type" to "Dog"), resolver))
                        assertFailure(petPattern.match(mapOf("weightKg" to 18.5), resolver))
                    }
                },
                multiVersionCompositeCase(name = "discriminator allOf branch requirements apply to inherited properties", OpenApiVersion.OAS30, OpenApiVersion.OAS31) {
                    schema("PetDetails") {
                        schema {
                            put("type", "object")
                            put("required", listOf("petType"))
                            put("properties", mapOf("petType" to mapOf("type" to "string"), "id" to mapOf("type" to "string")))
                        }
                    }
                    schema("DogRequirements") {
                        schema {
                            put("type", "object")
                            put("required", listOf("id"))
                        }
                    }
                    schema("Dog") {
                        schema {
                            put("allOf", listOf(
                                mapOf($$"$ref" to "#/components/schemas/PetDetails"),
                                mapOf($$"$ref" to "#/components/schemas/DogRequirements")
                            ))
                        }
                    }
                    schema("Pet") {
                        schema {
                            put("allOf", listOf(mapOf($$"$ref" to "#/components/schemas/PetDetails")))
                            put("discriminator", mapOf(
                                "propertyName" to "petType",
                                "mapping" to mapOf("dog" to "#/components/schemas/Dog")
                            ))
                        }
                    }
                    validate { patterns, resolver ->
                        val dogPattern = resolvedHop(patterns.getValue("Dog"), resolver) as JSONObjectPattern
                        assertThat(dogPattern.pattern.keys).containsExactlyInAnyOrder("petType", "id")
                        assertSuccess(dogPattern.match(mapOf("petType" to "dog", "id" to "dog-1"), resolver))
                        assertFailure(dogPattern.match(mapOf("petType" to "dog"), resolver))

                        val petPattern = patterns.getValue("Pet")
                        assertSuccess(petPattern.match(mapOf("petType" to "dog", "id" to "dog-1"), resolver))
                        assertFailure(petPattern.match(mapOf("petType" to "dog"), resolver))
                        assertFailure(petPattern.match(mapOf("petType" to "cat", "id" to "cat-1"), resolver))
                    }
                },
                multiVersionCompositeCase(name = "discriminator allOf with mappings", OpenApiVersion.OAS30, OpenApiVersion.OAS31) {
                    schema("BasePet") {
                        schema {
                            put("type", "object")
                            put("properties", mapOf("petType" to mapOf("type" to "string")))
                            put("required", listOf("petType"))
                        }
                    }
                    schema("Dog") {
                        schema {
                            put("allOf", listOf(
                                mapOf("\$ref" to "#/components/schemas/BasePet"),
                                mapOf(
                                    "type" to "object",
                                    "properties" to mapOf("name" to mapOf("type" to "string")),
                                    "required" to listOf("name")
                                )
                            ))
                        }
                    }
                    schema("Cat") {
                        schema {
                            put("allOf", listOf(
                                mapOf("\$ref" to "#/components/schemas/BasePet"),
                                mapOf(
                                    "type" to "object",
                                    "properties" to mapOf("age" to mapOf("type" to "integer")),
                                    "required" to listOf("age")
                                )
                            ))
                        }
                    }
                    schema("Pet") {
                        schema {
                            put("allOf", listOf(mapOf("\$ref" to "#/components/schemas/BasePet")))
                            put("discriminator", mapOf(
                                "propertyName" to "petType",
                                "mapping" to mapOf("dog" to "#/components/schemas/Dog", "cat" to "#/components/schemas/Cat")
                            ))
                        }
                        validate { pattern ->
                            assertSuccess(pattern.match(mapOf("petType" to "dog", "name" to "Fido")))
                            assertSuccess(pattern.match(mapOf("petType" to "cat", "age" to 4)))
                            assertFailure(pattern.match(mapOf("petType" to "dog", "age" to 4)))
                            assertFailure(pattern.match(mapOf("petType" to "bird", "name" to "Tweety")))
                        }
                    }
                },
                multiVersionCompositeCase(name = "discriminator oneOf with refs", OpenApiVersion.OAS30, OpenApiVersion.OAS31) {
                    schema("Dog") {
                        schema {
                            put("type", "object")
                            put("properties", mapOf("petType" to mapOf("type" to "string"), "name" to mapOf("type" to "string")))
                            put("required", listOf("petType", "name"))
                        }
                    }
                    schema("Cat") {
                        schema {
                            put("type", "object")
                            put("properties", mapOf("petType" to mapOf("type" to "string"), "age" to mapOf("type" to "integer")))
                            put("required", listOf("petType", "age"))
                        }
                    }
                    schema("Pet") {
                        schema {
                            put("oneOf", listOf(mapOf("\$ref" to "#/components/schemas/Dog"), mapOf("\$ref" to "#/components/schemas/Cat")))
                            put("discriminator", mapOf(
                                "propertyName" to "petType",
                                "mapping" to mapOf("dog" to "#/components/schemas/Dog", "cat" to "#/components/schemas/Cat")
                            ))
                        }
                    }
                    validate { patterns, resolver ->
                        val petPattern = patterns.getValue("Pet")
                        assertSuccess(petPattern.match(mapOf("petType" to "dog", "name" to "Fido"), resolver))
                        assertSuccess(petPattern.match(mapOf("petType" to "cat", "age" to 4), resolver))
                        assertFailure(petPattern.match(mapOf("petType" to "dog", "age" to 4), resolver))
                        assertFailure(petPattern.match(mapOf("petType" to "bird", "name" to "Tweety"), resolver))
                    }
                },
                multiVersionCompositeCase(name = "discriminator oneOf with multiple aliases targeting the same schema", OpenApiVersion.OAS30, OpenApiVersion.OAS31) {
                    schema("Dog") {
                        schema {
                            put("type", "object")
                            put("properties", mapOf("petType" to mapOf("type" to "string"), "breed" to mapOf("type" to "string")))
                            put("required", listOf("petType", "breed"))
                        }
                    }
                    schema("Cat") {
                        schema {
                            put("type", "object")
                            put("properties", mapOf("petType" to mapOf("type" to "string"), "furColour" to mapOf("type" to "string")))
                            put("required", listOf("petType", "furColour"))
                        }
                    }
                    schema("Pet") {
                        schema {
                            put("oneOf", listOf(mapOf("\$ref" to "#/components/schemas/Dog"), mapOf("\$ref" to "#/components/schemas/Cat")))
                            put("discriminator", mapOf(
                                "propertyName" to "petType",
                                "mapping" to mapOf(
                                    "DOG" to "#/components/schemas/Dog",
                                    "CANINE" to "#/components/schemas/Dog",
                                    "CAT" to "#/components/schemas/Cat"
                                )
                            ))
                        }
                    }
                    validate { patterns, resolver ->
                        val petPattern = patterns.getValue("Pet")
                        assertSuccess(petPattern.match(mapOf("petType" to "DOG", "breed" to "Beagle"), resolver))
                        assertSuccess(petPattern.match(mapOf("petType" to "CANINE", "breed" to "Beagle"), resolver))
                        assertSuccess(petPattern.match(mapOf("petType" to "CAT", "furColour" to "Grey"), resolver))
                        assertFailure(petPattern.match(mapOf("petType" to "DOG", "furColour" to "Grey"), resolver))
                    }
                },
                multiVersionCompositeCase(name = "discriminator anyOf with explicit mappings", OpenApiVersion.OAS30, OpenApiVersion.OAS31) {
                    schema("Dog") {
                        schema {
                            put("type", "object")
                            put("properties", mapOf("petType" to mapOf("type" to "string"), "breed" to mapOf("type" to "string")))
                            put("required", listOf("petType", "breed"))
                        }
                    }
                    schema("Cat") {
                        schema {
                            put("type", "object")
                            put("properties", mapOf("petType" to mapOf("type" to "string"), "furColour" to mapOf("type" to "string")))
                            put("required", listOf("petType", "furColour"))
                        }
                    }
                    schema("Pet") {
                        schema {
                            put("anyOf", listOf(mapOf("\$ref" to "#/components/schemas/Dog"), mapOf("\$ref" to "#/components/schemas/Cat")))
                            put("discriminator", mapOf(
                                "propertyName" to "petType",
                                "mapping" to mapOf("DOG" to "#/components/schemas/Dog", "CAT" to "#/components/schemas/Cat")
                            ))
                        }
                    }
                    validate { patterns, resolver ->
                        val petPattern = patterns.getValue("Pet")
                        assertSuccess(petPattern.match(mapOf("petType" to "DOG", "breed" to "Beagle"), resolver))
                        assertSuccess(petPattern.match(mapOf("petType" to "CAT", "furColour" to "Grey"), resolver))
                        assertFailure(petPattern.match(mapOf("petType" to "DOG", "furColour" to "Grey"), resolver))
                    }
                },
                multiVersionCompositeCase(name = "discriminator oneOf branch with subset of root mappings", OpenApiVersion.OAS30, OpenApiVersion.OAS31) {
                    schema("Dog") {
                        schema {
                            put("type", "object")
                            put("properties", mapOf("petType" to mapOf("type" to "string"), "breed" to mapOf("type" to "string")))
                            put("required", listOf("petType", "breed"))
                            put("discriminator", mapOf(
                                "propertyName" to "petType",
                                "mapping" to mapOf("DOG" to "#/components/schemas/Dog")
                            ))
                        }
                    }
                    schema("Cat") {
                        schema {
                            put("type", "object")
                            put("properties", mapOf("petType" to mapOf("type" to "string"), "furColour" to mapOf("type" to "string")))
                            put("required", listOf("petType", "furColour"))
                        }
                    }
                    schema("Pet") {
                        schema {
                            put("oneOf", listOf(mapOf("\$ref" to "#/components/schemas/Dog"), mapOf("\$ref" to "#/components/schemas/Cat")))
                            put("discriminator", mapOf(
                                "propertyName" to "petType",
                                "mapping" to mapOf("DOG" to "#/components/schemas/Dog", "CAT" to "#/components/schemas/Cat")
                            ))
                        }
                    }
                    validate { patterns, resolver ->
                        val petPattern = patterns.getValue("Pet")
                        assertSuccess(petPattern.match(mapOf("petType" to "DOG", "breed" to "Beagle"), resolver))
                        assertSuccess(petPattern.match(mapOf("petType" to "CAT", "furColour" to "Grey"), resolver))
                    }
                }
            ).flatten().stream()
        }

        @JvmStatic
        fun refScenarios(): Stream<Arguments> {
            return listOf(
                multiVersionCompositeCase(name = "standard ref schema", OpenApiVersion.OAS30, OpenApiVersion.OAS31) {
                    schema("ActualObject") {
                        schema {
                            put("type", "object")
                            put("properties", mapOf("id" to mapOf("type" to "integer"), "name" to mapOf("type" to "string")))
                            put("required", listOf("id", "name"))
                        }
                    }
                    schema("RefWrapper") {
                        schema {
                            put("\$ref", "#/components/schemas/ActualObject")
                        }
                        validate { pattern ->
                            assertThat(pattern).isInstanceOf(io.specmatic.core.pattern.DeferredPattern::class.java)
                        }
                    }
                },
                singleVersionCompositeCase(name = "ref to schema with sibling constraints", OpenApiVersion.OAS31) {
                    schema("JustAStringSchema") {
                        schema {
                            put("type", "string")
                        }
                        validate { pattern ->
                            assertThat(pattern).isInstanceOf(StringPattern::class.java)
                        }
                    }
                    schema("EmailRef") {
                        schema {
                            put("\$ref", "#/components/schemas/JustAStringSchema")
                            put("format", "email")
                        }
                        validate { pattern ->
                            assertThat(pattern).isInstanceOf(DeferredPattern::class.java)
                        }
                    }
                    validate { patterns, resolver ->
                        val justAStringSchemaPattern = patterns.getValue("JustAStringSchema")
                        assertSuccess(justAStringSchemaPattern.match("test@example.com", resolver))
                        assertSuccess(justAStringSchemaPattern.match("not-an-email", resolver))
                        assertFailure(justAStringSchemaPattern.match(123, resolver))

                        val emailRefPattern = patterns.getValue("EmailRef")
                        assertSuccess(emailRefPattern.match("test@example.com", resolver))
                        assertFailure(emailRefPattern.match("not-an-email", resolver))
                        assertFailure(emailRefPattern.match(123, resolver))
                    }
                },
                singleVersionCompositeCase(name = "nested ref with sibling constraints", OpenApiVersion.OAS31) {
                    schema("JustAStringSchema") {
                        schema {
                            put("type", "string")
                        }
                        validate { pattern ->
                            assertThat(pattern).isInstanceOf(StringPattern::class.java)
                        }
                    }
                    schema("EmailRefObject") {
                        schema {
                            put("type", "object")
                            put("properties", mapOf("email" to mapOf("\$ref" to "#/components/schemas/JustAStringSchema", "format" to "email")))
                            put("required", listOf("email"))
                        }
                        validate { pattern ->
                            assertThat(pattern).isInstanceOf(JSONObjectPattern::class.java)
                            assertSuccess(pattern.match(mapOf("email" to "test@example.com")))
                            assertFailure(pattern.match(mapOf("email" to "not-an-email")))
                            assertFailure(pattern.match(mapOf("email" to 123)))
                        }
                    }
                    validate { _, resolver ->
                        assertThat(resolver.newPatterns.keys).containsExactlyInAnyOrder("(JustAStringSchema)", "(EmailRefObject)")
                    }
                },
                multiVersionCompositeCase(name = "object with additionalProperties as ref", OpenApiVersion.OAS30, OpenApiVersion.OAS31) {
                    schema("TagSchema") {
                        schema {
                            put("type", "string")
                            put("minLength", 1)
                        }
                        validate { pattern ->
                            assertThat(pattern).isInstanceOf(StringPattern::class.java)
                        }
                    }
                    schema("TagMap") {
                        schema {
                            put("type", "object")
                            put("additionalProperties", mapOf("\$ref" to "#/components/schemas/TagSchema"))
                        }
                        validate { pattern ->
                            assertThat(pattern).isInstanceOf(JSONObjectPattern::class.java); pattern as JSONObjectPattern
                            assertThat(pattern.additionalProperties).isInstanceOf(AdditionalProperties.PatternConstrained::class.java)
                            assertThat((pattern.additionalProperties as AdditionalProperties.PatternConstrained).pattern).isInstanceOf(DeferredPattern::class.java)
                        }
                    }
                    validate { patterns, resolver ->
                        val tagMapPattern = patterns.getValue("TagMap")
                        assertThat(resolver.newPatterns.keys).containsExactlyInAnyOrder("(TagSchema)", "(TagMap)")
                        assertSuccess(tagMapPattern.match(mapOf("tag" to "test"), resolver))
                        assertFailure(tagMapPattern.match(mapOf("tag" to ""), resolver))
                        assertFailure(tagMapPattern.match(mapOf("tag" to 123), resolver))
                    }
                },
                multiVersionCompositeCase(name = "xml ref inside object property", OpenApiVersion.OAS30, OpenApiVersion.OAS31) {
                    schema("IdSchema") {
                        schema {
                            put("type", "integer")
                            put("minimum", 1)
                        }
                        validate { pattern ->
                            assertThat(pattern).isInstanceOf(NumberPattern::class.java)
                        }
                    }
                    schema("Product") {
                        schema {
                            put("type", "object")
                            put("properties", mapOf(
                                "id" to mapOf("\$ref" to "#/components/schemas/IdSchema", "xml" to mapOf("name" to "id")),
                                "name" to mapOf("type" to "string")
                            ))
                            put("required", listOf("id", "name"))
                            put("xml", mapOf("name" to "Product"))
                        }
                        validate { pattern ->
                            assertThat(pattern).isInstanceOf(io.specmatic.core.pattern.XMLPattern::class.java)
                        }
                    }
                    validate { patterns, resolver ->
                        val productPattern = patterns.getValue("Product")
                        assertSuccess(productPattern.matchParseValue("<Product><id>10</id><name>Soap</name></Product>", resolver))
                        assertFailure(productPattern.matchParseValue("<Product><id>0</id><name>Soap</name></Product>", resolver))
                        assertFailure(productPattern.matchParseValue("<Product><id>ABC</id><name>Soap</name></Product>", resolver))
                    }
                },
                singleVersionCompositeCase(name = "xml ref inside array items", OpenApiVersion.OAS30) {
                    schema("TagSchema") {
                        schema {
                            put("type", "string")
                            put("minLength", 3)
                            put("xml", mapOf("name" to "tag"))
                        }
                        validate { pattern ->
                            assertThat(pattern).isInstanceOf(StringPattern::class.java)
                        }
                    }
                    schema("ProductTags") {
                        schema {
                            put("type", "object")
                            put("properties", mapOf("tags" to mapOf("type" to "array", "items" to mapOf("\$ref" to "#/components/schemas/TagSchema"))))
                            put("required", listOf("tags"))
                            put("xml", mapOf("name" to "Tags"))
                        }
                        validate { pattern ->
                            assertThat(pattern).isInstanceOf(io.specmatic.core.pattern.XMLPattern::class.java)
                        }
                    }
                    validate { patterns, resolver ->
                        val productPattern = patterns.getValue("ProductTags")
                        assertSuccess(productPattern.matchParseValue("<Tags><tag>new</tag><tag>sale</tag></Tags>", resolver))
                        assertFailure(productPattern.matchParseValue("<Tags><tag>AB</tag></Tags>", resolver))
                    }
                },
                singleVersionCompositeCase(name = "xml ref inside array items", OpenApiVersion.OAS31) {
                    schema("TagSchema") {
                        schema {
                            put("type", "string")
                            put("minLength", 3)
                        }
                        validate { pattern ->
                            assertThat(pattern).isInstanceOf(StringPattern::class.java)
                        }
                    }
                    schema("ProductTags") {
                        schema {
                            put("type", "object")
                            put("properties", mapOf(
                                "tags" to mapOf(
                                    "type" to "array",
                                    "items" to mapOf("\$ref" to "#/components/schemas/TagSchema", "xml" to mapOf("name" to "tag"))
                                )
                            ))
                            put("required", listOf("tags"))
                            put("xml", mapOf("name" to "Tags"))
                        }
                        validate { pattern ->
                            assertThat(pattern).isInstanceOf(io.specmatic.core.pattern.XMLPattern::class.java)
                        }
                    }
                    validate { patterns, resolver ->
                        val productPattern = patterns.getValue("ProductTags")
                        assertSuccess(productPattern.matchParseValue("<Tags><tag>new</tag><tag>sale</tag></Tags>", resolver))
                        assertFailure(productPattern.matchParseValue("<Tags><tag>AB</tag></Tags>", resolver))
                    }
                }
            ).flatten().stream()
        }

        @JvmStatic
        fun constScenarios(): Stream<Arguments> {
            return listOf(
                singleVersionCase("string const", OpenApiVersion.OAS31) {
                    schema {
                        put("const", "FIXED")
                    }
                    validate { pattern ->
                        assertThat(pattern).isInstanceOf(ExactValuePattern::class.java)
                        assertSuccess(pattern.match("FIXED"))
                        assertFailure(pattern.match("OTHER"))
                        assertFailure(pattern.match(10))
                    }
                },
                singleVersionCase("number const", OpenApiVersion.OAS31) {
                    schema {
                        put("const", 42)
                    }
                    validate { pattern ->
                        assertThat(pattern).isInstanceOf(ExactValuePattern::class.java)
                        assertSuccess(pattern.match(42))
                        assertFailure(pattern.match(41))
                        assertFailure(pattern.match("42"))
                    }
                },
                singleVersionCase("null const", OpenApiVersion.OAS31) {
                    schema {
                        put("const", null)
                    }
                    validate { pattern ->
                        assertThat(pattern).isInstanceOf(ExactValuePattern::class.java)
                        assertSuccess(pattern.match(null))
                        assertFailure(pattern.match("anything"))
                        assertFailure(pattern.match(0))
                    }
                }
            ).flatten().stream()
        }

        @JvmStatic
        fun xmlSchemaScenarios(): Stream<Arguments> {
            return listOf(
                multiVersionCase("basic object schema with xml name", OpenApiVersion.OAS30, OpenApiVersion.OAS31) {
                    schema {
                        put("type", "object")
                        put("properties", mapOf(
                            "productId" to mapOf("type" to "integer"),
                            "inventory" to mapOf("type" to "integer", "minimum" to 1)
                        ))
                        put("required", listOf("productId", "inventory"))
                        put("xml", mapOf("name" to "Inventory"))
                    }
                    validate { pattern ->
                        assertThat(pattern).isInstanceOf(io.specmatic.core.pattern.XMLPattern::class.java)
                        assertSuccess(pattern.matchParseValue("<Inventory><productId>123</productId><inventory>50</inventory></Inventory>"))
                        assertFailure(pattern.matchParseValue("<Inventory><productId>123</productId><inventory>0</inventory></Inventory>"))
                        assertFailure(pattern.matchParseValue("<Inventory><productId>123</productId><inventory>102</inventory><extra>extra</extra></Inventory>"))
                        assertFailure(pattern.matchParseValue("<Inventory><productId>123</productId></Inventory>"))
                    }
                },
                multiVersionCase("object with xml attribute", OpenApiVersion.OAS30, OpenApiVersion.OAS31) {
                    schema {
                        put("type", "object")
                        put("properties", mapOf(
                            "id" to mapOf("type" to "integer", "xml" to mapOf("attribute" to true)),
                            "name" to mapOf("type" to "string")
                        ))
                        put("required", listOf("id", "name"))
                        put("xml", mapOf("name" to "Product"))
                    }
                    validate { pattern ->
                        assertThat(pattern).isInstanceOf(io.specmatic.core.pattern.XMLPattern::class.java)
                        assertSuccess(pattern.matchParseValue("<Product id=\"123\"><name>Widget</name></Product>"))
                        assertFailure(pattern.matchParseValue("<Product id=\"ABC\"><name>Widget</name></Product>"))
                        assertFailure(pattern.matchParseValue("<Product><name>Widget</name></Product>"))
                    }
                },
                multiVersionCase("object with xml namespace", OpenApiVersion.OAS30, OpenApiVersion.OAS31) {
                    schema {
                        put("type", "object")
                        put("properties", mapOf("value" to mapOf("type" to "string")))
                        put("required", listOf("value"))
                        put("xml", mapOf("name" to "Data", "namespace" to "http://example.com/ns"))
                    }
                    validate { pattern ->
                        assertSuccess(pattern.matchParseValue("<Data xmlns=\"http://example.com/ns\"><value>test</value></Data>"))
                        // assertFailure(pattern.matchParseValue("<Data><value>test</value></Data>")) // TODO: Not sure if this shoudl be strict
                    }
                },
                multiVersionCase("array wrapped in xml", OpenApiVersion.OAS30, OpenApiVersion.OAS31) {
                    schema {
                        put("type", "array")
                        put("items", mapOf("type" to "integer", "xml" to mapOf("name" to "Item")))
                        put("xml", mapOf("name" to "Items", "wrapped" to true))
                    }
                    validate { pattern ->
                        assertThat(pattern).isInstanceOf(io.specmatic.core.pattern.XMLPattern::class.java)
                        assertSuccess(pattern.matchParseValue("<Items><Item>1</Item><Item>2</Item></Items>"))
                        assertFailure(pattern.matchParseValue("<Items><Item>A</Item><Item>B</Item></Items>"))
                    }
                },
                multiVersionCase("array not wrapped in xml", OpenApiVersion.OAS30, OpenApiVersion.OAS31) {
                    schema {
                        put("type", "object")
                        put("properties", mapOf("books" to mapOf("type" to "array", "items" to mapOf("type" to "integer"))))
                        put("required", listOf("books"))
                        put("xml", mapOf("name" to "Books"))
                    }
                    validate { pattern ->
                        assertThat(pattern).isInstanceOf(io.specmatic.core.pattern.XMLPattern::class.java)
                        assertSuccess(pattern.matchParseValue("<Books><books>1</books><books>2</books></Books>"))
                        assertFailure(pattern.matchParseValue("<Books><books>A</books><books>B</books></Books>"))
                    }
                },
                multiVersionCase("nested wrapped xml array with item name", OpenApiVersion.OAS30, OpenApiVersion.OAS31) {
                    schema {
                        put("type", "object")
                        put("properties", mapOf("books" to mapOf("type" to "array", "items" to mapOf("type" to "integer", "xml" to mapOf("name" to "book")))))
                        put("required", listOf("books"))
                        put("xml", mapOf("name" to "Books"))
                    }
                    validate { pattern ->
                        assertThat(pattern).isInstanceOf(io.specmatic.core.pattern.XMLPattern::class.java)
                        assertSuccess(pattern.matchParseValue("<Books><book>1</book><book>2</book></Books>"))
                        assertFailure(pattern.matchParseValue("<Books><book>A</book><book>B</book></Books>"))
                    }
                },
                multiVersionCase("nested xml object structure", OpenApiVersion.OAS30, OpenApiVersion.OAS31) {
                    schema {
                        put("type", "object")
                        put("properties", mapOf(
                            "product" to mapOf(
                                "type" to "object",
                                "properties" to mapOf("id" to mapOf("type" to "integer"), "name" to mapOf("type" to "string")),
                                "required" to listOf("id", "name"),
                                "xml" to mapOf("name" to "Product")
                            ),
                            "quantity" to mapOf("type" to "integer")
                        ))
                        put("required", listOf("product", "quantity"))
                        put("xml", mapOf("name" to "Order"))
                    }
                    validate { pattern ->
                        assertSuccess(pattern.matchParseValue("<Order><Product><id>123</id><name>Widget</name></Product><quantity>10</quantity></Order>"))
                        assertFailure(pattern.matchParseValue("<Order><Product><id>123</id></Product><quantity>10</quantity></Order>"))
                    }
                },
            ).flatten().stream()
        }

        @JvmStatic
        fun casesInvolvingComponents(): Stream<Arguments>  {
            return listOf(
                multiVersionCompositeCase(name = "single element allOf behaves like the target", OpenApiVersion.OAS30, OpenApiVersion.OAS31) {
                    schema("Status") {
                        schema {
                            put("type", "string")
                            put("enum", listOf("Active", "Inactive"))
                        }
                    }
                    schema("Wrapper") {
                        schema {
                            put("type", "object")
                            put("required", listOf("status"))
                            put("properties", mapOf("status" to mapOf("allOf" to listOf(mapOf($$"$ref" to "#/components/schemas/Status")))))
                        }
                    }
                    validate { patterns, resolver ->
                        val wrapperPattern = patterns.getValue("Wrapper")
                        assertFailure(wrapperPattern.match(mapOf("status" to null), resolver))
                        assertSuccess(wrapperPattern.match(mapOf("status" to "Active"), resolver))
                        assertSuccess(wrapperPattern.match(mapOf("status" to "Inactive"), resolver))
                        assertFailure(wrapperPattern.match(mapOf("status" to "SomethingElse"), resolver))
                    }
                },
                singleVersionCompositeCase(name = "single element allOf nullability is retained within the target 3.0", OpenApiVersion.OAS30) {
                    schema("Status") {
                        schema {
                            put("type", "string")
                            put("enum", listOf("Active", "Inactive"))
                        }
                    }
                    schema("NullableWrapper") {
                        schema {
                            put("type", "object")
                            put("properties", mapOf(
                                "allOfStatus" to mapOf(
                                    "nullable" to true,
                                    "allOf" to listOf(mapOf($$"$ref" to "#/components/schemas/Status"))
                                ),
                                "anyOfStatus" to mapOf(
                                    "nullable" to true,
                                    "anyOf" to listOf(mapOf($$"$ref" to "#/components/schemas/Status"))
                                ),
                                "oneOfStatus" to mapOf(
                                    "nullable" to true,
                                    "oneOf" to listOf(mapOf($$"$ref" to "#/components/schemas/Status"))
                                ),
                                "allOfAnyOfStatus" to mapOf(
                                    "nullable" to true,
                                    "anyOf" to listOf(mapOf("allOf" to listOf(mapOf($$"$ref" to "#/components/schemas/Status"))))
                                ),
                                "allOfOneOfStatus" to mapOf(
                                    "nullable" to true,
                                    "oneOf" to listOf(mapOf("allOf" to listOf(mapOf($$"$ref" to "#/components/schemas/Status"))))
                                ),
                            ))
                        }
                    }
                    validate { patterns, resolver ->
                        val wrapperPattern = patterns.getValue("NullableWrapper")
                        listOf("allOfStatus", "anyOfStatus", "oneOfStatus", "allOfAnyOfStatus", "allOfOneOfStatus").forEach { property ->
                            assertSuccess(wrapperPattern.match(mapOf(property to null), resolver))
                            assertSuccess(wrapperPattern.match(mapOf(property to "Active"), resolver))
                            assertSuccess(wrapperPattern.match(mapOf(property to "Inactive"), resolver))
                            assertFailure(wrapperPattern.match(mapOf(property to "SomethingElse"), resolver))
                        }
                    }
                },
                singleVersionCompositeCase(name = "single element allOf nullability is retained within the target 3.1", OpenApiVersion.OAS30) {
                    schema("Status") {
                        schema {
                            put("type", "string")
                            put("enum", listOf("Active", "Inactive"))
                        }
                    }
                    schema("NullableWrapper") {
                        schema {
                            put("type", "object")
                            put("properties", mapOf(
                                "anyOfStatus" to mapOf(
                                    "anyOf" to listOf(
                                        mapOf("type" to "null"),
                                        mapOf($$"$ref" to "#/components/schemas/Status"),
                                    )
                                ),
                                "oneOfStatus" to mapOf(
                                    "oneOf" to listOf(
                                        mapOf("type" to "null"),
                                        mapOf($$"$ref" to "#/components/schemas/Status"),
                                    ),
                                ),
                                "allOfAnyOfStatus" to mapOf(
                                    "anyOf" to listOf(
                                        mapOf("type" to "null"),
                                        mapOf("allOf" to listOf(mapOf($$"$ref" to "#/components/schemas/Status")))
                                    )
                                ),
                                "allOfOneOfStatus" to mapOf(
                                    "oneOf" to listOf(
                                        mapOf("type" to "null"),
                                        mapOf("allOf" to listOf(mapOf($$"$ref" to "#/components/schemas/Status")))
                                    )
                                ),
                            ))
                        }
                    }
                    validate { patterns, resolver ->
                        val wrapperPattern = patterns.getValue("NullableWrapper")
                        listOf("anyOfStatus", "oneOfStatus", "allOfAnyOfStatus", "allOfOneOfStatus",).forEach { property ->
                            assertSuccess(wrapperPattern.match(mapOf(property to null), resolver))
                            assertSuccess(wrapperPattern.match(mapOf(property to "Active"), resolver))
                            assertSuccess(wrapperPattern.match(mapOf(property to "Inactive"), resolver))
                            assertFailure(wrapperPattern.match(mapOf(property to "SomethingElse"), resolver))
                        }
                    }
                },
            ).flatten().stream()
        }

        private fun Pattern.match(value: Any?, resolver: Resolver = Resolver()): Result {
            val parsedValue = toValue(value)
            return this.matches(parsedValue, resolver)
        }

        private fun Pattern.matchParseValue(value: String?, resolver: Resolver = Resolver()): Result {
            val parsedValue = parsedValue(value)
            return this.matches(parsedValue, resolver)
        }

        private fun assertSuccess(result: Result) {
            if (!result.isSuccess()) fail("Expected success but failed, Report: ${result.reportString()}")
        }

        private fun assertFailure(result: Result) {
            if (result.isSuccess()) fail("Expected failure but succeeded")
            logger.log("<------------------------->")
            logger.log(result.reportString())
            logger.log("<------------------------->")
            logger.boundary()
        }
    }
}
