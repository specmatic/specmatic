package io.specmatic.core.examples.module

import io.specmatic.conversions.OpenApiSpecification
import io.specmatic.core.*
import io.specmatic.core.examples.server.ExampleMismatchMessages
import io.specmatic.core.lifecycle.AfterLoadingStaticExamples
import io.specmatic.core.lifecycle.LifecycleHooks
import io.specmatic.core.pattern.*
import io.specmatic.core.utilities.Flags
import io.specmatic.core.value.JSONObjectValue
import io.specmatic.core.value.NumberValue
import io.specmatic.core.value.StringValue
import io.specmatic.mock.ScenarioStub
import io.specmatic.core.StandardRuleViolation
import io.specmatic.license.core.SpecmaticProtocol
import io.specmatic.reporter.model.SpecType
import io.specmatic.toViolationReportString
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File

private val XML_ONEOF_CONTRACT_WITH_INLINE_EXAMPLES =
    File("src/test/resources/openapi/xml_oneof_document_parcel/api_with_inline_examples.yaml")

class ExampleValidationModuleTest {
    private val exampleValidationModule = ExampleValidationModule(specmaticConfig = SpecmaticConfig())

    @Test
    fun `validates raw JSON projections from a parsed ScenarioStub`(@TempDir tempDir: File) {
        val feature = OpenApiSpecification
            .fromFile(XML_ONEOF_CONTRACT_WITH_INLINE_EXAMPLES.path)
            .toFeature()

        val exampleFile = feature.inlineNamedStubs.first().stub.toExample(tempDir)
        val example = ScenarioStub.readFromFile(exampleFile, strictMode = false)
        assertThat(exampleValidationModule.validateProjectedInlineExample(feature, example).isSuccess()).isTrue()
    }

    @Test
    fun `validation includes ScenarioStub validation errors`() {
        val feature = OpenApiSpecification.fromYAML(
            """
            openapi: 3.0.3
            info: { title: Sample, version: 1.0.0 }
            paths:
              /hello:
                get:
                  responses:
                    '200': { description: ok }
            """.trimIndent(),
            "api.yaml"
        ).toFeature()
        val example = ScenarioStub(
            strictMode = false,
            request = HttpRequest("GET", "/hello"),
            response = HttpResponse(status = 200),
            validationErrors = Result.Failure("validation error")
        )

        val result = exampleValidationModule.validateExample(feature, example)

        assertThat(result).isInstanceOf(Result.Failure::class.java)
        assertThat(result.reportString()).contains("validation error")
    }

    @Test
    fun `should validate inline xml oneOf examples`() {
        val feature = OpenApiSpecification
            .fromFile(XML_ONEOF_CONTRACT_WITH_INLINE_EXAMPLES.path)
            .toFeature()

        val validationResults = exampleValidationModule.validateInlineExamples(feature, feature.inlineNamedStubs)

        assertThat(validationResults.values).allSatisfy { result ->
            assertThat(result.isSuccess()).withFailMessage(result.reportString()).isTrue()
        }
    }

    @Test
    fun `should validate inline examples with discriminators on the base and response schemas`() {
        val feature = OpenApiSpecification
            .fromFile("src/test/resources/openapi/discriminator_inline_examples/pet_discriminators.yaml", lenientMode = true)
            .toFeature()

        val validationResults = exampleValidationModule.validateInlineExamples(feature, feature.inlineNamedStubs)

        assertThat(validationResults.values).allSatisfy { result ->
            assertThat(result.isSuccess()).withFailMessage(result.reportString()).isTrue()
        }
    }

    @Test
    fun `should reject inline example when explicit discriminator mapping value is outside the property enum`() {
        val feature = OpenApiSpecification
            .fromFile("src/test/resources/openapi/discriminator_inline_examples/mapping_value_outside_enum.yaml", lenientMode = true)
            .toFeature()

        val validationResults = exampleValidationModule.validateInlineExamples(feature, feature.inlineNamedStubs)

        assertThat(validationResults.values).hasSize(1)
        assertThat(validationResults.values.single().isSuccess()).isFalse()
    }

    @Test
    fun `should be able to match on pattern tokens instead of literal values`() {
        val scenario = Scenario(
            ScenarioInfo(
            httpRequestPattern = HttpRequestPattern(
                method = "POST",
                httpPathPattern = buildHttpPathPattern("/add"),
                body = JSONObjectPattern(mapOf("first" to NumberPattern(), "second" to NumberPattern()))
            ),
            httpResponsePattern = HttpResponsePattern(
                status = 200,
                body = JSONObjectPattern(mapOf("result" to NumberPattern()))
            ),
                protocol = SpecmaticProtocol.HTTP, specType = SpecType.OPENAPI
        )
        )
        val example = ScenarioStub(
            request = HttpRequest(
                method = "POST",
                path = "/add",
                body = JSONObjectValue(mapOf(
                    "first" to StringValue("(number)"),
                    "second" to NumberValue(10)
                ))
            ),
            response = HttpResponse(
                status = 200,
                body = JSONObjectValue(mapOf(
                    "result" to StringValue("(number)")
                ))
            )
        )

        val result = exampleValidationModule.validateExampleReturningResults(Feature(listOf(scenario), name= "", protocol = SpecmaticProtocol.HTTP), example)
        assertThat(result.toResultIfAny()).isInstanceOf(Result.Success::class.java)
    }

    @Test
    fun `should complain when pattern token does not match the underlying pattern`() {
        val scenario = Scenario(
            ScenarioInfo(
            httpRequestPattern = HttpRequestPattern(
                method = "POST",
                httpPathPattern = buildHttpPathPattern("/add"),
                body = JSONObjectPattern(mapOf("first" to NumberPattern(), "second" to NumberPattern()))
            ),
            httpResponsePattern = HttpResponsePattern(
                status = 200,
                body = JSONObjectPattern(mapOf("result" to NumberPattern()))
            ),
                protocol = SpecmaticProtocol.HTTP, specType = SpecType.OPENAPI
        )
        )
        val example = ScenarioStub(
            request = HttpRequest(
                method = "POST",
                path = "/add",
                body = JSONObjectValue(mapOf(
                    "first" to StringValue("(string)"),
                    "second" to NumberValue(10)
                ))
            ),
            response = HttpResponse(
                status = 200,
                body = JSONObjectValue(mapOf(
                    "result" to StringValue("(uuid)")
                ))
            )
        )

        val result = exampleValidationModule.validateExampleReturningResults(Feature(listOf(scenario), name= "", protocol = SpecmaticProtocol.HTTP), example)
        assertThat(result.report()).isEqualToNormalizingWhitespace("""
        In scenario ""
        API: POST /add -> 200
        ${
            toViolationReportString(
                breadCrumb = "REQUEST.BODY.first",
                details = "Specification expected number but example contained string",
                StandardRuleViolation.TYPE_MISMATCH
            )
        }
        ${
            toViolationReportString(
                breadCrumb = "RESPONSE.BODY.result",
                details = "Specification expected number but example contained uuid",
                StandardRuleViolation.TYPE_MISMATCH
            )
        }
        """.trimIndent())
    }

    @Test
    fun `should match pattern tokens on schema examples`() {
        val pattern = JSONObjectPattern(mapOf("first" to NumberPattern(), "second" to NumberPattern()))
        val example = JSONObjectValue(mapOf("first" to StringValue("(number)"), "second" to NumberValue(10)))

        val scenario = Scenario(ScenarioInfo(patterns = mapOf("(Test)" to pattern),
            protocol = SpecmaticProtocol.HTTP, specType = SpecType.OPENAPI))
        val feature = Feature(listOf(scenario), name= "", protocol = SpecmaticProtocol.HTTP)

        val result = feature.matchResultSchemaFlagBased(null, "Test", example, DefaultMismatchMessages)
        assertThat(result).isInstanceOf(Result.Success::class.java)
    }

    @Test
    fun `should result in a failure on pattern token mismatch on schema examples`() {
        val pattern = JSONObjectPattern(mapOf("first" to NumberPattern(), "second" to NumberPattern()))
        val example = JSONObjectValue(mapOf("first" to StringValue("(string)"), "second" to NumberValue(10)))

        val scenario = Scenario(ScenarioInfo(patterns = mapOf("(Test)" to pattern),
            protocol = SpecmaticProtocol.HTTP, specType = SpecType.OPENAPI))
        val feature = Feature(listOf(scenario), name= "", protocol = SpecmaticProtocol.HTTP)

        val result = feature.matchResultSchemaFlagBased(null, "Test", example, DefaultMismatchMessages)
        assertThat(result).isInstanceOf(Result.Failure::class.java)
        assertThat(result.reportString()).isEqualToNormalizingWhitespace("""
        ${
            toViolationReportString(
                breadCrumb = "first",
                details = DefaultMismatchMessages.patternMismatch("number", "string"),
                StandardRuleViolation.TYPE_MISMATCH
            )
        }
        """.trimIndent())
    }

    @Test
    fun `should provide meaningful error message when 2xx example has path mutation`() {
        val scenario = Scenario(
            ScenarioInfo(
                httpRequestPattern = HttpRequestPattern(method = "GET", httpPathPattern = buildHttpPathPattern("/test/(id:number)/name/(name:string)")),
                httpResponsePattern = HttpResponsePattern(status = 200),
                protocol = SpecmaticProtocol.HTTP, specType = SpecType.OPENAPI
            )
        )
        val feature = Feature(listOf(scenario), name = "", protocol = SpecmaticProtocol.HTTP)
        val example = ScenarioStub(request = HttpRequest(method = "GET", path = "/test/abc/name/123"), response = HttpResponse.OK)
        val result = exampleValidationModule.validateExampleReturningResults(feature, example).toResultIfAny()

        assertThat(result).isInstanceOf(Result.Failure::class.java)
        assertThat(result.reportString()).isEqualToNormalizingWhitespace("""
        In scenario ""
        API: GET /test/(id:number)/name/(name:string) -> 200
        ${toViolationReportString(
            breadCrumb = "REQUEST.PARAMETERS.PATH.id",
            details = ExampleMismatchMessages.typeMismatch("number", "\"abc\"", "string"),
            StandardRuleViolation.TYPE_MISMATCH
        )}
        """.trimIndent())
    }

    @Test
    fun `should not complain when path mutation happens on 4xx example`() {
        val scenario = Scenario(
            ScenarioInfo(
                httpRequestPattern = HttpRequestPattern(method = "GET", httpPathPattern = buildHttpPathPattern("/test/(id:number)/name/(name:string)")),
                httpResponsePattern = HttpResponsePattern(status = 400),
                protocol = SpecmaticProtocol.HTTP, specType = SpecType.OPENAPI
            )
        )
        val feature = Feature(listOf(scenario), name = "", protocol = SpecmaticProtocol.HTTP)
        val example = ScenarioStub(request = HttpRequest(method = "GET", path = "/test/abc/name/123"), response = HttpResponse(status = 400))
        val result = exampleValidationModule.validateExampleReturningResults(feature, example)

        assertThat(result.toResultIfAny()).isInstanceOf(Result.Success::class.java)
    }

    @Test
    fun `should be able to validate partial example`(@TempDir tempDir: File) {
        val scenario = Scenario(
            ScenarioInfo(
                httpRequestPattern = HttpRequestPattern(
                    method = "POST",
                    httpPathPattern = buildHttpPathPattern("/test"),
                    body = JSONObjectPattern(mapOf("name" to StringPattern(), "age" to NumberPattern()))
                ),
                httpResponsePattern = HttpResponsePattern(
                    status = 201,
                    body = JSONObjectPattern(mapOf("id" to NumberPattern(), "name" to StringPattern(), "age" to NumberPattern()))
                ),
                protocol = SpecmaticProtocol.HTTP, specType = SpecType.OPENAPI
            )
        )
        val feature = Feature(listOf(scenario), name = "", protocol = SpecmaticProtocol.HTTP)

        val example = ScenarioStub(
            request = HttpRequest("POST", "/test", body = parsedJSONObject("""{"name": "John"}""")),
            response = HttpResponse(status = 201, body = JSONObjectValue(emptyMap()))
        )
        val exampleFile = example.toPartialExample(tempDir)
        val result = exampleValidationModule.validateExample(feature, exampleFile)

        assertThat(result).isInstanceOf(Result.Success::class.java)
    }

    @Test
    fun `should return failure when partial example has invalid value`(@TempDir tempDir: File) {
        val scenario = Scenario(
            ScenarioInfo(
                httpRequestPattern = HttpRequestPattern(
                    method = "POST",
                    httpPathPattern = buildHttpPathPattern("/test"),
                    body = JSONObjectPattern(mapOf("name" to StringPattern(), "age" to NumberPattern()))
                ),
                httpResponsePattern = HttpResponsePattern(
                    status = 201,
                    body = JSONObjectPattern(mapOf("id" to NumberPattern(), "name" to StringPattern(), "age" to NumberPattern()))
                ),
                protocol = SpecmaticProtocol.HTTP, specType = SpecType.OPENAPI
            )
        )
        val feature = Feature(listOf(scenario), name = "", protocol = SpecmaticProtocol.HTTP)

        val example = ScenarioStub(
            request = HttpRequest("POST", "/test", body = parsedJSONObject("""{"name": 123}""")),
            response = HttpResponse(status = 201, body = parsedJSONObject("""{"id": "abc"}"""))
        )
        val exampleFile = example.toPartialExample(tempDir)
        val result = exampleValidationModule.validateExample(feature, exampleFile)

        assertThat(result).isInstanceOf(Result.Failure::class.java)
        assertThat(result.reportString()).isEqualToNormalizingWhitespace("""
        ${
            toViolationReportString(
                breadCrumb = "partial.REQUEST.BODY.name",
                details = ExampleMismatchMessages.typeMismatch("string", "123", "number"),
                StandardRuleViolation.TYPE_MISMATCH 
            )
        }
        ${
            toViolationReportString(
                breadCrumb = "partial.RESPONSE.BODY.id",
                details = ExampleMismatchMessages.typeMismatch("number", "\"abc\"", "string"),
                StandardRuleViolation.TYPE_MISMATCH
            )
        }
        """.trimIndent())
    }

    @Test
    fun `should be able to validate partial example with pattern tokens`(@TempDir tempDir: File) {
        val scenario = Scenario(
            ScenarioInfo(
                httpRequestPattern = HttpRequestPattern(
                    method = "POST",
                    httpPathPattern = buildHttpPathPattern("/test"),
                    body = JSONObjectPattern(mapOf("name" to StringPattern(), "age" to NumberPattern()))
                ),
                httpResponsePattern = HttpResponsePattern(
                    status = 201,
                    body = JSONObjectPattern(mapOf("id" to NumberPattern(), "name" to StringPattern(), "age" to NumberPattern()))
                ),
                protocol = SpecmaticProtocol.HTTP, specType = SpecType.OPENAPI
            )
        )
        val feature = Feature(listOf(scenario), name = "", protocol = SpecmaticProtocol.HTTP)

        val example = ScenarioStub(
            request = HttpRequest("POST", "/test", body = parsedJSONObject("""{"name": "(number)", "age": "(number)"}""")),
            response = HttpResponse(status = 201, body = parsedJSONObject("""{"id": "(string)"}"""))
        )
        val exampleFile = example.toPartialExample(tempDir)
        val result = exampleValidationModule.validateExample(feature, exampleFile)

        assertThat(result).isInstanceOf(Result.Failure::class.java)
        assertThat(result.reportString()).isEqualToNormalizingWhitespace("""
        ${
            toViolationReportString(
                breadCrumb = "partial.REQUEST.BODY.name",
                details = ExampleMismatchMessages.patternMismatch("string", "number"),
                StandardRuleViolation.TYPE_MISMATCH
            )
        }
        ${
            toViolationReportString(
                breadCrumb = "partial.RESPONSE.BODY.id",
                details = ExampleMismatchMessages.patternMismatch("number", "string"),
                StandardRuleViolation.TYPE_MISMATCH
            )
        }
        """.trimIndent())
    }

    @Test
    fun `should return failure when values are missing on non-partial example`(@TempDir tempDir: File) {
        val scenario = Scenario(
            ScenarioInfo(
                httpRequestPattern = HttpRequestPattern(
                    method = "POST",
                    httpPathPattern = buildHttpPathPattern("/test"),
                    body = JSONObjectPattern(mapOf("name" to StringPattern(), "age" to NumberPattern()))
                ),
                httpResponsePattern = HttpResponsePattern(
                    status = 201,
                    body = JSONObjectPattern(mapOf("id" to NumberPattern(), "name" to StringPattern(), "age" to NumberPattern()))
                ),
                protocol = SpecmaticProtocol.HTTP, specType = SpecType.OPENAPI
            )
        )
        val feature = Feature(listOf(scenario), name = "", protocol = SpecmaticProtocol.HTTP)

        val example = ScenarioStub(
            request = HttpRequest("POST", "/test", body = parsedJSONObject("""{"name": "John"}""")),
            response = HttpResponse(status = 201, body = JSONObjectValue(emptyMap()))
        )
        val exampleFile = tempDir.resolve("example.json")
        exampleFile.writeText(example.toJSON().toStringLiteral())
        val result = exampleValidationModule.validateExample(feature, exampleFile)

        assertThat(result).isInstanceOf(Result.Failure::class.java)
        assertThat(result.reportString()).isEqualToNormalizingWhitespace("""
        ${
            toViolationReportString(
                breadCrumb = "REQUEST.BODY.age",
                details = ExampleMismatchMessages.expectedKeyWasMissing("property", "age"),
                StandardRuleViolation.REQUIRED_PROPERTY_MISSING
            )
        }
        ${
            toViolationReportString(
                breadCrumb = "RESPONSE.BODY.id",
                details = ExampleMismatchMessages.expectedKeyWasMissing("property", "id"),
                StandardRuleViolation.REQUIRED_PROPERTY_MISSING
            )
        }
        ${
            toViolationReportString(
                breadCrumb = "RESPONSE.BODY.name",
                details = ExampleMismatchMessages.expectedKeyWasMissing("property", "name"),
                StandardRuleViolation.REQUIRED_PROPERTY_MISSING
            )
        }
        ${
            toViolationReportString(
                breadCrumb = "RESPONSE.BODY.age",
                details = ExampleMismatchMessages.expectedKeyWasMissing("property", "age"),
                StandardRuleViolation.REQUIRED_PROPERTY_MISSING
            )
        }
        """.trimIndent())
    }

    @Test
    fun `should complain when response does not adhere to attribute selection`(@TempDir tempDir: File) {
        val scenario = Scenario(
            ScenarioInfo(
                httpRequestPattern = HttpRequestPattern(
                    method = "GET",
                    httpPathPattern = buildHttpPathPattern("/test"),
                    httpQueryParamPattern = HttpQueryParamPattern(mapOf("columns" to QueryParameterScalarPattern(StringPattern())))
                ),
                httpResponsePattern = HttpResponsePattern(
                    status = 201,
                    body = ListPattern(JSONObjectPattern(mapOf("id" to NumberPattern(), "name" to StringPattern(), "age" to NumberPattern())))
                ),
                protocol = SpecmaticProtocol.HTTP, specType = SpecType.OPENAPI
            )
        ).copy(attributeSelectionPattern = AttributeSelectionPattern(defaultFields = listOf("id"), queryParamKey = "columns"))
        val feature = Feature(listOf(scenario), name = "", protocol = SpecmaticProtocol.HTTP)

        val example = ScenarioStub(
            request = HttpRequest("GET", "/test", queryParams = QueryParameters(mapOf("columns" to "name"))),
            response = HttpResponse(status = 201, body = parsedJSONArray("""[ {"age": 10, "extra": "value"} ]"""))
        )
        val exampleFile = example.toExample(tempDir)
        val result = exampleValidationModule.validateExample(feature, exampleFile)

        assertThat(result).isInstanceOf(Result.Failure::class.java)
        assertThat(result.reportString()).isEqualToNormalizingWhitespace("""
        ${
            toViolationReportString(
                breadCrumb = "RESPONSE.BODY[0].id",
                details = AttributeSelectionWithExampleMismatchMessages.expectedKeyWasMissing("property", "id"),
                StandardRuleViolation.REQUIRED_PROPERTY_MISSING
            )
        }
        ${
            toViolationReportString(
                breadCrumb = "RESPONSE.BODY[0].name",
                details = AttributeSelectionWithExampleMismatchMessages.expectedKeyWasMissing("property", "name"),
                StandardRuleViolation.REQUIRED_PROPERTY_MISSING
            )
        }
        ${
            toViolationReportString(
                breadCrumb = "RESPONSE.BODY[0].age",
                details = AttributeSelectionWithExampleMismatchMessages.unexpectedKey("property", "age"),
                StandardRuleViolation.UNKNOWN_PROPERTY
            )
        }
        ${
            toViolationReportString(
                breadCrumb = "RESPONSE.BODY[0].extra",
                details = AttributeSelectionWithExampleMismatchMessages.unexpectedKey("property", "extra"), 
                StandardRuleViolation.UNKNOWN_PROPERTY
            )
        }
        """.trimIndent())
    }

    @Test
    fun `should not complain when mandatory keys are missing because they're not attribute selected`(@TempDir tempDir: File) {
        val scenario = Scenario(
            ScenarioInfo(
                httpRequestPattern = HttpRequestPattern(
                    method = "GET",
                    httpPathPattern = buildHttpPathPattern("/test"),
                    httpQueryParamPattern = HttpQueryParamPattern(mapOf("columns" to QueryParameterScalarPattern(StringPattern())))
                ),
                httpResponsePattern = HttpResponsePattern(
                    status = 201,
                    body = ListPattern(JSONObjectPattern(mapOf("id" to NumberPattern(), "name" to StringPattern(), "age" to NumberPattern())))
                ),
                protocol = SpecmaticProtocol.HTTP, specType = SpecType.OPENAPI
            )
        ).copy(attributeSelectionPattern = AttributeSelectionPattern(defaultFields = listOf("id"), queryParamKey = "columns"))
        val feature = Feature(listOf(scenario), name = "", protocol = SpecmaticProtocol.HTTP)

        val example = ScenarioStub(
            request = HttpRequest("GET", "/test", queryParams = QueryParameters(mapOf("columns" to "name"))),
            response = HttpResponse(status = 201, body = parsedJSONArray("""[ {"id": 10, "name": "JohnDoe"} ]"""))
        )
        val exampleFile = example.toExample(tempDir)
        val result = exampleValidationModule.validateExample(feature, exampleFile)

        assertThat(result).isInstanceOf(Result.Success::class.java)
    }

    @Test
    fun `attribute selection should work with partial example`(@TempDir tempDir: File) {
        val scenario = Scenario(
            ScenarioInfo(
                httpRequestPattern = HttpRequestPattern(
                    method = "GET",
                    httpPathPattern = buildHttpPathPattern("/test"),
                    httpQueryParamPattern = HttpQueryParamPattern(mapOf("columns" to QueryParameterScalarPattern(StringPattern())))
                ),
                httpResponsePattern = HttpResponsePattern(
                    status = 201,
                    body = ListPattern(JSONObjectPattern(mapOf("id" to NumberPattern(), "name" to StringPattern(), "age" to NumberPattern())))
                ),
                protocol = SpecmaticProtocol.HTTP, specType = SpecType.OPENAPI
            )
        ).copy(attributeSelectionPattern = AttributeSelectionPattern(defaultFields = listOf("id"), queryParamKey = "columns"))
        val feature = Feature(listOf(scenario), name = "", protocol = SpecmaticProtocol.HTTP)

        val invalidExample = ScenarioStub(
            request = HttpRequest("GET", "/test", queryParams = QueryParameters(mapOf("columns" to "name"))),
            response = HttpResponse(status = 201, body = parsedJSONArray("""[ {"age": 10, "extra": "value"} ]"""))
        )
        val validExample = ScenarioStub(
            request = HttpRequest("GET", "/test", queryParams = QueryParameters(mapOf("columns" to "name"))),
            response = HttpResponse(status = 201, body = parsedJSONArray("""[ {"id": 10, "name": "JohnDoe"} ]"""))
        )

        val partialInvalidExample = invalidExample.toPartialExample(tempDir)
        val partialInvalidExampleResult = exampleValidationModule.validateExample(feature, partialInvalidExample)

        val partialValidExample = validExample.toPartialExample(tempDir)
        val partialValidExampleResult = exampleValidationModule.validateExample(feature, partialValidExample)

        assertThat(partialValidExampleResult).isInstanceOf(Result.Success::class.java)
        assertThat(partialInvalidExampleResult).isInstanceOf(Result.Failure::class.java)
        assertThat(partialInvalidExampleResult.reportString()).isEqualToNormalizingWhitespace("""
        
        ${
            toViolationReportString(
                breadCrumb = "partial.RESPONSE.BODY[0].id",
                details = AttributeSelectionWithExampleMismatchMessages.expectedKeyWasMissing("property", "id"),
                StandardRuleViolation.REQUIRED_PROPERTY_MISSING
            )
        }
        ${
            toViolationReportString(
                breadCrumb = "partial.RESPONSE.BODY[0].name",
                details = AttributeSelectionWithExampleMismatchMessages.expectedKeyWasMissing("property", "name"),
                StandardRuleViolation.REQUIRED_PROPERTY_MISSING
            )
        }
        ${
            toViolationReportString(
                breadCrumb = "partial.RESPONSE.BODY[0].age",
                details = AttributeSelectionWithExampleMismatchMessages.unexpectedKey("property", "age"),
                StandardRuleViolation.UNKNOWN_PROPERTY
            )
        }
        ${
            toViolationReportString(
                breadCrumb = "partial.RESPONSE.BODY[0].extra",
                details = AttributeSelectionWithExampleMismatchMessages.unexpectedKey("property", "extra"),
                StandardRuleViolation.UNKNOWN_PROPERTY
            )
        }
        """.trimIndent())
    }

    @Test
    fun `should complain if additional out-of-spec headers are included in the example`(@TempDir tempDir: File) {
        val scenario = Scenario(ScenarioInfo(
            httpRequestPattern = HttpRequestPattern(
                method = "GET",
                httpPathPattern = buildHttpPathPattern("/test"),
                headersPattern = HttpHeadersPattern(mapOf("REQUEST-HEADER" to StringPattern()))
            ),
            httpResponsePattern = HttpResponsePattern(
                status = 200,
                headersPattern = HttpHeadersPattern(mapOf("RESPONSE-HEADER" to StringPattern()))
            ),
            protocol = SpecmaticProtocol.HTTP, specType = SpecType.OPENAPI
        ))
        val feature = Feature(listOf(scenario), name = "", protocol = SpecmaticProtocol.HTTP)
        val example = ScenarioStub(
            request = HttpRequest("GET", "/test", headers = mapOf("REQUEST-HEADER" to "request-value", "EXTRA-HEADER" to "extra-value")),
            response = HttpResponse(status = 200, headers = mapOf("RESPONSE-HEADER" to "response-value", "EXTRA-HEADER" to "extra-value"))
        ).toExample(tempDir)
        val result = exampleValidationModule.validateExample(feature, example)

        assertThat(result).isInstanceOf(Result.Failure::class.java)
        assertThat(result.reportString()).isEqualToNormalizingWhitespace("""
        ${
            toViolationReportString(
                breadCrumb = "REQUEST.PARAMETERS.HEADER.EXTRA-HEADER",
                details = ExampleMismatchMessages.unexpectedKey("header", "EXTRA-HEADER"),
                StandardRuleViolation.UNKNOWN_PROPERTY
            )
        }
        ${
            toViolationReportString(
                breadCrumb = "RESPONSE.HEADER.EXTRA-HEADER",
                details = ExampleMismatchMessages.unexpectedKey("header", "EXTRA-HEADER"),
                StandardRuleViolation.UNKNOWN_PROPERTY
            )
        }
        """.trimIndent())
    }

    @Test
    fun `should validate additional headers if the example is partial`(@TempDir tempDir: File) {
        val scenario = Scenario(ScenarioInfo(
            httpRequestPattern = HttpRequestPattern(
                method = "GET",
                httpPathPattern = buildHttpPathPattern("/test"),
                headersPattern = HttpHeadersPattern(mapOf("REQUEST-HEADER" to StringPattern()))
            ),
            httpResponsePattern = HttpResponsePattern(
                status = 200,
                headersPattern = HttpHeadersPattern(mapOf("RESPONSE-HEADER" to StringPattern()))
            ),
            protocol = SpecmaticProtocol.HTTP, specType = SpecType.OPENAPI
        ))
        val feature = Feature(listOf(scenario), name = "", protocol = SpecmaticProtocol.HTTP)
        val example = ScenarioStub(
            request = HttpRequest("GET", "/test", headers = mapOf("REQUEST-HEADER" to "request-value", "EXTRA-HEADER" to "extra-value")),
            response = HttpResponse(status = 200, headers = mapOf("RESPONSE-HEADER" to "response-value", "EXTRA-HEADER" to "extra-value"))
        ).toPartialExample(tempDir)
        val result = exampleValidationModule.validateExample(feature, example)

        assertThat(result).isInstanceOf(Result.Failure::class.java)
        assertThat(result.reportString()).isEqualToNormalizingWhitespace("""
        ${
            toViolationReportString(
                breadCrumb = "partial.REQUEST.PARAMETERS.HEADER.EXTRA-HEADER",
                details = ExampleMismatchMessages.unexpectedKey("header", "EXTRA-HEADER"),
                StandardRuleViolation.UNKNOWN_PROPERTY
            )
        }
        ${
            toViolationReportString(
                breadCrumb = "partial.RESPONSE.HEADER.EXTRA-HEADER",
                details = ExampleMismatchMessages.unexpectedKey("header", "EXTRA-HEADER"),
                StandardRuleViolation.UNKNOWN_PROPERTY
            )
        }
        """.trimIndent())
    }

    @Test
    fun `should allow additional headers if extensible schema is set`(@TempDir tempDir: File) {
        val scenario = Scenario(ScenarioInfo(
            httpRequestPattern = HttpRequestPattern(
                method = "GET",
                httpPathPattern = buildHttpPathPattern("/test"),
                headersPattern = HttpHeadersPattern(mapOf("REQUEST-HEADER" to StringPattern()))
            ),
            httpResponsePattern = HttpResponsePattern(
                status = 200,
                headersPattern = HttpHeadersPattern(mapOf("RESPONSE-HEADER" to StringPattern()))
            ),
            protocol = SpecmaticProtocol.HTTP, specType = SpecType.OPENAPI
        ))
        val example = ScenarioStub(
            request = HttpRequest("GET", "/test", headers = mapOf("REQUEST-HEADER" to "request-value", "EXTRA-HEADER" to "extra-value")),
            response = HttpResponse(status = 200, headers = mapOf("RESPONSE-HEADER" to "response-value", "EXTRA-HEADER" to "extra-value"))
        ).toExample(tempDir)

        Flags.using(Flags.EXTENSIBLE_SCHEMA to "true") {
            val feature = Feature(listOf(scenario), name = "", protocol = SpecmaticProtocol.HTTP)
            val result = exampleValidationModule.validateExample(feature, example)
            assertThat(result).isInstanceOf(Result.Success::class.java)
        }
    }

    @Test
    fun `should validate request content-type for 4xx examples along with path structure and method`(@TempDir tempDir: File) {
        val scenario = Scenario(ScenarioInfo(
            httpRequestPattern = HttpRequestPattern(
                method = "GET",
                httpPathPattern = buildHttpPathPattern("/test"),
                headersPattern = HttpHeadersPattern(contentType = "application/json-patch-query+json")
            ),
            httpResponsePattern = HttpResponsePattern(status = 400),
            protocol = SpecmaticProtocol.HTTP, specType = SpecType.OPENAPI
        ))
        val example = ScenarioStub(
            request = HttpRequest("GET", "/test", headers = mapOf("Content-Type" to "application/json")),
            response = HttpResponse(status = 400, headers = mapOf("Content-Type" to "application/json"))
        ).toExample(tempDir)
        val feature = Feature(listOf(scenario), name = "", protocol = SpecmaticProtocol.HTTP)
        val result = exampleValidationModule.validateExample(feature, example)

        assertThat(result).isInstanceOf(Result.Failure::class.java)
    }

    @Test
    fun `should validate external examples when media types have parameters`() {
        val openApiFile = parameterizedMediaTypeSpec("valid/api.yaml")
        val feature = OpenApiSpecification.fromFile(openApiFile.canonicalPath).toFeature()
        val example = openApiFile.resolveSibling("api_examples/create_order.json")

        val result = exampleValidationModule.validateExample(feature, example)

        assertThat(result).isInstanceOf(Result.Success::class.java)
    }

    @Test
    fun `should reject external examples with media type parameters when payload does not match`() {
        val openApiFile = parameterizedMediaTypeSpec("invalid_payload/api.yaml")
        val feature = OpenApiSpecification.fromFile(openApiFile.canonicalPath).toFeature()
        val example = openApiFile.resolveSibling("api_examples/create_order.json")

        val result = exampleValidationModule.validateExample(feature, example)

        assertThat(result).isInstanceOf(Result.Failure::class.java)
        assertThat(result.reportString()).contains("REQUEST.BODY.id")
    }

    @Test
    fun `should reject external examples with unmatched media type parameters`() {
        val openApiFile = parameterizedMediaTypeSpec("unmatched_content_type/api.yaml")
        val feature = OpenApiSpecification.fromFile(openApiFile.canonicalPath).toFeature()
        val example = openApiFile.resolveSibling("api_examples/create_order.json")

        val result = exampleValidationModule.validateExample(feature, example)

        assertThat(result).isInstanceOf(Result.Failure::class.java)
    }

    @Test
    fun `should be able to validate examples where the OAS has shadowed paths`() {
        val openApiFile = File("src/test/resources/openapi/has_shadow_paths/api.yaml")
        val feature = OpenApiSpecification.fromFile(openApiFile.canonicalPath).toFeature()
        val validExamplesDir = openApiFile.resolveSibling("valid_examples")
        val examples = validExamplesDir.listFiles()

        assertThat(examples).allSatisfy { example ->
            val result = exampleValidationModule.validateExample(feature, example)
            assertThat(result).isInstanceOf(Result.Success::class.java)
        }
    }

    @Test
    fun `should provide accurate errors when shadowed paths have invalid external examples`() {
        val openApiFile = File("src/test/resources/openapi/has_shadow_paths/api.yaml")
        val feature = OpenApiSpecification.fromFile(openApiFile.canonicalPath).toFeature()
        val invalidExamplesDir = openApiFile.resolveSibling("invalid_examples")
        val examples = invalidExamplesDir.listFiles()

        assertThat(examples).allSatisfy { example ->
            val requestPath = ScenarioStub.readFromFile(example, strictMode = false)
                .requestElsePartialRequest().path
            val result = exampleValidationModule.validateExample(feature, example)

            assertThat(result).isInstanceOf(Result.Failure::class.java)
            assertThat(result.reportString()).satisfiesAnyOf(
                {
                    assertThat(requestPath).isIn("/test/latest", "/123/reports/456")
                    assertThat(it).isEqualToNormalizingWhitespace("""
                    ${toViolationReportString(
                        breadCrumb = "REQUEST.BODY.value",
                        details = ExampleMismatchMessages.typeMismatch("boolean", "123", "number"),
                        StandardRuleViolation.TYPE_MISMATCH
                    )}
                    ${toViolationReportString(
                        breadCrumb = "RESPONSE.BODY.value",
                        details = ExampleMismatchMessages.typeMismatch("boolean", "123", "number"),
                        StandardRuleViolation.TYPE_MISMATCH
                    )}
                    """.trimIndent())
                },
                {
                    assertThat(requestPath).isIn("/test/123", "/reports/123/latest")
                    assertThat(it).isEqualToNormalizingWhitespace("""
                    ${toViolationReportString(
                        breadCrumb = "REQUEST.BODY.value",
                        details = ExampleMismatchMessages.typeMismatch("number", "true", "boolean"),
                        StandardRuleViolation.TYPE_MISMATCH
                    )}
                    ${toViolationReportString(
                        breadCrumb = "RESPONSE.BODY.value",
                        details = ExampleMismatchMessages.typeMismatch("number", "true", "boolean"),
                        StandardRuleViolation.TYPE_MISMATCH
                    )}
                    """.trimIndent())
                }
            )
        }
    }

    @Test
    fun `callLifecycleHook preserves stubToken and filePath for transient and persistent examples`(@TempDir tempDir: File) {
        val feature = OpenApiSpecification
            .fromFile(XML_ONEOF_CONTRACT_WITH_INLINE_EXAMPLES.path)
            .toFeature()

        val persistentFile = tempDir.resolve("persistent.json")
        persistentFile.writeText(
            """
            {
              "http-request": { "method": "POST", "path": "/documents", "body": { "type": "document", "title": "Doc" } },
              "http-response": { "status": 200, "body": { "id": "1" } }
            }
            """.trimIndent()
        )
        val transientFile = tempDir.resolve("transient.json")
        transientFile.writeText(
            """
            {
              "transient": true,
              "http-request": { "method": "POST", "path": "/documents", "body": { "type": "document", "title": "Doc" } },
              "http-response": { "status": 200, "body": { "id": "2" } }
            }
            """.trimIndent()
        )
        val stubIdFile = tempDir.resolve("stub-id.json")
        stubIdFile.writeText(
            """
            {
              "http-stub-id": "token-1",
              "http-request": { "method": "POST", "path": "/documents", "body": { "type": "document", "title": "Doc" } },
              "http-response": { "status": 200, "body": { "id": "3" } }
            }
            """.trimIndent()
        )

        val captured = mutableListOf<ScenarioStub>()
        val hook = AfterLoadingStaticExamples { _, examples ->
            captured += examples.flatMap { it.second }
            Result.Success()
        }
        LifecycleHooks.afterLoadingStaticExamples.register(hook)
        try {
            val result = exampleValidationModule.callLifecycleHook(
                feature,
                listOf(
                    ScenarioStub.readFromFile(persistentFile, strictMode = false),
                    ScenarioStub.readFromFile(transientFile, strictMode = false),
                    ScenarioStub.readFromFile(stubIdFile, strictMode = false),
                )
            )
            assertThat(result.isSuccess()).isTrue()
        } finally {
            LifecycleHooks.afterLoadingStaticExamples.remove(hook)
        }

        assertThat(captured).hasSize(3)
        assertThat(captured[0].stubToken).isNull()
        assertThat(captured[0].filePath).isEqualTo(persistentFile.path)
        assertThat(captured[1].stubToken).isNotNull()
        assertThat(captured[1].filePath).isEqualTo(transientFile.path)
        assertThat(captured[2].stubToken).isEqualTo("token-1")
        assertThat(captured[2].filePath).isEqualTo(stubIdFile.path)
    }

    private fun ScenarioStub.toPartialExample(tempDir: File): File {
        val example = JSONObjectValue(mapOf("partial" to this.toJSON()))
        val exampleFile = tempDir.resolve("example.json")
        exampleFile.writeText(example.toStringLiteral())
        return exampleFile
    }

    private fun ScenarioStub.toExample(tempDir: File): File {
        val example = this.toJSON()
        val exampleFile = tempDir.resolve("example.json")
        exampleFile.writeText(example.toStringLiteral())
        return exampleFile
    }

    private fun parameterizedMediaTypeSpec(relativePath: String): File {
        return File("src/test/resources/openapi/parameterized_media_type_examples/$relativePath")
    }
}
