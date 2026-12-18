package io.specmatic.conversions

import io.specmatic.testPort

import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.dataformat.yaml.YAMLFactory
import integration_tests.testCount
import io.ktor.util.reflect.*
import io.mockk.every
import io.mockk.mockk
import io.mockk.unmockkAll
import io.specmatic.conversions.lenient.CollectorContext
import io.specmatic.core.*
import io.specmatic.core.SPECMATIC_RESULT_HEADER
import io.specmatic.core.log.CompositePrinter
import io.specmatic.core.log.LogMessage
import io.specmatic.core.log.LogStrategy
import io.specmatic.core.examples.module.ExampleValidationModule
import io.specmatic.core.pattern.*
import io.specmatic.core.utilities.Flags
import io.specmatic.core.utilities.exceptionCauseMessage
import io.specmatic.core.value.EmptyString
import io.specmatic.core.value.BinaryValue
import io.specmatic.core.value.JSONObjectValue
import io.specmatic.core.value.NumberValue
import io.specmatic.core.value.StringValue
import io.specmatic.core.value.Value
import io.specmatic.core.StandardRuleViolation
import io.specmatic.license.core.SpecmaticProtocol
import io.specmatic.toViolationReportString
import io.specmatic.mock.NoMatchingScenario
import io.specmatic.mock.ScenarioStub
import io.specmatic.reporter.commands.InsightsReportOptions
import io.specmatic.reporter.model.SpecType
import io.specmatic.stub.HttpStub
import io.specmatic.stub.HttpStubData
import io.specmatic.stub.captureStandardOutput
import io.specmatic.stub.createStub
import io.specmatic.stub.createStubFromContracts
import io.specmatic.test.ScenarioAsTest
import io.specmatic.test.TestExecutor
import io.specmatic.trimmedLinesString
import io.swagger.v3.core.util.Yaml
import io.swagger.v3.oas.models.OpenAPI
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatCode
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.assertj.core.api.Assertions.fail
import org.junit.jupiter.api.*
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.condition.DisabledOnOs
import org.junit.jupiter.api.condition.OS
import org.junit.jupiter.api.io.CleanupMode
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.Arguments
import org.junit.jupiter.params.provider.MethodSource
import java.io.File
import java.math.BigDecimal
import java.net.ServerSocket
import java.util.*
import java.util.function.Consumer
import java.util.stream.Stream

fun openAPIToString(openAPI: OpenAPI): String {
    return Yaml.pretty(openAPI)
}

internal class OpenApiSpecificationTest {

    data class FormExplodedObjectQueryExampleCase(
        val name: String,
        val specPath: String,
        val expectedQueryParams: Map<String, String>,
        val unexpectedQueryParams: Set<String> = setOf("info")
    ) {
        override fun toString(): String = name
    }

    companion object {
        const val OPENAPI_FILE_WITH_YAML_EXTENSION = "openApiTest.yaml"
        const val OPENAPI_FILE_WITH_YML_EXTENSION = "openApiTest.yml"
        const val OPENAPI_FILE_WITH_REFERENCE = "openApiWithRef.yaml"
        const val PET_OPENAPI_FILE = "Pet.yaml"
        const val SCHEMAS_DIRECTORY = "schemas"

        @JvmStatic
        fun listOfOpenApiFiles(): Stream<Arguments> {
            return Stream.of(
                Arguments.of(OPENAPI_FILE_WITH_YAML_EXTENSION),
                Arguments.of(OPENAPI_FILE_WITH_YML_EXTENSION)
            )
        }

    @JvmStatic
        fun nonObjectAdditionalPropertiesVariants(): Stream<Arguments> {
      return Stream.of(
        Arguments.of("{}"),
        Arguments.of("true"),
        Arguments.of("false")
      )
    }

        @JvmStatic
        fun componentsPathItemsOpenApiVersions(): Stream<Arguments> {
            return Stream.of(
                Arguments.of("3.0.1"),
                Arguments.of("3.1.0"),
            )
        }

        @JvmStatic
        fun formExplodedObjectQueryExampleCases(): Stream<Arguments> {
            return Stream.of(
                Arguments.of(
                    FormExplodedObjectQueryExampleCase(
                        name = "inline object parameter example",
                        specPath = "src/test/resources/openapi/object_query_examples/inline_object_parameter_example.yaml",
                        expectedQueryParams = mapOf("status" to "200", "message" to "ok")
                    )
                ),
                Arguments.of(
                    FormExplodedObjectQueryExampleCase(
                        name = "required object with required property only",
                        specPath = "src/test/resources/openapi/object_query_examples/required_object_with_required_property_only.yaml",
                        expectedQueryParams = mapOf("status" to "200"),
                        unexpectedQueryParams = setOf("info", "message")
                    )
                ),
                Arguments.of(
                    FormExplodedObjectQueryExampleCase(
                        name = "optional object parameter with required property",
                        specPath = "src/test/resources/openapi/object_query_examples/optional_object_parameter_with_required_property.yaml",
                        expectedQueryParams = mapOf("status" to "200", "message" to "ok")
                    )
                ),
                Arguments.of(
                    FormExplodedObjectQueryExampleCase(
                        name = "schema ref",
                        specPath = "src/test/resources/openapi/object_query_examples/schema_ref.yaml",
                        expectedQueryParams = mapOf("status" to "200", "message" to "ok")
                    )
                ),
                Arguments.of(
                    FormExplodedObjectQueryExampleCase(
                        name = "example ref",
                        specPath = "src/test/resources/openapi/object_query_examples/example_ref.yaml",
                        expectedQueryParams = mapOf("status" to "200", "message" to "ok")
                    )
                )
            )
        }
    }

    private fun portableComparisonAcrossBuildEnvironments(actual: String, expected: String) {
        assertThat(adjusted(actual)).isEqualTo(
            adjusted(expected.removePrefix("---"))
        )
    }

    private fun adjusted(actual: String) =
        actual.trimIndent().replace("\"", "").replace("'", "")

    @BeforeEach
    fun setup() {
        unmockkAll()
        val openAPI = """
openapi: 3.0.0
info:
  title: Sample API
  description: Optional multiline or single-line description in [CommonMark](http://commonmark.org/help/) or HTML.
  version: 0.1.9
servers:
  - url: http://api.example.com/v1
    description: Optional server description, e.g. Main (production) server
  - url: http://staging-api.example.com
    description: Optional server description, e.g. Internal staging server for testing
paths:
  /hello/{id}:
    get:
      summary: hello world
      description: Optional extended description in CommonMark or HTML.
      parameters:
        - in: path
          name: id
          schema:
            type: integer
          required: true
          description: Numeric ID
      responses:
        '200':
          description: Says hello
          content:
            application/json:
              schema:
                type: string
              examples:
                200_OKAY:
                  value: hello
                  summary: response example without any matching parameters with examples
        '404':
          description: Not Found
          content:
            application/json:
              schema:
                type: string
        '400':
          description: Bad Request
          content:
            application/json:
              schema:
                type: string
  /nested/types/without/ref/to/parent:
    get:
      summary: Nested Types
      description: Optional extended description in CommonMark or HTML.
      responses:
        '200':
          description: Returns nested type
          content:
            application/json:
              schema:
                ${"$"}ref: '#/components/schemas/NestedTypeWithoutRef'
  /nested/types/with/ref/to/parent:
    get:
      summary: Nested Types
      description: Optional extended description in CommonMark or HTML.
      responses:
        '200':
          description: Returns nested type
          content:
            application/json:
              schema:
                ${"$"}ref: '#/components/schemas/NestedTypeWithRef'

components:
  schemas:
    NestedTypeWithoutRef:
      description: ''
      type: object
      properties:
        Parent:
          type: object
          properties:
            Child:
              type: object
              properties:
                Parent:
                  type: object
                  properties:
                    Child:
                      type: string
    NestedTypeWithRef:
      description: ''
      type: object
      properties:
        Parent:
          type: object
          properties:
            Child:
              ${"$"}ref: '#/components/schemas/NestedTypeWithRef'
    """.trim()

        val openApiWithRef = """
openapi: "3.0.0"
info:
  version: 1.0.0
  title: Swagger Petstore
  description: A sample API that uses a petstore as an example to demonstrate features in the OpenAPI 3.0 specification
  termsOfService: http://swagger.io/terms/
  contact:
    name: Swagger API Team
    email: apiteam@swagger.io
    url: http://swagger.io
  license:
    name: Apache 2.0
    url: https://www.apache.org/licenses/LICENSE-2.0.html
servers:
  - url: http://petstore.swagger.io/api
paths:
  /pets:
    get:
      description: get all pets
      operationId: getPets
      responses:
        200:
          description: pet response
          content:
            application/json:
              schema:
                ${"$"}ref: './${SCHEMAS_DIRECTORY}/${PET_OPENAPI_FILE}'
components:
  schemas:
        """.trim()

        val pet = """
Pet:
  type: object
  required:
    - id
    - name
  properties:
    name:
      type: string
    id:
      type: integer
      format: int64
        """.trim()

        listOf(OPENAPI_FILE_WITH_YAML_EXTENSION, OPENAPI_FILE_WITH_YML_EXTENSION).forEach {
            val openApiFile = File(it)
            openApiFile.createNewFile()
            openApiFile.writeText(openAPI)
        }

        val openApiFileWithRef = File(OPENAPI_FILE_WITH_REFERENCE)
        openApiFileWithRef.createNewFile()
        openApiFileWithRef.writeText(openApiWithRef)

        File("./${SCHEMAS_DIRECTORY}").mkdirs()
        val petFile = File("./${SCHEMAS_DIRECTORY}/$PET_OPENAPI_FILE")
        petFile.createNewFile()
        petFile.writeText(pet)
    }

    @ParameterizedTest
    @MethodSource("nonObjectAdditionalPropertiesVariants")
    fun `should remove additionalProperties from non object schemas`(additionalPropertiesValue: String) {
        val yaml = """
openapi: 3.0.0
info:
  title: Sample API
  version: 1.0.0
paths: {}
components:
  schemas:
    Sample:
      type: string
      additionalProperties: $additionalPropertiesValue
""".trimIndent()

        val specification = OpenApiSpecification.fromYAML(yaml, "")
        val schema = specification.parsedOpenApi.components?.schemas?.get("Sample")

        assertThat(schema?.additionalProperties).isNull()
        assertThat(schema?.type).isEqualTo("string")
    }

    @Test
    fun `should retain additionalProperties for object schemas`() {
        val yaml = """
openapi: 3.0.0
info:
  title: Sample API
  version: 1.0.0
paths: {}
components:
  schemas:
    Sample:
      type: object
      additionalProperties:
        type: string
""".trimIndent()

        val specification = OpenApiSpecification.fromYAML(yaml, "")
        val schema = specification.parsedOpenApi.components?.schemas?.get("Sample")

        assertThat(schema?.additionalProperties).isNotNull
    }

    @Test
    fun `should not alter additionalProperties inside examples`() {
        val yaml = """
openapi: 3.0.0
info:
  title: Sample API
  version: 1.0.0
paths:
  /ping:
    get:
      responses:
        '200':
          description: OK
          content:
            application/json:
              schema:
                type: object
              examples:
                sample:
                  value:
                    additionalProperties:
                      nested: true
components:
  schemas:
    NonObject:
      type: string
      additionalProperties: {}
""".trimIndent()

    val method = OpenApiSpecification.Companion::class.java.getDeclaredMethod(
      "preprocessYamlForAdditionalProperties",
      String::class.java,
      CollectorContext::class.java
    )
    method.isAccessible = true

    val processedYaml = method.invoke(OpenApiSpecification.Companion, yaml, CollectorContext()) as String
    val mapper = ObjectMapper(YAMLFactory())
    val processedRoot = mapper.readTree(processedYaml)

    val processedSchemaNode = processedRoot.path("components").path("schemas").path("NonObject")
    assertThat(processedSchemaNode.has("additionalProperties")).isFalse()
    assertThat(processedSchemaNode.path("type").textValue()).isEqualTo("string")

    val exampleNode = processedRoot
      .path("paths")
      .path("/ping")
      .path("get")
      .path("responses")
      .path("200")
      .path("content")
      .path("application/json")
      .path("examples")
      .path("sample")
      .path("value")

  assertThat(exampleNode.isMissingNode).isFalse()
    assertThat(exampleNode.has("additionalProperties")).isTrue()
    }

    @Test
    fun `should log removal path for additionalProperties`() {
        val yaml = """
openapi: 3.0.0
info:
  title: Sample API
  version: 1.0.0
paths: {}
components:
  schemas:
    Person:
      name:
        type: string
        additionalProperties: {}
""".trimIndent()
        val (stdout, _) = captureStandardOutput {
            OpenApiSpecification.fromYAML(yaml, "spec.yaml").toFeature()
        }

        assertThat(stdout).containsIgnoringWhitespaces(toViolationReportString(
            breadCrumb = "components.schemas.Person.name.additionalProperties",
            details = "additionalProperties should only be defined for object schema, found for type \"string\", this will be ignored, Please remove it.",
            OpenApiLintViolations.INVALID_ADDITIONAL_PROPERTIES_USAGE
        ))
    }

    @AfterEach
    fun teardown() {
        listOf(OPENAPI_FILE_WITH_YAML_EXTENSION, OPENAPI_FILE_WITH_YML_EXTENSION).forEach {
            File(it).delete()
        }
        File(OPENAPI_FILE_WITH_REFERENCE).delete()
        File(SCHEMAS_DIRECTORY).deleteRecursively()
    }

    @Disabled
    @ParameterizedTest
    @MethodSource("listOfOpenApiFiles")
    fun `should generate 200 OK scenarioInfos from openAPI`(openApiFile: String) {
        val openApiSpecification = OpenApiSpecification.fromFile(openApiFile)
        val (scenarioInfos, _) = openApiSpecification.toScenarioInfos()
        assertThat(scenarioInfos.size).isEqualTo(3)
    }

    @Test
    fun `nullable ref`() {
        val gherkin = """
            Feature: Test
              Scenario: Test
                Given type Address
                | street | (string) |
                When POST /user
                And request-body
                | address | (Address?) |
                Then status 200
                And response-body (string)
        """.trimIndent()

        val gherkinToOpenAPI = parseGherkinStringToFeature(gherkin).toOpenApi()
        val yamlFromGherkin = openAPIToString(gherkinToOpenAPI)
        println(yamlFromGherkin)
        val spec = OpenApiSpecification.fromYAML(yamlFromGherkin, "")
        val feature = spec.toFeature()

        assertThat(
            feature.matchingStub(
                HttpRequest(
                    "POST",
                    "/user",
                    body = parsedJSON("""{"address": {"street": "Baker Street"}}""")
                ), HttpResponse.ok("success")
            ).response.headers["X-Specmatic-Result"]
        ).isEqualTo("success")

        assertThat(
            feature.matchingStub(
                HttpRequest(
                    "POST",
                    "/user",
                    body = parsedJSON("""{"address": null}""")
                ), HttpResponse.ok("success")
            ).response.headers["X-Specmatic-Result"]
        ).isEqualTo("success")
    }

    @ParameterizedTest
    @MethodSource("listOfOpenApiFiles")
    fun `should not resolve non ref nested types to Deferred Pattern`(openApiFile: String) {
        val openApiSpecification = OpenApiSpecification.fromFile(openApiFile)
        val (scenarioInfoData, _) = openApiSpecification.toScenarioInfos()
        val nestedTypeWithoutRef = scenarioInfoData.first().patterns.getOrDefault("(NestedTypeWithoutRef)", NullPattern)
        assertThat(containsDeferredPattern(nestedTypeWithoutRef)).isFalse
    }

    @ParameterizedTest
    @MethodSource("listOfOpenApiFiles")
    fun `should resolve ref nested types to Deferred Pattern`(openApiFile: String) {
        val openApiSpecification = OpenApiSpecification.fromFile(openApiFile)
        val (scenarioInfos, _) = openApiSpecification.toScenarioInfos()
        val nestedTypeWithRef = scenarioInfos[4].patterns["(NestedTypeWithRef)"]
        assertThat(containsDeferredPattern(nestedTypeWithRef!!)).isTrue
    }

    private fun containsDeferredPattern(pattern: Pattern): Boolean {
        val innerPattern = pattern.pattern

        if (innerPattern !is Map<*, *>)
            return false

        val childPattern = (innerPattern).values.firstOrNull() ?: return false
        if (childPattern !is Pattern)
            return false

        return if (childPattern.instanceOf(DeferredPattern::class)) true
        else containsDeferredPattern(childPattern)
    }

    @ParameterizedTest
    @MethodSource("listOfOpenApiFiles")
    fun `none of the scenarios should expect the Content-Type header`(openApiFile: String) {
        val openApiSpecification = OpenApiSpecification.fromFile(openApiFile)
        val (scenarioInfos, _) = openApiSpecification.toScenarioInfos()

        for (scenarioInfo in scenarioInfos) {
            assertNotFoundInHeaders(scenarioInfo.httpRequestPattern.headersPattern)
            assertNotFoundInHeaders(scenarioInfo.httpResponsePattern.headersPattern)
        }
    }

    @Test
    fun `programmatically construct OpenAPI YAML for GET with request headers and path and query params`() {
        val feature = parseGherkinStringToFeature(
            """
Feature: Product API

Scenario: Get product by id
  When GET /product/(id:number)/variants/(variantId:number)?tag=(string)
  And request-header Authentication (string)
  And request-header OptionalHeader? (string)
  Then status 200
  And response-body (string)
""".trim()
        )
        val openAPI = feature.toOpenApi()
        val openAPIYaml = openAPIToString(openAPI)
        portableComparisonAcrossBuildEnvironments(
            openAPIYaml,
            """
            ---
            openapi: "3.0.1"
            info:
              title: "Product API"
              version: "1"
            paths:
              /product/{id}/variants/{variantId}:
                get:
                  summary: "Get product by id"
                  parameters:
                  - name: "id"
                    in: "path"
                    required: true
                    schema:
                      type: "integer"
                  - name: "variantId"
                    in: "path"
                    required: true
                    schema:
                      type: "integer"
                  - name: "tag"
                    in: "query"
                    schema:
                      type: "string"
                  - name: "Authentication"
                    in: "header"
                    required: true
                    schema:
                      type: "string"
                  - name: "OptionalHeader"
                    in: "header"
                    required: false
                    schema:
                      type: "string"
                  responses:
                    200:
                      description: "Get product by id"
                      content:
                        text/plain:
                          schema:
                            type: "string"
            """.trimIndent()
        )
    }

    @Test
    fun `programmatically construct OpenAPI YAML for POST with JSON request body`() {
        val feature = parseGherkinStringToFeature(
            """
            Feature: Person API
            
            Scenario: Get person by id
              When POST /person
              And request-body
              | id | (string) |
              Then status 200
              And response-body (string)
            """.trimIndent()
        )
        val openAPI = feature.toOpenApi()
        val openAPIYaml = openAPIToString(openAPI)
        portableComparisonAcrossBuildEnvironments(
            openAPIYaml,
            """
                ---
                openapi: "3.0.1"
                info:
                  title: "Person API"
                  version: "1"
                paths:
                  /person:
                    post:
                      summary: "Get person by id"
                      parameters: []
                      requestBody:
                        content:
                          application/json:
                            schema:
                              required:
                              - "id"
                              type: object
                              properties:
                                id:
                                  type: "string"
                        required: true
                      responses:
                        200:
                          description: "Get person by id"
                          content:
                            text/plain:
                              schema:
                                type: "string"
            """.trimIndent()
        )
    }

    @Test
    fun `programmatically construct OpenAPI YAML for POST with JSON request body that includes external type definitions`() {
        val feature = parseGherkinStringToFeature(
            """
            Feature: Person API
            
            Scenario: Add person by id
              Given type Address
              | street | (string) |
              | locality | (string) |
              When POST /person
              And request-body
              | id | (string) |
              | address | (Address) |
              Then status 200
              And response-body (string)
            """.trimIndent()
        )
        val openAPI = feature.toOpenApi()
        val openAPIYaml = openAPIToString(openAPI)
        portableComparisonAcrossBuildEnvironments(
            openAPIYaml,
            """
            ---
            openapi: "3.0.1"
            info:
              title: "Person API"
              version: "1"
            paths:
              /person:
                post:
                  summary: "Add person by id"
                  parameters: []
                  requestBody:
                    content:
                      application/json:
                        schema:
                          required:
                          - "address"
                          - "id"
                          type: object
                          properties:
                            id:
                              type: "string"
                            address:
                              ${"$"}ref: '#/components/schemas/Address'
                    required: true
                  responses:
                    200:
                      description: "Add person by id"
                      content:
                        text/plain:
                          schema:
                            type: "string"
            components:
              schemas:
                Address:
                  required:
                  - "locality"
                  - "street"
                  type: object
                  properties:
                    street:
                      type: "string"
                    locality:
                      type: "string"
            """.trimIndent()
        )
    }

    @Test
    fun `programmatically construct OpenAPI YAML for POST with JSON request body containing array of objects`() {
        val feature = parseGherkinStringToFeature(
            """
            Feature: Person API
            
            Scenario: Get person by id
              Given type Address
              | street | (string) |
              | locality | (string) |
              When POST /person
              And request-body
              | id | (string) |
              | address | (Address*) |
              Then status 200
              And response-body (string)
            """.trimIndent()
        )
        val openAPI = feature.toOpenApi()

        with(OpenApiSpecification("/file.yaml", openAPI).toFeature()) {
            assertThat(
                this.matches(
                    HttpRequest(
                        "POST",
                        "/person",
                        body = parsedJSON("""{"id": "123", "address": [{"street": "baker street", "locality": "London"}]}""")
                    ), HttpResponse.ok("success")
                )
            ).isTrue
        }

        val openAPIYaml = openAPIToString(openAPI)
        portableComparisonAcrossBuildEnvironments(
            openAPIYaml,
            """
            ---
            openapi: "3.0.1"
            info:
              title: "Person API"
              version: "1"
            paths:
              /person:
                post:
                  summary: "Get person by id"
                  parameters: []
                  requestBody:
                    content:
                      application/json:
                        schema:
                          required:
                          - "address"
                          - "id"
                          type: object
                          properties:
                            id:
                              type: "string"
                            address:
                              type: "array"
                              items:
                                ${"$"}ref: '#/components/schemas/Address'
                    required: true
                  responses:
                    200:
                      description: "Get person by id"
                      content:
                        text/plain:
                          schema:
                            type: "string"
            components:
              schemas:
                Address:
                  required:
                  - "locality"
                  - "street"
                  type: object
                  properties:
                    street:
                      type: "string"
                    locality:
                      type: "string"
            """.trimIndent()
        )
    }

    @Test
    fun `OpenAPI contract where the request body refers to externalised type`() {
        val openAPIYaml = """
            ---
            openapi: "3.0.1"
            info:
              title: "Person API"
              version: "1"
            paths:
              /person:
                post:
                  summary: "Get person by id"
                  parameters: []
                  requestBody:
                    content:
                      application/json:
                        schema:
                          ${"$"}ref: '#/components/schemas/Address'
                  responses:
                    200:
                      description: "Get person by id"
                      content:
                        text/plain:
                          schema:
                            type: "string"
            components:
              schemas:
                Address:
                  required:
                  - "locality"
                  - "street"
                  properties:
                    street:
                      type: "string"
                    locality:
                      type: "string"
            """.trimIndent()

        val feature = OpenApiSpecification.fromYAML(openAPIYaml, "file.yaml").toFeature()

        assertThat(
            feature.matches(
                HttpRequest(
                    "POST",
                    "/person",
                    body = parsedJSON("""{"street": "baker street", "locality": "London"}""")
                ), HttpResponse.ok("success")
            )
        ).isTrue
    }

    @Test
    fun `programmatically construct OpenAPI YAML for POST with JSON request body containing a nullable object`() {
        val feature = parseGherkinStringToFeature(
            """
            Feature: Person API
            
            Scenario: Get person by id
              Given type Address
              | street | (string) |
              | locality | (string) |
              When POST /person
              And request-body
              | id | (string) |
              | address | (Address?) |
              Then status 200
              And response-body (string)
            """.trimIndent()
        )
        val openAPI = feature.toOpenApi()

        with(OpenApiSpecification("/file.yaml", openAPI).toFeature()) {
            assertThat(
                this.matches(
                    HttpRequest(
                        "POST",
                        "/person",
                        body = parsedJSON("""{"id": "123", "address": null}""")
                    ), HttpResponse.ok("success")
                )
            ).isTrue
        }

        val openAPIYaml = openAPIToString(openAPI)
        portableComparisonAcrossBuildEnvironments(
            openAPIYaml,
            """
            ---
            openapi: "3.0.1"
            info:
              title: "Person API"
              version: "1"
            paths:
              /person:
                post:
                  summary: "Get person by id"
                  parameters: []
                  requestBody:
                    content:
                      application/json:
                        schema:
                          required:
                          - "address"
                          - "id"
                          type: object
                          properties:
                            id:
                              type: "string"
                            address:
                              oneOf:
                              - properties: {}
                                nullable: true
                              - ${"$"}ref: '#/components/schemas/Address'
                    required: true
                  responses:
                    200:
                      description: "Get person by id"
                      content:
                        text/plain:
                          schema:
                            type: "string"
            components:
              schemas:
                Address:
                  required:
                  - "locality"
                  - "street"
                  type: object
                  properties:
                    street:
                      type: "string"
                    locality:
                      type: "string"
                      """.trimIndent()
        )
    }

    @Test
    fun `programmatically construct OpenAPI YAML for POST with JSON request body containing a nullable primitive`() {
        val feature = parseGherkinStringToFeature(
            """
            Feature: Person API
            
            Scenario: Get person by id
              When POST /person
              And request-body
              | id | (string?) |
              Then status 200
              And response-body (string)
            """.trimIndent()
        )
        val openAPI = feature.toOpenApi()

        with(OpenApiSpecification("/file.yaml", openAPI).toFeature()) {
            assertThat(
                this.matches(
                    HttpRequest(
                        "POST",
                        "/person",
                        body = parsedJSON("""{"id": null}""")
                    ), HttpResponse.ok("success")
                )
            ).isTrue
        }

        val openAPIYaml = openAPIToString(openAPI)
        portableComparisonAcrossBuildEnvironments(
            openAPIYaml,
            """
            ---
            openapi: "3.0.1"
            info:
              title: "Person API"
              version: "1"
            paths:
              /person:
                post:
                  summary: "Get person by id"
                  parameters: []
                  requestBody:
                    content:
                      application/json:
                        schema:
                          required:
                          - "id"
                          type: object
                          properties:
                            id:
                              type: "string"
                              nullable: true
                    required: true
                  responses:
                    200:
                      description: "Get person by id"
                      content:
                        text/plain:
                          schema:
                            type: "string"
                      """.trimIndent()
        )
    }

    @Test
    fun `programmatically construct OpenAPI YAML for POST with JSON request body containing a nullable primitive in string`() {
        val feature = parseGherkinStringToFeature(
            """
            Feature: Person API
            
            Scenario: Get person by id
              When POST /person
              And request-body
              | id | (number in string?) |
              Then status 200
              And response-body (string)
            """.trimIndent()
        )
        val openAPI = feature.toOpenApi()

        with(OpenApiSpecification("/file.yaml", openAPI).toFeature()) {
            assertThat(
                this.matches(
                    HttpRequest(
                        "POST",
                        "/person",
                        body = parsedJSON("""{"id": null}""")
                    ), HttpResponse.ok("success")
                )
            ).isTrue
            assertThat(
                this.matches(
                    HttpRequest(
                        "POST",
                        "/person",
                        body = parsedJSON("""{"id": "10"}""")
                    ), HttpResponse.ok("success")
                )
            ).isTrue
        }

        val openAPIYaml = openAPIToString(openAPI)
        portableComparisonAcrossBuildEnvironments(
            openAPIYaml,
            """
            ---
            openapi: "3.0.1"
            info:
              title: "Person API"
              version: "1"
            paths:
              /person:
                post:
                  summary: "Get person by id"
                  parameters: []
                  requestBody:
                    content:
                      application/json:
                        schema:
                          required:
                          - "id"
                          type: object
                          properties:
                            id:
                              type: "string"
                              nullable: true
                    required: true
                  responses:
                    200:
                      description: "Get person by id"
                      content:
                        text/plain:
                          schema:
                            type: "string"
                      """.trimIndent()
        )
    }

    @Test
    fun `programmatically construct OpenAPI YAML for POST with JSON request body containing a nullable array`() {
        val feature = parseGherkinStringToFeature(
            """
            Feature: Person API
            
            Scenario: Get person by id
              Given type Address
              | street | (string) |
              | locality | (string) |
              When POST /person
              And request-body
              | id | (string) |
              | address | (Address*?) |
              Then status 200
              And response-body (string)
            """.trimIndent()
        )
        val openAPI = feature.toOpenApi()

        with(OpenApiSpecification("/file.yaml", openAPI).toFeature()) {
            with(
                this.scenarios.first().matchesMock(
                    HttpRequest(
                        "POST",
                        "/person",
                        body = parsedJSON("""{"id": "123", "address": [{"street": "baker street", "locality": "London"}]}""")
                    ), HttpResponse.ok("success")
                )
            ) {
                assertThat(this).isInstanceOf(Result.Success::class.java)
            }

            with(
                this.scenarios.first().matchesMock(
                    HttpRequest(
                        "POST",
                        "/person",
                        body = parsedJSON("""{"id": "123", "address": null}""")
                    ), HttpResponse.ok("success")
                )
            ) {

                assertThat(this).isInstanceOf(Result.Success::class.java)
            }
        }

        val openAPIYaml = openAPIToString(openAPI)
        portableComparisonAcrossBuildEnvironments(
            openAPIYaml,
            """
            ---
            openapi: "3.0.1"
            info:
              title: "Person API"
              version: "1"
            paths:
              /person:
                post:
                  summary: "Get person by id"
                  parameters: []
                  requestBody:
                    content:
                      application/json:
                        schema:
                          required:
                          - "address"
                          - "id"
                          type: object
                          properties:
                            id:
                              type: "string"
                            address:
                              type: "array"
                              nullable: true
                              items:
                                ${"$"}ref: '#/components/schemas/Address'
                    required: true
                  responses:
                    200:
                      description: "Get person by id"
                      content:
                        text/plain:
                          schema:
                            type: "string"
            components:
              schemas:
                Address:
                  required:
                  - "locality"
                  - "street"
                  type: object
                  properties:
                    street:
                      type: "string"
                    locality:
                      type: "string"
            """.trimIndent()
        )
    }

    @Test
    fun `programmatically construct OpenAPI YAML for POST with JSON request body containing an array of nullable values`() {
        val feature = parseGherkinStringToFeature(
            """
            Feature: Person API
            
            Scenario: Get person by id
              Given type Address
              | street | (string) |
              | locality | (string) |
              When POST /person
              And request-body
              | id | (string) |
              | address | (Address?*) |
              Then status 200
              And response-body (string)
            """.trimIndent()
        )
        val openAPI = feature.toOpenApi()

        with(OpenApiSpecification("/file.yaml", openAPI).toFeature()) {
            assertThat(
                this.matches(
                    HttpRequest(
                        "POST",
                        "/person",
                        body = parsedJSON("""{"id": "123", "address": [{"street": "baker street", "locality": "London"}, null]}""")
                    ), HttpResponse.ok("success")
                )
            ).isTrue
        }

        val openAPIYaml = openAPIToString(openAPI)
        portableComparisonAcrossBuildEnvironments(
            openAPIYaml,
            """
            ---
            openapi: "3.0.1"
            info:
              title: "Person API"
              version: "1"
            paths:
              /person:
                post:
                  summary: "Get person by id"
                  parameters: []
                  requestBody:
                    content:
                      application/json:
                        schema:
                          required:
                          - "address"
                          - "id"
                          type: object
                          properties:
                            id:
                              type: "string"
                            address:
                              type: "array"
                              items:
                                oneOf:
                                - properties: {}
                                  nullable: true
                                - ${"$"}ref: '#/components/schemas/Address'
                    required: true
                  responses:
                    200:
                      description: "Get person by id"
                      content:
                        text/plain:
                          schema:
                            type: "string"
            components:
              schemas:
                Address:
                  required:
                  - "locality"
                  - "street"
                  type: object
                  properties:
                    street:
                      type: "string"
                    locality:
                      type: "string"
            """.trimIndent()
        )
    }

    @Test
    fun `programmatically construct OpenAPI YAML for POST with www-urlencoded request body containing a json field`() {
        val feature = parseGherkinStringToFeature(
            """
            Feature: Person API
                Scenario: Add Person
                  Given type Address
                  | street | (string) |
                  | locality | (string) |
                  And type Person
                  | id | (string) |
                  | address | (Address) |
                  When POST /person
                  And form-field person (Person)
                  Then status 200
                  And response-body (string)
            """.trimIndent()
        )
        val openAPI = feature.toOpenApi()

        with(OpenApiSpecification("/file.yaml", openAPI).toFeature()) {
            this.matchingStub(
                HttpRequest(
                    "POST",
                    "/person",
                    formFields = mapOf("person" to """{"id": "123", "address": {"street": "baker street", "locality": "London"}}""")
                ), HttpResponse.ok("success")
            )
        }

        val openAPIYaml = openAPIToString(openAPI)
        portableComparisonAcrossBuildEnvironments(
            openAPIYaml,
            """
            ---
            openapi: "3.0.1"
            info:
              title: "Person API"
              version: "1"
            paths:
              /person:
                post:
                  summary: "Add Person"
                  parameters: []
                  requestBody:
                    content:
                      application/x-www-form-urlencoded:
                        schema:
                          required:
                          - "person"
                          type: object
                          properties:
                            person:
                              ${"$"}ref: '#/components/schemas/Person'
                        encoding:
                          person:
                            contentType: "application/json"
                    required: true
                  responses:
                    200:
                      description: "Add Person"
                      content:
                        text/plain:
                          schema:
                            type: "string"
            components:
              schemas:
                Address:
                  required:
                  - "locality"
                  - "street"
                  type: object
                  properties:
                    street:
                      type: "string"
                    locality:
                      type: "string"
                Person:
                  required:
                  - "address"
                  - "id"
                  type: object
                  properties:
                    id:
                      type: "string"
                    address:
                      ${"$"}ref: '#/components/schemas/Address'
            """.trimIndent()
        )
    }

    @Test
    fun `merge a POST request with www-urlencoded request body containing a primitive form field`() {
        val feature = parseGherkinStringToFeature(
            """
            Feature: API
                Scenario: Add Data
                  When POST /data
                  And form-field data (string)
                  Then status 200

                Scenario: Add Data
                  When POST /data
                  And form-field data (string)
                  Then status 200
            """.trimIndent()
        )
        val openAPI = feature.toOpenApi()

        with(OpenApiSpecification("/file.yaml", openAPI).toFeature()) {
            this.matchingStub(
                HttpRequest(
                    "POST",
                    "/data",
                    formFields = mapOf("data" to "hello world")
                ), HttpResponse.OK
            )
        }

        val openAPIYaml = openAPIToString(openAPI)
        portableComparisonAcrossBuildEnvironments(
            openAPIYaml,
            """
            ---
            openapi: "3.0.1"
            info:
              title: "API"
              version: "1"
            paths:
              /data:
                post:
                  summary: "Add Data"
                  parameters: []
                  requestBody:
                    content:
                      application/x-www-form-urlencoded:
                        schema:
                          required:
                          - "data"
                          type: object
                          properties:
                            data:
                              type: "string"
                    required: true
                  responses:
                    200:
                      description: "Add Data"
            """.trimIndent()
        )
    }

    @Test
    fun `programmatically construct OpenAPI YAML for POST and merge JSON request bodies structures with common names`() {
        val feature = parseGherkinStringToFeature(
            """
            Feature: Person API
            
            Scenario: Add Person
              Given type Person
              | address | (string) |
              When POST /person
              And request-body (Person)
              Then status 200
              And response-body (string)

            Scenario: Add Person Details
              Given type Person
              | id | (string) |
              | address | (string) |
              When POST /person
              And request-body (Person)
              Then status 200
              And response-body (string)
            """.trimIndent()
        )
        val openAPI = feature.toOpenApi()

        with(OpenApiSpecification("/file.yaml", openAPI).toFeature()) {
            assertThat(
                this.matches(
                    HttpRequest(
                        "POST",
                        "/person",
                        body = parsedJSON("""{"id": "10", "address": "Baker street"}""")
                    ), HttpResponse.ok("success")
                )
            ).isTrue
        }

        val openAPIYaml = openAPIToString(openAPI)
        portableComparisonAcrossBuildEnvironments(
            openAPIYaml,
            """
            ---
            openapi: "3.0.1"
            info:
              title: "Person API"
              version: "1"
            paths:
              /person:
                post:
                  summary: "Add Person"
                  parameters: []
                  requestBody:
                    content:
                      application/json:
                        schema:
                          ${"$"}ref: '#/components/schemas/Person'
                    required: true
                  responses:
                    200:
                      description: "Add Person"
                      content:
                        text/plain:
                          schema:
                            type: "string"
            components:
              schemas:
                Person:
                  required:
                  - "address"
                  type: object
                  properties:
                    address:
                      type: "string"
                    id:
                      type: "string"
            """.trimIndent()
        )
    }

    @Test
    fun `programmatically construct OpenAPI YAML for GET and merge JSON response bodies structures with common names`() {
        val feature = parseGherkinStringToFeature(
            """
            Feature: Person API
            
            Scenario: Add Person
              Given type Person
              | address | (string) |
              When GET /person1
              Then status 200
              And response-body (Person)

            Scenario: Add Person Details
              Given type Person
              | id | (string) |
              | address | (string) |
              When GET /person2
              Then status 200
              And response-body (Person)
            """.trimIndent()
        )
        val openAPI = feature.toOpenApi()

        with(OpenApiSpecification("/file.yaml", openAPI).toFeature()) {
            assertThat(
                this.matches(
                    HttpRequest(
                        "GET",
                        "/person1"
                    ), HttpResponse.ok(body = parsedJSON("""{"id": "10", "address": "Baker street"}"""))
                )
            ).isTrue
            assertThat(
                this.matches(
                    HttpRequest(
                        "GET",
                        "/person2"
                    ), HttpResponse.ok(body = parsedJSON("""{"id": "10", "address": "Baker street"}"""))
                )
            ).isTrue
            assertThat(
                this.matches(
                    HttpRequest(
                        "GET",
                        "/person1"
                    ), HttpResponse.ok(body = parsedJSON("""{"address": "Baker street"}"""))
                )
            ).isTrue
            assertThat(
                this.matches(
                    HttpRequest(
                        "GET",
                        "/person2"
                    ), HttpResponse.ok(body = parsedJSON("""{"address": "Baker street"}"""))
                )
            ).isTrue
        }

        val openAPIYaml = openAPIToString(openAPI)
        portableComparisonAcrossBuildEnvironments(
            openAPIYaml,
            """
            ---
            openapi: "3.0.1"
            info:
              title: "Person API"
              version: "1"
            paths:
              /person1:
                get:
                  summary: "Add Person"
                  parameters: []
                  responses:
                    200:
                      description: "Add Person"
                      content:
                        application/json:
                          schema:
                            ${"$"}ref: '#/components/schemas/Person'
              /person2:
                get:
                  summary: "Add Person Details"
                  parameters: []
                  responses:
                    200:
                      description: "Add Person Details"
                      content:
                        application/json:
                          schema:
                            ${"$"}ref: '#/components/schemas/Person'
            components:
              schemas:
                Person:
                  required:
                  - "address"
                  type: object
                  properties:
                    address:
                      type: "string"
                    id:
                      type: "string"
            """.trimIndent()
        )
    }

    @Test
    fun `programmatically construct OpenAPI YAML for POST with request type string`() {
        val feature = parseGherkinStringToFeature(
            """
            Feature: Person API
            
            Scenario: Add Person
              When POST /person
              And request-body (string)
              Then status 200
            """
        )
        val openAPI = feature.toOpenApi()

        with(OpenApiSpecification("/file.yaml", openAPI).toFeature()) {
            this.matchingStub(
                HttpRequest(
                    "POST",
                    "/person",
                    body = StringValue("test")
                ), HttpResponse.OK
            )
        }

        val openAPIYaml = openAPIToString(openAPI)
        portableComparisonAcrossBuildEnvironments(
            openAPIYaml,
            """
            ---
            openapi: "3.0.1"
            info:
              title: "Person API"
              version: "1"
            paths:
              /person:
                post:
                  summary: "Add Person"
                  parameters: []
                  requestBody:
                    content:
                      text/plain:
                        schema:
                          type: "string"
                    required: true
                  responses:
                    200:
                      description: "Add Person"
            """.trimIndent()
        )
    }

    @Test
    fun `programmatically construct OpenAPI YAML for POST with request body with exact value`() {
        val feature = parseGherkinStringToFeature(
            """
            Feature: Person API
            
            Scenario: Add Person
              When POST /person
              And request-body hello
              Then status 200
            """
        )
        val openAPI = feature.toOpenApi()

        with(OpenApiSpecification("/file.yaml", openAPI).toFeature()) {
            this.matchingStub(
                HttpRequest(
                    "POST",
                    "/person",
                    body = StringValue("hello")
                ), HttpResponse.OK
            )
        }

        val openAPIYaml = openAPIToString(openAPI)
        portableComparisonAcrossBuildEnvironments(
            openAPIYaml,
            """
            ---
            openapi: "3.0.1"
            info:
              title: "Person API"
              version: "1"
            paths:
              /person:
                post:
                  summary: "Add Person"
                  parameters: []
                  requestBody:
                    content:
                      text/plain:
                        schema:
                          type: "string"
                          enum:
                          - "hello"
                    required: true
                  responses:
                    200:
                      description: "Add Person"
            """.trimIndent()
        )
    }

    @Test
    fun `programmatically construct OpenAPI YAML for POST with header with exact value`() {
        val feature = parseGherkinStringToFeature(
            """
            Feature: Person API
            
            Scenario: Add Person
              When POST /person
              And request-header X-Exact-Value hello
              Then status 200
            """
        )
        val openAPI = feature.toOpenApi()

        with(OpenApiSpecification("/file.yaml", openAPI).toFeature()) {
            this.matchingStub(
                HttpRequest(
                    "POST",
                    "/person",
                    headers = mapOf("X-Exact-Value" to "hello")
                ), HttpResponse.OK
            )
        }

        val openAPIYaml = openAPIToString(openAPI)
        portableComparisonAcrossBuildEnvironments(
            openAPIYaml,
            """
            ---
            openapi: "3.0.1"
            info:
              title: "Person API"
              version: "1"
            paths:
              /person:
                post:
                  summary: "Add Person"
                  parameters:
                  - name: "X-Exact-Value"
                    in: "header"
                    required: true
                    schema:
                      type: "string"
                      enum:
                      - "hello"
                  responses:
                    200:
                      description: "Add Person"
            """.trimIndent()
        )
    }

    @Test
    fun `programmatically construct OpenAPI YAML for POST with request type number`() {
        val feature = parseGherkinStringToFeature(
            """
            Feature: Person API
            
            Scenario: Add Person
              When POST /person
              And request-body (number)
              Then status 200
            """.trimIndent()
        )
        val openAPI = feature.toOpenApi()

        with(OpenApiSpecification("/file.yaml", openAPI).toFeature()) {
            this.matchingStub(
                HttpRequest(
                    "POST",
                    "/person",
                    body = NumberValue(10)
                ), HttpResponse.OK
            )
        }

        val openAPIYaml = openAPIToString(openAPI)
        portableComparisonAcrossBuildEnvironments(
            openAPIYaml,
            """
            ---
            openapi: "3.0.1"
            info:
              title: "Person API"
              version: "1"
            paths:
              /person:
                post:
                  summary: "Add Person"
                  parameters: []
                  requestBody:
                    content:
                      text/plain:
                        schema:
                          type: "number"
                    required: true
                  responses:
                    200:
                      description: "Add Person"
            """.trimIndent()
        )
    }

    @Test
    fun `programmatically construct OpenAPI YAML for POST with type number in string`() {
        val feature = parseGherkinStringToFeature(
            """
            Feature: Person API
            
            Scenario: Add Person
              When POST /person
              And request-body
              | id | (number in string) |
              Then status 200
            """.trimIndent()
        )
        val openAPI = feature.toOpenApi()

        with(OpenApiSpecification("/file.yaml", openAPI).toFeature()) {
            this.matchingStub(
                HttpRequest(
                    "POST",
                    "/person",
                    body = parsedValue("""{"id": "10"}""")
                ), HttpResponse.OK
            )
        }

        val openAPIYaml = openAPIToString(openAPI)
        portableComparisonAcrossBuildEnvironments(
            openAPIYaml,
            """
            ---
            openapi: "3.0.1"
            info:
              title: "Person API"
              version: "1"
            paths:
              /person:
                post:
                  summary: "Add Person"
                  parameters: []
                  requestBody:
                    content:
                      application/json:
                        schema:
                          required:
                          - "id"
                          type: object
                          properties:
                            id:
                              type: "string"
                    required: true
                  responses:
                    200:
                      description: "Add Person"
            """.trimIndent()
        )
    }

    @Test
    fun `programmatically construct OpenAPI YAML for PUT`() {
        val feature = parseGherkinStringToFeature(
            """
            Feature: Person API
            
            Scenario: Add Person
              When PUT /person
              And request-body
              | id | (number in string) |
              Then status 200
            """.trimIndent()
        )
        val openAPI = feature.toOpenApi()

        with(OpenApiSpecification("/file.yaml", openAPI).toFeature()) {
            this.matchingStub(
                HttpRequest(
                    "PUT",
                    "/person",
                    body = parsedValue("""{"id": "10"}""")
                ), HttpResponse.OK
            )
        }

        val openAPIYaml = openAPIToString(openAPI)
        portableComparisonAcrossBuildEnvironments(
            openAPIYaml,
            """
            ---
            openapi: "3.0.1"
            info:
              title: "Person API"
              version: "1"
            paths:
              /person:
                put:
                  summary: "Add Person"
                  parameters: []
                  requestBody:
                    content:
                      application/json:
                        schema:
                          required:
                          - "id"
                          type: object
                          properties:
                            id:
                              type: "string"
                    required: true
                  responses:
                    200:
                      description: "Add Person"
            """.trimIndent()
        )
    }

    @Test
    fun `programmatically construct OpenAPI YAML for POST and merge JSON request bodies structures with request type string`() {
        val feature = parseGherkinStringToFeature(
            """
            Feature: Person API
            
            Scenario: Add Person
              When POST /person
              And request-body (string)
              Then status 200

            Scenario: Add Person Details
              When POST /person
              And request-body (string)
              Then status 200
            """.trimIndent()
        )
        val openAPI = feature.toOpenApi()

        with(OpenApiSpecification("/file.yaml", openAPI).toFeature()) {
            this.matchingStub(
                HttpRequest(
                    "POST",
                    "/person",
                    body = StringValue("test")
                ), HttpResponse.OK
            )
        }

        val openAPIYaml = openAPIToString(openAPI)
        portableComparisonAcrossBuildEnvironments(
            openAPIYaml,
            """
            ---
            openapi: "3.0.1"
            info:
              title: "Person API"
              version: "1"
            paths:
              /person:
                post:
                  summary: "Add Person"
                  parameters: []
                  requestBody:
                    content:
                      text/plain:
                        schema:
                          type: "string"
                    required: true
                  responses:
                    200:
                      description: "Add Person"
            """.trimIndent()
        )
    }

    @Test
    fun `programmatically construct OpenAPI YAML for POST and merge JSON response bodies structures with response type number`() {
        val feature = parseGherkinStringToFeature(
            """
            Feature: Person API
            
            Scenario: Add Person
              When POST /person
              Then status 200
              And response-body (number)

            Scenario: Add Person Details
              When POST /person
              Then status 200
              And response-body (number)
            """.trimIndent()
        )
        val openAPI = feature.toOpenApi()

        with(OpenApiSpecification("/file.yaml", openAPI).toFeature()) {
            this.matchingStub(
                HttpRequest(
                    "POST",
                    "/person"
                ), HttpResponse.ok(NumberValue(10))
            )
        }

        val openAPIYaml = openAPIToString(openAPI)
        portableComparisonAcrossBuildEnvironments(
            openAPIYaml,
            """
            ---
            openapi: "3.0.1"
            info:
              title: "Person API"
              version: "1"
            paths:
              /person:
                post:
                  summary: "Add Person"
                  parameters: []
                  responses:
                    200:
                      description: "Add Person"
                      content:
                        text/plain:
                          schema:
                            type: "number"
            """.trimIndent()
        )
    }

    @Test
    fun `response headers in gherkin are converted to response headers in OpenAIP`() {
        val feature = parseGherkinStringToFeature(
            """
            Feature: Person API
            
            Scenario: Get Person
              Given type Person
              | address | (string) |
              When GET /person
              Then status 200
              And response-header X-Hello-World (string)
              And response-body (Person)
            """.trimIndent()
        )
        val openAPI = feature.toOpenApi()

        with(OpenApiSpecification("/file.yaml", openAPI).toFeature()) {
            assertThat(
                this.matches(
                    HttpRequest(
                        "GET",
                        "/person"
                    ),
                    HttpResponse.ok(parsedJSON("""{"address": "Baker Street"}"""))
                        .copy(headers = mapOf("X-Hello-World" to "hello"))
                )
            ).isTrue
        }

        val openAPIYaml = openAPIToString(openAPI)
        portableComparisonAcrossBuildEnvironments(
            openAPIYaml,
            """
            ---
            openapi: "3.0.1"
            info:
              title: "Person API"
              version: "1"
            paths:
              /person:
                get:
                  summary: "Get Person"
                  parameters: []
                  responses:
                    200:
                      description: "Get Person"
                      headers:
                        X-Hello-World:
                          required: true
                          schema:
                            type: "string"
                      content:
                        application/json:
                          schema:
                            ${"$"}ref: '#/components/schemas/Person'
            components:
              schemas:
                Person:
                  required:
                  - "address"
                  type: object
                  properties:
                    address:
                      type: "string"
            """.trimIndent()
        )
    }

    @Test
    fun `JSON response in gherkin is converted to JSON response in OpenAIP`() {
        val feature = parseGherkinStringToFeature(
            """
            Feature: Person API
            
            Scenario: Get Person
              Given type Person
              | address | (string) |
              When GET /person
              Then status 200
              And response-body (Person)
            """.trimIndent()
        )
        val openAPI = feature.toOpenApi()

        with(OpenApiSpecification("/file.yaml", openAPI).toFeature()) {
            assertThat(
                this.matches(
                    HttpRequest(
                        "GET",
                        "/person"
                    ), HttpResponse.ok(parsedJSON("""{"address": "Baker Street"}"""))
                )
            ).isTrue
        }

        val openAPIYaml = openAPIToString(openAPI)
        portableComparisonAcrossBuildEnvironments(
            openAPIYaml,
            """
            ---
            openapi: "3.0.1"
            info:
              title: "Person API"
              version: "1"
            paths:
              /person:
                get:
                  summary: "Get Person"
                  parameters: []
                  responses:
                    200:
                      description: "Get Person"
                      content:
                        application/json:
                          schema:
                            ${"$"}ref: '#/components/schemas/Person'
            components:
              schemas:
                Person:
                  required:
                  - "address"
                  type: object
                  properties:
                    address:
                      type: "string"
            """.trimIndent()
        )
    }

    @Test
    fun `defaults to nullable string for null type in gherkin`() {
        val feature = parseGherkinStringToFeature(
            """
            Feature: Person API
            
            Scenario: Add Person
              Given type Person
              | address | (null) |
              When POST /person
              And request-body (Person)
              Then status 200
              And response-body (string)
            """.trimIndent()
        )
        val openAPI = feature.toOpenApi()

        with(OpenApiSpecification("/file.yaml", openAPI).toFeature()) {
            assertThat(
                this.matches(
                    HttpRequest(
                        "POST",
                        "/person",
                        body = parsedJSON("""{"address": null}""")
                    ), HttpResponse.ok("success")
                )
            ).isTrue
        }

        val openAPIYaml = openAPIToString(openAPI)
        portableComparisonAcrossBuildEnvironments(
            openAPIYaml,
            """
            ---
            openapi: "3.0.1"
            info:
              title: "Person API"
              version: "1"
            paths:
              /person:
                post:
                  summary: "Add Person"
                  parameters: []
                  requestBody:
                    content:
                      application/json:
                        schema:
                          ${"$"}ref: '#/components/schemas/Person'
                    required: true
                  responses:
                    200:
                      description: "Add Person"
                      content:
                        text/plain:
                          schema:
                            type: "string"
            components:
              schemas:
                Person:
                  required:
                  - "address"
                  type: object
                  properties:
                    address:
                      nullable: true
            """.trimIndent()
        )
    }

    @Test
    fun `converts empty json array in gherkin to string array in openapi`() {
        val feature = parseGherkinStringToFeature(
            """
            Feature: Person API
            
            Scenario: Add Person
              Given type Person
              | address | [] |
              When POST /person
              And request-body (Person)
              Then status 200
              And response-body (string)
            """.trimIndent()
        )
        val openAPI = feature.toOpenApi()

        with(OpenApiSpecification("/file.yaml", openAPI).toFeature()) {
            assertThat(
                this.matches(
                    HttpRequest(
                        "POST",
                        "/person",
                        body = parsedJSON("""{"address": []}""")
                    ), HttpResponse.ok("success")
                )
            ).isTrue
        }

        val openAPIYaml = openAPIToString(openAPI)
        portableComparisonAcrossBuildEnvironments(
            openAPIYaml,
            """
            ---
            openapi: "3.0.1"
            info:
              title: "Person API"
              version: "1"
            paths:
              /person:
                post:
                  summary: "Add Person"
                  parameters: []
                  requestBody:
                    content:
                      application/json:
                        schema:
                          ${"$"}ref: '#/components/schemas/Person'
                    required: true
                  responses:
                    200:
                      description: "Add Person"
                      content:
                        text/plain:
                          schema:
                            type: "string"
            components:
              schemas:
                Person:
                  required:
                  - "address"
                  type: object
                  properties:
                    address:
                      type: "array"
                      items:
                        type: "string"
            """.trimIndent()
        )
    }

    @Test
    fun `payload is a list of nullables`() {
        val feature = parseGherkinStringToFeature(
            """
            Feature: Person API
            
            Scenario: Add Person
              Given type Person
              | address | (string?*) |
              When POST /person
              And request-body (Person)
              Then status 200
              And response-body (string)
            """.trimIndent()
        )
        val openAPI = feature.toOpenApi()

        with(OpenApiSpecification("/file.yaml", openAPI).toFeature()) {
            val result: Result = this.scenarios.first().matchesMock(
                HttpRequest(
                    "POST",
                    "/person",
                    body = parsedJSON("""{"address": [null, "Baker Street"]}""")
                ), HttpResponse.ok("success")
            )

            assertThat(result).isInstanceOf(Result.Success::class.java)
        }

        val openAPIYaml = openAPIToString(openAPI)
        portableComparisonAcrossBuildEnvironments(
            openAPIYaml,
            """
            ---
            openapi: "3.0.1"
            info:
              title: "Person API"
              version: "1"
            paths:
              /person:
                post:
                  summary: "Add Person"
                  parameters: []
                  requestBody:
                    content:
                      application/json:
                        schema:
                          ${"$"}ref: '#/components/schemas/Person'
                    required: true
                  responses:
                    200:
                      description: "Add Person"
                      content:
                        text/plain:
                          schema:
                            type: "string"
            components:
              schemas:
                Person:
                  required:
                  - "address"
                  type: object
                  properties:
                    address:
                      type: "array"
                      items:
                        oneOf:
                        - properties: {}
                          nullable: true
                        - type: "string"
            """.trimIndent()
        )
    }

    @Test
    fun `same request headers from multiple scenarios`() {
        val feature = parseGherkinStringToFeature(
            """
            Feature: API
            
            Scenario: Get details
              When GET /data
              And request-header X-Data (string)
              Then status 200
              And response-body (string)

            Scenario: Get details
              When GET /data
              And request-header X-Data (string)
              Then status 200
              And response-body (string)
            """.trimIndent()
        )
        val openAPI = feature.toOpenApi()

        with(OpenApiSpecification("/file.yaml", openAPI).toFeature()) {
            assertThat(
                this.matches(
                    HttpRequest(
                        "GET",
                        "/data",
                        headers = mapOf("X-Data" to "data")
                    ), HttpResponse.ok("success")
                )
            ).isTrue
        }

        val openAPIYaml = openAPIToString(openAPI)
        portableComparisonAcrossBuildEnvironments(
            openAPIYaml,
            """
            ---
            openapi: "3.0.1"
            info:
              title: "API"
              version: "1"
            paths:
              /data:
                get:
                  summary: "Get details"
                  parameters:
                  - name: "X-Data"
                    in: "header"
                    required: true
                    schema:
                      type: "string"
                  responses:
                    200:
                      description: "Get details"
                      content:
                        text/plain:
                          schema:
                            type: "string"
            """.trimIndent()
        )
    }

    @Test
    fun `same response headers from multiple scenarios`() {
        val feature = parseGherkinStringToFeature(
            """
            Feature: API
            
            Scenario: Get details
              When GET /data
              Then status 200
              And response-header X-Data (string)
              And response-body (string)

            Scenario: Get details
              When GET /data
              Then status 200
              And response-header X-Data (string)
              And response-body (string)
            """.trimIndent()
        )
        val openAPI = feature.toOpenApi()

        with(OpenApiSpecification("/file.yaml", openAPI).toFeature()) {
            assertThat(
                this.matches(
                    HttpRequest(
                        "GET",
                        "/data"
                    ), HttpResponse.ok("success").copy(headers = mapOf("X-Data" to "data"))
                )
            ).isTrue
        }

        val openAPIYaml = openAPIToString(openAPI)
        portableComparisonAcrossBuildEnvironments(
            openAPIYaml,
            """
            ---
            openapi: "3.0.1"
            info:
              title: "API"
              version: "1"
            paths:
              /data:
                get:
                  summary: "Get details"
                  parameters: []
                  responses:
                    200:
                      description: "Get details"
                      headers:
                        X-Data:
                          required: true
                          schema:
                            type: "string"
                      content:
                        text/plain:
                          schema:
                            type: "string"
            """.trimIndent()
        )
    }

    @Test
    fun `different response headers from multiple scenarios with the same method and path`() {
        val feature = parseGherkinStringToFeature(
            """
            Feature: API
            
            Scenario: Get details
              When GET /data
              Then status 200
              And response-header X-Data-One (string)
              And response-body (string)

            Scenario: Get details
              When GET /data
              Then status 200
              And response-header X-Data-Two (string)
              And response-body (string)
            """.trimIndent()
        )
        val openAPI = feature.toOpenApi()

        with(OpenApiSpecification("/file.yaml", openAPI).toFeature()) {
            assertThat(
                this.matches(
                    HttpRequest(
                        "GET",
                        "/data"
                    ), HttpResponse.ok("success").copy(headers = mapOf("X-Data-One" to "data"))
                )
            ).isTrue
            assertThat(
                this.matches(
                    HttpRequest(
                        "GET",
                        "/data"
                    ), HttpResponse.ok("success").copy(headers = mapOf("X-Data-Two" to "data"))
                )
            ).isTrue
            assertThat(
                this.matches(
                    HttpRequest(
                        "GET",
                        "/data"
                    ), HttpResponse.ok("success")
                )
            ).isTrue
        }

        val openAPIYaml = openAPIToString(openAPI)
        portableComparisonAcrossBuildEnvironments(
            openAPIYaml,
            """
            ---
            openapi: "3.0.1"
            info:
              title: "API"
              version: "1"
            paths:
              /data:
                get:
                  summary: "Get details"
                  parameters: []
                  responses:
                    200:
                      description: "Get details"
                      headers:
                        X-Data-One:
                          required: false
                          schema:
                            type: "string"
                        X-Data-Two:
                          required: false
                          schema:
                            type: "string"
                      content:
                        text/plain:
                          schema:
                            type: "string"
            """.trimIndent()
        )
    }

    @Test
    fun `different request headers from multiple scenarios with the same method and path`() {
        val feature = parseGherkinStringToFeature(
            """
            Feature: API
            
            Scenario: Get details
              When GET /data
              And request-header X-Data-One (string)
              Then status 200
              And response-body (string)

            Scenario: Get details
              When GET /data
              And request-header X-Data-Two (string)
              Then status 200
              And response-body (string)
            """.trimIndent()
        )
        val openAPI = feature.toOpenApi()

        with(OpenApiSpecification("/file.yaml", openAPI).toFeature()) {
            assertThat(
                this.matches(
                    HttpRequest(
                        "GET",
                        "/data",
                        headers = mapOf("X-Data-One" to "data")
                    ), HttpResponse.ok("success")
                )
            ).isTrue
            assertThat(
                this.matches(
                    HttpRequest(
                        "GET",
                        "/data",
                        headers = mapOf("X-Data-One" to "data")
                    ), HttpResponse.ok("success")
                )
            ).isTrue
            assertThat(
                this.matches(
                    HttpRequest(
                        "GET",
                        "/data",
                        headers = mapOf("X-Data-One" to "data")
                    ), HttpResponse.ok("success")
                )
            ).isTrue
        }

        val openAPIYaml = openAPIToString(openAPI)
        portableComparisonAcrossBuildEnvironments(
            openAPIYaml,
            """
            ---
            openapi: "3.0.1"
            info:
              title: "API"
              version: "1"
            paths:
              /data:
                get:
                  summary: "Get details"
                  parameters:
                  - name: "X-Data-One"
                    in: "header"
                    required: false
                    schema:
                      type: "string"
                  - name: "X-Data-Two"
                    in: "header"
                    required: false
                    schema:
                      type: "string"
                  responses:
                    200:
                      description: "Get details"
                      content:
                        text/plain:
                          schema:
                            type: "string"
            """.trimIndent()
        )
    }

    @Test
    fun `multiple scenarios with the same query parameters`() {
        val feature = parseGherkinStringToFeature(
            """
            Feature: API
            
            Scenario: Get details
              When GET /data?param=(string)
              Then status 200
              And response-body (string)

            Scenario: Get details
              When GET /data?param=(string)
              Then status 200
              And response-body (string)
            """.trimIndent()
        )
        val openAPI = feature.toOpenApi()

        with(OpenApiSpecification("/file.yaml", openAPI).toFeature()) {
            assertThat(
                this.matches(
                    HttpRequest(
                        "GET",
                        "/data"
                    ), HttpResponse.OK.copy(body = StringValue("success"))
                )
            ).isTrue
            assertThat(
                this.matches(
                    HttpRequest(
                        "GET",
                        "/data",
                        queryParametersMap = mapOf("param" to "data")
                    ), HttpResponse.OK.copy(body = StringValue("success"))
                )
            ).isTrue
        }

        val openAPIYaml = openAPIToString(openAPI)
        portableComparisonAcrossBuildEnvironments(
            openAPIYaml,
            """
            ---
            openapi: "3.0.1"
            info:
              title: "API"
              version: "1"
            paths:
              /data:
                get:
                  summary: "Get details"
                  parameters:
                  - name: "param"
                    in: "query"
                    schema:
                      type: "string"
                  responses:
                    200:
                      description: "Get details"
                      content:
                        text/plain:
                          schema:
                            type: "string"
            """.trimIndent()
        )
    }

    @Test
    fun `multiple scenarios with the different query parameters`() {
        val feature = parseGherkinStringToFeature(
            """
            Feature: API
            
            Scenario: Get details
              When GET /data?param1=(string)
              Then status 200
              And response-body (string)

            Scenario: Get details
              When GET /data?param2=(string)
              Then status 200
              And response-body (string)
            """.trimIndent()
        )
        val openAPI = feature.toOpenApi()

        with(OpenApiSpecification("/file.yaml", openAPI).toFeature()) {
            assertThat(
                this.matches(
                    HttpRequest(
                        "GET",
                        "/data"
                    ), HttpResponse.OK.copy(body = StringValue("success"))
                )
            ).isTrue
            assertThat(
                this.matches(
                    HttpRequest(
                        "GET",
                        "/data",
                        queryParametersMap = mapOf("param1" to "data")
                    ), HttpResponse.OK.copy(body = StringValue("success"))
                )
            ).isTrue
            assertThat(
                this.matches(
                    HttpRequest(
                        "GET",
                        "/data",
                        queryParametersMap = mapOf("param2" to "data")
                    ), HttpResponse.OK.copy(body = StringValue("success"))
                )
            ).isTrue
            assertThat(
                this.matches(
                    HttpRequest(
                        "GET",
                        "/data",
                        queryParametersMap = mapOf("param1" to "data", "param2" to "data")
                    ), HttpResponse.OK.copy(body = StringValue("success"))
                )
            ).isTrue
        }

        val openAPIYaml = openAPIToString(openAPI)
        portableComparisonAcrossBuildEnvironments(
            openAPIYaml,
            """
            ---
            openapi: "3.0.1"
            info:
              title: "API"
              version: "1"
            paths:
              /data:
                get:
                  summary: "Get details"
                  parameters:
                  - name: "param1"
                    in: "query"
                    schema:
                      type: "string"
                  - name: "param2"
                    in: "query"
                    schema:
                      type: "string"
                  responses:
                    200:
                      description: "Get details"
                      content:
                        text/plain:
                          schema:
                            type: "string"
            """.trimIndent()
        )
    }

    @Test
    fun `multiple scenarios with the same form fields containing JSON`() {
        val feature = parseGherkinStringToFeature(
            """
            Feature: API
            
            Scenario: Get details
              Given type Record
              | id | (number) |
              When POST /data
              And form-field Data (Record)
              Then status 200
              And response-body (string)

            Scenario: Get details
              Given type Record
              | id | (number) |
              When POST /data
              And form-field Data (Record)
              Then status 200
              And response-body (string)
            """.trimIndent()
        )
        val openAPI = feature.toOpenApi()

        with(OpenApiSpecification("/file.yaml", openAPI).toFeature()) {
            assertThat(
                this.matches(
                    HttpRequest(
                        "POST",
                        "/data",
                        formFields = mapOf("Data" to """{"id": 10}""")
                    ), HttpResponse.OK.copy(body = StringValue("success"))
                )
            ).isTrue
        }

        val openAPIYaml = openAPIToString(openAPI)
        portableComparisonAcrossBuildEnvironments(
            openAPIYaml,
            """
            ---
            openapi: "3.0.1"
            info:
              title: "API"
              version: "1"
            paths:
              /data:
                post:
                  summary: "Get details"
                  parameters: []
                  requestBody:
                    content:
                      application/x-www-form-urlencoded:
                        schema:
                          required:
                          - "Data"
                          type: object
                          properties:
                            Data:
                              ${"$"}ref: '#/components/schemas/Record'
                        encoding:
                          Data:
                            contentType: "application/json"
                    required: true
                  responses:
                    200:
                      description: "Get details"
                      content:
                        text/plain:
                          schema:
                            type: "string"
            components:
              schemas:
                Record:
                  required:
                  - "id"
                  type: object
                  properties:
                    id:
                      type: "number"
            """.trimIndent()
        )
    }

    @Test
    fun `merge multiple scenarios with the different status codes during gherkin-openapi conversion`() {
        val feature = parseGherkinStringToFeature(
            """
            Feature: API
            
            Scenario: Get details
              When POST /data
              Then status 200

            Scenario: Get details error
              When POST /data
              Then status 500
            """.trimIndent()
        )
        val openAPI = feature.toOpenApi()

        with(OpenApiSpecification("/file.yaml", openAPI).toFeature()) {
            assertThat(
                this.matches(
                    HttpRequest(
                        "POST",
                        "/data"
                    ), HttpResponse.OK
                )
            ).isTrue

            assertThat(
                matches(
                    HttpRequest(
                        "POST",
                        "/data"
                    ), HttpResponse(500)
                )
            ).isTrue
        }

        val openAPIYaml = openAPIToString(openAPI)
        portableComparisonAcrossBuildEnvironments(
            openAPIYaml,
            """
            ---
            openapi: "3.0.1"
            info:
              title: "API"
              version: "1"
            paths:
              /data:
                post:
                  summary: "Get details"
                  parameters: []
                  responses:
                    200:
                      description: "Get details"
                    500:
                      description: "Get details error"
            """.trimIndent()
        )
    }

    @Test
    fun `empty request and response body should not result in string body when converting from gherkin to OpenAPI `() {
        val feature = parseGherkinStringToFeature(
            """
            Feature: API
            
            Scenario: Get details
              When GET /data
              Then status 200
            """.trimIndent()
        )
        val openAPI = feature.toOpenApi()

        with(OpenApiSpecification("/file.yaml", openAPI).toFeature()) {
            assertThat(
                this.matches(
                    HttpRequest(
                        "GET",
                        "/data"
                    ), HttpResponse.OK
                )
            ).isTrue
        }

        val openAPIYaml = openAPIToString(openAPI)
        portableComparisonAcrossBuildEnvironments(
            openAPIYaml,
            """
            ---
            openapi: "3.0.1"
            info:
              title: "API"
              version: "1"
            paths:
              /data:
                get:
                  summary: "Get details"
                  parameters: []
                  responses:
                    200:
                      description: "Get details"
            """.trimIndent()
        )
    }

    @Test
    fun `payload type conversion when there are multiple request bodies named RequestBody should add prefixes to the type name and keep the request bodies separate`() {
        val feature = parseGherkinStringToFeature(
            """
            Feature: API
            
            Scenario: API 1
              Given type RequestBody
              | hello | (string) |
              When POST /data1
              And request-body (RequestBody)
              Then status 200

            Scenario: API 2
              Given type RequestBody
              | world | (string) |
              When POST /data2
              And request-body (RequestBody)
              Then status 200
            """.trimIndent()
        )
        val openAPI = feature.toOpenApi()

        with(OpenApiSpecification("/file.yaml", openAPI).toFeature()) {
            assertThat(
                this.matches(
                    HttpRequest(
                        "POST",
                        "/data1",
                        body = parsedJSON("""{"hello": "Jill"}""")
                    ), HttpResponse.OK
                )
            ).isTrue
            assertThat(
                this.matches(
                    HttpRequest(
                        "POST",
                        "/data2",
                        body = parsedJSON("""{"world": "Jack"}""")
                    ), HttpResponse.OK
                )
            ).isTrue
        }

        val openAPIYaml = openAPIToString(openAPI)
        portableComparisonAcrossBuildEnvironments(
            openAPIYaml,
            """
            ---
            openapi: 3.0.1
            info:
              title: API
              version: 1
            paths:
              /data1:
                post:
                  summary: API 1
                  parameters: []
                  requestBody:
                    content:
                      application/json:
                        schema:
                          ${"$"}ref: '#/components/schemas/Data1_POST_RequestBody'
                    required: true
                  responses:
                    200:
                      description: API 1
              /data2:
                post:
                  summary: API 2
                  parameters: []
                  requestBody:
                    content:
                      application/json:
                        schema:
                          ${"$"}ref: '#/components/schemas/Data2_POST_RequestBody'
                    required: true
                  responses:
                    200:
                      description: API 2
            components:
              schemas:
                Data1_POST_RequestBody:
                  required:
                  - hello
                  type: object
                  properties:
                    hello:
                      type: string
                Data2_POST_RequestBody:
                  required:
                  - world
                  type: object
                  properties:
                    world:
                      type: string
              """.trimIndent()
        )
    }

    @Test
    fun `scenario 1 has string and scenario 2 has null and the paths are the same`() {
        val feature = parseGherkinStringToFeature(
            """
            Feature: API
            
            Scenario: API 1
              Given type RequestBody
              | hello | (string) |
              When POST /data
              And request-body (RequestBody)
              Then status 200

            Scenario: API 2
              Given type RequestBody
              | hello | (null) |
              When POST /data
              And request-body (RequestBody)
              Then status 200
            """.trimIndent()
        )
        val openAPI = feature.toOpenApi()

        with(OpenApiSpecification("/file.yaml", openAPI).toFeature()) {
            assertThat(
                this.matches(
                    HttpRequest(
                        "POST",
                        "/data",
                        body = parsedJSON("""{"hello": "Jill"}""")
                    ), HttpResponse.OK
                )
            ).isTrue
            assertThat(
                this.matches(
                    HttpRequest(
                        "POST",
                        "/data",
                        body = parsedJSON("""{"hello": null}""")
                    ), HttpResponse.OK
                )
            ).isTrue
        }

        val openAPIYaml = openAPIToString(openAPI)
        portableComparisonAcrossBuildEnvironments(
            openAPIYaml,
            """
            ---
            openapi: 3.0.1
            info:
              title: API
              version: 1
            paths:
              /data:
                post:
                  summary: API 1
                  parameters: []
                  requestBody:
                    content:
                      application/json:
                        schema:
                          ${"$"}ref: '#/components/schemas/Data_POST_RequestBody'
                    required: true
                  responses:
                    200:
                      description: API 1
            components:
              schemas:
                Data_POST_RequestBody:
                  required:
                  - hello
                  type: object
                  properties:
                    hello:
                      type: string
                      nullable: true
              """.trimIndent()
        )
    }

    @Test
    fun `scenario 1 has an object and scenario 2 has null but the paths are the same`() {
        val feature = parseGherkinStringToFeature(
            """
            Feature: API
            
            Scenario: API 1
              Given type RequestBody
              | hello | (Hello) |
              And type Hello
              | world | (string) |
              When POST /data
              And request-body (RequestBody)
              Then status 200

            Scenario: API 2
              Given type RequestBody
              | hello | (null) |
              When POST /data
              And request-body (RequestBody)
              Then status 200
            """.trimIndent()
        )
        val openAPI = feature.toOpenApi()

        with(OpenApiSpecification("/file.yaml", openAPI).toFeature()) {
            assertThat(
                this.matches(
                    HttpRequest(
                        "POST",
                        "/data",
                        body = parsedJSON("""{"hello": {"world": "jill"}}""")
                    ), HttpResponse.OK
                )
            ).isTrue
            assertThat(
                this.matches(
                    HttpRequest(
                        "POST",
                        "/data",
                        body = parsedJSON("""{"hello": null}""")
                    ), HttpResponse.OK
                )
            ).isTrue
        }

        val openAPIYaml = openAPIToString(openAPI)
        portableComparisonAcrossBuildEnvironments(
            openAPIYaml,
            """
            ---
            openapi: 3.0.1
            info:
              title: API
              version: 1
            paths:
              /data:
                post:
                  summary: API 1
                  parameters: []
                  requestBody:
                    content:
                      application/json:
                        schema:
                          ${"$"}ref: '#/components/schemas/Data_POST_RequestBody'
                    required: true
                  responses:
                    200:
                      description: API 1
            components:
              schemas:
                Hello:
                  required:
                  - world
                  type: object
                  properties:
                    world:
                      type: string
                Data_POST_RequestBody:
                  required:
                  - hello
                  type: object
                  properties:
                    hello:
                      oneOf:
                      - properties: {}
                        nullable: true
                      - ${"$"}ref: '#/components/schemas/Hello'
            """.trimIndent()
        )
    }

    @Test
    fun `scenario 1 has an object and scenario two has a nullable object of the same type but the paths are the same`() {
        val feature = parseGherkinStringToFeature(
            """
            Feature: API
            
            Scenario: API 1
              Given type RequestBody
              | hello | (Hello) |
              And type Hello
              | world | (string) |
              When POST /data
              And request-body (RequestBody)
              Then status 200

            Scenario: API 2
              Given type RequestBody
              | hello | (Hello?) |
              When POST /data
              And request-body (RequestBody)
              Then status 200
            """.trimIndent()
        )
        val openAPI = feature.toOpenApi()

        with(OpenApiSpecification("/file.yaml", openAPI).toFeature()) {
            assertThat(
                this.matches(
                    HttpRequest(
                        "POST",
                        "/data",
                        body = parsedJSON("""{"hello": {"world": "jill"}}""")
                    ), HttpResponse.OK
                )
            ).isTrue
            assertThat(
                this.matches(
                    HttpRequest(
                        "POST",
                        "/data",
                        body = parsedJSON("""{"hello": null}""")
                    ), HttpResponse.OK
                )
            ).isTrue
        }

        val openAPIYaml = openAPIToString(openAPI)
        portableComparisonAcrossBuildEnvironments(
            openAPIYaml,
            """
            ---
            openapi: 3.0.1
            info:
              title: API
              version: 1
            paths:
              /data:
                post:
                  summary: API 1
                  parameters: []
                  requestBody:
                    content:
                      application/json:
                        schema:
                          ${"$"}ref: '#/components/schemas/Data_POST_RequestBody'
                    required: true
                  responses:
                    200:
                      description: API 1
            components:
              schemas:
                Hello:
                  required:
                  - world
                  type: object
                  properties:
                    world:
                      type: string
                Data_POST_RequestBody:
                  required:
                  - hello
                  type: object
                  properties:
                    hello:
                      oneOf:
                      - properties: {}
                        nullable: true
                      - ${"$"}ref: '#/components/schemas/Hello'
            """.trimIndent()
        )
    }

    @Test
    fun `lookup string value in gherkin should result in a string type in yaml`() {
        val feature = parseGherkinStringToFeature(
            """
            Feature: API
            
            Scenario: API
              When POST /data
              And request-body (RequestBody: string)
              Then status 200
            """.trimIndent()
        )
        val openAPI = feature.toOpenApi()

        with(OpenApiSpecification("/file.yaml", openAPI).toFeature()) {
            assertThat(
                this.matches(
                    HttpRequest(
                        "POST",
                        "/data",
                        body = StringValue("Hello world")
                    ), HttpResponse.OK
                )
            ).isTrue
        }

        val openAPIYaml = openAPIToString(openAPI)
        portableComparisonAcrossBuildEnvironments(
            openAPIYaml,
            """
            ---
            openapi: 3.0.1
            info:
              title: API
              version: 1
            paths:
              /data:
                post:
                  summary: API
                  parameters: []
                  requestBody:
                    content:
                      text/plain:
                        schema:
                          type: string
                    required: true
                  responses:
                    200:
                      description: API
            """.trimIndent()
        )
    }

    @Test
    fun `recursive array ref`() {
        val feature = parseGherkinStringToFeature(
            """
            Feature: API
            
            Scenario: API
              Given type Data
              | id | (number) |
              | data? | (Data*) |
              When POST /data
              And request-body (Data)
              Then status 200
            """.trimIndent()
        )
        val openAPI = feature.toOpenApi()

        with(OpenApiSpecification("/file.yaml", openAPI).toFeature()) {
            assertThat(
                this.matches(
                    HttpRequest(
                        "POST",
                        "/data",
                        body = parsedJSON("""{"id": 10}""")
                    ), HttpResponse.OK
                )
            ).isTrue
        }

        val openAPIYaml = openAPIToString(openAPI)
        portableComparisonAcrossBuildEnvironments(
            openAPIYaml,
            """
            ---
            openapi: 3.0.1
            info:
              title: API
              version: 1
            paths:
              /data:
                post:
                  summary: API
                  parameters: []
                  requestBody:
                    content:
                      application/json:
                        schema:
                          ${"$"}ref: '#/components/schemas/Data'
                    required: true
                  responses:
                    200:
                      description: API
            components:
              schemas:
                Data:
                  required:
                  - id
                  type: object
                  properties:
                    id:
                      type: number
                    data:
                      type: array
                      items:
                        ${"$"}ref: '#/components/schemas/Data'
            """.trimIndent()
        )
    }

    @Test
    fun `handle object inside array inside object correctly`() {
        val openAPI =
            """
---
openapi: 3.0.1
info:
  title: API
  version: 1
paths:
  /data:
    post:
      summary: API
      parameters: []
      requestBody:
        content:
          application/json:
            schema:
              ${"$"}ref: '#/components/schemas/Data'
      responses:
        200:
          description: API
components:
  schemas:
    Data:
      properties:
        data:
          type: array
          items:
            type: object
            properties:
              id:
                type: integer
""".trimIndent()

        val feature = OpenApiSpecification.fromYAML(openAPI, "").toFeature()

        val request = HttpRequest("POST", "/data", body = parsedValue("""{"data": [{"id": 10}]}"""))
        val response = HttpResponse.OK

        val stub: HttpStubData = feature.matchingStub(request, response)

        println(stub.requestType)

        assertThat(stub.requestType.method).isEqualTo("POST")

    }

    @Test
    fun `support path parameter as enum inline`() {
        val openAPI =
            """
---
openapi: 3.0.1
info:
  title: API
  version: 1
paths:
  /permissions/state/{state}:
    get:
      parameters:
      - name: state
        in: path
        schema:
          type: string
          enum:
          - ALLOW
          - DENY
      responses:
        200:
          description: API
""".trimIndent()

        val feature = OpenApiSpecification.fromYAML(openAPI, "").toFeature()

        val request = HttpRequest("GET", "/permissions/state/ALLOW")
        val response = HttpResponse.OK

        val stub: HttpStubData = feature.matchingStub(request, response)

        println(stub.requestType)

        assertThat(stub.requestType.method).isEqualTo("GET")
        assertThat(stub.response.status).isEqualTo(200)
    }

    @Test
    fun `support path parameter as enum reference`() {
        val openAPI =
            """
---
openapi: 3.0.1
info:
  title: API
  version: 1
paths:
  /permissions/state/{state}:
    get:
      parameters:
      - ${'$'}ref: '#/components/parameters/stateParam'
      responses:
        200:
          description: API
components:
  parameters:
    stateParam:
      name: state
      in: path
      schema:
        type: string
        enum:
        - ALLOW
        - DENY
""".trimIndent()

        val feature = OpenApiSpecification.fromYAML(openAPI, "").toFeature()

        val request = HttpRequest("GET", "/permissions/state/ALLOW")
        val response = HttpResponse.OK

        val stub: HttpStubData = feature.matchingStub(request, response)

        println(stub.requestType)

        assertThat(stub.requestType.method).isEqualTo("GET")
        assertThat(stub.response.status).isEqualTo(200)
    }

    @Test
    fun `support dictionary object type in request body with data structure as reference`() {
        val openAPI =
            """
---
openapi: 3.0.1
info:
  title: API
  version: 1
paths:
  /data:
    post:
      summary: API
      parameters: []
      requestBody:
        content:
          application/json:
            schema:
              type: object
              additionalProperties:
                ${"$"}ref: Data
      responses:
        200:
          description: API
components:
  schemas:
    Data:
      type: object
      properties:
        name:
          type: string
""".trimIndent()

        val feature = OpenApiSpecification.fromYAML(openAPI, "").toFeature()

        val request =
            HttpRequest("POST", "/data", body = parsedValue("""{"10": {"name": "Jill"}, "20": {"name": "Jack"}}"""))
        val response = HttpResponse.OK

        val stub: HttpStubData = feature.matchingStub(request, response)

        println(stub.requestType)

        assertThat(stub.requestType.method).isEqualTo("POST")
        assertThat(stub.response.status).isEqualTo(200)
    }

    @Test
    fun `support dictionary object type in request body with inline data structure`() {
        val openAPI =
            """
---
openapi: 3.0.1
info:
  title: API
  version: 1
paths:
  /data:
    post:
      summary: API
      parameters: []
      requestBody:
        content:
          application/json:
            schema:
              type: object
              additionalProperties:
                type: object
                properties:
                  name:
                    type: string
      responses:
        200:
          description: API
""".trimIndent()

        val feature = OpenApiSpecification.fromYAML(openAPI, "").toFeature()

        val request =
            HttpRequest("POST", "/data", body = parsedValue("""{"10": {"name": "Jill"}, "20": {"name": "Jack"}}"""))
        val response = HttpResponse.OK

        val stub: HttpStubData = feature.matchingStub(request, response)

        println(stub.requestType)

        assertThat(stub.requestType.method).isEqualTo("POST")
        assertThat(stub.response.status).isEqualTo(200)
    }

    @Test
    fun `support dictionary object type as JSON value`() {
        val openAPI =
            """
---
openapi: 3.0.1
info:
  title: API
  version: 1
paths:
  /data:
    post:
      summary: API
      parameters: []
      requestBody:
        content:
          application/json:
            schema:
              type: object
              properties:
                Data:
                  type: object
                  additionalProperties:
                    ${"$"}ref: Person
      responses:
        200:
          description: API
components:
  schemas:
    Person:
      type: object
      properties:
        name:
          type: string
""".trimIndent()

        val feature = OpenApiSpecification.fromYAML(openAPI, "").toFeature()

        val request = HttpRequest(
            "POST",
            "/data",
            body = parsedValue("""{"Data": {"10": {"name": "Jill"}, "20": {"name": "Jack"}}}""")
        )
        val response = HttpResponse.OK

        val stub: HttpStubData = feature.matchingStub(request, response)

        println(stub.requestType)

        assertThat(stub.requestType.method).isEqualTo("POST")
        assertThat(stub.response.status).isEqualTo(200)

    }

    @Test
    fun `support dictionary object type with composed oneOf value`() {
        val openAPI =
            """
---
openapi: 3.0.1
info:
  title: API
  version: 1
paths:
  /data:
    post:
      summary: API
      parameters: []
      requestBody:
        content:
          application/json:
            schema:
              type: object
              properties:
                myValues:
                  type: object
                  additionalProperties:
                    oneOf:
                    - ${"$"}ref: Person
                    - ${"$"}ref: Alien
      responses:
        200:
          description: API
components:
  schemas:
    Person:
      type: object
      properties:
        name:
          type: string
    Alien:
      type: object
      properties:
        moniker:
          type: string
        homePlanet:
          type: string
""".trimIndent()

        val feature = OpenApiSpecification.fromYAML(openAPI, "").toFeature()

        val request = HttpRequest(
            "POST",
            "/data",
            body = parsedValue("""{"myValues": {"10": {"name": "Jill"}, "20": {"moniker": "Vin", "homePlanet": "Scadrial"}}}""")
        )
        val response = HttpResponse.OK

        val stub: HttpStubData = feature.matchingStub(request, response)

        println(stub.requestType)

        assertThat(stub.requestType.method).isEqualTo("POST")
        assertThat(stub.response.status).isEqualTo(200)

    }

    @Test
    fun `support dictionary object type in request body with inline fixed keys`() {
        val openAPI =
            """
---
openapi: 3.0.1
info:
  title: API
  version: 1
paths:
  /data:
    post:
      summary: API
      parameters: []
      requestBody:
        content:
          application/json:
            schema:
              type: object
              additionalProperties:
                type: string
      responses:
        200:
          description: API
""".trimIndent()

        val feature = OpenApiSpecification.fromYAML(openAPI, "").toFeature()

        val request =
            HttpRequest("POST", "/data", body = parsedValue("""{"10": "Jill", "20": "Jack"}"""))
        val response = HttpResponse.OK

        val stub: HttpStubData = feature.matchingStub(request, response)

        println(stub.requestType)

        assertThat(stub.requestType.method).isEqualTo("POST")
        assertThat(stub.response.status).isEqualTo(200)
    }

    @Nested
    inner class WhenAdditionalPropertiesIsFalse {
        private val openAPI =
            """
---
openapi: 3.0.1
info:
  title: API
  version: 1
paths:
  /data:
    post:
      summary: API
      parameters: []
      requestBody:
        required: true
        content:
          application/json:
            schema:
              type: object
              properties:
                id:
                  type: integer
              additionalProperties: false
      responses:
        200:
          description: API
""".trimIndent()

        val feature = OpenApiSpecification.fromYAML(openAPI, "").toFeature()

        @Test
        fun `an object with no additional properties should match the specification`() {
            val request =
                HttpRequest("POST", "/data", body = parsedValue("""{"id": 10}"""))
            val response = HttpResponse.OK

            val stub: HttpStubData = feature.matchingStub(request, response)
            assertThat(stub.requestType.matches(request, Resolver())).isInstanceOf(Result.Success::class.java)
        }

        @Test
        fun `an object with additional properties should not match the specification`() {
            val invalidRequest =
                HttpRequest("POST", "/data", body = parsedValue("""{"id": 10, "name": "Jill"}"""))
            val response = HttpResponse.OK

            assertThatThrownBy { feature.matchingStub(invalidRequest, response) }
                .isInstanceOf(NoMatchingScenario::class.java)
                .hasMessageContaining("REQUEST.BODY.name")
        }
    }


    @Nested
    inner class WhenAdditionalPropertiesIsTrue {
        private val openAPI =
            """
---
openapi: 3.0.1
info:
  title: API
  version: 1
paths:
  /data:
    post:
      summary: API
      parameters: []
      requestBody:
        required: true
        content:
          application/json:
            schema:
              type: object
              additionalProperties: true
      responses:
        200:
          description: API
""".trimIndent()

        val feature = OpenApiSpecification.fromYAML(openAPI, "").toFeature()

        @Test
        fun `an object with string keys with values of any type should meet the specification`() {
            val request =
                HttpRequest(
                    "POST",
                    "/data",
                    body = parsedValue("""{"id": 10, "address": {"street": "Link Road", "city": "Mumbai", "country": "India"}}""")
                )
            val response = HttpResponse.OK

            val stub: HttpStubData = feature.matchingStub(request, response)
            assertThat(stub.requestType.matches(request, Resolver())).isInstanceOf(Result.Success::class.java)
        }

        @Test
        fun `an object with string keys with some values set as null should match the specification`() {
            val request =
                HttpRequest("POST", "/data", body = parsedValue("""{"id": 10, "address": null}"""))
            val response = HttpResponse.OK

            val stub: HttpStubData = feature.matchingStub(request, response)
            assertThat(stub.requestType.matches(request, Resolver())).isInstanceOf(Result.Success::class.java)
        }

        @Test
        fun `a string value should not match the specification`() {
            val invalidRequest =
                HttpRequest("POST", "/data", body = StringValue("some data"))
            val response = HttpResponse.OK

            assertThatThrownBy { feature.matchingStub(invalidRequest, response) }
                .isInstanceOf(NoMatchingScenario::class.java)
                .hasMessageContaining("Expected json object, actual was some data")
        }
    }

    @Test
    fun `conversion supports dictionary type`() {
        val gherkin = """
            Feature: Test
              Scenario: Test
                Given type Data
                | name | (string) |
                When GET /
                Then status 200
                And response-header Content-Type application/json
                And response-body (dictionary string Data)
        """.trimIndent()

        val feature = parseGherkinStringToFeature(gherkin)
        val openAPI = feature.toOpenApi()

        with(OpenApiSpecification("/file.yaml", openAPI).toFeature()) {
            val request = HttpRequest(
                "GET",
                "/"
            )
            val response = HttpResponse.ok(
                body = parsedJSON("""{"10": {"name": "Jane"}}""")
            )

            val matchResult =
                this.matchResult(
                    request,
                    response
                )

            assertThat(matchResult).withFailMessage(matchResult.reportString()).isInstanceOf(Result.Success::class.java)
        }

    }

    @Test
    fun `should resolve ref to another file`() {
        val openApiSpecification = OpenApiSpecification.fromFile(OPENAPI_FILE_WITH_REFERENCE)
        val (scenarioInfos, _) = openApiSpecification.toScenarioInfos()
        assertThat((scenarioInfos).size).isEqualTo(1)
        assertThat(openApiSpecification.patterns["(Pet)"]).isNotNull
    }

    private fun assertNotFoundInHeaders(headersPattern: HttpHeadersPattern) {
        assertThat(headersPattern.pattern.keys.map { it.lowercase() }).doesNotContain(CONTENT_TYPE.lowercase())
    }

    @Nested
    inner class XML {
        @Test
        fun `basic xml contract`() {
            val xmlContract = """
            openapi: 3.0.3
            info:
              title: test-xml
              version: '1.0'
            paths:
              '/users':
                post:
                  responses:
                    '200':
                      description: OK
                  requestBody:
                    content:
                      application/xml:
                        schema:
                          type: object
                          xml:
                            name: user
                          properties:
                            id:
                              type: integer
                          required:
                            - id
        """.trimIndent()

            val xmlFeature = OpenApiSpecification.fromYAML(xmlContract, "").toFeature()

            val xmlSnippet = """<user><id>10</id></user>"""

            assertMatchesSnippet(xmlSnippet, xmlFeature)
        }

        @Test
        fun `xml request body should support inline oneOf references`() {
            val xmlContract = """
            openapi: 3.0.3
            info:
              title: test-xml
              version: '1.0'
            paths:
              '/items':
                post:
                  responses:
                    '200':
                      description: OK
                  requestBody:
                    content:
                      application/xml:
                        schema:
                          oneOf:
                            - ${"$"}ref: '#/components/schemas/document'
                            - ${"$"}ref: '#/components/schemas/parcel'
            components:
              schemas:
                document:
                  type: object
                  xml:
                    name: document
                  properties:
                    id:
                      type: integer
                  required:
                    - id
                parcel:
                  type: object
                  xml:
                    name: parcel
                  properties:
                    trackingNumber:
                      type: string
                  required:
                    - trackingNumber
        """.trimIndent()

            val xmlFeature = OpenApiSpecification.fromYAML(xmlContract, "").toFeature()

            assertMatchesSnippet("/items", """<document><id>10</id></document>""", xmlFeature)
            assertMatchesSnippet("/items", """<parcel><trackingNumber>ABC123</trackingNumber></parcel>""", xmlFeature)
        }

        @Test
        fun `xml response body should support inline oneOf references`() {
            val xmlContract = """
            openapi: 3.0.3
            info:
              title: test-xml
              version: '1.0'
            paths:
              '/items':
                get:
                  responses:
                    '200':
                      description: OK
                      content:
                        application/xml:
                          schema:
                            oneOf:
                              - ${"$"}ref: '#/components/schemas/document'
                              - ${"$"}ref: '#/components/schemas/parcel'
            components:
              schemas:
                document:
                  type: object
                  xml:
                    name: document
                  properties:
                    id:
                      type: integer
                  required:
                    - id
                parcel:
                  type: object
                  xml:
                    name: parcel
                  properties:
                    trackingNumber:
                      type: string
                  required:
                    - trackingNumber
        """.trimIndent()

            val xmlFeature = OpenApiSpecification.fromYAML(xmlContract, "").toFeature()

            assertMatchesResponseSnippet("/items", """<document><id>10</id></document>""", xmlFeature)
            assertMatchesResponseSnippet("/items", """<parcel><trackingNumber>ABC123</trackingNumber></parcel>""", xmlFeature)
        }

        @Test
        fun `xml contract with attributes`() {
            val xmlContract = """
            openapi: 3.0.3
            info:
              title: test-xml
              version: '1.0'
            paths:
              '/users':
                post:
                  responses:
                    '200':
                      description: OK
                  requestBody:
                    content:
                      application/xml:
                        schema:
                          type: object
                          xml:
                            name: user
                          properties:
                            id:
                              type: integer
                            name:
                              type: string
                              xml:
                                attribute: true
                          required:
                            - id
        """.trimIndent()

            val xmlFeature = OpenApiSpecification.fromYAML(xmlContract, "").toFeature()

            val xmlSnippet = """<user name="John Doe"><id>10</id></user>"""

            assertMatchesSnippet(xmlSnippet, xmlFeature)
        }

        @Test
        fun `xml contract shows error when compulsory node is not available`() {
            val xmlContract = """
            openapi: 3.0.3
            info:
              title: test-xml
              version: '1.0'
            paths:
              '/users':
                post:
                  responses:
                    '200':
                      description: OK
                  requestBody:
                    content:
                      application/xml:
                        schema:
                          type: object
                          xml:
                            name: user
                          properties:
                            id:
                              type: integer
                            name:
                              type: string
                          required:
                            - id
                            - name
        """.trimIndent()

            val xmlFeature = OpenApiSpecification.fromYAML(xmlContract, "").toFeature()
            val xmlSnippet = """<user><id>10</id></user>"""
            val request = HttpRequest("POST", "/users", body = parsedValue(xmlSnippet))
            assertThatThrownBy {
                xmlFeature.matchingStub(
                    request,
                    HttpResponse.OK
                )
            }.isInstanceOf(NoMatchingScenario::class.java)
        }

        @Test
        fun `xml contract with optional node`() {
            val xmlContract = """
            openapi: 3.0.3
            info:
              title: test-xml
              version: '1.0'
            paths:
              '/users':
                post:
                  responses:
                    '200':
                      description: OK
                  requestBody:
                    content:
                      application/xml:
                        schema:
                          type: object
                          xml:
                            name: user
                          properties:
                            id:
                              type: integer
                            name:
                              type: string
                          required:
                            - id
        """.trimIndent()

            val xmlFeature = OpenApiSpecification.fromYAML(xmlContract, "").toFeature()

            val xmlSnippet = """<user><id>10</id></user>"""

            assertMatchesSnippet(xmlSnippet, xmlFeature)
        }

        @Test
        fun `xml contract with attributes in child node`() {
            val xmlContract = """
            openapi: 3.0.3
            info:
              title: test-xml
              version: '1.0'
            paths:
              '/users':
                post:
                  responses:
                    '200':
                      description: OK
                  requestBody:
                    content:
                      application/xml:
                        schema:
                          type: object
                          xml:
                            name: user
                          properties:
                            id:
                              type: integer
                            address:
                              type: object
                              properties:
                                street:
                                  type: string
                                pincode:
                                  type: string
                                  xml:
                                    attribute: true
                              required:
                                - street
                                - pincode
                          required:
                            - id
                            - address
        """.trimIndent()

            val xmlFeature = OpenApiSpecification.fromYAML(xmlContract, "").toFeature()

            val xmlSnippet =
                """<user><id>10</id><address pincode="101010"><street>Baker street</street></address></user>"""

            assertMatchesSnippet(xmlSnippet, xmlFeature)
        }

        @Test
        fun `xml contract with unwrapped xml node array marked required`() {
            val xmlContract = """
            openapi: 3.0.3
            info:
              title: test-xml
              version: '1.0'
            paths:
              '/cart':
                post:
                  responses:
                    '200':
                      description: OK
                  requestBody:
                    content:
                      application/xml:
                        schema:
                          type: object
                          xml:
                            name: products
                          properties:
                            id:
                              type: array
                              items:
                                type: number
                          required:
                            - id
        """.trimIndent()

            val xmlFeature = OpenApiSpecification.fromYAML(xmlContract, "").toFeature()

            val xmlSnippet = """<products><id>10</id><id>10</id></products>"""

            assertMatchesSnippet("/cart", xmlSnippet, xmlFeature)
        }

        @Test
        fun `xml contract with unwrapped xml node array which is not marked required`() {
            val xmlContract = """
            openapi: 3.0.3
            info:
              title: test-xml
              version: '1.0'
            paths:
              '/cart':
                post:
                  responses:
                    '200':
                      description: OK
                  requestBody:
                    content:
                      application/xml:
                        schema:
                          type: object
                          xml:
                            name: products
                          properties:
                            id:
                              type: array
                              items:
                                type: number
        """.trimIndent()

            val xmlFeature = OpenApiSpecification.fromYAML(xmlContract, "").toFeature()

            val xmlSnippet = """<products><id>10</id><id>10</id></products>"""

            assertMatchesSnippet("/cart", xmlSnippet, xmlFeature)
        }

        @Test
        fun `xml contract with unwrapped xml node array that specifies it's own name`() {
            val xmlContract = """
            openapi: 3.0.3
            info:
              title: test-xml
              version: '1.0'
            paths:
              '/cart':
                post:
                  responses:
                    '200':
                      description: OK
                  requestBody:
                    content:
                      application/xml:
                        schema:
                          type: object
                          xml:
                            name: products
                          properties:
                            id:
                              type: array
                              items:
                                type: number
                                xml:
                                  name: productid
                          required:
                            - id
        """.trimIndent()

            val xmlFeature = OpenApiSpecification.fromYAML(xmlContract, "").toFeature()

            val xmlSnippet = """<products><productid>10</productid><productid>10</productid></products>"""

            assertMatchesSnippet("/cart", xmlSnippet, xmlFeature)
        }

        @Test
        fun `xml contract with wrapped xml node array that specifies wrapper name`() {
            val xmlContract = """
            openapi: 3.0.3
            info:
              title: test-xml
              version: '1.0'
            paths:
              '/cart':
                post:
                  responses:
                    '200':
                      description: OK
                  requestBody:
                    content:
                      application/xml:
                        schema:
                          type: array
                          items:
                            type: number
                            xml:
                              name: products
                          xml:
                            wrapped: true
                            name: products
        """.trimIndent()

            val xmlFeature = OpenApiSpecification.fromYAML(xmlContract, "").toFeature()

            val xmlSnippet = """<products><products>10</products><products>10</products></products>"""

            assertMatchesSnippet("/cart", xmlSnippet, xmlFeature)
        }

        @Test
        fun `xml contract with wrapped xml node array that does not specify wrapper name`() {
            val xmlContract = """
            openapi: 3.0.3
            info:
              title: test-xml
              version: '1.0'
            paths:
              '/cart':
                post:
                  responses:
                    '200':
                      description: OK
                  requestBody:
                    content:
                      application/xml:
                        schema:
                          ${'$'}ref: '#/components/schemas/products'
            components:
              schemas:
                products:
                  type: array
                  items:
                    type: number
                    xml:
                      name: id
                  xml:
                    wrapped: true
        """.trimIndent()

            val xmlFeature = OpenApiSpecification.fromYAML(xmlContract, "").toFeature()

            val xmlSnippet = """<products><id>10</id><id>10</id></products>"""

            assertMatchesSnippet("/cart", xmlSnippet, xmlFeature)
        }

        @Test
        fun `xml contract with wrapped xml node array that changes wrapper name but not member element name`() {
            val xmlContract = """
            openapi: 3.0.3
            info:
              title: test-xml
              version: '1.0'
            paths:
              '/cart':
                post:
                  responses:
                    '200':
                      description: OK
                  requestBody:
                    content:
                      application/xml:
                        schema:
                          ${'$'}ref: '#/components/schemas/product'
            components:
              schemas:
                product:
                  type: array
                  items:
                    type: number
                    xml:
                      name: products
                  xml:
                    wrapped: true
                    name: products
        """.trimIndent()

            val xmlFeature = OpenApiSpecification.fromYAML(xmlContract, "").toFeature()

            val xmlSnippet = """<products><products>10</products><products>10</products></products>"""

            assertMatchesSnippet("/cart", xmlSnippet, xmlFeature)
        }

        @Test
        fun `xml contract with wrapped xml node array that sets the array name without setting wrapper to true`() {
            val xmlContract = """
            openapi: 3.0.3
            info:
              title: test-xml
              version: '1.0'
            paths:
              '/cart':
                post:
                  responses:
                    '200':
                      description: OK
                  requestBody:
                    content:
                      application/xml:
                        schema:
                          ${'$'}ref: '#/components/schemas/product'
            components:
              schemas:
                product:
                  type: object
                  properties:
                    productdata:
                      type: array
                      items:
                        type: number
                      xml:
                        name: products
        """.trimIndent()

            val xmlFeature = OpenApiSpecification.fromYAML(xmlContract, "").toFeature()

            val xmlSnippet = """<product><productdata>10</productdata><productdata>10</productdata></product>"""

            assertMatchesSnippet("/cart", xmlSnippet, xmlFeature)
        }

        @Test
        fun `xml contract with wrapped xml node array defined in an object that sets the array name and sets wrapper to true`() {
            val xmlContract = """
            openapi: 3.0.3
            info:
              title: test-xml
              version: '1.0'
            paths:
              '/cart':
                post:
                  responses:
                    '200':
                      description: OK
                  requestBody:
                    content:
                      application/xml:
                        schema:
                          ${'$'}ref: '#/components/schemas/productdata'
            components:
              schemas:
                productdata:
                  type: object
                  properties:
                    productinner:
                      type: array
                      items:
                        type: number
                        xml:
                          name: products
                      xml:
                        name: products
                        wrapped: true
        """.trimIndent()

            val xmlFeature = OpenApiSpecification.fromYAML(xmlContract, "").toFeature()

            val xmlSnippet =
                """<productdata><products><products>10</products><products>10</products></products></productdata>"""

            assertMatchesSnippet("/cart", xmlSnippet, xmlFeature)
        }

        @Test
        fun `xml contract with body defined by ref having xml name`() {
            val xmlContract = """
            openapi: 3.0.3
            info:
              title: test-xml
              version: '1.0'
            paths:
              '/cart':
                post:
                  responses:
                    '200':
                      description: OK
                  requestBody:
                    content:
                      application/xml:
                        schema:
                          ${'$'}ref: '#/components/schemas/RequestBody'
            components:
              schemas:
                RequestBody:
                  type: object
                  xml:
                    name: products
                  properties:
                    id:
                      type: number
        """.trimIndent()

            val xmlFeature = OpenApiSpecification.fromYAML(xmlContract, "").toFeature()

            val xmlSnippet = """<products><id>10</id></products>"""

            assertMatchesSnippet("/cart", xmlSnippet, xmlFeature)
        }

        @Test
        fun `xml contract with body defined by ref having no xml name`() {
            val xmlContract = """
            openapi: 3.0.3
            info:
              title: test-xml
              version: '1.0'
            paths:
              '/cart':
                post:
                  responses:
                    '200':
                      description: OK
                  requestBody:
                    content:
                      application/xml:
                        schema:
                          ${'$'}ref: '#/components/schemas/products'
            components:
              schemas:
                products:
                  type: object
                  properties:
                    id:
                      type: number
        """.trimIndent()

            val xmlFeature = OpenApiSpecification.fromYAML(xmlContract, "").toFeature()

            val xmlSnippet = """<products><id>10</id></products>"""

            assertMatchesSnippet("/cart", xmlSnippet, xmlFeature)
        }

        @Test
        fun `xml contract with xml response body`() {
            val xmlContract = """
            openapi: 3.0.3
            info:
              title: test-xml
              version: '1.0'
            paths:
              '/cart':
                get:
                  responses:
                    '200':
                      description: OK
                      content:
                        application/xml:
                          schema:
                            ${'$'}ref: '#/components/schemas/products'
            components:
                  schemas:
                    products:
                      type: object
                      properties:
                        id:
                          type: number
        """.trimIndent()

            val xmlFeature = OpenApiSpecification.fromYAML(xmlContract, "").toFeature()

            val xmlSnippet = """<products><id>10</id></products>"""

            assertMatchesResponseSnippet("/cart", xmlSnippet, xmlFeature)
        }

        @Test
        fun `xml contract with xml ref within an xml payload`() {
            val xmlContract = """
            openapi: 3.0.3
            info:
              title: test-xml
              version: '1.0'
            paths:
              '/user':
                get:
                  responses:
                    '200':
                      description: OK
                      content:
                        application/xml:
                          schema:
                            type: object
                            xml:
                              name: user
                            properties:
                              id:
                                type: number
                              company:
                                type: object
                                properties:
                                  id:
                                    type: number
                                  address:
                                    ${"$"}ref: '#/components/schemas/AddressData' 
            components:
                  schemas:
                    AddressData:
                      type: object
                      properties:
                        flat:
                          type: string
                        street:
                          type: string
        """.trimIndent()

            val xmlFeature = OpenApiSpecification.fromYAML(xmlContract, "").toFeature()

            val xmlSnippet =
                """<user><id>10</id><company><id>100</id><address><flat>221B</flat><street>Baker Street</street></address></company></user>"""

            assertMatchesResponseSnippet("/user", xmlSnippet, xmlFeature)
        }

        @Test
        fun `xml contract with xml ref within an xml payload nested at the second level`() {
            val xmlContract = """
            openapi: 3.0.3
            info:
              title: test-xml
              version: '1.0'
            paths:
              '/user':
                get:
                  responses:
                    '200':
                      description: OK
                      content:
                        application/xml:
                          schema:
                            type: object
                            xml:
                              name: user
                            properties:
                              id:
                                type: number
                              address:
                                ${"$"}ref: '#/components/schemas/AddressData' 
            components:
                  schemas:
                    AddressData:
                      type: object
                      properties:
                        flat:
                          type: string
                        street:
                          type: string
        """.trimIndent()

            val xmlFeature = OpenApiSpecification.fromYAML(xmlContract, "").toFeature()

            val xmlSnippet =
                """<user><id>10</id><address><flat>221B</flat><street>Baker Street</street></address></user>"""

            assertMatchesResponseSnippet("/user", xmlSnippet, xmlFeature)
        }

        @Test
        fun `xml contract with array items specified as ref`() {
            val xmlContract = """
            openapi: 3.0.3
            info:
              title: test-xml
              version: '1.0'
            paths:
              '/user':
                post:
                  responses:
                    '200':
                      description: OK
                  requestBody:
                    content:
                      application/xml:
                        schema:
                          type: object
                          xml:
                            name: users
                          properties:
                            productid:
                              type: array
                              items:
                                ${"$"}ref: '#/components/schemas/UserData'
            components:
              schemas:
                UserData:
                  type: object
                  xml:
                    name: user
                  properties:
                    id:
                      type: number
                    name:
                      type: string
        """.trimIndent()

            val xmlFeature = OpenApiSpecification.fromYAML(xmlContract, "").toFeature()

            val xmlSnippet =
                """<users><user><id>10</id><name>John Doe</name></user><user><id>20</id><name>Jane Doe</name></user></users>"""

            assertMatchesSnippet("/user", xmlSnippet, xmlFeature)
        }

        @Disabled // TODO: Fix the recursive handling of deferred pattern in XMLPattern.matches
        fun `xml contract with value specified as ref pointing to an array type`() {
            val xmlContract1 = """
            openapi: 3.0.3
            info:
              title: test-xml
              version: '1.0'
            paths:
              '/user':
                post:
                  responses:
                    '200':
                      description: OK
                  requestBody:
                    content:
                      application/xml:
                        schema:
                          type: object
                          xml:
                            name: users
                          properties:
                            user:
                              ${'$'}ref: '#/components/schemas/UserArray'
            components:
              schemas:
                UserData:
                  type: object
                  properties:
                    id:
                      type: number
                    name:
                      type: string
                UserArray:
                  type: array
                  items:
                    ${"$"}ref: '#/components/schemas/UserData'
                  xml:
                    name: user
        """.trimIndent()

            val xmlContract2 = """
            openapi: 3.0.3
            info:
              title: test-xml
              version: '1.0'
            paths:
              '/user':
                post:
                  responses:
                    '200':
                      description: OK
                  requestBody:
                    content:
                      application/xml:
                        schema:
                          type: object
                          xml:
                            name: users
                          properties:
                            user:
                              type: array
                              xml:
                                name: user
                              items:
                                ${"$"}ref: '#/components/schemas/UserData'
            components:
              schemas:
                UserData:
                  type: object
                  properties:
                    id:
                      type: number
                    name:
                      type: string
        """.trimIndent()

            for (xmlContract in listOf(xmlContract1, xmlContract2)) {
                val xmlFeature = OpenApiSpecification.fromYAML(xmlContract, "").toFeature()

                val xmlSnippet =
                    """<users><user><id>10</id><name>John Doe</name></user><user><id>20</id><name>Jane Doe</name></user></users>"""

                assertMatchesSnippet("/user", xmlSnippet, xmlFeature)
            }
        }

        @Test
        fun `xml contract with recursive type definition`() {
            val xmlContract = """
            openapi: 3.0.3
            info:
              title: test-xml
              version: '1.0'
            paths:
              '/user':
                post:
                  responses:
                    '200':
                      description: OK
                  requestBody:
                    content:
                      application/xml:
                        schema:
                          ${'$'}ref: '#/components/schemas/user'
            components:
              schemas:
                user:
                  type: object
                  properties:
                    id:
                      type: number
                    name:
                      type: string
                    next:
                      ${'$'}ref: '#/components/schemas/user'
        """.trimIndent()

            val xmlFeature = OpenApiSpecification.fromYAML(xmlContract, "").toFeature()

            val xmlSnippet =
                """<user><id>10</id><name>John Doe</name><next><id>20</id><name>Jane Doe</name></next></user>"""

            assertMatchesSnippet("/user", xmlSnippet, xmlFeature)
        }

        @Test
        fun `xml contract with prefix`() {
            val xmlContract = """
            openapi: 3.0.3
            info:
              title: test-xml
              version: '1.0'
            paths:
              '/user':
                post:
                  responses:
                    '200':
                      description: OK
                  requestBody:
                    content:
                      application/xml:
                        schema:
                          type: object
                          xml:
                            name: user
                            prefix: test
                          properties:
                            id:
                              type: number
                            name:
                              type: string
        """.trimIndent()

            val xmlFeature = OpenApiSpecification.fromYAML(xmlContract, "").toFeature()

            val xmlSnippet = """<test:user><id>10</id><name>John Doe</name></test:user>"""

            assertMatchesSnippet("/user", xmlSnippet, xmlFeature)

            val body = xmlFeature.scenarios.first().httpRequestPattern.body as XMLPattern
            assertThat(body.pattern.realName).isEqualTo("test:user")
        }

        @Test
        fun `xml contract with prefix and namespace`() {
            val xmlContract = """
            openapi: 3.0.3
            info:
              title: test-xml
              version: '1.0'
            paths:
              '/user':
                post:
                  responses:
                    '200':
                      description: OK
                  requestBody:
                    content:
                      application/xml:
                        schema:
                          type: object
                          xml:
                            name: user
                            prefix: test
                            namespace: 'http://helloworld.com'
                          properties:
                            id:
                              type: number
                            name:
                              type: string
        """.trimIndent()

            val xmlFeature = OpenApiSpecification.fromYAML(xmlContract, "").toFeature()

            val xmlSnippet =
                """<test:user xmlns:test="http://helloworld.com"><id>10</id><name>John Doe</name></test:user>"""

            assertMatchesSnippet("/user", xmlSnippet, xmlFeature)

            val body = xmlFeature.scenarios.first().httpRequestPattern.body as XMLPattern
            assertThat(body.pattern.realName).isEqualTo("test:user")
            val testNamespaceAttribute = body.pattern.attributes.getValue("xmlns:test") as ExactValuePattern
            assertThat(testNamespaceAttribute.pattern.toStringLiteral()).isEqualTo("http://helloworld.com")
        }

        private fun assertMatchesSnippet(xmlSnippet: String, xmlFeature: Feature) {
            assertMatchesSnippet("/users", xmlSnippet, xmlFeature)
        }

        private fun assertMatchesSnippet(path: String, xmlSnippet: String, xmlFeature: Feature) {
            val request = HttpRequest("POST", path, body = parsedValue(xmlSnippet))
            val stubData = xmlFeature.matchingStub(request, HttpResponse.OK)

            val stubMatchResult =
                stubData.requestType.body.matches(parsedValue(xmlSnippet), xmlFeature.scenarios.first().resolver)

            assertThat(stubMatchResult).isInstanceOf(Result.Success::class.java)
        }

        private fun assertMatchesResponseSnippet(path: String, xmlSnippet: String, xmlFeature: Feature) {
            val request = HttpRequest("GET", path)
            val stubData = xmlFeature.matchingStub(
                request,
                HttpResponse(200, headers = mapOf(CONTENT_TYPE to "application/xml"), body = parsedValue(xmlSnippet))
            )

            val stubMatchResult =
                stubData.responsePattern.body.matches(parsedValue(xmlSnippet), xmlFeature.scenarios.first().resolver)

            assertThat(stubMatchResult).isInstanceOf(Result.Success::class.java)
        }

    }

    @Test
    fun `support for multipart form data tests`(@TempDir(cleanup = CleanupMode.ALWAYS) tempDir: File) {
        val openAPI = """
            ---
            openapi: "3.0.1"
            info:
              title: "Data API"
              version: "1"
            paths:
              /data_csv:
                post:
                  summary: "Save data"
                  parameters: []
                  requestBody:
                    ${'$'}ref: '#/components/requestBodies/SaveData'
                  responses:
                    200:
                      description: "Get product by id"
                      content:
                        text/plain:
                          schema:
                            type: "string"
            components:
              requestBodies:
                SaveData:
                  content:
                      multipart/form-data:
                        encoding:
                          csv:
                            contentType: text/csv
                        schema:
                          ${'$'}ref: '#/components/schemas/CsvContent'
              schemas:
                CsvContent:
                  type: object
                  required:
                    - "csv"
                  properties:
                    csv:
                      type: "string"
            """.trimIndent()

        val openAPIFile = tempDir.resolve("data.yaml")
        openAPIFile.writeText(openAPI)

        val csvFile = tempDir.resolve("data.csv")
        val csvFileContent = "1,2,3"
        csvFile.writeText(csvFileContent)

        val spec = """
            Feature: Data API
            
              Background:
                Given openapi data.yaml
                
              Scenario Outline: Save data
                When POST /data_csv
                Then status 200
                
                Examples:
                | csv         |
                | (@${csvFile.canonicalPath}) |
        """.trimIndent()

        val specFile = tempDir.resolve("data.spec")
        specFile.writeText(spec)

        val feature = parseContractFileToFeature(specFile)

        val testScenario = feature.generateContractTestScenarios().toList().map { it.second.value }.single()

        val requestPattern = testScenario.httpRequestPattern
        assertThat(requestPattern.multiPartFormDataPattern.single().name).isEqualTo("csv")
        assertThat(requestPattern.multiPartFormDataPattern.single().contentType).isEqualTo("text/csv")

        val generatedValue: MultiPartContentValue =
            requestPattern.multiPartFormDataPattern.single().generate(Resolver()) as MultiPartContentValue
        assertThat(generatedValue.content.toStringLiteral()).isEqualTo(csvFileContent)
    }

    @Nested
    @DisabledOnOs(OS.WINDOWS)
    inner class MultiPartRequestBody {
        private val openAPI = """
            ---
            openapi: "3.0.1"
            info:
              title: "Data API"
              version: "1"
            paths:
              /data_csv:
                post:
                  summary: "Save data"
                  parameters: []
                  requestBody:
                    content:
                      multipart/form-data:
                        encoding:
                          csv:
                            contentType: text/csv
                        schema:
                          required:
                          -  csv
                          properties:
                            csv:
                              type: "string"
                  responses:
                    200:
                      description: "Get product by id"
                      content:
                        text/plain:
                          schema:
                            type: "string"
            """.trimIndent()

        @Test
        fun `multipart schema creates content patterns without filename expectations and uses OpenAPI content type defaults`() {
            val openAPIWithStringAndBinaryParts = """
                openapi: 3.0.1
                info:
                  title: Multipart API
                  version: "1"
                paths:
                  /data:
                    post:
                      requestBody:
                        required: true
                        content:
                          multipart/form-data:
                            schema:
                              type: object
                              required: [description, document]
                              properties:
                                description:
                                  type: string
                                document:
                                  type: string
                                  format: binary
                      responses:
                        "200":
                          description: OK
            """.trimIndent()

            val patterns = OpenApiSpecification.fromYAML(openAPIWithStringAndBinaryParts, "")
                .toFeature()
                .scenarios
                .single()
                .httpRequestPattern
                .multiPartFormDataPattern
                .associateBy { it.name }

            assertThat(patterns.getValue("description").contentType).isEqualTo("text/plain")
            assertThat(patterns.getValue("document").contentType).isEqualTo("application/octet-stream")
            assertThat(patterns.values).allMatch { it.filename == FilenamePattern.Ignore }
            assertThat(patterns.values.map { it.generate(Resolver()).filename }).containsOnlyNulls()
        }

        @Test
        fun `should make multipart type optional or non-optional as per the schema`() {
            val openAPINonOptional = """
            ---
            openapi: "3.0.1"
            info:
              title: "Data API"
              version: "1"
            paths:
              /data_csv:
                post:
                  summary: "Save data"
                  parameters: []
                  requestBody:
                    content:
                      multipart/form-data:
                        encoding:
                          csv:
                            contentType: text/csv
                        schema:
                          required:
                          -  csv
                          properties:
                            csv:
                              type: "string"
                  responses:
                    200:
                      description: "Get product by id"
                      content:
                        text/plain:
                          schema:
                            type: "string"
            """.trimIndent()

            OpenApiSpecification.fromYAML(openAPINonOptional, "").toFeature().let {
                assertThat(it.scenarios.single().httpRequestPattern.multiPartFormDataPattern.single().name).doesNotEndWith(
                    "?"
                )
            }

            val openAPIOptional = """
            ---
            openapi: "3.0.1"
            info:
              title: "Data API"
              version: "1"
            paths:
              /data_csv:
                post:
                  summary: "Save data"
                  parameters: []
                  requestBody:
                    content:
                      multipart/form-data:
                        encoding:
                          csv:
                            contentType: text/csv
                        schema:
                          properties:
                            csv:
                              type: "string"
                  responses:
                    200:
                      description: "Get product by id"
                      content:
                        text/plain:
                          schema:
                            type: "string"
            """.trimIndent()

            OpenApiSpecification.fromYAML(openAPIOptional, "").toFeature().let {
                assertThat(it.scenarios.single().httpRequestPattern.multiPartFormDataPattern.single().name).endsWith("?")
            }
        }

        @Test
        fun `support for multipart form data file stub`(@TempDir(cleanup = CleanupMode.ALWAYS) tempDir: File) {
            val openAPIFile = tempDir.resolve("data.yaml")
            openAPIFile.writeText(openAPI)

            val csvFile = tempDir.resolve("data.csv")
            val csvFileContent = "1,2,3"
            csvFile.writeText(csvFileContent)

            val stubContent = """
            {
              "http-request": {
                "method": "POST",
                "path": "/data_csv",
                "multipart-formdata": [{
                  "name": "csv",
                  "filename": "@${csvFile.canonicalPath}",
                  "contentType": "text/csv"
                }]
              },
              "http-response": {
                "status": 200,
                "body": "success"
              }
            }
        """.trimIndent()

            val stubDir = tempDir.resolve("data_examples")
            stubDir.mkdirs()
            val stubFile = stubDir.resolve("stub.json")
            stubFile.writeText(stubContent)

            var testStatus: String

            createStubFromContracts(listOf(openAPIFile.canonicalPath), "localhost", testPort(), timeoutMillis = 0).use {
                testStatus = "test ran"

                val request = HttpRequest(
                    method = "POST",
                    path = "/data_csv",
                    multiPartFormData = listOf(
                        MultiPartFileValue("csv", csvFile.canonicalPath, "text/csv")
                    )
                )

                val response = it.client.execute(request)

                assertThat(response.status).isEqualTo(200)
                assertThat(response.body.toStringLiteral()).isEqualTo("success")
            }

            assertThat(testStatus).isEqualTo("test ran")
        }

        @Test
        fun `support for multipart form data file stub and validate content`(@TempDir(cleanup = CleanupMode.ALWAYS) tempDir: File) {
            val openAPIFile = tempDir.resolve("data.yaml")
            openAPIFile.writeText(openAPI)

            val csvFile = tempDir.resolve("data.csv")
            val csvFileContent = "1,2,3"
            csvFile.writeText(csvFileContent)

            val stubContent = """
            {
              "http-request": {
                "method": "POST",
                "path": "/data_csv",
                "multipart-formdata": [
                  {
                    "name": "csv",
                    "content": "1,2,3",
                    "contentType": "text/csv"
                  }
                ]
              },
              "http-response": {
                "status": 200,
                "body": "success"
              }
            }
        """.trimIndent()

            val stubDir = tempDir.resolve("data_examples")
            stubDir.mkdirs()
            val stubFile = stubDir.resolve("stub.json")
            stubFile.writeText(stubContent)

            var testStatus: String

            createStubFromContracts(listOf(openAPIFile.canonicalPath), "localhost", testPort(), timeoutMillis = 0).use {
                testStatus = "test ran"

                val request = HttpRequest(
                    method = "POST",
                    path = "/data_csv",
                    multiPartFormData = listOf(
                        MultiPartFileValue("csv", csvFile.canonicalPath, "text/csv")
                    )
                )

                val response = it.client.execute(request)

                assertThat(response.status).isEqualTo(200)
                println(response.body.toStringLiteral())
            }

            assertThat(testStatus).isEqualTo("test ran")
        }

        @Test
        fun `support for multipart form data non-file stub and validate content`(@TempDir(cleanup = CleanupMode.ALWAYS) tempDir: File) {
            val openAPIFile = tempDir.resolve("data.yaml")
            openAPIFile.writeText(openAPI)

            val csvFile = tempDir.resolve("data.csv")
            val csvFileContent = "1,2,3"
            csvFile.writeText(csvFileContent)

            val stubContent = """
            {
              "http-request": {
                "method": "POST",
                "path": "/data_csv",
                "multipart-formdata": [
                  {
                    "name": "csv",
                    "content": "1,2,3",
                    "contentType": "text/csv"
                  }
                ]
              },
              "http-response": {
                "status": 200,
                "body": "success"
              }
            }
        """.trimIndent()

            val stubDir = tempDir.resolve("data_examples")
            stubDir.mkdirs()
            val stubFile = stubDir.resolve("stub.json")
            stubFile.writeText(stubContent)

            var testStatus: String

            createStubFromContracts(listOf(openAPIFile.canonicalPath), "localhost", testPort(), timeoutMillis = 0).use {
                testStatus = "test ran"

                val request = HttpRequest(
                    method = "POST",
                    path = "/data_csv",
                    multiPartFormData = listOf(
                        MultiPartContentValue("csv", StringValue("1,2,3"), specifiedContentType = "text/csv")
                    )
                )

                val response = it.client.execute(request)

                assertThat(response.status).isEqualTo(200)
                println(response.body.toStringLiteral())
            }

            assertThat(testStatus).isEqualTo("test ran")
        }
    }

    @Test
    fun `recognizes null value`() {
        val contractString = """
                openapi: 3.0.3
                info:
                  title: test
                  version: '1.0'
                paths:
                  '/users':
                    post:
                      responses:
                        '200':
                          description: OK
                      requestBody:
                        content:
                          application/json:
                            schema:
                              ${'$'}ref: '#/components/schemas/user'
                components:
                  schemas:
                    user:
                      type: object
                      properties:
                        id:
                          nullable: true
                      required:
                        - id
            """.trimIndent()

        val contract: Feature = OpenApiSpecification.fromYAML(contractString, "").toFeature()

        val scenario = contract.scenarios.single()
        val resolver = scenario.resolver

        val requestPattern = scenario.httpRequestPattern

        val matchingRequest = HttpRequest("POST", "/users", body = parsedJSON("""{"id": null}"""))
        assertThat(requestPattern.matches(matchingRequest, resolver)).isInstanceOf(Result.Success::class.java)

        val nonMatchingRequest = HttpRequest("POST", "/users", body = parsedJSON("""{"id": 10}"""))
        assertThat(requestPattern.matches(nonMatchingRequest, resolver)).isInstanceOf(Result.Failure::class.java)
    }

    @Test
    fun `should generate tests for inline payload definitions with examples`() {
        val contractString = """
                openapi: 3.0.3
                info:
                  title: test
                  version: '1.0'
                paths:
                  '/users':
                    post:
                      responses:
                        '200':
                          description: OK
                          content:
                            text/plain:
                              schema:
                                type: string
                              examples:
                                200_OK:
                                  value:
                      requestBody:
                        content:
                          application/json:
                            examples:
                              200_OK:
                                value:
                                    id: abc123
                            schema:
                              type: object
                              properties:
                                id:
                                  type: string
                              required:
                                - id
            """.trimIndent()

        val feature = OpenApiSpecification.fromYAML(contractString, "").toFeature()

        val results: List<Result> =
            feature.generateContractTests().toList().map {
                it.runTest(object : TestExecutor {
                    override fun execute(request: HttpRequest): HttpResponse {
                        assertThat(request.body).isInstanceOf(JSONObjectValue::class.java)

                        val body = request.body as JSONObjectValue
                        assertThat(body.jsonObject).hasSize(1)
                        assertThat(body.jsonObject).containsEntry("id", StringValue("abc123"))
                        return HttpResponse.OK
                    }
                }).result
            }

        assertThat(results).hasSize(1)

        assertThat(results[0]).isInstanceOf(Result.Success::class.java)
    }

    @Test
    fun `should generate tests for form fields with examples`() {
        val contractString = """
                openapi: 3.0.3
                info:
                  title: test
                  version: '1.0'
                paths:
                  '/users':
                    post:
                      responses:
                        '200':
                          description: OK
                          content:
                            text/plain:
                              schema:
                                type: string
                              examples:
                                200_OK:
                                  value:
                      requestBody:
                        content:
                          application/x-www-form-urlencoded:
                             examples:
                               200_OK:
                                 value:
                                     Data:
                                       id: abc123
                             encoding:
                               Data:
                                 contentType: application/json
                             schema:
                               type: object
                               properties:
                                 Data:
                                   type: object
                                   properties:
                                     id:
                                       type: string
                                   required:
                                     - id
            """.trimIndent()

        val feature = OpenApiSpecification.fromYAML(contractString, "").toFeature()

        val results: List<Result> =
            feature.generateContractTests().toList().map {
                it.runTest(object : TestExecutor {
                    override fun execute(request: HttpRequest): HttpResponse {
                        assertThat(request.formFields).containsKey("Data")

                        var parsedValue: Value = JSONObjectValue()
                        assertThatCode {
                            parsedValue = parsedJSON(request.formFields["Data"]!!)
                        }.doesNotThrowAnyException()

                        assertThat((parsedValue as JSONObjectValue).jsonObject).containsEntry(
                            "id",
                            StringValue("abc123")
                        )
                        assertThat(request.formFields).hasSize(1)
                        return HttpResponse.OK
                    }
                }).result
            }

        assertThat(results).hasSize(1)
        println(results.single().reportString())

        assertThat(results.single()).isInstanceOf(Result.Success::class.java)
    }

    @Test
    fun `should generate tests for form fields with examples when the fields are in a ref`() {
        val contractString = """
                openapi: 3.0.3
                info:
                  title: test
                  version: '1.0'
                paths:
                  '/users':
                    post:
                      responses:
                        '200':
                          description: OK
                          content:
                            text/plain:
                              schema:
                                type: string
                              examples:
                                200_OK:
                                  value:
                      requestBody:
                        content:
                          application/x-www-form-urlencoded:
                             examples:
                               200_OK:
                                 value:
                                     Data: abc123
                             schema:
                               ${"$"}ref: '#/components/schemas/Data'
                components:
                  schemas:
                    Data:
                      type: object
                      properties:
                        Data:
                          type: string
            """.trimIndent()

        val feature = OpenApiSpecification.fromYAML(contractString, "").toFeature()

        val results: List<Result> =
            feature.generateContractTests().toList().map {
                it.runTest(object : TestExecutor {
                    override fun execute(request: HttpRequest): HttpResponse {
                        assertThat(request.formFields).containsKey("Data")
                        assertThat(request.formFields["Data"]).isEqualTo("abc123")
                        assertThat(request.formFields).hasSize(1)

                        return HttpResponse.OK
                    }
                }).result
            }

        assertThat(results).hasSize(1)
        println(results.single().reportString())

        assertThat(results.single()).isInstanceOf(Result.Success::class.java)
    }

    @Test
    fun `generated form tests include all and required only fields without examples`() {
        val feature = formFieldsGenerationFeature()
        val requests = mutableListOf<Map<String, String>>()

        val results = feature.generateContractTests().toList().map { test ->
            test.runTest(object : TestExecutor {
                override fun execute(request: HttpRequest): HttpResponse {
                    requests.add(request.formFields)
                    return HttpResponse(200, "ok", mapOf(CONTENT_TYPE to "text/plain"))
                }
            }).result
        }

        assertThat(results).hasSize(2).allSatisfy { assertThat(it).isInstanceOf(Result.Success::class.java) }
        assertThat(requests.map { it.keys }).containsExactlyInAnyOrder(
            setOf("cmd", "optA", "optB"),
            setOf("cmd")
        )
    }

    @Test
    fun `generated form tests retain example values in all and minimal field sets`() {
        val feature = formFieldsGenerationFeature(mapOf("cmd" to "run", "optA" to "example-a"))
        val requests = mutableListOf<Map<String, String>>()

        val results = feature.generateContractTests().toList().map { test ->
            test.runTest(object : TestExecutor {
                override fun execute(request: HttpRequest): HttpResponse {
                    requests.add(request.formFields)
                    return HttpResponse(200, "ok", mapOf(CONTENT_TYPE to "text/plain"))
                }
            }).result
        }

        assertThat(results).hasSize(2).allSatisfy { assertThat(it).isInstanceOf(Result.Success::class.java) }
        assertThat(requests.map { it.keys }).containsExactlyInAnyOrder(
            setOf("cmd", "optA", "optB"),
            setOf("cmd", "optA")
        )
        assertThat(requests).allSatisfy { request ->
            assertThat(request).containsEntry("cmd", "run").containsEntry("optA", "example-a")
        }
        assertThat(requests.single { "optB" in it }).containsKey("optB")
    }

    @Test
    fun `generated form test with all example fields has no duplicate`() {
        val exampleFields = mapOf("cmd" to "run", "optA" to "example-a", "optB" to "example-b")
        val feature = formFieldsGenerationFeature(exampleFields)
        val requests = mutableListOf<Map<String, String>>()

        val results = feature.generateContractTests().toList().map { test ->
            test.runTest(object : TestExecutor {
                override fun execute(request: HttpRequest): HttpResponse {
                    requests.add(request.formFields)
                    return HttpResponse(200, "ok", mapOf(CONTENT_TYPE to "text/plain"))
                }
            }).result
        }

        assertThat(results).hasSize(1).allSatisfy { assertThat(it).isInstanceOf(Result.Success::class.java) }
        assertThat(requests).containsExactly(exampleFields)
    }

    private fun formFieldsGenerationFeature(exampleFields: Map<String, String>? = null): Feature {
        val requestExamples = exampleFields?.entries?.joinToString(", ") { (name, value) -> "$name: '$value'" }
            ?.let { "examples: {sample: {value: {$it}}}" }.orEmpty()
        val responseExamples = if (exampleFields == null) "" else "examples: {sample: {value: ok}}"
        val contract = """
            openapi: 3.0.3
            info: {title: Optional form fields, version: '1'}
            paths:
              /form:
                post:
                  requestBody:
                    required: true
                    content:
                      application/x-www-form-urlencoded:
                        schema:
                          type: object
                          required: [cmd]
                          properties:
                            cmd: {type: string}
                            optA: {type: string}
                            optB: {type: string}
                        $requestExamples
                  responses:
                    '200':
                      description: OK
                      content:
                        text/plain:
                          schema: {type: string}
                          $responseExamples
        """.trimIndent()

        return OpenApiSpecification.fromYAML(contract, "").toFeature()
    }

    @Test
    fun `should generate tests for multipart fields with examples`() {
        val contractString = """
                openapi: 3.0.3
                info:
                  title: test
                  version: '1.0'
                paths:
                  '/users':
                    post:
                      responses:
                        '200':
                          description: OK
                          content:
                            text/plain:
                              schema:
                                type: string
                              examples:
                                200_OK:
                                  value:
                      requestBody:
                        content:
                          multipart/form-data:
                             examples:
                               200_OK:
                                 value:
                                   Data: abc123
                             schema:
                               type: object
                               properties:
                                 Data:
                                   type: string
                               required:
                                 - Data
            """.trimIndent()

        val feature = OpenApiSpecification.fromYAML(contractString, "").toFeature()

        val inlineStub = feature.inlineNamedStubs.single { it.name == "200_OK" }
        assertThat(inlineStub.stub.request.multiPartFormData).hasSize(1)
        assertThat(inlineStub.stub.request.multiPartFormData.single().name).isEqualTo("Data")
        assertThat(inlineStub.source?.requestVariantPointer)
            .isEqualTo("/paths/~1users/post/requestBody/content/multipart~1form-data")

        val results: List<Result> =
            feature.generateContractTests().toList().map {
                it.runTest(object : TestExecutor {
                    override fun execute(request: HttpRequest): HttpResponse {
                        assertThat(request.multiPartFormData.first().name).isEqualTo("Data")

                        val content = request.multiPartFormData.first() as MultiPartContentValue
                        assertThat(content.content.toStringLiteral()).isEqualTo("abc123")

                        assertThat(request.multiPartFormData).hasSize(1)
                        return HttpResponse.OK
                    }
                }).result
            }

        assertThat(results).hasSize(1)
        println(results.single().reportString())

        assertThat(results.single()).isInstanceOf(Result.Success::class.java)
    }

    @Test
    fun `should test and mock each multipart inline example`() {
        val contractString = """
        openapi: 3.0.3
        info:
          title: test
          version: '1.0'
        paths:
          /users:
            post:
              requestBody:
                content:
                  multipart/form-data:
                    schema:
                      type: object
                      required: [Data]
                      properties:
                        Data:
                          type: string
                    examples:
                      first:
                        value:
                          Data: abc123
                      second:
                        value:
                          Data: xyz789
              responses:
                '200':
                  description: OK
                  content:
                    text/plain:
                      schema:
                        type: string
                      examples:
                        first:
                          value:
                        second:
                          value:
        """.trimIndent()

        val feature = OpenApiSpecification.fromYAML(contractString, "").toFeature()
        val requests = feature.inlineNamedStubs.associate { it.name to it.stub.request }

        val testedRequests = mutableListOf<HttpRequest>()
        val testResults = feature.executeTests(object : TestExecutor {
            override fun execute(request: HttpRequest): HttpResponse {
                testedRequests += request
                return HttpResponse.OK
            }
        })

        assertThat(testResults.success()).withFailMessage(testResults.report()).isTrue()
        assertThat(testedRequests.map { it.multiPartFormData.single().content.toStringLiteral() })
            .containsExactlyInAnyOrder("abc123", "xyz789")

        HttpStub(feature, port = testPort()).use { stub ->
            requests.forEach { (exampleName, request) ->
                val response = stub.client.execute(request)
                assertThat(response.status)
                    .withFailMessage("Mock did not match inline example $exampleName")
                    .isEqualTo(200)
            }
        }
    }

    @Test
    fun `should preserve filename in multipart inline example`() {
        val contractString = """
        openapi: 3.0.3
        info:
          title: test
          version: '1.0'
        paths:
          /documents:
            post:
              requestBody:
                content:
                  multipart/form-data:
                    schema:
                      type: object
                      required: [document]
                      properties:
                        document:
                          type: string
                          format: binary
                    examples:
                      upload:
                        value:
                          document:
                            externalValue: document.bin
              responses:
                '200':
                  description: OK
                  content:
                    text/plain:
                      schema:
                        type: string
                      examples:
                        upload:
                          value: uploaded
        """.trimIndent()

        val feature = OpenApiSpecification.fromYAML(contractString, "").toFeature()
        val inlineStub = feature.inlineNamedStubs.single { it.name == "upload" }
        val part = inlineStub.stub.request.multiPartFormData.single()

        assertThat(part.filename).isEqualTo("document.bin")
        assertThat(inlineStub.source?.requestVariantPointer)
            .isEqualTo("/paths/~1documents/post/requestBody/content/multipart~1form-data")

        val result = feature.generateContractTests().single().runTest(object : TestExecutor {
            override fun execute(request: HttpRequest): HttpResponse {
                assertThat(request.multiPartFormData.single().filename).isEqualTo("document.bin")
                return HttpResponse.ok("uploaded")
            }
        }).result

        assertThat(result).isInstanceOf(Result.Success::class.java)
    }

    @Test
    fun `nullable oneOf ref in yaml`() {
        val openAPIText = """
            ---
            openapi: "3.0.1"
            info:
              title: "Test"
              version: "1"
            paths:
              /user:
                post:
                  summary: "Test"
                  parameters: []
                  requestBody:
                    content:
                      application/json:
                        schema:
                          required:
                          - "location"
                          properties:
                            location:
                              oneOf:
                              - nullable: true
                              - ${'$'}ref: '#/components/schemas/Address'
                              - ${'$'}ref: '#/components/schemas/LatLong'
                  responses:
                    "200":
                      description: "Test"
                      content:
                        text/plain:
                          schema:
                            type: "string"
            components:
              schemas:
                Address:
                  required:
                  - "street"
                  properties:
                    street:
                      type: "string"
                LatLong:
                  required:
                  - "latitude"
                  - "longitude"
                  properties:
                    latitude:
                      type: "number"
                    longitude:
                      type: "number"
        """.trimIndent()

        val feature = OpenApiSpecification.fromYAML(openAPIText, "").toFeature()

        assertThat(
            feature.matchingStub(
                HttpRequest(
                    "POST",
                    "/user",
                    body = parsedJSON("""{"location": {"street": "Baker Street"}}""")
                ), HttpResponse.ok("success")
            ).response.headers["X-Specmatic-Result"]
        ).isEqualTo("success")

        assertThat(
            feature.matchingStub(
                HttpRequest(
                    "POST",
                    "/user",
                    body = parsedJSON("""{"location": {"latitude": 51.523160, "longitude": -0.158070}}""")
                ), HttpResponse.ok("success")
            ).response.headers["X-Specmatic-Result"]
        ).isEqualTo("success")

        assertThat(
            feature.matchingStub(
                HttpRequest(
                    "POST",
                    "/user",
                    body = parsedJSON("""{"location": null}""")
                ), HttpResponse.ok("success")
            ).response.headers["X-Specmatic-Result"]
        ).isEqualTo("success")
    }

    @Test
    fun `non-nullable oneOf ref in yaml`() {
        val openAPIText = """
            ---
            openapi: "3.0.1"
            info:
              title: "Test"
              version: "1"
            paths:
              /user:
                post:
                  summary: "Test"
                  parameters: []
                  requestBody:
                    content:
                      application/json:
                        schema:
                          required:
                          - "location"
                          properties:
                            location:
                              oneOf:
                              - ${'$'}ref: '#/components/schemas/Address'
                              - ${'$'}ref: '#/components/schemas/LatLong'
                  responses:
                    "200":
                      description: "Test"
                      content:
                        text/plain:
                          schema:
                            type: "string"
            components:
              schemas:
                Address:
                  required:
                  - "street"
                  properties:
                    street:
                      type: "string"
                LatLong:
                  required:
                  - "latitude"
                  - "longitude"
                  properties:
                    latitude:
                      type: "number"
                    longitude:
                      type: "number"
        """.trimIndent()

        val feature = OpenApiSpecification.fromYAML(openAPIText, "").toFeature()

        assertThat(
            feature.matchingStub(
                HttpRequest(
                    "POST",
                    "/user",
                    body = parsedJSON("""{"location": {"street": "Baker Street"}}""")
                ), HttpResponse.ok("success")
            ).response.headers["X-Specmatic-Result"]
        ).isEqualTo("success")

        assertThat(
            feature.matchingStub(
                HttpRequest(
                    "POST",
                    "/user",
                    body = parsedJSON("""{"location": {"latitude": 51.523160, "longitude": -0.158070}}""")
                ), HttpResponse.ok("success")
            ).response.headers["X-Specmatic-Result"]
        ).isEqualTo("success")

        assertThatThrownBy {
            feature.matchingStub(
                HttpRequest(
                    "POST",
                    "/user",
                    body = parsedJSON("""{"location": null}""")
                ), HttpResponse.ok("success")
            )
        }.satisfies(Consumer { it.instanceOf(NoMatchingScenario::class) })
    }

    // See https://swagger.io/docs/specification/data-models/oneof-anyof-allof-not/#allof
    @Test
    fun `oneOf with discriminator in yaml`() {
        val openAPIText = """
            ---
            openapi: "3.0.1"
            info:
              title: "Test"
              version: "1"
            paths:
              /pets:
                patch:
                  requestBody:
                    content:
                      application/json:
                        schema:
                          ${'$'}ref: "#/components/schemas/Pet_Polymorphic"
                  responses:
                    "200":
                      description: "updated"
                      content:
                        text/plain:
                          schema:
                            type: "string"
            components:
              schemas:
                Pet:
                  type: object
                  required:
                  - pet_type
                  properties:
                    pet_type:
                      type: string
                  discriminator:
                    propertyName: pet_type
                Pet_Polymorphic:
                  oneOf:
                    - ${'$'}ref: '#/components/schemas/Cat'
                    - ${'$'}ref: '#/components/schemas/Dog'
                Dog:
                  allOf:
                  - ${'$'}ref: '#/components/schemas/Pet'
                  - type: object
                    properties:
                      bark:
                        type: boolean
                      breed:
                        type: string
                        enum: [Dingo, Husky]
                Cat:
                  allOf:
                  - ${'$'}ref: '#/components/schemas/Pet'
                  - type: object
                    properties:
                      hunts:
                        type: boolean
                      age:
                        type: integer
        """.trimIndent()
        val feature = OpenApiSpecification.fromYAML(openAPIText, "").toFeature()

        assertThat(
            feature.matchingStub(
                HttpRequest(
                    "PATCH",
                    "/pets",
                    body = parsedJSON("""{"pet_type": "Cat", "age": 3}""")
                ), HttpResponse.ok("success")
            ).response.headers["X-Specmatic-Result"]
        ).isEqualTo("success")

        assertThat(
            feature.matchingStub(
                HttpRequest(
                    "PATCH",
                    "/pets",
                    body = parsedJSON("""{"pet_type": "Dog", "bark": true}""")
                ), HttpResponse.ok("success")
            ).response.headers["X-Specmatic-Result"]
        ).isEqualTo("success")

        assertThat(
            feature.matchingStub(
                HttpRequest(
                    "PATCH",
                    "/pets",
                    body = parsedJSON("""{"pet_type": "Dog", "bark": false, "breed": "Dingo"}""")
                ), HttpResponse.ok("success")
            ).response.headers["X-Specmatic-Result"]
        ).isEqualTo("success")

        assertThatThrownBy {
            feature.matchingStub(
                HttpRequest(
                    "PATCH",
                    "/pets",
                    body = parsedJSON("""{"age": 3}""")
                ), HttpResponse.ok("success")
            )
        }.isInstanceOf(NoMatchingScenario::class.java)

        assertThatThrownBy {
            feature.matchingStub(
                HttpRequest(
                    "PATCH",
                    "/pets",
                    body = parsedJSON("""{"pet_type": "Cat", "bark": true}""")
                ), HttpResponse.ok("success")
            )
        }.isInstanceOf(NoMatchingScenario::class.java)
    }

    @Test
    fun `should read WIP tag in OpenAPI paths`() {
        val contractString = """
                openapi: 3.0.3
                info:
                  title: test
                  version: '1.0'
                paths:
                  '/users':
                    post:
                      tags:
                        - WIP
                      responses:
                        '200':
                          description: OK
                          content:
                            text/plain:
                              schema:
                                type: string
                      requestBody:
                        content:
                          application/json:
                            schema:
                              type: object
                              properties:
                                id:
                                  type: string
                              required:
                                - id
            """.trimIndent()

        val feature = OpenApiSpecification.fromYAML(contractString, "").toFeature()

        assertThat(feature.scenarios.first().ignoreFailure).isTrue()
    }

    @Test
    fun `should not break when there are no tags in OpenAPI paths`() {
        val contractString = """
                openapi: 3.0.3
                info:
                  title: test
                  version: '1.0'
                paths:
                  '/users':
                    post:
                      responses:
                        '200':
                          description: OK
                          content:
                            text/plain:
                              schema:
                                type: string
                      requestBody:
                        content:
                          application/json:
                            schema:
                              type: object
                              properties:
                                id:
                                  type: string
                              required:
                                - id
            """.trimIndent()

        val feature = OpenApiSpecification.fromYAML(contractString, "").toFeature()

        assertThat(feature.scenarios.first().ignoreFailure).isFalse()
    }

    @Test
    fun `should be able to accept expectations when examples are provided and should not hardcode the request to the specific examples`() {
        val contractString = """
                openapi: 3.0.3
                info:
                  title: test
                  version: '1.0'
                paths:
                  '/users':
                    post:
                      responses:
                        '200':
                          description: OK
                          content:
                            text/plain:
                              schema:
                                type: string
                              examples:
                                200_OK:
                                  value: success
                      requestBody:
                        content:
                          application/json:
                            examples:
                                200_OK:
                                  value:
                                    id: "abc123"
                            schema:
                              type: object
                              properties:
                                id:
                                  type: string
                              required:
                                - id
            """.trimIndent()

        val feature = OpenApiSpecification.fromYAML(contractString, "").toFeature()
        val match: List<Pair<Scenario, Result>> = feature.compatibilityLookup(
            HttpRequest(
                "POST",
                "/users",
                body = parsedJSONObject("""{"id": "xyz789"}""")
            )
        )

        val result = match.single().second
        println(result.reportString())

        assertThat(result).isInstanceOf(Result.Success::class.java)
    }

    @Test
    fun `two APIs with IDs in the URL should be merged into one API`() {
        val feature = parseGherkinStringToFeature(
            """
            Feature: API
            
            Scenario: API 1
              Given type RequestBody
              | hello | (string) |
              When POST /data/10
              And request-body (RequestBody)
              Then status 200

            Scenario: API 2
              Given type RequestBody
              | hello | (string) |
              When POST /data/20
              And request-body (RequestBody)
              Then status 200
            """.trimIndent()
        )
        val openAPI = feature.toOpenApi()

        with(OpenApiSpecification("/file.yaml", openAPI).toFeature()) {
            assertThat(
                this.matches(
                    HttpRequest(
                        "POST",
                        "/data/30",
                        body = parsedJSON("""{"hello": "Jill"}""")
                    ), HttpResponse.OK
                )
            ).isTrue
        }

        val openAPIYaml = openAPIToString(openAPI)
        portableComparisonAcrossBuildEnvironments(
            openAPIYaml,
            """
            ---
            openapi: 3.0.1
            info:
              title: API
              version: 1
            paths:
              /data/{param}:
                post:
                  summary: API 1
                  parameters:
                  - name: param
                    in: path
                    required: true
                    schema:
                      type: integer
                  requestBody:
                    content:
                      application/json:
                        schema:
                          ${"$"}ref: '#/components/schemas/Data_param_POST_RequestBody'
                    required: true
                  responses:
                    200:
                      description: API 1
            components:
              schemas:
                Data_param_POST_RequestBody:
                  required:
                  - hello
                  type: object
                  properties:
                    hello:
                      type: string
              """.trimIndent()
        )
    }

    @Test
    fun `a single API with an ID in the URL should be turn into a URL matcher with an id path param`() {
        val feature = parseGherkinStringToFeature(
            """
            Feature: API
            
            Scenario: API 1
              Given type RequestBody
              | hello | (string) |
              When POST /data/10
              And request-body (RequestBody)
              Then status 200
            """.trimIndent()
        )
        val openAPI = feature.toOpenApi()

        with(OpenApiSpecification("/file.yaml", openAPI).toFeature()) {
            assertThat(
                this.matches(
                    HttpRequest(
                        "POST",
                        "/data/30",
                        body = parsedJSON("""{"hello": "Jill"}""")
                    ), HttpResponse.OK
                )
            ).isTrue
        }

        val openAPIYaml = openAPIToString(openAPI)
        portableComparisonAcrossBuildEnvironments(
            openAPIYaml,
            """
            ---
            openapi: 3.0.1
            info:
              title: API
              version: 1
            paths:
              /data/{param}:
                post:
                  summary: API 1
                  parameters:
                  - name: param
                    in: path
                    required: true
                    schema:
                      type: integer
                  requestBody:
                    content:
                      application/json:
                        schema:
                          ${"$"}ref: '#/components/schemas/Data_param_POST_RequestBody'
                    required: true
                  responses:
                    200:
                      description: API 1
            components:
              schemas:
                Data_param_POST_RequestBody:
                  required:
                  - hello
                  type: object
                  properties:
                    hello:
                      type: string
              """.trimIndent()
        )
    }

    @Test
    fun `should log messages from the parser when parsing fails`() {
        val contractHasBadDescriptionInResponseSchema = """
openapi: 3.0.0
info:
  title: Sample API
  description: Optional multiline or single-line description in [CommonMark](http://commonmark.org/help/) or HTML.
  version: 0.1.9
servers:
  - url: http://api.example.com/v1
    description: Optional server description, e.g. Main (production) server
  - url: http://staging-api.example.com
    description: Optional server description, e.g. Internal staging server for testing
paths:
  /hello/{id}:
    get:
      summary: hello world
      description: Optional extended description in CommonMark or HTML.
      parameters:
        - in: path
          name: id
          schema:
            type: integer
          required: true
          description: Numeric ID
      responses:
        '200':
          description: Says hello
          content:
            text/plain:
              schema:
              description: Says hello
                type: string
        """.trimIndent()

        val testLogger = object : LogStrategy {
            val messages = mutableListOf<String>()
            override val printer: CompositePrinter
                get() = TODO("Not yet implemented")
            override var infoLoggingEnabled: Boolean
                get() = true
                set(value) {}

            override fun keepReady(msg: LogMessage) {
                TODO("Not yet implemented")
            }

            override fun exceptionString(e: Throwable, msg: String?): String {
                TODO("Not yet implemented")
            }

            override fun ofTheException(e: Throwable, msg: String?): LogMessage {
                TODO("Not yet implemented")
            }

            override fun log(e: Throwable, msg: String?) {
                TODO("Not yet implemented")
            }

            override fun log(msg: String) {
                messages.add(msg)
            }

            override fun log(msg: LogMessage) {
                TODO("Not yet implemented")
            }

            override fun logError(e: Throwable) {
                TODO("Not yet implemented")
            }

            override fun newLine() {
                TODO("Not yet implemented")
            }

            override fun debug(msg: String): String {
                TODO("Not yet implemented")
            }

            override fun debug(msg: LogMessage) {
                TODO("Not yet implemented")
            }

            override fun debug(e: Throwable, msg: String?) {
                TODO("Not yet implemented")
            }

            override fun <T> withIndentation(count: Int, block: () -> T): T {
                return block()
            }

            override fun boundary() {
                TODO("Not yet implemented")
            }
        }

        ignoreButLogException {
            OpenApiSpecification.fromYAML(contractHasBadDescriptionInResponseSchema, "", testLogger)
        }

        assertThat(testLogger.messages).isNotEmpty
    }

    @Test
    fun `should log messages from the parser when parsing does not fail`() {
        val contractHasBadDescriptionInResponseSchema = """
openapi: 3.0.0
info:
  title: Sample API
  description: Optional multiline or single-line description in [CommonMark](http://commonmark.org/help/) or HTML.
  version: 0.1.9
servers:
  - url: http://api.example.com/v1
    description: Optional server description, e.g. Main (production) server
  - url: http://staging-api.example.com
    description: Optional server description, e.g. Internal staging server for testing
paths:
  /data:
    post:
      summary: hello world
      description: Optional extended description in CommonMark or HTML.
      requestBody:
        content:
      responses:
        '200':
          description: Says hello
          content:
            text/plain:
              schema:
                type: string
        """.trimIndent()

        val testLogger = object : LogStrategy {
            val messages = mutableListOf<String>()
            override val printer: CompositePrinter
                get() = TODO("Not yet implemented")
            override var infoLoggingEnabled: Boolean
                get() = true
                set(value) {}

            override fun keepReady(msg: LogMessage) {
                TODO("Not yet implemented")
            }

            override fun exceptionString(e: Throwable, msg: String?): String {
                TODO("Not yet implemented")
            }

            override fun ofTheException(e: Throwable, msg: String?): LogMessage {
                TODO("Not yet implemented")
            }

            override fun log(e: Throwable, msg: String?) {
                TODO("Not yet implemented")
            }

            override fun log(msg: String) {
                println(msg)
                messages.add(msg)
            }

            override fun log(msg: LogMessage) {
                TODO("Not yet implemented")
            }

            override fun logError(e: Throwable) {
                TODO("Not yet implemented")
            }

            override fun newLine() {
                TODO("Not yet implemented")
            }

            override fun debug(msg: String): String {
                TODO("Not yet implemented")
            }

            override fun debug(msg: LogMessage) {
                TODO("Not yet implemented")
            }

            override fun debug(e: Throwable, msg: String?) {
                TODO("Not yet implemented")
            }

            override fun <T> withIndentation(count: Int, block: () -> T): T {
                return block()
            }
        }

        ignoreButLogException {
            OpenApiSpecification.fromYAML(contractHasBadDescriptionInResponseSchema, "", testLogger)
        }

        assertThat(testLogger.messages).isNotEmpty
    }

    @Test
    fun `nullable empty object should translate to null when found in oneOf`() {
        val contract = OpenApiSpecification.fromYAML(
            """
---
openapi: "3.0.1"
info:
  title: "Person API"
  version: "1"
paths:
  /person:
    post:
      summary: "Add person by id"
      parameters: []
      requestBody:
        required: true
        content:
          application/json:
            schema:
              required:
              - "address"
              - "id"
              properties:
                id:
                  type: "string"
                address:
                  oneOf:
                    - properties: {}
                      nullable: true
                    - type: string
      responses:
        200:
          description: "Add person by id"
          content:
            text/plain:
              schema:
                type: "string"
""".trimIndent(), ""
        ).toFeature()

        val requestBodyType = contract.scenarios.first().httpRequestPattern.body as JSONObjectPattern
        val addressType = requestBodyType.pattern["address"] as AnyPattern

        assertThat(addressType.pattern).hasSize(2)
        assertThat(NullPattern).isIn(addressType.pattern)
        assertThat(StringPattern()).isIn(addressType.pattern)
    }

    @Test
    fun `should be possible to have two stubs of authorization header with different values`() {
        val specification = """
            openapi: 3.0.1
            info:
              title: New Feature
              version: "1"
            paths:
              /test:
                post:
                  summary: auth
                  parameters:
                    - in: header
                      name: Authorization
                      schema:
                        type: string
                      required: true
                  requestBody:
                    content:
                      application/json:
                        schema:
                          ${'$'}ref: '#/components/schemas/Request'
                    required: true
                  responses:
                    "200":
                      description: New scenario
                      content:
                        text/plain:
                          schema:
                            type: string
                    "400":
                      description: New scenario
                      content:
                        text/plain:
                          schema:
                            type: string
            components:
              schemas:
                Request:
                  type: object
                  required:
                    - item
                  properties:
                    item:
                      type: string

        """.trimIndent()

        val feature = OpenApiSpecification.fromYAML(specification, "/file.yaml").toFeature()

        val validAuthStub = ScenarioStub(
            HttpRequest(
                "POST",
                "/test",
                mapOf("Authorization" to "valid"),
                body = parsedJSONObject("""{"item": "data"}""")
            ),
            HttpResponse.ok("success")
        )

        val invalidAuthStub = ScenarioStub(
            HttpRequest(
                "POST",
                "/test",
                mapOf("Authorization" to "invalid"),
                body = parsedJSONObject("""{"item": "data"}""")
            ),
            HttpResponse(400, "failed")
        )

        HttpStub(feature, listOf(invalidAuthStub, validAuthStub), port = testPort()).use { stub ->
            val request = HttpRequest(
                "POST",
                "/test",
                body = parsedJSONObject("""{"item": "data"}""")
            )

            with(stub.client.execute(request.copy(headers = mapOf("Authorization" to "valid")))) {
                assertThat(this.body.toStringLiteral()).isEqualTo("success")
                assertThat(this.status).isEqualTo(200)
            }

            with(stub.client.execute(request.copy(headers = mapOf("Authorization" to "invalid")))) {
                assertThat(this.body.toStringLiteral()).isEqualTo("failed")
                assertThat(this.status).isEqualTo(400)
            }
        }
    }

    @Test
    fun `validate the second element in a list`() {
        val feature = OpenApiSpecification.fromYAML(
            """
            ---
            openapi: "3.0.1"
            info:
              title: "Person API"
              version: "1"
            paths:
              /person:
                post:
                  summary: "Get person by id"
                  parameters: []
                  requestBody:
                    required: true
                    content:
                      application/json:
                        schema:
                          type: array
                          items:
                            type: object
                            required:
                              - id
                              - name
                            properties:
                              id:
                                type: string
                              name:
                                type: string
                  responses:
                    200:
                      description: "Get person by id"
                      content:
                        text/plain:
                          schema:
                            type: "string"
            components:
              schemas: {}
        """.trimIndent(), ""
        ).toFeature()

        with(feature) {
            val result =
                this.scenarios.first().matchesMock(
                    HttpRequest(
                        "POST",
                        "/person",
                        body = parsedJSON("""[{"id": "123", "name": "Jack Sprat"}, {"id": "456"}]""")
                    ), HttpResponse.ok("success")
                )

            assertThat(result.reportString().trimmedLinesString()).isEqualTo("""
            ${
                toViolationReportString(
                    breadCrumb = "REQUEST.BODY[1].name",
                    details = DefaultMismatchMessages.expectedKeyWasMissing("property", "name"),
                    StandardRuleViolation.REQUIRED_PROPERTY_MISSING
                )
            }
            """.trimIndent().trimmedLinesString())
        }
    }

    @Test
    fun `validate a nullable array`() {
        val feature = OpenApiSpecification.fromYAML(
            """
            ---
            openapi: "3.0.1"
            info:
              title: "Person API"
              version: "1"
            paths:
              /person:
                post:
                  summary: "Get person by id"
                  parameters: []
                  requestBody:
                    content:
                      application/json:
                        schema:
                          type: array
                          items:
                            type: object
                            required:
                              - id
                              - names
                            properties:
                              id:
                                type: string
                              names:
                                type: array
                                nullable: true
                                items:
                                  type: string
                  responses:
                    200:
                      description: "Get person by id"
                      content:
                        text/plain:
                          schema:
                            type: "string"
            components:
              schemas: {}
        """.trimIndent(), ""
        ).toFeature()

        with(feature) {
            val result =
                this.scenarios.first().matchesMock(
                    HttpRequest(
                        "POST",
                        "/person",
                        body = parsedJSON("""[{"id": "123", "names": ["Jack", "Sprat"]}, {"id": "456", "names": null}]""")
                    ), HttpResponse.ok("success")
                )

            assertThat(result).isInstanceOf(Result.Success::class.java)
        }
    }

    @Test
    fun `accept null response for a nullable array`() {
        val feature = OpenApiSpecification.fromYAML(
            """
            openapi: 3.0.1
            info:
              title: Pet API
              version: "1"
            paths:
              /pets:
                get:
                  responses:
                    200:
                      description: Pets
                      content:
                        application/json:
                          schema:
                            type: array
                            nullable: true
                            items:
                              ${"$"}ref: '#/components/schemas/Pet'
            components:
              schemas:
                Pet:
                  type: object
                  required:
                    - id
                  properties:
                    id:
                      type: integer
            """.trimIndent(),
            ""
        ).toFeature()

        val result = feature.scenarios.single().matchesMock(
            HttpRequest("GET", "/pets"),
            HttpResponse(
                status = 200,
                body = "null",
                headers = mapOf(CONTENT_TYPE to "application/json")
            )
        )

        assertThat(result).isInstanceOf(Result.Success::class.java)
    }

    @Test
    fun `randomized response when stubbing out API with byte array request body`() {
        val specification = OpenApiSpecification.fromYAML(
            """
            ---
            openapi: "3.0.1"
            info:
              title: "Data API"
              version: "1"
            paths:
              /data:
                post:
                  summary: "Add data"
                  requestBody:
                    content:
                      application/octet-stream:
                        schema:
                          type: string
                          format: byte
                  responses:
                    200:
                      description: "Result"
                      content:
                        text/plain:
                          schema:
                            type: string
        """.trimIndent(), ""
        ).toFeature()

        HttpStub(specification, port = testPort()).use { stub ->
            val base64EncodedRequestBody = Base64.getEncoder().encodeToString("hello world".encodeToByteArray())

            val response = stub.client.execute(
                HttpRequest(
                    method = "POST",
                    path = "/data",
                    headers = mapOf(CONTENT_TYPE to "application/octet-stream"),
                    body = StringValue(base64EncodedRequestBody)
                )
            )

            assertThat(response.status).isEqualTo(200)
        }
    }

    @Test
    fun `stubbed response when stubbing out API with byte array request body`() {
        val specification = OpenApiSpecification.fromYAML(
            """
            ---
            openapi: "3.0.1"
            info:
              title: "Data API"
              version: "1"
            paths:
              /data:
                post:
                  summary: "Add data"
                  requestBody:
                    content:
                      application/octet-stream:
                        schema:
                          type: string
                          format: byte
                  responses:
                    200:
                      description: "Result"
                      content:
                        text/plain:
                          schema:
                            type: string
        """.trimIndent(), ""
        ).toFeature()

        HttpStub(specification, port = testPort()).use { stub ->
            val base64EncodedRequestBody = Base64.getEncoder().encodeToString("hello world".encodeToByteArray())

            val stubbedRequest = HttpRequest(
                method = "POST",
                path = "/data",
                headers = mapOf(
                    "Content-Type" to "application/octet-stream"
                ),
                body = StringValue(base64EncodedRequestBody)
            )

            stub.client.execute(
                HttpRequest(
                    method = "POST",
                    path = "/_specmatic/expectations",
                    body = StringValue(
                        """
                        {
                            "http-request": {
                                "method": "POST",
                                "path": "/data",
                                "body": "$base64EncodedRequestBody"
                            },
                            "http-response": {
                                "status": 200,
                                "body": "success"
                            }
                        }
                    """.trimIndent()
                    )
                )
            ).also { response ->
                assertThat(response.status).isEqualTo(200)
            }

            val response = stub.client.execute(stubbedRequest)
            assertThat(response.status).withFailMessage("Got a non-200 status which means that the stub did not respond to the request")
                .isEqualTo(200)
            assertThat(response.body.toStringLiteral()).withFailMessage("Did not get success, most likely got a random response, which means that the stubbed response was not returned")
                .isEqualTo("success")
        }
    }

    @Test
    fun `cannot stub out non-base64 request for a byte array request body`() {
        val specification = OpenApiSpecification.fromYAML(
            """
            ---
            openapi: "3.0.1"
            info:
              title: "Data API"
              version: "1"
            paths:
              /data:
                post:
                  summary: "Add data"
                  requestBody:
                    content:
                      application/octet-stream:
                        schema:
                          type: string
                          format: byte
                  responses:
                    200:
                      description: "Result"
                      content:
                        text/plain:
                          schema:
                            type: string
        """.trimIndent(), ""
        ).toFeature()

        HttpStub(specification, port = testPort()).use { stub ->
            val vanillaNonBase64Request = "]"

            stub.client.execute(
                HttpRequest(
                    method = "POST",
                    path = "/_specmatic/expectations",
                    body = StringValue(
                        """
                        {
                            "http-request": {
                                "method": "POST",
                                "path": "/data",
                                "body": "$vanillaNonBase64Request"
                            },
                            "http-response": {
                                "status": 200,
                                "body": "success"
                            }
                        }
                    """.trimIndent()
                    )
                )
            ).also { response ->
                assertThat(response.status).isEqualTo(400)
            }
        }
    }

    @Test
    fun `test request of type byte array request body sends a random base64 request value`() {
        val specification = OpenApiSpecification.fromYAML(
            """
            ---
            openapi: "3.0.1"
            info:
              title: "Data API"
              version: "1"
            paths:
              /data:
                post:
                  summary: "Add data"
                  requestBody:
                    content:
                      application/octet-stream:
                        schema:
                          type: string
                          format: byte
                  responses:
                    200:
                      description: "Result"
                      content:
                        text/plain:
                          schema:
                            type: string
        """.trimIndent(), ""
        ).toFeature()

        val results = specification.executeTests(object : TestExecutor {
            override fun execute(request: HttpRequest): HttpResponse {
                assertThat(request.body.toStringLiteral()).isBase64()
                return HttpResponse.OK
            }
        })

        assertThat(results.success()).withFailMessage(results.report()).isTrue()
    }

    @Test
    fun `test request of type byte array request body loads sends a base64 example`() {
        val base64EncodedRequestBody = Base64.getEncoder().encodeToString("hello world".encodeToByteArray())

        val specification = OpenApiSpecification.fromYAML(
            """
            ---
            openapi: "3.0.1"
            info:
              title: "Data API"
              version: "1"
            paths:
              /data:
                post:
                  summary: "Add data"
                  requestBody:
                    content:
                      application/octet-stream:
                        schema:
                          type: string
                          format: byte
                        examples:
                          SUCCESS:
                            value: $base64EncodedRequestBody
                  responses:
                    200:
                      description: "Result"
                      content:
                        text/plain:
                          schema:
                            type: string
                          examples:
                            SUCCESS:
                              value: success
        """.trimIndent(), ""
        ).toFeature()

        val results = specification.executeTests(object : TestExecutor {
            override fun execute(request: HttpRequest): HttpResponse {
                val expectedRequestBody = "hello world".toByteArray()
                val actualRequestBody = request.body.toStringLiteral()

                assertThat(actualRequestBody).asBase64Decoded().isEqualTo(expectedRequestBody)

                return HttpResponse.OK
            }
        })

        assertThat(results.success()).withFailMessage(results.report()).isTrue()
    }

    @Test
    fun `support for multipart form data part array with a return type byte array string`() {
        val openAPI = """
                openapi: 3.0.3
                info:
                  title: Return type of multipart-form-data with string format byte
                  description: Service to add a test case to a Specmatic feature
                  version: 1.0.0
                tags:
                  - name: UploadFile
                paths:
                  "/file":
                    post:
                      tags:
                        - UploadFile
                      operationId: sendMessage
                      requestBody:
                        content:
                          multipart/form-data:
                            schema:
                              type: object
                              properties:
                                filesPart:
                                  type: string
                                  format: binary
                              required:
                                - filesPart
                      responses:
                        "200":
                          description: "Send Message Response"
                          content:
                            application/json:
                              schema:
                                type: object
                                properties:
                                  filename:
                                    type: string
                                    format: byte
            """.trimIndent()

        val specifications = OpenApiSpecification.fromYAML(openAPI, "").toScenarioInfos()
        assertTrue(specifications.first.isNotEmpty())
        with(OpenApiSpecification.fromYAML(openAPI, "").toFeature()) {
            val result =
                this.scenarios.first().matchesMock(
                    HttpRequest(
                        "POST",
                        "/file",
                        multiPartFormData = listOf(
                            MultiPartFileValue(
                                "filesPart",
                                "test.pdf",
                                "application/octet-stream",
                                "UTF-8"
                            )
                        )
                    ), HttpResponse(200, parsedJSONObject("{\"filename\": \"ThIsi5ByT3sD4tA\"}"))
                )
            assertThat(result).isInstanceOf(Result.Success::class.java)
        }
    }

    @Test
    fun `binary multipart parts generate raw content without inventing a filename`(@TempDir(cleanup = CleanupMode.ALWAYS) tempDir: File) {
        val openAPI = """
            openapi: 3.0.0
            info:
              title: Multipart Binary Upload API
              version: 0.1.0
            paths:
              /documents:
                post:
                  requestBody:
                    required: true
                    content:
                      multipart/form-data:
                        schema:
                          type: object
                          required:
                            - content
                          properties:
                            content:
                              type: string
                              format: binary
                  responses:
                    '200':
                      description: Document stored successfully
        """.trimIndent()

        val feature = OpenApiSpecification.fromYAML(openAPI, "").toFeature()
        val request = feature.scenarios.single().generateHttpRequest()
        val contentPart = request.multiPartFormData.single()

        assertThat(contentPart.filename).isNull()
        assertThat((contentPart.content as BinaryValue).byteArray).isNotEmpty()
        assertThat(contentPart.contentType).isEqualTo("application/octet-stream")
        assertThat(feature.scenarios.single().matches(request)).isInstanceOf(Result.Success::class.java)

        val openAPIFile = tempDir.resolve("specification.yaml").apply { writeText(openAPI) }
        createStubFromContracts(listOf(openAPIFile.canonicalPath), "localhost", testPort(), timeoutMillis = 0).use { stub ->
            assertThat(stub.client.execute(request).status).isEqualTo(200)
        }
    }

    @Test
    fun `show clear error for non-numerical response codes`() {
        try {
            OpenApiSpecification.fromYAML(
                """
            openapi: 3.0.1
            info:
              title: Random
              version: "1"
            paths:
              /random1:
                post:
                  summary: With examples
                  parameters: []
                  requestBody:
                    content:
                      application/json:
                        schema:
                          required:
                          - id
                          properties:
                            id:
                              type: number
                  responses:
                    "2xx":
                      description: Random
                      content:
                        text/plain:
                          schema:
                            type: string
        """.trimIndent(), ""
            ).toFeature()
        } catch (e: Throwable) {
            assertThat(exceptionCauseMessage(e)).contains("2xx")
        }
    }

    @Test
    fun `should indicate the xml schema if no properties are found`() {
        assertThatThrownBy {
            OpenApiSpecification.fromYAML(
                """
openapi: "3.0.3"
info:
  description: This documentation contains REST API contract details
  version: "1.0.0"
  title: REST API
paths:
  /xyz:
    post:
      tags:
        - V1
      summary: Post an entry
      description: Post an entry
      operationId: postEntry
      requestBody:
        content:
          application/xml:
            schema:
              ${"$"}ref: '#/components/schemas/PostEntryXmlRequest'
      responses:
        '202':
          description: Accepted
components:
  schemas:
    PostEntryXmlRequest:
      title: PostEntryXmlRequest
      type: object
      xml:
        name: Document
        """.trimIndent(), "").toFeature()
        }.satisfies(
            {
                assertThat(exceptionCauseMessage(it)).contains("Document")
            }
        )
    }

    @Test
    fun `should indicate the xml schema by property name if no properties are found`() {
        assertThatThrownBy {
            OpenApiSpecification.fromYAML(
                """
openapi: "3.0.3"
info:
  description: This documentation contains REST API contract details
  version: "1.0.0"
  title: REST API
paths:
  /xyz:
    post:
      tags:
        - V1
      summary: Post an entry
      description: Post an entry
      operationId: postEntry
      requestBody:
        content:
          application/xml:
            schema:
              ${"$"}ref: '#/components/schemas/PostEntryXmlRequest'
      responses:
        '202':
          description: Accepted
components:
  schemas:
    Id:
      type: object
    PostEntryXmlRequest:
      title: PostEntryXmlRequest
      type: object
      properties:
        id:
          ${"$"}ref: '#/components/schemas/Id'
      xml:
        name: Document
        """.trimIndent(), "").toFeature()
        }.satisfies(
            {
                assertThat(exceptionCauseMessage(it)).withFailMessage(exceptionCauseMessage(it)).contains("Id")
            }
        )
    }

    @Test
    fun `should load externalized test data with name in file`() {
        val specFilePath = "core/src/test/resources/openapi/spec_with_externalized_test_data.yaml"
        val spec = OpenApiSpecification.fromFile(specFilePath, "").toFeature().loadExternalisedExamples()

        val results = spec.executeTests(object : TestExecutor {
            override fun execute(request: HttpRequest): HttpResponse {
                assertThat(request.path).isEqualTo("/resource/10")
                return HttpResponse.ok("success")
            }
        })

        assertThat(results.success()).withFailMessage(results.report()).isTrue()
        assertThat(results.successCount).isOne()
    }

    @Test
    fun `should load externalized test data using filename when name is not in file`() {
        val specFilePath = "core/src/test/resources/openapi/spec_with_unnamed_externalized_test_data.yaml"
        val spec = OpenApiSpecification.fromFile(specFilePath, "")
            .toFeature()
            .loadExternalisedExamples()

        val tests = spec.generateContractTestScenarios().toList().map { it.second.value }
        assertThat(tests.single().testDescription()).contains("file_name_as_test_label")
    }

    @Test
    fun `should contain the positive test names with details around the enum value picked up as a request header`() {
        val specFilePath = "core/src/test/resources/openapi/spec_with_request_header_as_enum.yaml"
        val spec = OpenApiSpecification.fromFile(specFilePath, "")
            .toFeature()

        val tests = spec.generateContractTestScenarios().toList().map { it.second.value }

        val testDescriptionList = tests.map { it.testDescription() }
        assertThat(testDescriptionList).containsExactlyInAnyOrder(
            "Scenario: GET /items -> 200 with a request where REQUEST.PARAMETERS.HEADER contains the header 'X-region' AND X-region is set to 'FIRST' from enum",
            "Scenario: GET /items -> 200 with a request where REQUEST.PARAMETERS.HEADER contains the header 'X-region' AND X-region is set to 'SECOND' from enum",
            "Scenario: GET /items -> 200 with a request where REQUEST.PARAMETERS.HEADER contains the header 'X-region' AND X-region is set to 'THIRD' from enum"
        )
    }

    @Test
    @Disabled
    fun `should contain the positive test names with details around the enum value picked up as a request query param`() {
        val specFilePath = "core/src/test/resources/openapi/spec_with_request_query_param_as_enum.yaml"
        val spec = OpenApiSpecification.fromFile(specFilePath, "")
            .toFeature()

        val tests = spec.generateContractTestScenarios().toList().map { it.second.value }

        val testDescriptionList = tests.map { it.testDescription() }
        assertThat(testDescriptionList).containsExactlyInAnyOrder(
            " Scenario: GET /items -> 200 [REQUEST.QUERY-PARAMS.region selected FIRST from enum]",
            " Scenario: GET /items -> 200 [REQUEST.QUERY-PARAMS.region selected SECOND from enum]",
            " Scenario: GET /items -> 200 [REQUEST.QUERY-PARAMS.region selected THIRD from enum]"
        )
    }

    @Test
    fun `show an error when parameter name is not provided`() {
        assertThatThrownBy {
            OpenApiSpecification.fromYAML(
                """
openapi: 3.0.3
info:
  title: My service
  description: My service
  version: 1.0.0
servers:
  - url: 'https://localhost:8080'
paths:
  /api/nocontent:
    get:
      parameters:
      - in: query
        schema:
          type: string
      responses:
        204:
          description: No content
            """.trimIndent(), ""
            ).toFeature()
        }.satisfies(
            {
                println(exceptionCauseMessage(it))
                assertThat(exceptionCauseMessage(it)).contains("""Parameter has no name defined""")
            }
        )
    }

    @Test
    fun `show an error when parameter schema is not provided`() {
        assertThatThrownBy {
            OpenApiSpecification.fromYAML(
                """
openapi: 3.0.3
info:
  title: My service
  description: My service
  version: 1.0.0
servers:
  - url: 'https://localhost:8080'
paths:
  /api/nocontent:
    get:
      parameters:
      - in: query
        name: id
      responses:
        204:
          description: No content
            """.trimIndent(), ""
            ).toFeature()
        }.satisfies(
            {
                println(exceptionCauseMessage(it))
                assertThat(exceptionCauseMessage(it)).contains("""Parameter has no schema defined""")
            }
        )
    }

    @Test
    fun `show an error when parameter schema is array and items is not provided`() {
        assertThatThrownBy {
            OpenApiSpecification.fromYAML(
                """
openapi: 3.0.3
info:
  title: My service
  description: My service
  version: 1.0.0
servers:
  - url: 'https://localhost:8080'
paths:
  /api/nocontent:
    get:
      parameters:
      - in: query
        name: id
        schema:
          type: array
      responses:
        204:
          description: No content
            """.trimIndent(), ""
            ).toFeature()
        }.satisfies(
            {
                println(exceptionCauseMessage(it))
                assertThat(exceptionCauseMessage(it)).contains("Array Parameter has no items schema defined")
            }
        )
    }

    @Test
    fun `should recognize a mandatory query param`() {
        val feature = OpenApiSpecification.fromYAML(
            """
openapi: 3.0.3
info:
  title: My service
  description: My service
  version: 1.0.0
servers:
  - url: 'https://localhost:8080'
paths:
  /api/nocontent:
    get:
      parameters:
      - in: query
        name: id
        schema:
          type: string
        required: true
      responses:
        200:
          description: Success message
          content:
            text/plain:
              schema:
                type: string
            """.trimIndent(), ""
        ).toFeature()

        val request = HttpRequest("GET", "/api/nocontent", queryParams = QueryParameters(mapOf("id" to "123")))
        feature.matchResult(request, HttpResponse.OK).let { result ->
            assertThat(result).withFailMessage(result.reportString()).isInstanceOf(Result.Success::class.java)
        }
    }

    @Test
    fun `backward compatibility should fail when a new mandatory query parameter is added`() {
        val oldSpec = OpenApiSpecification.fromYAML(
            """
openapi: 3.0.3
info:
  title: My service
  description: My service
  version: 1.0.0
servers:
  - url: 'https://localhost:8080'
paths:
  /data:
    get:
      responses:
        204:
          description: No content
            """.trimIndent(), ""
        ).toFeature()


        val newSpec = OpenApiSpecification.fromYAML(
            """
openapi: 3.0.3
info:
  title: My service
  description: My service
  version: 1.0.0
servers:
  - url: 'https://localhost:8080'
paths:
  /data:
    get:
      parameters:
      - in: query
        name: id
        schema:
          type: integer
        required: true
      responses:
        204:
          description: No content
            """.trimIndent(), ""
        ).toFeature()

        val result = testBackwardCompatibility(oldSpec, newSpec, InsightsReportOptions())

        assertThat(result.success()).isFalse()

        assertThat(result.report()).contains(NewAndOldSpecificationRequestMismatches.expectedKeyWasMissing("query param", "id"))
    }

    @Test
    fun `as per openapi spec requestBody should be optional by default when required is omitted`() {
        val feature = OpenApiSpecification.fromYAML(
            """
                ---
                openapi: "3.0.1"
                info:
                  title: "Person API"
                  version: "1"
                paths:
                  /person:
                    post:
                      summary: "Get person by id"
                      requestBody:
                        content:
                          application/json:
                            schema:
                              required:
                              - id
                              properties:
                                id:
                                  type: string
                      responses:
                        200:
                          description: "Get person by id"
                          content:
                            text/plain:
                              schema:
                                type: string
                """.trimIndent(), ""
        ).toFeature()

        feature.matchResult(
            HttpRequest("POST", "/person", body = NoBodyValue),
            HttpResponse.OK
        ).let { matchResult ->
            assertThat(matchResult).withFailMessage(matchResult.reportString()).isInstanceOf(Result.Success::class.java)
        }
    }

    @Test
    fun `requestBody can be made required explicitly`() {
        val feature = OpenApiSpecification.fromYAML(
            """
                ---
                openapi: "3.0.1"
                info:
                  title: "Person API"
                  version: "1"
                paths:
                  /person:
                    post:
                      summary: "Get person by id"
                      requestBody:
                        required: true
                        content:
                          application/json:
                            schema:
                              required:
                              - id
                              properties:
                                id:
                                  type: string
                      responses:
                        200:
                          description: "Get person by id"
                          content:
                            text/plain:
                              schema:
                                type: string
                """.trimIndent(), ""
        ).toFeature()

        feature.matchResult(
            HttpRequest("POST", "/person", body = parsedJSONObject("""{"id": "abc123"}""")),
            HttpResponse.OK
        ).let { matchResult ->
            assertThat(matchResult).withFailMessage(matchResult.reportString()).isInstanceOf(Result.Success::class.java)
        }

        feature.matchResult(
            HttpRequest("POST", "/person", body = NoBodyValue),
            HttpResponse.OK
        ).let { matchResult ->
            assertThat(matchResult).withFailMessage(matchResult.reportString()).isInstanceOf(Result.Failure::class.java)
        }
    }

    @Test
    fun `requestBody can be made optional`() {
        val feature = OpenApiSpecification.fromYAML(
            """
                ---
                openapi: "3.0.1"
                info:
                  title: "Person API"
                  version: "1"
                paths:
                  /person:
                    post:
                      summary: "Get person by id"
                      requestBody:
                        required: false
                        content:
                          application/json:
                            schema:
                              required:
                              - id
                              properties:
                                id:
                                  type: string
                      responses:
                        200:
                          description: "Get person by id"
                          content:
                            text/plain:
                              schema:
                                type: string
                """.trimIndent(), ""
        ).toFeature()

        feature.matchResult(
            HttpRequest("POST", "/person", body = parsedJSONObject("""{"id": "abc123"}""")),
            HttpResponse.OK
        ).let { matchResult ->
            assertThat(matchResult).withFailMessage(matchResult.reportString()).isInstanceOf(Result.Success::class.java)
        }

        feature.matchResult(
            HttpRequest("POST", "/person", body = NoBodyValue),
            HttpResponse.OK
        ).let { matchResult ->
            assertThat(matchResult).withFailMessage(matchResult.reportString()).isInstanceOf(Result.Success::class.java)
        }
    }

    @Test
    fun `requestBody marked optional should use OptionalBodyPattern`() {
        val feature = OpenApiSpecification.fromYAML(
            """
                ---
                openapi: "3.0.1"
                info:
                  title: "Person API"
                  version: "1"
                paths:
                  /person:
                    post:
                      summary: "Get person by id"
                      requestBody:
                        required: false
                        content:
                          application/json:
                            schema:
                              required:
                              - id
                              properties:
                                id:
                                  type: string
                      responses:
                        200:
                          description: "Get person by id"
                          content:
                            text/plain:
                              schema:
                                type: string
                """.trimIndent(), ""
        ).toFeature()

        val scenario = feature.scenarios.single()

        assertThat(scenario.httpRequestPattern.body).isInstanceOf(OptionalBodyPattern::class.java)
    }

    @Test
    fun `requestBody is by default optional and should use OptionalBodyPattern`() {
        val feature = OpenApiSpecification.fromYAML(
            """
                ---
                openapi: "3.0.1"
                info:
                  title: "Person API"
                  version: "1"
                paths:
                  /person:
                    post:
                      summary: "Get person by id"
                      requestBody:
                        content:
                          application/json:
                            schema:
                              required:
                              - id
                              properties:
                                id:
                                  type: string
                      responses:
                        200:
                          description: "Get person by id"
                          content:
                            text/plain:
                              schema:
                                type: string
                """.trimIndent(), ""
        ).toFeature()

        val scenario = feature.scenarios.single()

        assertThat(scenario.httpRequestPattern.body).isInstanceOf(OptionalBodyPattern::class.java)
    }

    @Test
    fun `requestBody marked optional should generate no-body positive scenarios and no no-body negative scenarios`() {
        val feature = OpenApiSpecification.fromYAML(
            """
                ---
                openapi: "3.0.1"
                info:
                  title: "Person API"
                  version: "1"
                paths:
                  /person:
                    post:
                      requestBody:
                        required: false
                        content:
                          application/json:
                            schema:
                              required:
                              - id
                              properties:
                                id:
                                  type: string
                      responses:
                        200:
                          description: "Get person by id"
                          content:
                            text/plain:
                              schema:
                                type: string
                        400:
                          description: "Bad request"
            """.trimIndent(), ""
        ).toFeature()

        assertThat(generatedPositiveRequests(feature).map { it.body }).contains(NoBodyValue)
        assertThat(generatedNegativeRequests(feature).map { it.body }).doesNotContain(NoBodyValue)
    }

    @Test
    fun `requestBody omitted required should generate no-body positive scenarios and no no-body negative scenarios`() {
        val feature = OpenApiSpecification.fromYAML(
            """
                ---
                openapi: "3.0.1"
                info:
                  title: "Person API"
                  version: "1"
                paths:
                  /person:
                    post:
                      requestBody:
                        content:
                          application/json:
                            schema:
                              required:
                              - id
                              properties:
                                id:
                                  type: string
                      responses:
                        200:
                          description: "Get person by id"
                          content:
                            text/plain:
                              schema:
                                type: string
                        400:
                          description: "Bad request"
            """.trimIndent(), ""
        ).toFeature()

        assertThat(generatedPositiveRequests(feature).map { it.body }).contains(NoBodyValue)
        assertThat(generatedNegativeRequests(feature).map { it.body }).doesNotContain(NoBodyValue)
    }

    @Test
    fun `requestBody marked required should generate no-body negative scenarios and no no-body positive scenarios`() {
        val feature = OpenApiSpecification.fromYAML(
            """
                ---
                openapi: "3.0.1"
                info:
                  title: "Person API"
                  version: "1"
                paths:
                  /person:
                    post:
                      requestBody:
                        required: true
                        content:
                          application/json:
                            schema:
                              required:
                              - id
                              properties:
                                id:
                                  type: string
                      responses:
                        200:
                          description: "Get person by id"
                          content:
                            text/plain:
                              schema:
                                type: string
                        400:
                          description: "Bad request"
            """.trimIndent(), ""
        ).toFeature()

        assertThat(generatedPositiveRequests(feature).map { it.body }).doesNotContain(NoBodyValue)
        assertThat(generatedNegativeRequests(feature).map { it.body }).contains(NoBodyValue)
    }

    @Test
    fun `requestBody marked required with text plain should not generate no-body negative scenarios`() {
        val feature = OpenApiSpecification.fromYAML(
            """
                ---
                openapi: "3.0.1"
                info:
                  title: "Person API"
                  version: "1"
                paths:
                  /person:
                    post:
                      requestBody:
                        required: true
                        content:
                          text/plain:
                            schema:
                              type: string
                      responses:
                        200:
                          description: "Get person by id"
                          content:
                            text/plain:
                              schema:
                                type: string
                        400:
                          description: "Bad request"
            """.trimIndent(), ""
        ).toFeature()

        assertThat(generatedNegativeRequests(feature).map { it.body }).doesNotContain(NoBodyValue)
    }

    @Test
    fun `a JSON key with no type can hold a value of any valid JSON type`() {
        val feature = OpenApiSpecification.fromYAML(
            """
                ---
                openapi: "3.0.1"
                info:
                  title: "Person API"
                  version: "1"
                paths:
                  /person:
                    post:
                      summary: "Get person by id"
                      requestBody:
                        content:
                          application/json:
                            schema:
                              required:
                              - id
                              properties:
                                id:
                                  description: id of the person
                      responses:
                        200:
                          description: "Get person by id"
                          content:
                            text/plain:
                              schema:
                                type: string
                """.trimIndent(), ""
        ).toFeature()

        feature.matchResult(
            HttpRequest("POST", "/person", body = parsedJSONObject("""{"id": "abc123"}""")),
            HttpResponse.OK
        ).let { matchResult ->
            assertThat(matchResult).withFailMessage(matchResult.reportString()).isInstanceOf(Result.Success::class.java)
        }

        feature.matchResult(
            HttpRequest("POST", "/person", body = parsedJSONObject("""{"id": 10}""")),
            HttpResponse.OK
        ).let { matchResult ->
            assertThat(matchResult).withFailMessage(matchResult.reportString()).isInstanceOf(Result.Success::class.java)
        }

        HttpStub(feature, port = testPort()).use { stub ->
            val expectedRequest = HttpRequest("POST", "/person", body = parsedJSONObject("""{"id": true}"""))
            val expectedResponse = HttpResponse.ok("succeeded!")

            val expectation = ScenarioStub(expectedRequest, expectedResponse)
            stub.setExpectation(expectation)

            val response = stub.client.execute(expectedRequest)
            assertThat(response.body).isEqualTo(expectedResponse.body)
        }
    }

    @Test
    fun `a JSON key with no type can hold a null`() {
        val feature = OpenApiSpecification.fromYAML(
            """
                ---
                openapi: "3.0.1"
                info:
                  title: "Person API"
                  version: "1"
                paths:
                  /person:
                    post:
                      summary: "Get person by id"
                      requestBody:
                        content:
                          application/json:
                            schema:
                              required:
                              - id
                              properties:
                                id:
                                  description: id of the person
                      responses:
                        200:
                          description: "Get person by id"
                          content:
                            text/plain:
                              schema:
                                type: string
                """.trimIndent(), ""
        ).toFeature()

        feature.matchResult(
            HttpRequest("POST", "/person", body = parsedJSONObject("""{"id": null}""")),
            HttpResponse.OK
        ).let { matchResult ->
            assertThat(matchResult).isInstanceOf(Result.Success::class.java)
        }
    }

    @Test
    fun `a JSON key with a nullable value of any type can hold a null`() {
        val feature = OpenApiSpecification.fromYAML(
            """
                ---
                openapi: "3.0.1"
                info:
                  title: "Person API"
                  version: "1"
                paths:
                  /person:
                    post:
                      summary: "Get person by id"
                      requestBody:
                        content:
                          application/json:
                            schema:
                              required:
                              - id
                              properties:
                                id:
                                  description: id of the person
                                  nullable: true
                      responses:
                        200:
                          description: "Get person by id"
                          content:
                            text/plain:
                              schema:
                                type: string
                """.trimIndent(), ""
        ).toFeature()

        feature.matchResult(
            HttpRequest("POST", "/person", body = parsedJSONObject("""{"id": null}""")),
            HttpResponse.OK
        ).let { matchResult ->
            assertThat(matchResult).withFailMessage(matchResult.reportString()).isInstanceOf(Result.Success::class.java)
        }
    }

    @Test
    fun `a response body with empty content should be considered an empty response`() {
        val feature = OpenApiSpecification.fromYAML(
            """
                ---
                openapi: "3.0.1"
                info:
                  title: "Person API"
                  version: "1"
                paths:
                  /person:
                    post:
                      summary: "Get person by id"
                      requestBody:
                        content:
                          application/json:
                            schema:
                              required:
                              - id
                              properties:
                                id:
                                  description: id of the person
                                  type: string
                      responses:
                        204:
                          description: "Get person by id"
                          content: {}
                """.trimIndent(), ""
        ).toFeature()

        feature.matchResult(
            HttpRequest("POST", "/person", body = parsedJSONObject("""{"id": "abc123"}""")),
            HttpResponse(204, EmptyString)
        ).let { matchResult ->
            assertThat(matchResult).withFailMessage(matchResult.reportString()).isInstanceOf(Result.Success::class.java)
        }
    }

    @Test
    fun `minimum maximum and exclusivity keywords in Number and Integer types get wired up`() {
        val minAge = BigDecimal(18.0)
        val maxAge = BigDecimal(120.0)
        val feature = OpenApiSpecification.fromYAML(
            """
                ---
                openapi: "3.0.1"
                info:
                  title: "Person API"
                  version: "1"
                paths:
                  /person:
                    post:
                      summary: "Get person by id"
                      requestBody:
                        required: true
                        content:
                          application/json:
                            schema:
                              required:
                              - age
                              properties:
                                age:
                                  description: age of the person
                                  type: number
                                  minimum: $minAge
                                  maximum: $maxAge
                                  exclusiveMinimum: true
                                  exclusiveMaximum: true
                      responses:
                        204:
                          description: "Get person by id"
                          content: {}
                        400:
                          description: "Invalid age"
                          content: {}
                """.trimIndent(), ""
        ).toFeature().enableGenerativeTesting()

        val actualAges = mutableListOf<BigDecimal>()

        val results = feature.executeTests(object : TestExecutor {
            override fun execute(request: HttpRequest): HttpResponse {
                return when (val requestBody = request.body) {
                    is JSONObjectValue -> {
                        when (val age = requestBody.jsonObject["age"]) {
                            is NumberValue -> {
                                val ageValue = BigDecimal(age.number.toString())
                                actualAges.add(ageValue)
                                if (minAge < ageValue && ageValue < maxAge)
                                    HttpResponse(204, EmptyString)
                                else
                                    HttpResponse(400, EmptyString)
                            }

                            else -> HttpResponse(400, EmptyString)
                        }
                    }

                    else -> HttpResponse(400, EmptyString)
                }
            }
        })

        val minOutsideBounds = minAge
        val maxOutsideBounds = maxAge

        assertThat(actualAges).contains(
            minOutsideBounds,
            maxOutsideBounds
        )

        assertThat(results.results.size).isEqualTo(9)
        assertThat(results.success()).withFailMessage(results.report()).isTrue()
    }

    @Test
    fun `400 status named response examples with no corresponding named request example should be ignored`() {
        val feature = OpenApiSpecification.fromYAML(
            """
                ---
                openapi: "3.0.1"
                info:
                  title: "Data API"
                  version: "1"
                paths:
                  /data:
                    get:
                      summary: "Get data"
                      responses:
                        200:
                          description: "The data"
                          content:
                            text/plain:
                              schema:
                                type: integer
                        400:
                          description: "Could not get the data"
                          content:
                            text/plain:
                              schema:
                                type: string
                              examples:
                                FAILED:
                                  value: "failed"
                    """.trimIndent(), ""
        ).toFeature().enableGenerativeTesting()

        val results = feature.executeTests(object : TestExecutor {
            override fun execute(request: HttpRequest): HttpResponse {
                return HttpResponse.ok(NumberValue(10))
            }
        })

        assertThat(results.testCount).isEqualTo(1)
        assertThat(results.success()).withFailMessage { results.toResultIfAny().reportString() }.isTrue()
    }

    @Test
    fun `references in an XML structure which contains a ref should get dereferenced`() {
        val xmlSpec = """
            openapi: 3.0.0
            info:
              title: Testing API
              version: 1.0.0
              description: |
                Testing XML
            paths:
              /ReqListKeys:
                post:
                  summary: Request list of keys
                  operationId: reqListKeys
                  requestBody:
                    required: true
                    content:
                      application/xml:
                        schema:
                          ${"$"}ref: '#/components/schemas/ReqListKeys'
                  responses:
                    '200':
                      description: Successful response
                      content:
                        application/xml:
                          schema:
                            ${"$"}ref: '#/components/schemas/RespListKeys'
            components:
              schemas:
                ReqListKeys:
                  type: object
                  xml:
                    name: "ReqListKeys"
                    namespace: "http://xyz.org/upi/schema//"
                    prefix: "upi"
                  properties:
                    Head:
                      ${"$"}ref: '#/components/schemas/Head'
                Head:
                  type: object
                  xml:
                    name: "Head"
                  properties:
                    msgId:
                      type: string
                      xml:
                        name: "msgId"
                        attribute: true
                    orgId:
                      type: string
                      xml:
                        name: "orgId"
                        attribute: true
                    prodType:
                      type: string
                      xml:
                        name: "prodType"
                        attribute: true
                    ts:
                      type: string
                      xml:
                        name: "ts"
                        attribute: true
                    ver:
                      type: string
                      enum: [1.0, 2.0]
                      xml:
                        name: "ver"
                        attribute: true
                RespListKeys:
                  type: object
                  xml:
                    name: "RespListKeys"
                    namespace: "http://xyz.org/upi/schema/"
                    prefix: "ns2"
                  properties:
                    Head:
                      ${"$"}ref: '#/components/schemas/Head'

        """.trimIndent()

        val feature = OpenApiSpecification.fromYAML(xmlSpec, "").toFeature()

        val rawStub = """
            {
                "http-request": {
                    "path": "/ReqListKeys",
                    "method": "POST",
                    "headers": {
                        "Content-Type": "application/xml"
                    },
                    "body": "<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n<upi:ReqListKeys xmlns:upi=\"http://xyz.org/upi/schema/\">\n    <Head msgId=\"abcde\" orgId=\"157776\" prodType=\"UPI\" ts=\"1970-01-01T05:30:00+05:30\" ver=\"2.0\"/>\n</upi:ReqListKeys>"
                },
                "http-response": {
                    "status": 200,
                    "body": "<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n<ns2:RespListKeys xmlns:ns2=\"http://xyz.org/upi/schema/\">\n    <Head msgId=\"syz\" orgId=\"org\" ts=\"2024-05-27T15:35:12+05:30\" ver=\"2.0\"/>\n</ns2:RespListKeys>\n",
                    "status-text": "OK",
                    "headers": {
                        "Content-Type": "application/xml"
                    }
                }
            }
        """.trimIndent()

        val expectation: ScenarioStub = ScenarioStub.parse(StringValue(rawStub))

        HttpStub(feature, listOf(expectation), port = testPort()).use { stub ->
            val request = expectation.request

            val response = stub.client.execute(request)

            assertThat(response.status).isEqualTo(200)
            assertThat(response.body.toStringLiteral()).contains("msgId")
        }
    }

    @Test
    fun `check that a console warning is printed when a named response example for 4xx has no corresponding named request example`() {
        val (stdout, _) = captureStandardOutput {
            OpenApiSpecification.fromYAML(
                """
                    ---
                    openapi: "3.0.1"
                    info:
                      title: "Person API"
                      version: "1"
                    paths:
                      /person:
                        post:
                          summary: "Get person by id"
                          requestBody:
                            content:
                              application/json:
                                schema:
                                  required:
                                  - age
                                  properties:
                                    age:
                                      description: age of the person
                                      type: number
                          responses:
                            400:
                              description: "Get person by id"
                              content:
                                text/plain:
                                  schema:
                                    type: string
                                  examples:
                                    SUCCESSFUL_API_CALL:
                                      value: added
                    """.trimIndent(), ""
            ).toFeature()
        }

        println(stdout)

        val exampleName = "SUCCESSFUL_API_CALL"
        assertThat(stdout)
            .contains(missingRequestExampleErrorMessageForTest(exampleName))
    }

    @Test
    fun `check that a console warning is printed when a named request example has no corresponding named response example`() {
        val (stdout, _) = captureStandardOutput {
            OpenApiSpecification.fromYAML(
                """
                    ---
                    openapi: "3.0.1"
                    info:
                      title: "Person API"
                      version: "1"
                    paths:
                      /person:
                        post:
                          summary: "Get person by id"
                          requestBody:
                            content:
                              application/json:
                                schema:
                                  required:
                                  - age
                                  properties:
                                    age:
                                      description: age of the person
                                      type: number
                                examples:
                                  SUCCESSFUL_API_CALL:
                                    value:
                                      age: 10
                          responses:
                            200:
                              description: "Get person by id"
                              content:
                                text/plain:
                                  schema:
                                    type: string
                    """.trimIndent(), ""
            ).toFeature()
        }

        println(stdout)

        val exampleName = "SUCCESSFUL_API_CALL"

        assertThat(stdout)
            .contains("WARNING: Ignoring request example named $exampleName for test or stub data, because no associated response example named $exampleName was found.")
    }

    @Test
    fun `when a header is missing in an expectation the header from the spec should be used`() {
        val defaultSpecmaticConfig = Configuration.configFilePath

        try {
            Configuration.configFilePath = "src/test/resources/openapi/response_expectation_missing_content_type/specmatic.yaml"

            createStub("localhost", testPort(), 1000, false, "src/test/resources/openapi/response_expectation_missing_content_type/specmatic.yaml").use { stub ->
                val response = stub.client.execute(
                    HttpRequest("POST", "/person", body = StringValue("hello"))
                )

                val responseContentType = response.headers["Content-Type"]

                assertThat(responseContentType).isEqualTo("text/something_else")

                assertThat(response.body.toStringLiteral()).isEqualTo("world")
            }
        } finally {
            Configuration.configFilePath = defaultSpecmaticConfig
        }
    }

    @Test
    fun `when a workflow exists id of a created entity should be passed on to subsequent API calls`() {
        val spec = """
openapi: 3.0.0
info:
  title: Simple Order API
  version: 1.0.0
  description: A simple API for creating and fetching orders
paths:
  /orders:
    post:
      summary: Create a new order
      requestBody:
        required: true
        content:
          application/json:
            schema:
              ${"$"}ref: '#/components/schemas/Order'
            examples:
              SUCCESSFUL_ORDER:
                value:
                  productid: "abc123"
                  quantity: 10
      responses:
        '201':
          description: Order created successfully
          content:
            application/json:
              schema:
                type: object
                required:
                  - id
                properties:
                  id:
                    type: string
              examples:
                SUCCESSFUL_ORDER:
                  value:
                    id: "pqr123"
  /orders/{orderId}:
    get:
      summary: Get order details
      parameters:
        - in: path
          name: orderId
          required: true
          schema:
            type: string
          examples:
            GET_ORDER:
              value: "pqr123"
      responses:
        '200':
          description: Successful response
          content:
            application/json:
              schema:
                ${"$"}ref: '#/components/schemas/Order'
              examples:
                GET_ORDER:
                  value:
                    productid: "abc123"
                    quantity: 10

components:
  schemas:
    Order:
      type: object
      required:
        - productId
        - quantity
      properties:
        productid:
          type: string
        quantity:
          type: integer
          minimum: 1
        """.trimIndent()

        val specmaticConfig = SpecmaticConfigV1V2Common(
            workflow = WorkflowConfiguration(
                mapOf(
                    "POST /orders -> 201" to WorkflowIDOperation(extract = "BODY.id"),
                    "GET /orders/(orderId:string) -> 200" to WorkflowIDOperation(use = "PATH.orderId")
                )
            )
        )
        val feature = OpenApiSpecification.fromYAML(spec, "", specmaticConfig = specmaticConfig).toFeature()

        lateinit var path: String

        val results = feature.executeTests(object : TestExecutor {
            override fun execute(request: HttpRequest): HttpResponse {
                if(request.method == "POST")
                    return HttpResponse(201, body = parsedJSONObject("""{"id": "xyzabc"}"""))
                else {
                    path = request.path!!
                    return HttpResponse(200, parsedJSONObject("""{"productid": "pqr123", "quantity": 10}"""))
                }
            }
        })

        assertThat(path).endsWith("/xyzabc")
        assertThat(results.success()).isTrue()
    }

    @Test
    fun `when the content types in header and response code match exactly then map them one to one in scenarios rather than exploding`() {
        val feature = OpenApiSpecification.fromYAML("""
            openapi: 3.0.3
            info:
              title: Product API
              version: '1.0.0'
              description: |
                This API allows you to create a new product. The POST /products endpoint 
                accepts a product name in both plain text and JSON formats, and responds 
                with the same formats.
              contact:
                name: API Support
                url: https://api.example.com/support
                email: support@example.com

            servers:
              - url: https://api.example.com/v1
                description: Production server
              - url: https://staging-api.example.com/v1
                description: Staging server
            tags:
              - name: create
            paths:
              /products:
                post:
                  summary: Create a new product
                  description: "temp"
                  tags:
                    - create
                  operationId: create-product
                  requestBody:
                    required: true
                    content:
                      text/plain:
                        schema:
                          type: string
                      application/json:
                        schema:
                          type: object
                          required:
                            - product_name
                          properties:
                            product_name:
                              type: string
                  responses:
                    '200':
                      description: Successfully created product
                      content:
                        text/plain:
                          schema:
                            type: string
                        application/json:
                          schema:
                            type: object
                            required:
                              - product_name
                            properties:
                              product_name:
                                type: string
                    '202':
                      description: Successfully created product
                      content:
                        application/json:
                          schema:
                            type: object
                            required:
                              - id
                            properties:
                              id:
                                type: string
        """.trimIndent(), "").toFeature()

        assertThat(feature.scenarios.size).isEqualTo(4)

        val requestResponsePairs = feature.scenarios.map {
            it.httpRequestPattern.headersPattern.contentType to it.httpResponsePattern.headersPattern.contentType
        }

        val expected = listOf(
            "text/plain" to "text/plain",
            "application/json" to "application/json",
            "text/plain" to "application/json",
            "application/json" to "application/json",
        )

        assertThat(requestResponsePairs).isEqualTo(expected)

    }

    @Test
    fun `should ignore inline examples when ignoreInlineExamples flag is set in specmatic config`() {
        val feature = OpenApiSpecification.fromYAML(
            """
                ---
                openapi: "3.0.1"
                info:
                  title: "Person API"
                  version: "1"
                paths:
                  /person:
                    post:
                      summary: "Get person by id"
                      requestBody:
                        required: true
                        content:
                          application/json:
                            schema:
                              required:
                              - age
                              properties:
                                age:
                                  description: age of the person
                                  type: number
                            examples:
                              SUCCESSFUL_API_CALL:
                                value:
                                  age: 10
                      responses:
                        200:
                          description: "Get person by id"
                          content:
                            text/plain:
                              schema:
                                type: string
                              examples:
                                SUCCESSFUL_API_CALL:
                                  value:
                                    age: "person data"
                """.trimIndent(), "",
            specmaticConfig = SpecmaticConfigV1V2Common(ignoreInlineExamples = true)
        ).toFeature()

        val results = feature.executeTests(object : TestExecutor {
            override fun execute(request: HttpRequest): HttpResponse {
                val jsonRequestBody = request.body as JSONObjectValue

                assertThat(jsonRequestBody.findFirstChildByPath("age")?.toStringLiteral()).isNotEqualTo("10")
                return HttpResponse(200, "person data")
            }
        })

        assertThat(results.testCount).isPositive()
        assertThat(results.success()).isTrue()
    }

    @Test
    fun `strict mode should retain only first example from first available 2xx response for tests when operation cannot contain a named request example`() {
        val spec = """
        ---
        openapi: "3.0.1"
        info:
          title: "Person API"
          version: "1"
        paths:
          /persons:
            get:
              summary: "Get all persons"
              responses:
                200:
                  description: "accepted without an example"
                201:
                  description: "all persons"
                  content:
                    text/plain:
                      schema:
                        type: "string"
                      examples:
                        SUCCESSFUL_API_CALL:
                          value: "all persons"
                        ANOTHER_SUCCESSFUL_API_CALL:
                          value: "another set of persons"
        """.trimIndent()
        val feature = OpenApiSpecification.fromYAML(spec, "", strictMode = true).toFeature()
        val responseWithoutExamples = feature.scenarios.single { it.status == 200 }
        val responseWithExamples = feature.scenarios.single { it.status == 201 }

        assertThat(responseWithoutExamples.examples).isEmpty()
        assertThat(responseWithExamples.examples.single().rows.map { it.name })
            .containsExactly("SUCCESSFUL_API_CALL")
    }

    @Test
    fun `strict mode should select first available 2xx response example in declaration order when operation cannot contain a named request example`() {
        val spec = """
            openapi: 3.0.3
            info:
              title: Declaration Order API
              version: 1.0.0
            paths:
              /result:
                get:
                  responses:
                    '201':
                      description: Created
                      content:
                        text/plain:
                          schema:
                            type: string
                          examples:
                            CREATED_FIRST:
                              value: first created response
                            CREATED_SECOND:
                              value: second created response
                    '200':
                      description: Success
                      content:
                        text/plain:
                          schema:
                            type: string
                          examples:
                            SUCCESS:
                              value: successful response
        """.trimIndent()

        val feature = OpenApiSpecification.fromYAML(spec, "", strictMode = true).toFeature()
        val firstDeclaredResponse = feature.scenarios.single { it.status == 201 }
        val laterDeclaredResponse = feature.scenarios.single { it.status == 200 }

        assertThat(firstDeclaredResponse.examples.single().rows.map { it.name })
            .containsExactly("CREATED_FIRST")
        assertThat(laterDeclaredResponse.examples).isEmpty()
    }

    @Test
    fun `strict mode should explain which inline example is selected when ignoring additional 2xx response examples`() {
        val path = "/customer"
        val spec = """
            openapi: 3.0.3
            info:
              title: Customer API
              version: 1.0.0
            paths:
              $path:
                get:
                  responses:
                    '201':
                      description: Created
                      content:
                        application/json:
                          schema:
                            type: string
                          examples:
                            SUCCESS_1:
                              value: success-1
                            SUCCESS_2:
                              value: success-2
                    '200':
                      description: Success
                      content:
                        application/json:
                          schema:
                            type: string
                          examples:
                            SUCCESS_3:
                              value: success-3
        """.trimIndent()

        val (output, _) = captureStandardOutput {
            OpenApiSpecification.fromYAML(spec, "", strictMode = true).toFeature()
        }

        assertThat(output).contains(
            unselected2xxResponseExampleWarning("SUCCESS_2", 201, "get", path, "SUCCESS_1", 201),
            unselected2xxResponseExampleWarning("SUCCESS_3", 200, "get", path, "SUCCESS_1", 201)
        )
    }

    @Test
    fun `strict mode should warn and ignore non-2xx response example when operation cannot contain a named request example`() {
        val path = "/health"
        val spec = """
            openapi: 3.0.3
            info:
              title: Health API
              version: 1.0.0
            paths:
              $path:
                get:
                  responses:
                    '200':
                      description: Healthy
                    '503':
                      description: Service unavailable
                      content:
                        application/json:
                          schema:
                            type: string
                          examples:
                            serviceUnavailable:
                              value: unavailable
        """.trimIndent()

        lateinit var feature: Feature
        val (output, _) = captureStandardOutput {
            feature = OpenApiSpecification.fromYAML(spec, "", strictMode = true).toFeature()
        }

        assertThat(output).contains(
            responseExampleWithoutRequestWarning("serviceUnavailable", 503, "get", path)
        )
        assertThat(feature.inlineNamedStubs).isEmpty()
        assertThat(feature.scenarios.single { it.status == 503 }.examples).isEmpty()
    }

    @Test
    fun `strict mode should create inline mock expectation from first 2xx response example when operation cannot contain a named request example`() {
        val spec = """
            openapi: 3.0.3
            info:
              title: Secured Ping API
              version: 1.0.0
            security:
              - apiKey: []
            paths:
              /ping:
                get:
                  responses:
                    '200':
                      description: Success without an example
                    '201':
                      description: Created
                      content:
                        text/plain:
                          schema:
                            type: string
                          examples:
                            PING:
                              value: success
                            ANOTHER_PING:
                              value: another success
            components:
              securitySchemes:
                apiKey:
                  type: apiKey
                  in: header
                  name: X-API-Key
        """.trimIndent()

        val feature = OpenApiSpecification.fromYAML(spec, "", strictMode = true).toFeature()
        val inlineStub = feature.inlineNamedStubs.single { it.name == "PING" }.stub

        assertThat(inlineStub.request.method).isEqualTo("GET")
        assertThat(inlineStub.request.path).isEqualTo("/ping")
        assertThat(inlineStub.request.headers).containsKey("X-API-Key")
        assertThat(inlineStub.response.status).isEqualTo(201)
        assertThat(inlineStub.response.body).isEqualTo(StringValue("success"))
        assertThat(feature.inlineNamedStubs.map { it.name }).containsExactly("PING")
        assertThat(feature.loadInlineExamplesAsStub()).hasSize(1)
    }

    @Test
    fun `strict mode should error when a parameter could contain the matching named request example`() {
        val spec = """
            openapi: 3.0.3
            info:
              title: Search API
              version: 1.0.0
            paths:
              /items:
                get:
                  parameters:
                    - name: pageToken
                      in: query
                      schema:
                        type: string
                  responses:
                    '200':
                      description: Items
                      content:
                        application/json:
                          schema:
                            type: array
                            items:
                              type: string
                          examples:
                            firstPage:
                              value: []
        """.trimIndent()

        val error = assertThrows<ContractException> {
            OpenApiSpecification.fromYAML(spec, "", strictMode = true).toFeature()
        }

        assertThat(error.message).isEqualTo(missingRequestExampleErrorMessage("firstPage"))
    }

    @Test
    fun `missing request example where request has one query param should generate only one test`() {
        val spec = """
        ---
        openapi: "3.0.1"
        info:
          title: "Person API"
          version: "1"
        paths:
          /persons:
            get:
              summary: "Get all persons"
              parameters:
                - in: query
                  name: id
                  schema:
                    type: string
              responses:
                200:
                  description: "all persons"
                  content:
                    text/plain:
                      schema:
                        type: "string"
                      examples:
                        SUCCESSFUL_API_CALL:
                          value: "all persons"
        """.trimIndent()
        val testCount =
            OpenApiSpecification.fromYAML(spec, "").toFeature().generateContractTests().toList().size
        assertThat(testCount).isEqualTo(1)
    }

    @Test
    fun `missing request example should generate still pick up the first valid 2xx response example`() {
        val spec = """
        ---
        openapi: "3.0.1"
        info:
          title: "Person API"
          version: "1"
        paths:
          /persons:
            get:
              summary: "Get all persons"
              parameters:
                - in: query
                  name: id
                  schema:
                    type: string
              responses:
                200:
                  description: "all persons"
                  content:
                    text/plain:
                      schema:
                        type: "string"
                      examples:
                        SUCCESSFUL_API_CALL:
                          value: "all persons"
                201:
                  description: "all persons"
                  content:
                    text/plain:
                      schema:
                        type: "string"
                      examples:
                        201_SUCCESSFUL_API_CALL:
                          value: "all persons"
        """.trimIndent()
        val feature = OpenApiSpecification.fromYAML(spec, "").toFeature()
        val name = feature.scenarios.find { it.httpResponsePattern.status == 200 }?.examples?.single()?.rows?.single()?.name
        assertThat(name).isEqualTo("SUCCESSFUL_API_CALL")
        val testCount = feature.scenarios.find { it.httpResponsePattern.status == 201 }?.examples?.size
        assertThat(testCount).isEqualTo(0)
    }

    @Test
    fun `should use the path parameter example for a no body response`() {
        val openAPI =
            """
---
openapi: 3.0.3
info:
  title: Example API
  description: An API with operations that have no response bodies or headers.
  version: 1.0.0
  contact:
    name: Jack
servers:
  - url: http://prod
tags:
  - name: mod
  - name: read
paths:
  /items/{itemId}:
    delete:
      summary: Delete an item
      operationId: deleteItem
      description: "Delete an item"
      tags:
        - mod
      parameters:
        - name: itemId
          in: path
          required: true
          description: ID of the item to delete
          schema:
            type: string
          examples:
            DELETE_ITEM:
              value: '123-to-be-deleted'
      responses:
        '204':
          description: No Content - The item was successfully deleted
""".trimIndent()

        val feature = OpenApiSpecification.fromYAML(openAPI, "").toFeature()

        val request = HttpRequest(
            "DELETE",
            "/items/123-to-be-deleted"
        )
        val response = HttpResponse(204, emptyMap())

        val stub: HttpStubData = feature.matchingStub(request, response)

        println(stub.requestType)

        assertThat(stub.requestType.method).isEqualTo("DELETE")
        assertThat(stub.response.status).isEqualTo(204)
    }

    @Test
    fun `should use all the path parameter examples for a no body response`() {
        val openAPI =
            """
---
openapi: 3.0.3
info:
  title: Example API
  description: An API with operations that have no response bodies or headers.
  version: 1.0.0
  contact:
    name: Jack
servers:
  - url: http://prod
tags:
  - name: mod
  - name: read
paths:
  /items/{itemId}:
    delete:
      summary: Delete an item
      operationId: deleteItem
      description: "Delete an item"
      tags:
        - mod
      parameters:
        - name: itemId
          in: path
          required: true
          description: ID of the item to delete
          schema:
            type: string
          examples:
            DELETE_ITEM:
              value: '123-to-be-deleted'
            DELETE_ANOTHER_ITEM:
              value: '456-to-be-deleted'
      responses:
        '204':
          description: No Content - The item was successfully deleted
        '203':
          description: No Content - 203
""".trimIndent()

        val feature = OpenApiSpecification.fromYAML(openAPI, "").toFeature()

        fun createAndAssertStub(request: HttpRequest, response: HttpResponse, expectedMethod: String, expectedStatus: Int) {
            val stub: HttpStubData = feature.matchingStub(request, response)

            println(stub.requestType)

            assertThat(stub.requestType.method).isEqualTo(expectedMethod)
            assertThat(stub.response.status).isEqualTo(expectedStatus)
        }

        val request1 = HttpRequest("DELETE", "/items/123-to-be-deleted")
        val response1 = HttpResponse(203, emptyMap())
        createAndAssertStub(request1, response1, "DELETE", 203)

        val request2 = HttpRequest("DELETE", "/items/456-to-be-deleted")
        val response2 = HttpResponse(203, emptyMap())
        createAndAssertStub(request2, response2, "DELETE", 203)
    }

    @Test
    fun `should respond with the first no body status given a stubbed request and it should have the specmatic random header`() {
        val openAPI =
            """
---
openapi: 3.0.3
info:
  title: Example API
  description: An API with operations that have no response bodies or headers.
  version: 1.0.0
  contact:
    name: Jack
servers:
  - url: http://prod
tags:
  - name: mod
  - name: read
paths:
  /items/{itemId}:
    delete:
      summary: Delete an item
      operationId: deleteItem
      description: "Delete an item"
      tags:
        - mod
      parameters:
        - name: itemId
          in: path
          required: true
          description: ID of the item to delete
          schema:
            type: string
          examples:
            DELETE_ITEM:
              value: '123-to-be-deleted'
            DELETE_ANOTHER_ITEM:
              value: '456-to-be-deleted'
      responses:
        '204':
          description: No Content - The item was successfully deleted
        '203':
          description: No Content - 203
""".trimIndent()

        val feature = OpenApiSpecification.fromYAML(openAPI, "").toFeature()

        HttpStub(feature, port = testPort()).use { stub ->
            stub.client.execute(HttpRequest("DELETE", "/items/123-to-be-deleted")).also { response ->
                assertThat(response.status).isEqualTo(203)
                assertThat(response.headers).doesNotContainEntry(SPECMATIC_TYPE_HEADER, "random")
            }

            stub.client.execute(HttpRequest("DELETE", "/items/456-to-be-deleted")).also { response ->
                assertThat(response.status).isEqualTo(203)
                assertThat(response.headers).doesNotContainEntry(SPECMATIC_TYPE_HEADER, "random")
            }
        }
    }

    @Test
    fun `example of no-body response should execute as test`() {
        val openAPI =
            """
---
openapi: 3.0.3
info:
  title: Example API
  description: An API with operations that have no response bodies or headers.
  version: 1.0.0
  contact:
    name: Jack
servers:
  - url: http://prod
tags:
  - name: mod
  - name: read
paths:
  /items/{itemId}:
    delete:
      summary: Delete an item
      operationId: deleteItem
      description: "Delete an item"
      tags:
        - mod
      parameters:
        - name: itemId
          in: path
          required: true
          description: ID of the item to delete
          schema:
            type: string
          examples:
            DELETE_ITEM:
              value: '123-to-be-deleted'
            DELETE_ANOTHER_ITEM:
              value: '456-to-be-deleted'
      responses:
        '204':
          description: No Content - The item was successfully deleted
        '203':
          description: No Content - 203
""".trimIndent()

        val feature = OpenApiSpecification.fromYAML(openAPI, "").toFeature()

        val results = feature.executeTests(object : TestExecutor {
            override fun execute(request: HttpRequest): HttpResponse {
                return if(request.path!!.contains("deleted"))
                    HttpResponse(203, NoBodyValue)
                else
                    HttpResponse(204, NoBodyValue)
            }
        })

        assertThat(results.success()).withFailMessage(results.report()).isTrue()
    }

    @Test
    fun `should use the path parameter example for a no body 304 response`() {
        val openAPI =
            """
---
openapi: 3.0.3
info:
  title: Example API
  description: An API with operations that have no response bodies or headers.
  version: 1.0.0
  contact:
    name: Jack
servers:
  - url: http://prod
tags:
  - name: mod
  - name: read
paths:
  /items/{itemId}:
    delete:
      summary: Delete an item
      operationId: deleteItem
      description: "Delete an item"
      tags:
        - mod
      parameters:
        - name: itemId
          in: path
          required: true
          description: ID of the item to delete
          schema:
            type: string
          examples:
            DELETE_ITEM:
              value: '123-to-be-deleted'
      responses:
        '304':
          description: No Content - The item was successfully deleted
""".trimIndent()

        val feature = OpenApiSpecification.fromYAML(openAPI, "").toFeature()

        val request = HttpRequest(
            "DELETE",
            "/items/123-to-be-deleted"
        )
        val response = HttpResponse(304, emptyMap())

        val stub: HttpStubData = feature.matchingStub(request, response)

        println(stub.requestType)

        assertThat(stub.requestType.method).isEqualTo("DELETE")
        assertThat(stub.response.status).isEqualTo(304)
    }

    @Test
    fun `should use the given response example if there is no request body or params present as part of the request`() {
        val openAPI =
            """
---
openapi: 3.0.3
info:
  title: example api
  description: an api with operations that have no response bodies or headers.
  version: 1.0.0
  contact:
    name: jack
servers:
  - url: http://prod
tags:
  - name: mod
  - name: read
paths:
  /ping:
    get:
      summary: Just ping to see if the service responds
      operationId: ping
      description: "Ping"
      tags:
        - mod
      responses:
        '200':
          description: Success
          content:
            text/plain:
              schema:
                type: string
              examples:
                PING:
                  value: success
""".trimIndent()

        val feature = OpenApiSpecification.fromYAML(openAPI, "").toFeature()

        val request = HttpRequest(
            "GET",
            "/ping"
        )
        val response = HttpResponse(200, emptyMap(), StringValue("success"))

        val stub: HttpStubData = feature.matchingStub(request, response)

        println(stub.requestType)

        assertThat(stub.requestType.method).isEqualTo("GET")
        assertThat(stub.response.status).isEqualTo(200)
        assertThat(stub.response.body).isInstanceOf(StringValue::class.java)
        val responseBody = stub.response.body as StringValue
        assertThat(responseBody.string).isEqualTo("success")
    }

    @Nested
    inner class NegativeScenariosForQueryParams {
        @Test
        fun `should generate the negative scenarios where the mandatory keys are missing`() {
            val spec = """
                ---
                openapi: "3.0.1"
                info:
                  title: "Person API"
                  version: "1"
                paths:
                  /persons:
                    get:
                      parameters:
                        - in: query
                          name: id
                          schema:
                            type: string
                          required: true
                        - in: query
                          name: name 
                          schema:
                            type: string
                          required: false
                        - in: query
                          name: age
                          schema:
                            type: string
                          required: true
                      responses:
                        200:
                          content:
                            text/plain:
                              schema:
                                type: "string"
            """.trimIndent()

            val feature = OpenApiSpecification.fromYAML(spec, "").toFeature()
            val tests = feature.negativeTestScenarios().toList()
            val firstScenario = tests.first().second.value
            val secondScenario = tests.last().second.value

            assertThat(tests.size).isEqualTo(2)

            val firstScenarioAsTest = ScenarioAsTest(
                scenario = firstScenario,
                feature = feature,
                originalScenario = firstScenario,
                flagsBased = DefaultStrategies,
                protocol = SpecmaticProtocol.HTTP, specType = SpecType.OPENAPI
            )
            val secondScenarioAsTest = ScenarioAsTest(
                scenario = secondScenario,
                feature = feature,
                originalScenario = secondScenario,
                flagsBased = DefaultStrategies,
                protocol = SpecmaticProtocol.HTTP, specType = SpecType.OPENAPI
            )

            firstScenarioAsTest.runTest(object: TestExecutor {
                override fun execute(request: HttpRequest): HttpResponse {
                    assertThat(request.queryParams.keys.toList()).contains("age").doesNotContain("id")
                    return HttpResponse.OK
                }
            })
            secondScenarioAsTest.runTest(object: TestExecutor {
                override fun execute(request: HttpRequest): HttpResponse {
                    assertThat(request.queryParams.keys.toList()).contains("id").doesNotContain("age")
                    return HttpResponse.OK
                }
            })

            assertThat(firstScenario.testDescription()).isEqualTo("Scenario: GET /persons -> 4xx with a request where REQUEST.PARAMETERS.QUERY contains the params 'name', 'age' AND id which is a mandatory query param, is not sent")
            assertThat(secondScenario.testDescription()).isEqualTo("Scenario: GET /persons -> 4xx with a request where REQUEST.PARAMETERS.QUERY contains the params 'id', 'name' AND age which is a mandatory query param, is not sent")
        }

        @Test
        fun `should generate the negative scenario where the mandatory keys of array based query params are missing`() {
            val spec = """
                    ---
                    openapi: "3.0.1"
                    info:
                      title: "Array Param API"
                      version: "1"
                    paths:
                      /items:
                        get:
                          parameters:
                            - in: query
                              name: ids
                              schema:
                                type: array
                                items:
                                  type: string
                              required: true
                            - in: query
                              name: category 
                              schema:
                                type: string
                              required: false
                          responses:
                            200:
                              content:
                                text/plain:
                                  schema:
                                    type: "string"
            """.trimIndent()

            val feature = OpenApiSpecification.fromYAML(spec, "").toFeature()
            val tests = feature.negativeTestScenarios().toList()

            assertThat(tests.size).isEqualTo(1)

            val firstScenario = tests.first().second.value
            val firstScenarioAsTest = ScenarioAsTest(
                scenario = firstScenario,
                feature = feature,
                originalScenario = firstScenario,
                flagsBased = DefaultStrategies,
                protocol = SpecmaticProtocol.HTTP, specType = SpecType.OPENAPI
            )
            firstScenarioAsTest.runTest(object: TestExecutor {
                override fun execute(request: HttpRequest): HttpResponse {
                    assertThat(request.queryParams.keys).doesNotContain("ids")
                    return HttpResponse.OK
                }
            })

            assertThat(firstScenario.testDescription()).isEqualTo("Scenario: GET /items -> 4xx with a request where REQUEST.PARAMETERS.QUERY contains the param 'category' AND ids which is a mandatory query param, is not sent")
        }

        @Test
        fun `should generate the negative scenarios where the mandatory keys are missing even if example is present`() {
            val spec = """
                ---
                openapi: "3.0.1"
                info:
                  title: "Person API"
                  version: "1"
                paths:
                  /persons:
                    get:
                      parameters:
                        - in: query
                          name: id
                          schema:
                            type: string
                          required: true
                          examples:
                            EXAMPLE:  
                              value: "id" 
                        - in: query
                          name: name 
                          schema:
                            type: string
                          required: false
                          examples:
                            EXAMPLE:  
                              value: "name" 
                        - in: query
                          name: age
                          schema:
                            type: string
                          required: true
                          examples:
                            EXAMPLE:  
                              value: "age" 
                      responses:
                        200:
                          content:
                            text/plain:
                              schema:
                                type: "string"
                              examples:
                                EXAMPLE:  
                                  value: "response" 

            """.trimIndent()

            val feature = OpenApiSpecification.fromYAML(spec, "").toFeature()
            val tests = feature.negativeTestScenarios().toList()

            assertThat(tests.size).isEqualTo(2)

            val firstScenario = tests.first().second.value
            val secondScenario = tests.last().second.value
            val firstScenarioAsTest = ScenarioAsTest(
                scenario = firstScenario,
                feature = feature,
                originalScenario = firstScenario,
                flagsBased = DefaultStrategies,
                protocol = SpecmaticProtocol.HTTP, specType = SpecType.OPENAPI
            )
            val secondScenarioAsTest = ScenarioAsTest(
                scenario = secondScenario,
                feature = feature,
                originalScenario = secondScenario,
                flagsBased = DefaultStrategies,
                protocol = SpecmaticProtocol.HTTP, specType = SpecType.OPENAPI
            )
            firstScenarioAsTest.runTest(object: TestExecutor {
                override fun execute(request: HttpRequest): HttpResponse {
                    assertThat(request.queryParams.keys.toList()).contains("age").doesNotContain("id")
                    return HttpResponse.OK
                }
            })
            secondScenarioAsTest.runTest(object: TestExecutor {
                override fun execute(request: HttpRequest): HttpResponse {
                    assertThat(request.queryParams.keys.toList()).contains("id").doesNotContain("age")
                    return HttpResponse.OK
                }
            })

            assertThat(firstScenario.testDescription()).isEqualTo("Scenario: GET /persons -> 4xx with the request from the example 'EXAMPLE' where REQUEST.PARAMETERS.QUERY contains the params 'name', 'age' AND id which is a mandatory query param, is not sent")
            assertThat(secondScenario.testDescription()).isEqualTo("Scenario: GET /persons -> 4xx with the request from the example 'EXAMPLE' where REQUEST.PARAMETERS.QUERY contains the params 'id', 'name' AND age which is a mandatory query param, is not sent")
        }

    }

    @Nested
    inner class NegativeScenariosForHeaders {
        @Test
        fun `should generate the negative scenarios where the mandatory headers are missing`() {
            val spec = """
                ---
                openapi: "3.0.1"
                info:
                  title: "Person API"
                  version: "1"
                paths:
                  /persons:
                    get:
                      parameters:
                        - in: header
                          name: X-Required-Header
                          schema:
                            type: string
                          required: true
                        - in: header
                          name: X-Optional-Header
                          schema:
                            type: string
                          required: false
                        - in: header
                          name: X-Another-Required-Header
                          schema:
                            type: string
                          required: true
                      responses:
                        200:
                          content:
                            text/plain:
                              schema:
                                type: "string"
            """.trimIndent()

            val feature = OpenApiSpecification.fromYAML(spec, "").toFeature()
            val tests = feature.negativeTestScenarios().toList()

            assertThat(tests.size).isEqualTo(2)

            val firstScenario = tests.first().second.value
            val secondScenario = tests.last().second.value
            val firstScenarioAsTest = ScenarioAsTest(
                scenario = firstScenario,
                feature = feature,
                originalScenario = firstScenario,
                flagsBased = DefaultStrategies,
                protocol = SpecmaticProtocol.HTTP, specType = SpecType.OPENAPI
            )
            val secondScenarioAsTest = ScenarioAsTest(
                scenario = secondScenario,
                feature = feature,
                originalScenario = secondScenario,
                flagsBased = DefaultStrategies,
                protocol = SpecmaticProtocol.HTTP, specType = SpecType.OPENAPI
            )

            firstScenarioAsTest.runTest(object: TestExecutor {
                override fun execute(request: HttpRequest): HttpResponse {
                    assertThat(request.headers.keys.toList())
                        .doesNotContain("X-Required-Header")
                        .contains("X-Another-Required-Header")
                    return HttpResponse.OK
                }
            })

            secondScenarioAsTest.runTest(object: TestExecutor {
                override fun execute(request: HttpRequest): HttpResponse {
                    assertThat(request.headers.keys.toList())
                        .contains("X-Required-Header")
                        .doesNotContain("X-Another-Required-Header")
                    return HttpResponse.OK
                }
            })

            assertThat(firstScenario.testDescription()).isEqualTo("Scenario: GET /persons -> 4xx with a request where REQUEST.PARAMETERS.HEADER contains the headers 'X-Optional-Header', 'X-Another-Required-Header' AND X-Required-Header which is a mandatory header, is not sent")
            assertThat(secondScenario.testDescription()).isEqualTo("Scenario: GET /persons -> 4xx with a request where REQUEST.PARAMETERS.HEADER contains the headers 'X-Required-Header', 'X-Optional-Header' AND X-Another-Required-Header which is a mandatory header, is not sent")
        }

        @Test
        fun `should generate the negative scenarios where the mandatory headers are missing even if example is present`() {
            val spec = """
                ---
                openapi: "3.0.1"
                info:
                  title: "Person API"
                  version: "1"
                paths:
                  /persons:
                    get:
                      parameters:
                        - in: header
                          name: X-Required-Header
                          schema:
                            type: string
                          required: true
                        - in: header
                          name: X-Optional-Header
                          schema:
                            type: string
                          required: false
                          examples:
                            EXAMPLE:  
                              value: "optional-value" 
                        - in: header
                          name: X-Another-Required-Header
                          schema:
                            type: string
                          required: true
                          examples:
                            EXAMPLE: 
                              value: "another-required-value"
                      responses:
                        200:
                          content:
                            text/plain:
                              schema:
                                type: "string"
                        400:
                          content:
                            text/plain:
                              schema:
                                type: "string"
                              examples:
                                EXAMPLE:
                                  value: "This is an error response"
            """.trimIndent()

            val feature = OpenApiSpecification.fromYAML(spec, "").toFeature()
            val tests = feature.negativeTestScenarios().toList()

            assertThat(tests.size).isEqualTo(2)

            val firstScenario = tests.first().second.value
            val secondScenario = tests.last().second.value
            val firstScenarioAsTest = ScenarioAsTest(
                scenario = firstScenario,
                feature = feature,
                originalScenario = firstScenario,
                flagsBased = DefaultStrategies,
                protocol = SpecmaticProtocol.HTTP, specType = SpecType.OPENAPI
            )
            val secondScenarioAsTest = ScenarioAsTest(
                scenario = secondScenario,
                feature = feature,
                originalScenario = secondScenario,
                flagsBased = DefaultStrategies,
                protocol = SpecmaticProtocol.HTTP, specType = SpecType.OPENAPI
            )

            firstScenarioAsTest.runTest(object: TestExecutor {
                override fun execute(request: HttpRequest): HttpResponse {
                    assertThat(request.headers.keys.toList())
                        .doesNotContain("X-Required-Header")
                        .contains("X-Another-Required-Header")
                    return HttpResponse.OK
                }
            })

            secondScenarioAsTest.runTest(object: TestExecutor {
                override fun execute(request: HttpRequest): HttpResponse {
                    assertThat(request.headers.keys.toList())
                        .contains("X-Required-Header")
                        .doesNotContain("X-Another-Required-Header")
                    return HttpResponse.OK
                }
            })
            assertThat(firstScenario.testDescription()).isEqualTo("Scenario: GET /persons -> 4xx with a request where REQUEST.PARAMETERS.HEADER contains the headers 'X-Optional-Header', 'X-Another-Required-Header' AND X-Required-Header which is a mandatory header, is not sent")
            assertThat(secondScenario.testDescription()).isEqualTo("Scenario: GET /persons -> 4xx with a request where REQUEST.PARAMETERS.HEADER contains the headers 'X-Required-Header', 'X-Optional-Header' AND X-Another-Required-Header which is a mandatory header, is not sent")
        }
    }

    @Test
    fun `workflow values should not used in negative tests`() {
        val baseDir = "src/test/resources/openapi/spec_with_workflow_config"
        val openApiFilePath = "$baseDir/spec.yaml"
        val specmaticConfig = loadSpecmaticConfig("$baseDir/specmatic.yaml")
        val feature = OpenApiSpecification
            .fromFile(openApiFilePath, specmaticConfig)
            .toFeature()
            .enableGenerativeTesting()


        class NegativeGETTestData(val actualId: Int, val idInRequest: String) {
            override fun toString(): String {
                return "actualId: $actualId, idInRequest: $idInRequest"
            }
        }

        val negativesSeenOfGET: MutableList<NegativeGETTestData> = mutableListOf()

        feature.executeTests(object : TestExecutor {
            var isNegative: Boolean = true
            val id: Int = 10

            override fun execute(request: HttpRequest): HttpResponse {
                if(isNegative) {
                    if(request.method == "GET")
                        negativesSeenOfGET.add(NegativeGETTestData(id, request.path!!.split("/").last()))

                    return HttpResponse(400, "failed")
                } else {
                    return if(request.method == "POST") {
                        HttpResponse(201, parsedJSONObject("""{"id": $id}"""))
                    } else {
                        HttpResponse(200, parsedJSONObject("""{"productId": "pqr", "quantity": 10}"""))
                    }
                }
            }

            override fun preExecuteScenario(scenario: Scenario, request: HttpRequest) {
                isNegative = scenario.isNegative
            }
        })

        assertThat(negativesSeenOfGET).isNotEmpty()
        assertThat(negativesSeenOfGET).allSatisfy {
            assertThat(it.actualId.toString()).isNotEqualTo(it.idInRequest)
        }

    }

    @Test
    fun `should mark the properties as required within the resolved allOf schema using an Any type via overlay`() {
        val specContent = """
            openapi: 3.0.3
            info:
              title: Product API
              version: 1.0.0
            paths:
              /products/{productId}:
                get:
                  summary: Retrieve a product by its ID
                  description: Retrieve details of a product using its unique identifier.
                  parameters:
                    - name: productId
                      in: path
                      required: true
                      schema:
                        type: string
                      description: The unique identifier of the product to retrieve
                  responses:
                    '200':
                      description: Product retrieved successfully
                      content:
                        application/json:
                          schema:
                            ${'$'}ref: '#/components/schemas/Product'
                    '404':
                      description: Product not found
            components:
              schemas:
                BaseProduct:
                  type: object
                  properties:
                    '@type':
                      type: string
                      description: Type of the product
                    description:
                      type: string
                      description: Detailed description of the product
                    href:
                      type: string
                      format: uri
                      description: URL to access the product details
                    id:
                      type: string
                      description: Unique identifier for the product
                    price:
                      type: number
                      format: float
                      description: Price of the product
                    category:
                      type: string
                      description: Category of the product
                Product:
                  allOf:
                    - ${'$'}ref: '#/components/schemas/BaseProduct'
                    - type: object
                      properties:
                        name:
                          type: string
                          description: Name of the product
                        status:
                          type: string
                          description: Availability status of the product
                          enum: [available, out_of_stock, discontinued]
        """.trimIndent()

        val overlayContent = """
            overlay: 1.0.0
            actions:
            - target: ${'$'}.components.schemas
              update:
                AnyValue: {}
            - target: ${'$'}.components.schemas.Product.allOf
              update:
                type: object
                required:
                - '@type'
                - description
                - id
                properties:
                  '@type':
                    type: '#/components/schemas/AnyValue'
                  description:
                    type: '#/components/schemas/AnyValue'
                  id:
                    type: '#/components/schemas/AnyValue'
        """.trimIndent()


        val feature = OpenApiSpecification.fromYAML(
            specContent,
            "",
            overlayContent = overlayContent
        ).toFeature()
        val scenario = feature.scenarios.first { it.isA2xxScenario() }

        val resolvedBodyPattern = resolvedHop(
            scenario.httpResponsePattern.body,
            scenario.resolver
        ) as JSONObjectPattern

        assertThat(resolvedBodyPattern.pattern.containsKey("@type"))
        assertThat(resolvedBodyPattern.pattern.keys).doesNotContain("@type?")

        assertThat(resolvedBodyPattern.pattern.containsKey("description"))
        assertThat(resolvedBodyPattern.pattern.keys).doesNotContain("description?")

        assertThat(resolvedBodyPattern.pattern.containsKey("id"))
        assertThat(resolvedBodyPattern.pattern.keys).doesNotContain("id?")
    }

    @Test
    fun `should preserve inherited discriminator alternatives and required response fields through allOf`() {
        val specFile = "src/test/resources/openapi/vehicle_deep_allof.yaml"

        val feature = OpenApiSpecification.fromFile(specFile).toFeature()

        assertThat(feature.scenarios).allSatisfy { scenario ->
            val responseBodyPattern = resolvedHop(scenario.httpResponsePattern.body, scenario.resolver).let {
                if (it is ListPattern) resolvedHop(it.pattern, scenario.resolver) else it
            }
            assertThat(responseBodyPattern).isInstanceOf(AnyPattern::class.java)
            val responseAlternatives = responseBodyPattern as AnyPattern
            assertThat(responseAlternatives.discriminator?.values).containsExactlyInAnyOrder("car", "truck")
            assertThat(responseAlternatives.pattern).hasSize(2).allSatisfy { alternative ->
                val objectPattern = resolvedHop(alternative, scenario.resolver) as JSONObjectPattern
                assertThat(objectPattern.pattern).containsKey("id").doesNotContainKey("id?")
            }

            if (scenario.httpRequestPattern.body !is NoBodyPattern) {
                val requestPattern = resolvedHop(scenario.httpRequestPattern.body, scenario.resolver) as AnyPattern
                assertThat(requestPattern.discriminator?.values).containsExactlyInAnyOrder("car", "truck")
                assertThat(requestPattern.pattern).hasSize(2).allSatisfy { alternative ->
                    val objectPattern = resolvedHop(alternative, scenario.resolver) as JSONObjectPattern
                    if (scenario.method == "PATCH")
                        assertThat(objectPattern.pattern).containsKey("id").doesNotContainKey("id?")
                    else
                        assertThat(objectPattern.pattern).containsKey("id?").doesNotContainKey("id")
                }
            }
        }
    }

    @Test
    fun `should apply top-level required fields to properties in resolved allOf schema`() {
        val specContent = """
        openapi: 3.0.3
        info:
          title: Products API
          description: API for managing products
          version: 1.0.0
        paths:
          /products:
            get:
              responses:
                '200':
                  description: A list of products
                  content:
                    application/json:
                      schema:
                        type: array
                        items:
                          ${'$'}ref: '#/components/schemas/ProductRes'
            post:
              requestBody:
                required: true
                content:
                  application/json:
                    schema:
                      ${'$'}ref: '#/components/schemas/ProductRes'
              responses:
                '201':
                  description: Successfully created a products
                  content:
                    application/json:
                      schema:
                        ${'$'}ref: '#/components/schemas/ProductRes'
        components:
          schemas:
            Product:
              type: object
              properties:
                id:
                  type: string
                description:
                  type: string
                type:
                  type: string
                createdAt:
                  type: string
                  format: date-time
              required:
                - type
            ProductRes:
              type: object
              allOf:
                - ${'$'}ref: '#/components/schemas/Product'
              required:
                - id
                - description
        """.trimIndent()
        val feature = OpenApiSpecification.fromYAML(specContent, "").toFeature()

        assertThat(feature.scenarios).allSatisfy { scenario ->
            val responsePattern = resolvedHop(scenario.httpResponsePattern.body, scenario.resolver)

            val requestBodyPattern = resolvedHop(scenario.httpRequestPattern.body, scenario.resolver) as? JSONObjectPattern
            val responseBodyPattern = when (responsePattern) {
                is JSONObjectPattern -> responsePattern
                is ListPattern -> resolvedHop(responsePattern.pattern, scenario.resolver) as JSONObjectPattern
                else -> throw IllegalArgumentException("Unexpected response pattern")
            }

            if (requestBodyPattern != null) {
                assertThat(requestBodyPattern.pattern).containsKey("type").doesNotContainKey("type?")
                assertThat(requestBodyPattern.pattern).containsKey("id").doesNotContainKey("id?")
                assertThat(requestBodyPattern.pattern).containsKey("description").doesNotContainKey("description?")
                assertThat(requestBodyPattern.pattern).containsKey("createdAt?").doesNotContainKey("createdAt")
            }

            assertThat(responseBodyPattern.pattern).containsKey("type").doesNotContainKey("type?")
            assertThat(responseBodyPattern.pattern).containsKey("id").doesNotContainKey("id?")
            assertThat(responseBodyPattern.pattern).containsKey("description").doesNotContainKey("description?")
            assertThat(responseBodyPattern.pattern).containsKey("createdAt?").doesNotContainKey("createdAt")
        }
    }

    @Test
    fun `should not propagate top-level required fields into nested schemas in allOf`() {
        val specContent = """
        openapi: 3.0.3
        info:
          title: Products API
          description: API for managing products
          version: 1.0.0
        paths:
          /products:
            get:
              responses:
                '200':
                  description: A list of products
                  content:
                    application/json:
                      schema:
                        type: array
                        items:
                          ${'$'}ref: '#/components/schemas/ProductRes'
            post:
              requestBody:
                required: true
                content:
                  application/json:
                    schema:
                      ${'$'}ref: '#/components/schemas/ProductRes'
              responses:
                '201':
                  description: Successfully created a products
                  content:
                    application/json:
                      schema:
                        ${'$'}ref: '#/components/schemas/ProductRes'
        components:
          schemas:
            Product:
              type: object
              properties:
                id:
                  type: string
                description:
                  type: string
                type:
                  type: string
                createdAt:
                  type: string
                  format: date-time
                buyer:
                  ${'$'}ref: '#/components/schemas/Buyer'
              required:
                - type
            ProductRes:
              allOf:
                - ${'$'}ref: '#/components/schemas/Product'
              required:
                - id
                - description
                - name
            Buyer:
              type: object
              properties:
                name:
                  type: string
                email:
                  type: string
        """.trimIndent()
        val feature = OpenApiSpecification.fromYAML(specContent, "").toFeature()

        assertThat(feature.scenarios).allSatisfy { scenario ->
            val responsePattern = resolvedHop(scenario.httpResponsePattern.body, scenario.resolver)
            val resolvedBodyPattern = when (responsePattern) {
                is JSONObjectPattern -> responsePattern
                is ListPattern -> resolvedHop(responsePattern.pattern, scenario.resolver) as JSONObjectPattern
                else -> throw IllegalArgumentException("Unexpected response pattern")
            }

            assertThat(resolvedBodyPattern.pattern).containsKey("type").doesNotContainKey("type?")
            assertThat(resolvedBodyPattern.pattern).containsKey("id").doesNotContainKey("id?")
            assertThat(resolvedBodyPattern.pattern).containsKey("description").doesNotContainKey("description?")

            assertThat(resolvedBodyPattern.pattern).containsKey("createdAt?").doesNotContainKey("createdAt")
            assertThat(resolvedBodyPattern.pattern).containsKey("buyer?").doesNotContainKey("buyer")

            val assignedToPattern = resolvedHop(resolvedBodyPattern.pattern["buyer?"]!!, scenario.resolver) as JSONObjectPattern
            assertThat(assignedToPattern.pattern).containsKey("name?").doesNotContainKey("name")
            assertThat(assignedToPattern.pattern).containsKey("email?").doesNotContainKey("email")
        }
    }

    @Test
    fun `should include unreferenced or indirectly referenced schema patterns`() {
        val specContent = """
        openapi: 3.0.3
        info:
          title: Products API
          version: 1.0.0
        paths:
          /products:
            get:
              responses:
                '200':
                  description: Successful response
                  content:
                    application/json:
                      schema:
                        type: array
                        items:
                          ${'$'}ref: '#/components/schemas/ExtendedDetails'
        components:
          schemas:
            User:
              type: object
              properties:
                name:
                  type: string
            ExtendedDetails:
              allOf:
                - ${'$'}ref: '#/components/schemas/BaseDetails'
                - ${'$'}ref: '#/components/schemas/User'
            BaseDetails:
              type: object
              properties:
                id:
                  type: string
                email:
                  type: string
              required:
                - id
            Address:
              type: object
              properties:
                street:
                  type: string
                city:
                  type: string
        """.trimIndent()
        val feature = OpenApiSpecification.fromYAML(specContent, "").toFeature()
        val directlyNonReferencedPatterns = listOf("(BaseDetails)", "(User)", "(Address)")

        assertThat(feature.scenarios).allSatisfy { scenario ->
            directlyNonReferencedPatterns.forEach {
                assertThat(scenario.patterns).containsKey(it)
                assertThat(scenario.resolver.newPatterns).containsKey(it)
            }
        }
    }

    @Test
    fun `should not require discriminator mappings when datatype value in propertyName field is the same as schema name in oneOf schema`() {
        val specContent = """
        openapi: 3.0.0
        info:
          title: Object API
          version: "2.0"
        paths:
          /sample:
            post:
              summary: Create a sample object
              requestBody:
                required: true
                content:
                  application/json:
                    schema:
                      ${'$'}ref: '#/components/schemas/sampleObject'
              responses:
                '201':
                  description: Created
                  content:
                    application/json:
                      schema:
                        type: string
        components:
          schemas:
            sampleObject:
              type: object
              oneOf:
                - ${'$'}ref: '#/components/schemas/simpleObject'
                - ${'$'}ref: '#/components/schemas/complexObject'
              discriminator:
                propertyName: objectType
            simpleObject:
              type: object
              required:
                - objectType
                - property1
              properties:
                objectType:
                  type: string
                property1:
                  type: string
            complexObject:
              type: object
              required:
                - objectType
                - property2
              properties:
                objectType:
                  type: string
                property2:
                  type: string
        """.trimIndent()
        val apiSpec = OpenApiSpecification.fromYAML(specContent, "")
        val feature = apiSpec.toFeature()
        val scenario = feature.scenarios.first()
        val resolver = scenario.resolver
        val requestBodyPattern = resolvedHop(scenario.httpRequestPattern.body, resolver)

        assertThat(requestBodyPattern).isInstanceOf(AnyPattern::class.java)
        (requestBodyPattern as AnyPattern).let {
      val discriminator = it.discriminator ?: fail("Expected discriminator")
      assertThat(discriminator.values).isEqualTo(setOf("simpleObject", "complexObject"))
      assertThat(discriminator.property).isEqualTo("objectType")
      assertThat(discriminator.mapping).isEqualTo(
                mapOf(
                    "simpleObject" to "#/components/schemas/simpleObject",
                    "complexObject" to "#/components/schemas/complexObject"
                )
            )
        }
    }

    @Test
    fun `implied discriminator mappings should not override user defined discriminator mappings in oneOf schema`() {
        val specContent = """
        openapi: 3.0.0
        info:
          title: Object API
          version: "2.0"
        paths:
          /sample:
            post:
              summary: Create a sample object
              requestBody:
                required: true
                content:
                  application/json:
                    schema:
                      ${'$'}ref: '#/components/schemas/sampleObject'
              responses:
                '201':
                  description: Created
                  content:
                    application/json:
                      schema:
                        type: string
        components:
          schemas:
            sampleObject:
              type: object
              oneOf:
                - ${'$'}ref: '#/components/schemas/simpleObject'
                - ${'$'}ref: '#/components/schemas/complexObject'
              discriminator:
                propertyName: objectType
                mapping:
                  simple: "#/components/schemas/simpleObject"
            simpleObject:
              type: object
              required:
                - objectType
                - property1
              properties:
                objectType:
                  type: string
                property1:
                  type: string
            complexObject:
              type: object
              required:
                - objectType
                - property2
              properties:
                objectType:
                  type: string
                property2:
                  type: string
        """.trimIndent()
        val apiSpec = OpenApiSpecification.fromYAML(specContent, "")
        val feature = apiSpec.toFeature()
        val scenario = feature.scenarios.first()
        val resolver = scenario.resolver
        val requestBodyPattern = resolvedHop(scenario.httpRequestPattern.body, resolver)

        assertThat(requestBodyPattern).isInstanceOf(AnyPattern::class.java)
        (requestBodyPattern as AnyPattern).let {
      val discriminator = it.discriminator ?: fail("Expected discriminator")
      assertThat(discriminator.values).isEqualTo(setOf("simple", "complexObject"))
      assertThat(discriminator.property).isEqualTo("objectType")
      assertThat(discriminator.mapping).isEqualTo(
                mapOf(
                    "simple" to "#/components/schemas/simpleObject",
                    "complexObject" to "#/components/schemas/complexObject"
                )
            )
        }
    }

    @Test
    fun `operations should inherit global security schemas when operation level security schemas are not defined`() {
        val specContent = """
        openapi: '3.0.3'
        info:
          title: Security API
          version: '1.0'
        paths:
          /security:
            get:
              responses:
                '200':
                  description: OK
        components:
          securitySchemes:
            bearerAuth:
              type: http
              scheme: bearer
        security:
          - bearerAuth: []
        """.trimIndent()
        val feature = OpenApiSpecification.fromYAML(specContent, "").toFeature()
        val secureScenario = feature.scenarios.first { it.path == "/security" }

        assertThat(secureScenario.httpRequestPattern.securitySchemes)
            .hasOnlyElementsOfType(BearerSecurityScheme::class.java)
            .hasSize(1)
    }

    @Test
    fun `operation level security schemas should override global level security schemas`() {
        val specContent = """
        openapi: '3.0.3'
        info:
          title: Security API
          version: '1.0'
        paths:
          /no-security:
            get:
              security: []
              responses:
                '200':
                  description: OK
        components:
          securitySchemes:
            bearerAuth:
              type: http
              scheme: bearer
        security:
          - bearerAuth: []
        """.trimIndent()

        val feature = OpenApiSpecification.fromYAML(specContent, "").toFeature()
        val unSecureScenario = feature.scenarios.first { it.path == "/no-security" }

        assertThat(unSecureScenario.httpRequestPattern.securitySchemes)
            .hasOnlyElementsOfType(NoSecurityScheme::class.java)
            .hasSize(1)
    }

    @Test
    fun `should ignore other properties when $ref is defined`() {
        val specContent = """
        openapi: '3.0.3'
        info:
          title: Simple Pet API
          version: '1.0'
        paths:
          /pet:
            get:
              responses:
                '200':
                  description: OK
                  content:
                    application/json:
                      schema:
                        ${'$'}ref: '#/components/schemas/Pet'
        components:
          schemas:
            Pet:
              type: object
              properties:
                name:
                  type: string
                pet-type:
                  type: string
                  ${"$"}ref: '#/components/schemas/PetType'
            PetType:
              type: string
              enum:
                - dog
                - cat
        """.trimIndent()
        val feature = OpenApiSpecification.fromYAML(specContent, "").toFeature()

        val petScenario = feature.scenarios.first { it.path == "/pet" }
        val petPattern = resolvedHop(petScenario.httpResponsePattern.body, petScenario.resolver) as JSONObjectPattern
        val petTypePattern = resolvedHop(petPattern.pattern.getValue("pet-type?"), petScenario.resolver) as EnumPattern

        assertThat(petPattern.pattern.values).hasSize(2).hasOnlyElementsOfTypes(StringPattern::class.java, DeferredPattern::class.java)
        assertThat(petTypePattern.pattern.pattern).hasSize(2).hasOnlyElementsOfTypes(ExactValuePattern::class.java)
        assertThat(petTypePattern.pattern.pattern.map { it.pattern }).containsExactlyInAnyOrder(
            StringValue("dog"), StringValue("cat")
        )
    }

    @Test
    fun `the patterns in AnyPattern for a discriminated schema should have the correct type-aliases`() {
        val specContent = """
        openapi: 3.0.0
        info:
          title: Object API
          version: "2.0"
        paths:
          /object:
            get:
              summary: Gets a object
              responses:
                '200':
                  description: Success
                  content:
                    application/json:
                      schema:
                        ${'$'}ref: '#/components/schemas/Object'
        components:
          schemas:
            Base:
              type: object
              required:
                - objectType
              properties:
                id:
                  type: number
                objectType:
                  type: string
            Object:
              allOf:
                - ${'$'}ref: '#/components/schemas/Base'
              discriminator:
                propertyName: objectType
                mapping:
                  simple: '#/components/schemas/simpleObject'
                  complex: '#/components/schemas/complexObject'
            simpleObject:
              allOf:
                - ${'$'}ref: '#/components/schemas/Object'
                - type: object
                  required:
                    - property1
                  properties:
                    property1:
                      type: string
            complexObject:
              allOf:
                - ${'$'}ref: '#/components/schemas/Object'
                - type: object
                  required:
                    - property2
                  properties:
                    property2:
                      type: string
        """.trimIndent()
        val apiSpec = OpenApiSpecification.fromYAML(specContent, "")
        val feature = apiSpec.toFeature()
        val scenario = feature.scenarios.first()
        val resolver = scenario.resolver
        val responseBodyPattern = resolvedHop(scenario.httpResponsePattern.body, resolver)

        assertThat(responseBodyPattern).isInstanceOf(AnyPattern::class.java)
        responseBodyPattern as AnyPattern
        assertThat(responseBodyPattern.typeAlias).isEqualTo("(Object)")
        assertThat(responseBodyPattern.pattern.map { it.typeAlias }).containsExactlyInAnyOrder(
            "(simpleObject)", "(complexObject)"
        )
    }

    @Test
    fun `object schema with additional properties set to true should be converted to freeForm object pattern`() {
        val specContent = """
        openapi: '3.0.3'
        info:
          title: Simple API
          version: '1.0'
        paths:
          /test:
            get:
              summary: A simple test
              responses:
                '200':
                  description: OK
                  content:
                    application/json:
                      schema:
                        ${'$'}ref: '#/components/schemas/FreeFormObject'
        components:
          schemas:
            FreeFormObject:
              type: object
              properties:
                name:
                  type: string
                address:
                  type: string
              required:
                - name
              additionalProperties: true
        """.trimIndent()
        val specification = OpenApiSpecification.fromYAML(specContent, "")
        val feature = specification.toFeature()
        val scenario =  feature.scenarios.first()
        val responseBodyPattern = resolvedHop(scenario.httpResponsePattern.body, scenario.resolver)

        assertThat(responseBodyPattern).isInstanceOf(JSONObjectPattern::class.java)
        responseBodyPattern as JSONObjectPattern
        assertThat(responseBodyPattern.typeAlias).isEqualTo("(FreeFormObject)")
        assertThat(responseBodyPattern.pattern).isEqualTo(mapOf(
            "name" to StringPattern(), "address?" to StringPattern()
        ))

        assertThat(responseBodyPattern.additionalProperties).isEqualTo(AdditionalProperties.FreeForm)
    }

    @Test
    fun `object schema with empty object additionalProperties should be converted to to freeForm object pattern`() {
        val specContent = """
        openapi: '3.0.3'
        info:
          title: Simple API
          version: '1.0'
        paths:
          /test:
            get:
              summary: A simple test
              responses:
                '200':
                  description: OK
                  content:
                    application/json:
                      schema:
                        ${'$'}ref: '#/components/schemas/FreeFormObject'
        components:
          schemas:
            FreeFormObject:
              type: object
              properties:
                name:
                  type: string
                address:
                  type: string
              required:
                - name
              additionalProperties: {}
        """.trimIndent()
        val specification = OpenApiSpecification.fromYAML(specContent, "")
        val feature = specification.toFeature()
        val scenario =  feature.scenarios.first()
        val responseBodyPattern = resolvedHop(scenario.httpResponsePattern.body, scenario.resolver)

        assertThat(responseBodyPattern).isInstanceOf(JSONObjectPattern::class.java)
        responseBodyPattern as JSONObjectPattern
        assertThat(responseBodyPattern.typeAlias).isEqualTo("(FreeFormObject)")
        assertThat(responseBodyPattern.pattern).isEqualTo(mapOf(
            "name" to StringPattern(), "address?" to StringPattern()
        ))

        assertThat(responseBodyPattern.additionalProperties).isEqualTo(AdditionalProperties.FreeForm)
    }

    @Test
    fun `object schema with primitive schema as additional properties should be converted to patternConstrained object pattern`() {
        val specContent = """
        openapi: '3.0.3'
        info:
          title: Simple API
          version: '1.0'
        paths:
          /test:
            get:
              summary: A simple test
              responses:
                '200':
                  description: OK
                  content:
                    application/json:
                      schema:
                        ${'$'}ref: '#/components/schemas/ValueConstrained'
        components:
          schemas:
            ValueConstrained:
              type: object
              properties:
                name:
                  type: string
                address:
                  type: string
              required:
                - name
              additionalProperties:
                type: string
                minLength: 1
                maxLength: 3
        """.trimIndent()
        val specification = OpenApiSpecification.fromYAML(specContent, "")
        val feature = specification.toFeature()
        val scenario =  feature.scenarios.first()
        val responseBodyPattern = resolvedHop(scenario.httpResponsePattern.body, scenario.resolver)

        assertThat(responseBodyPattern).isInstanceOf(JSONObjectPattern::class.java)
        responseBodyPattern as JSONObjectPattern
        assertThat(responseBodyPattern.typeAlias).isEqualTo("(ValueConstrained)")
        assertThat(responseBodyPattern.pattern).isEqualTo(mapOf(
            "name" to StringPattern(), "address?" to StringPattern()
        ))

        val additionalProperties = responseBodyPattern.additionalProperties
        assertThat(additionalProperties).isInstanceOf(AdditionalProperties.PatternConstrained::class.java)
        additionalProperties as AdditionalProperties.PatternConstrained
        assertThat(additionalProperties.pattern).isEqualTo(
            StringPattern(maxLength = 3, minLength = 1)
        )
    }

    @Test
    fun `object schema with complex schema as additional properties should be converted to patternConstrained object pattern`() {
        val specContent = """
        openapi: '3.0.3'
        info:
          title: Simple API
          version: '1.0'
        paths:
          /test:
            get:
              summary: A simple test
              responses:
                '200':
                  description: OK
                  content:
                    application/json:
                      schema:
                        ${'$'}ref: '#/components/schemas/ValueConstrained'
        components:
          schemas:
            ValueConstrained:
              type: object
              properties:
                name:
                  type: string
                address:
                  type: string
              required:
                - name
              additionalProperties:
                ${'$'}ref: '#/components/schemas/ComplexSchema'
            ComplexSchema:
              oneOf:
                - type: object
                  properties:
                    property1:
                      type: string
                - type: object
                  properties:
                    property2:
                      type: string
        """.trimIndent()
        val specification = OpenApiSpecification.fromYAML(specContent, "")
        val feature = specification.toFeature()
        val scenario = feature.scenarios.first()
        val responseBodyPattern = resolvedHop(scenario.httpResponsePattern.body, scenario.resolver)

        assertThat(responseBodyPattern).isInstanceOf(JSONObjectPattern::class.java)
        responseBodyPattern as JSONObjectPattern
        assertThat(responseBodyPattern.typeAlias).isEqualTo("(ValueConstrained)")
        assertThat(responseBodyPattern.pattern).isEqualTo(mapOf(
            "name" to StringPattern(), "address?" to StringPattern()
        ))

        val additionalProperties = responseBodyPattern.additionalProperties
        assertThat(additionalProperties).isInstanceOf(AdditionalProperties.PatternConstrained::class.java)
        additionalProperties as AdditionalProperties.PatternConstrained

        val patterns = listOf(
            parsedPattern("{ \"property1?\": \"(string)\" }"),
            parsedPattern("{ \"property2?\": \"(string)\" }")
        )
        assertThat(resolvedHop(additionalProperties.pattern, scenario.resolver)).isEqualTo(
            AnyPattern(
                pattern = patterns, typeAlias = "(ComplexSchema)", extensions = patterns.extractCombinedExtensions()
            )
        )
    }

    @Test
    fun `anyOf schema converts to AnyOfPattern with free form additional properties`() {
        val specContent = """
        openapi: '3.0.3'
        info:
          title: Simple API
          version: '1.0'
        paths:
          /choice:
            get:
              responses:
                '200':
                  description: OK
                  content:
                    application/json:
                      schema:
                        ${'$'}ref: '#/components/schemas/Choice'
        components:
          schemas:
            Choice:
              anyOf:
                - type: object
                  required:
                    - id
                  properties:
                    id:
                      type: string
                - type: object
                  required:
                    - code
                  properties:
                    code:
                      type: integer
        """.trimIndent()

        val specification = OpenApiSpecification.fromYAML(specContent, "")
        val feature = specification.toFeature()
        val scenario = feature.scenarios.first()
        val responseBodyPattern = resolvedHop(scenario.httpResponsePattern.body, scenario.resolver)

        assertThat(responseBodyPattern).isInstanceOf(AnyOfPattern::class.java)
        responseBodyPattern as AnyOfPattern

        val objectPatterns = responseBodyPattern.pattern.filterIsInstance<JSONObjectPattern>()
        assertThat(objectPatterns).hasSize(2)
        objectPatterns.forEach {
            assertThat(it.additionalProperties).isEqualTo(AdditionalProperties.FreeForm)
        }
    }

    @Test
    fun `stub and contract tests use anyOf examples`() {
        val spec =
            """
            openapi: '3.0.3'
            info:
              title: AnyOf API
              version: '1.0'
            paths:
              /choice:
                post:
                  requestBody:
                    content:
                      application/json:
                        schema:
                          ${"$"}ref: '#/components/schemas/Choice'
                        examples:
                          alphaExample:
                            value:
                              type: alpha
                              message: hello
                          betaExample:
                            value:
                              type: beta
                              count: 5
                  responses:
                    '200':
                      description: OK
                      content:
                        application/json:
                          schema:
                            type: object
                            properties:
                              status:
                                type: string
                          examples:
                            alphaExample:
                              value:
                                status: ok
                            betaExample:
                              value:
                                status: ok
            components:
              schemas:
                Choice:
                  anyOf:
                    - type: object
                      required:
                        - type
                        - message
                      properties:
                        type:
                          type: string
                          enum:
                            - alpha
                        message:
                          type: string
                    - type: object
                      required:
                        - type
                        - count
                      properties:
                        type:
                          type: string
                          enum:
                            - beta
                        count:
                          type: integer
            """.trimIndent()

        val feature = OpenApiSpecification.fromYAML(spec, "").toFeature()

        HttpStub(feature, port = testPort()).use { stub ->
            val alphaRequest = HttpRequest(
                method = "POST",
                path = "/choice",
                body = parsedJSONObject("""{"type":"alpha","message":"hello"}"""),
                headers = mapOf("Content-Type" to "application/json"),
            )

            val alphaResponse = stub.client.execute(alphaRequest)
            assertThat(alphaResponse.status).isEqualTo(200)
            assertThat(alphaResponse.headers).containsEntry(SPECMATIC_RESULT_HEADER, "success")
            assertThat(alphaResponse.body).isEqualTo(parsedJSONObject("""{"status":"ok"}"""))

            val betaRequest = HttpRequest(
                method = "POST",
                path = "/choice",
                body = parsedJSONObject("""{"type":"beta","count":5}"""),
                headers = mapOf("Content-Type" to "application/json"),
            )

            val betaResponse = stub.client.execute(betaRequest)
            assertThat(betaResponse.status).isEqualTo(200)
            assertThat(betaResponse.headers).containsEntry(SPECMATIC_RESULT_HEADER, "success")
            assertThat(betaResponse.body).isEqualTo(parsedJSONObject("""{"status":"ok"}"""))
        }

        val seenTypes = mutableSetOf<String>()
        val results =
            feature.executeTests(
                object : TestExecutor {
                    override fun execute(request: HttpRequest): HttpResponse {
                        assertThat(request.method).isEqualTo("POST")
                        assertThat(request.path).isEqualTo("/choice")

                        val body = request.body as JSONObjectValue
                        val type = (body.jsonObject["type"] as StringValue).string

                        when (type) {
                            "alpha" -> {
                                assertThat(body.jsonObject["message"]).isEqualTo(StringValue("hello"))
                                seenTypes.add("alpha")
                            }
                            "beta" -> {
                                assertThat(body.jsonObject["count"]).isEqualTo(NumberValue(5))
                                seenTypes.add("beta")
                            }
                            else -> fail("Unexpected anyOf example type $type")
                        }

                        return HttpResponse.ok(parsedJSONObject("""{"status":"ok"}"""))
                    }
                },
            )

        assertThat(results.success()).withFailMessage(results.report()).isTrue()
        assertThat(seenTypes).containsExactlyInAnyOrder("alpha", "beta")
    }

    @Test
    fun `should run the right count of contract test per anyOf example`() {
        val spec =
            """
            openapi: '3.0.3'
            info:
              title: AnyOf API
              version: '1.0'
            paths:
              /choice:
                post:
                  requestBody:
                    required: true
                    content:
                      application/json:
                        schema:
                          ${"$"}ref: '#/components/schemas/Choice'
                        examples:
                          messageExample:
                            value:
                              type: alpha
                              message: hello
                          countExample:
                            value:
                              type: beta
                              count: 5
                  responses:
                    '200':
                      description: OK
                      content:
                        application/json:
                          schema:
                            type: object
                            properties:
                              status:
                                type: string
                          examples:
                            messageExample:
                              value:
                                status: ok
                            countExample:
                              value:
                                status: ok
            components:
              schemas:
                Message:
                  type: object
                  required:
                    - type
                    - message
                  properties:
                    type:
                      type: string
                    message:
                      type: string
                Count:
                  type: object
                  required:
                    - type
                    - count
                  properties:
                    type:
                      type: string
                    count:
                      type: integer
                Choice:
                  oneOf:
                    - ${"$"}ref: '#/components/schemas/Message'
                    - ${"$"}ref: '#/components/schemas/Count'
            """.trimIndent()

        val feature =
            OpenApiSpecification
                .fromYAML(spec, "")
                .toFeature()
                .enableGenerativeTesting(onlyPositive = true)

        val results =
            feature.executeTests(
                object : TestExecutor {
                    override fun execute(request: HttpRequest): HttpResponse {
                        return HttpResponse.ok(parsedJSONObject("""{"status":"ok"}"""))
                    }

                    override fun preExecuteScenario(scenario: Scenario, request: HttpRequest) {
                        println("Executing scenario: ${scenario.testDescription()}")
                        println(request.toLogString())
                        println()
                    }
                },
            )

        assertThat(results.success()).withFailMessage(results.report()).isTrue()
        assertThat(results.results).hasSize(4)
    }

    @Test
    fun `when a content-type header with a specific value is given it should override the media-type`() {
        val spec = """
            openapi: 3.0.3
            info:
              title: Product API
              version: 1.0.0
            paths:
              /products:
                post:
                  summary: Add a new product
                  parameters:
                    - in: header
                      name: Content-Type
                      schema:
                        type: string
                        enum:
                        - 'application/json; charset=utf-8'
                      required: true
                      description: Unneeded content type
                  requestBody:
                    required: true
                    content:
                      application/json:
                        schema:
                          ${"$"}ref: '#/components/schemas/ProductDetails'
                  responses:
                    '201':
                      description: Product created successfully
                      content:
                        application/json:
                          schema:
                            ${"$"}ref: '#/components/schemas/Product'
            components:
              schemas:
                ProductId:
                  type: object
                  required:
                    - id
                  properties:
                    id:
                      type: integer
                ProductDetails:
                  type: object
                  required:
                    - name
                    - price
                    - category
                  properties:
                    name:
                      type: string
                    price:
                      type: number
                    category:
                      type: string
                      enum:
                        - Electronics
                        - Clothing
                        - Books
                Product:
                  allOf:
                    - ${"$"}ref: '#/components/schemas/ProductId'
                    - ${"$"}ref: '#/components/schemas/ProductDetails'
        """.trimIndent()

        val feature = OpenApiSpecification.fromYAML(spec, "").toFeature()

        val results = feature.executeTests(object : TestExecutor {
            override fun execute(request: HttpRequest): HttpResponse {
                assertThat(request.headers["Content-Type"]).isEqualTo("application/json; charset=utf-8")
                return HttpResponse(201, parsedJSONObject("""{"id": 1, "name": "Phone", "price": 1000, "category": "Electronics"}"""))
            }
        })

        assertThat(results.success()).withFailMessage(results.report()).isTrue()
    }

    @Test
    fun `should detect content type headers that conflict with media type at parse time`() {
        val spec = """
            openapi: 3.0.3
            info:
              title: Product API
              version: 1.0.0
            paths:
              /products:
                post:
                  summary: Add a new product
                  parameters:
                    - in: header
                      name: Content-Type
                      schema:
                        type: string
                        enum:
                        - application/json; charset=utf-8
                      required: true
                      description: Unneeded content type
                  requestBody:
                    required: true
                    content:
                      application/json:
                        schema:
                          ${"$"}ref: '#/components/schemas/ProductDetails'
                  responses:
                    '201':
                      description: Product created successfully
                      content:
                        application/json:
                          schema:
                            ${"$"}ref: '#/components/schemas/Product'
            components:
              schemas:
                ProductId:
                  type: object
                  required:
                    - id
                  properties:
                    id:
                      type: integer
                ProductDetails:
                  type: object
                  required:
                    - name
                    - price
                    - category
                  properties:
                    name:
                      type: string
                    price:
                      type: number
                    category:
                      type: string
                      enum:
                        - Electronics
                        - Clothing
                        - Books
                Product:
                  allOf:
                    - ${"$"}ref: '#/components/schemas/ProductId'
                    - ${"$"}ref: '#/components/schemas/ProductDetails'

        """.trimIndent()

        val (output, _) = captureStandardOutput {
            OpenApiSpecification.fromYAML(spec, "").toFeature()
        }

        assertThat(output).containsIgnoringWhitespaces(
            toViolationReportString(
                breadCrumb = "paths./products.post.parameters[0]",
                details = "Media type \"application/json\" does not match the respective Content-Type header. Using the Content-Type header as an override",
                OpenApiLintViolations.MEDIA_TYPE_OVERRIDDEN
            )
        )
    }

    @Test
    fun `inline examples should use the overridden request content type`() {
        val spec = """
            openapi: 3.0.3
            info:
              title: Product API
              version: 1.0.0
            paths:
              /products:
                post:
                  summary: Add a new product
                  parameters:
                    - in: header
                      name: Content-Type
                      schema:
                        type: string
                        enum:
                        - application/json; charset=utf-8
                      examples:
                        SUCCESS:
                          value: application/json; charset=utf-8
                      required: true
                      description: Unneeded content type
                  requestBody:
                    required: true
                    content:
                      application/json:
                        schema:
                          ${"$"}ref: '#/components/schemas/ProductDetails'
                        examples:
                          SUCCESS:
                            value:
                              name: Phone
                              price: 1000
                              category: Electronics
                  responses:
                    '201':
                      description: Product created successfully
                      content:
                        application/json:
                          schema:
                            ${"$"}ref: '#/components/schemas/Product'
                          examples:
                            SUCCESS:
                              value:
                                id: 1
                                name: Phone
                                price: 1000
                                category: Electronics
            components:
              schemas:
                ProductId:
                  type: object
                  required:
                    - id
                  properties:
                    id:
                      type: integer
                ProductDetails:
                  type: object
                  required:
                    - name
                    - price
                    - category
                  properties:
                    name:
                      type: string
                    price:
                      type: number
                    category:
                      type: string
                      enum:
                        - Electronics
                        - Clothing
                        - Books
                Product:
                  allOf:
                    - ${"$"}ref: '#/components/schemas/ProductId'
                    - ${"$"}ref: '#/components/schemas/ProductDetails'
        """.trimIndent()

        val feature = OpenApiSpecification.fromYAML(spec, "").toFeature()

        val results = feature.executeTests(object : TestExecutor {
            override fun execute(request: HttpRequest): HttpResponse {
                assertThat(request.headers["Content-Type"]).isEqualTo("application/json; charset=utf-8")
                return HttpResponse(201, body = parsedJSONObject("""{"id": 10, "name": "Phone", "price": 1000, "category": "Electronics"}"""))
            }
        })

        assertThat(results.success()).withFailMessage(results.report()).isTrue()
    }

    @Test
    fun `inline examples should use the overridden request content type when no example is given`() {
        val spec = """
            openapi: 3.0.3
            info:
              title: Product API
              version: 1.0.0
            paths:
              /products:
                post:
                  summary: Add a new product
                  parameters:
                    - in: header
                      name: Content-Type
                      schema:
                        type: string
                        enum:
                        - application/json; charset=utf-8
                      required: true
                      description: Unneeded content type
                  requestBody:
                    required: true
                    content:
                      application/json:
                        schema:
                          ${"$"}ref: '#/components/schemas/ProductDetails'
                        examples:
                          SUCCESS:
                            value:
                              name: Phone
                              price: 1000
                              category: Electronics
                  responses:
                    '201':
                      description: Product created successfully
                      content:
                        application/json:
                          schema:
                            ${"$"}ref: '#/components/schemas/Product'
                          examples:
                            SUCCESS:
                              value:
                                id: 1
                                name: Phone
                                price: 1000
                                category: Electronics
            components:
              schemas:
                ProductId:
                  type: object
                  required:
                    - id
                  properties:
                    id:
                      type: integer
                ProductDetails:
                  type: object
                  required:
                    - name
                    - price
                    - category
                  properties:
                    name:
                      type: string
                    price:
                      type: number
                    category:
                      type: string
                      enum:
                        - Electronics
                        - Clothing
                        - Books
                Product:
                  allOf:
                    - ${"$"}ref: '#/components/schemas/ProductId'
                    - ${"$"}ref: '#/components/schemas/ProductDetails'
        """.trimIndent()

        val feature = OpenApiSpecification.fromYAML(spec, "").toFeature()

        val results = feature.executeTests(object : TestExecutor {
            override fun execute(request: HttpRequest): HttpResponse {
                assertThat(request.headers["Content-Type"]).isEqualTo("application/json; charset=utf-8")
                return HttpResponse(201, body = parsedJSONObject("""{"id": 10, "name": "Phone", "price": 1000, "category": "Electronics"}"""))
            }
        })

        assertThat(results.success()).withFailMessage(results.report()).isTrue()
    }

    @Test
    fun `if inline example of overridden request Content Type header is wrong then parse should error out`() {
        val spec = """
            openapi: 3.0.3
            info:
              title: Product API
              version: 1.0.0
            paths:
              /products:
                post:
                  summary: Add a new product
                  parameters:
                  - in: header
                    name: Content-Type
                    schema:
                      type: string
                      enum:
                      - application/json; charset=utf-8
                    examples:
                      SUCCESS:
                        value: application/json
                    required: true
                    description: Unneeded content type
                  requestBody:
                    required: true
                    content:
                      application/json:
                        schema:
                          ${"$"}ref: '#/components/schemas/ProductDetails'
                        examples:
                          SUCCESS:
                            value:
                              name: Phone
                              price: 1000
                              category: Electronics
                  responses:
                    '201':
                      description: Product created successfully
                      content:
                        application/json:
                          schema:
                            ${"$"}ref: '#/components/schemas/Product'
                          examples:
                            SUCCESS:
                              value:
                                id: 1
                                name: Phone
                                price: 1000
                                category: Electronics
            components:
              schemas:
                ProductId:
                  type: object
                  required:
                    - id
                  properties:
                    id:
                      type: integer
                ProductDetails:
                  type: object
                  required:
                    - name
                    - price
                    - category
                  properties:
                    name:
                      type: string
                    price:
                      type: number
                    category:
                      type: string
                      enum:
                        - Electronics
                        - Clothing
                        - Books
                Product:
                  allOf:
                    - ${"$"}ref: '#/components/schemas/ProductId'
                    - ${"$"}ref: '#/components/schemas/ProductDetails'
        """.trimIndent()

        val feature = OpenApiSpecification.fromYAML(spec, "").toFeature()

        val results = feature.executeTests(object : TestExecutor {
            override fun execute(request: HttpRequest): HttpResponse {
                assertThat(request.headers["Content-Type"]).isEqualTo("application/json; charset=utf-8")
                return HttpResponse(201, body = parsedJSONObject("""{"id": 10, "name": "Phone", "price": 1000, "category": "Electronics"}"""))
            }
        })

        assertThat(results.report()).contains("""expected "application/json; charset=utf-8" but example contained "application/json"""")
    }

    @Test
    fun `inline examples should use the overridden response content type`() {
        val spec = """
            openapi: 3.0.3
            info:
              title: Product API
              version: 1.0.0
            paths:
              /products:
                post:
                  summary: Add a new product
                  requestBody:
                    required: true
                    content:
                      application/json:
                        schema:
                          ${"$"}ref: '#/components/schemas/ProductDetails'
                        examples:
                          SUCCESS:
                            value:
                              name: Phone
                              price: 1000
                              category: Electronics
                  responses:
                    '201':
                      description: Product created successfully
                      headers:
                        Content-Type:
                          schema:
                            type: string
                            enum:
                            - application/json; charset=utf-8
                          examples:
                            SUCCESS:
                              value: application/json; charset=utf-8
                      content:
                        application/json:
                          schema:
                            ${"$"}ref: '#/components/schemas/Product'
                          examples:
                            SUCCESS:
                              value:
                                id: 1
                                name: Phone
                                price: 1000
                                category: Electronics
            components:
              schemas:
                ProductId:
                  type: object
                  required:
                    - id
                  properties:
                    id:
                      type: integer
                ProductDetails:
                  type: object
                  required:
                    - name
                    - price
                    - category
                  properties:
                    name:
                      type: string
                    price:
                      type: number
                    category:
                      type: string
                      enum:
                        - Electronics
                        - Clothing
                        - Books
                Product:
                  allOf:
                    - ${"$"}ref: '#/components/schemas/ProductId'
                    - ${"$"}ref: '#/components/schemas/ProductDetails'
        """.trimIndent()

        val feature = OpenApiSpecification.fromYAML(spec, "").toFeature()

        HttpStub(feature, port = testPort()).use { stub ->
            val response = stub.client.execute(HttpRequest("POST", "/products", headers = mapOf("Content-Type" to "application/json; charset=utf-8"), body = parsedJSONObject("""{"name": "Phone", "price": 1000, "category": "Electronics"}""")))
            assertThat(response.headers["Content-Type"]).isEqualTo("application/json; charset=utf-8")
        }
    }

    @Test
    fun `inline examples should use the overridden response content type when no header example is given`() {
        val spec = """
            openapi: 3.0.3
            info:
              title: Product API
              version: 1.0.0
            paths:
              /products:
                post:
                  summary: Add a new product
                  requestBody:
                    required: true
                    content:
                      application/json:
                        schema:
                          ${"$"}ref: '#/components/schemas/ProductDetails'
                        examples:
                          SUCCESS:
                            value:
                              name: Phone
                              price: 1000
                              category: Electronics
                  responses:
                    '201':
                      description: Product created successfully
                      headers:
                        Content-Type:
                          schema:
                            type: string
                            enum:
                            - application/json; charset=utf-8
                      content:
                        application/json:
                          schema:
                            ${"$"}ref: '#/components/schemas/Product'
                          examples:
                            SUCCESS:
                              value:
                                id: 1
                                name: Phone
                                price: 1000
                                category: Electronics
            components:
              schemas:
                ProductId:
                  type: object
                  required:
                    - id
                  properties:
                    id:
                      type: integer
                ProductDetails:
                  type: object
                  required:
                    - name
                    - price
                    - category
                  properties:
                    name:
                      type: string
                    price:
                      type: number
                    category:
                      type: string
                      enum:
                        - Electronics
                        - Clothing
                        - Books
                Product:
                  allOf:
                    - ${"$"}ref: '#/components/schemas/ProductId'
                    - ${"$"}ref: '#/components/schemas/ProductDetails'
        """.trimIndent()

        val feature = OpenApiSpecification.fromYAML(spec, "").toFeature()

        val (output, _) = captureStandardOutput {
            HttpStub(feature, port = testPort()).use { stub ->
                val response = stub.client.execute(
                    HttpRequest(
                        "POST",
                        "/products",
                        headers = mapOf("Content-Type" to "application/json; charset=utf-8"),
                        body = parsedJSONObject("""{"name": "Phone", "price": 1000, "category": "Electronics"}""")
                    )
                )
                assertThat(response.headers["Content-Type"]).isEqualTo("application/json; charset=utf-8")
            }
        }

        assertThat(output).doesNotContain("does not match \"application/json; charset=utf-8\" in the spec")
    }

    @Test
    fun `if inline of overridden response Content Type header is wrong then parse should error out`() {
        val spec = """
            openapi: 3.0.3
            info:
              title: Product API
              version: 1.0.0
            paths:
              /products:
                post:
                  summary: Add a new product
                  parameters:
                    - in: header
                      name: Content-Type
                      schema:
                        type: string
                        enum:
                        - application/json; charset=utf-8
                      examples:
                        SUCCESS:
                          value: application/json
                      required: true
                      description: Unneeded content type
                  requestBody:
                    required: true
                    content:
                      application/json:
                        schema:
                          ${"$"}ref: '#/components/schemas/ProductDetails'
                        examples:
                          SUCCESS:
                            value:
                              name: Phone
                              price: 1000
                              category: Electronics
                  responses:
                    '201':
                      description: Product created successfully
                      headers:
                        Content-Type:
                          schema:
                            type: string
                            enum:
                            - application/json; charset=utf-8
                          examples:
                            SUCCESS:
                              value: application/json
                      content:
                        application/json:
                          schema:
                            ${"$"}ref: '#/components/schemas/Product'
                          examples:
                            SUCCESS:
                              value:
                                id: 1
                                name: Phone
                                price: 1000
                                category: Electronics
            components:
              schemas:
                ProductId:
                  type: object
                  required:
                    - id
                  properties:
                    id:
                      type: integer
                ProductDetails:
                  type: object
                  required:
                    - name
                    - price
                    - category
                  properties:
                    name:
                      type: string
                    price:
                      type: number
                    category:
                      type: string
                      enum:
                        - Electronics
                        - Clothing
                        - Books
                Product:
                  allOf:
                    - ${"$"}ref: '#/components/schemas/ProductId'
                    - ${"$"}ref: '#/components/schemas/ProductDetails'
        """.trimIndent()

        val feature = OpenApiSpecification.fromYAML(spec, "").toFeature()

        val results = feature.executeTests(object : TestExecutor {
            override fun execute(request: HttpRequest): HttpResponse {
                assertThat(request.headers["Content-Type"]).isEqualTo("application/json; charset=utf-8")
                return HttpResponse(201, body = parsedJSONObject("""{"id": 10, "name": "Phone", "price": 1000, "category": "Electronics"}"""))
            }
        })

        println(results.report())
        assertThat(results.report()).contains("""expected "application/json; charset=utf-8" but example contained "application/json"""")
    }

    @Test
    fun `should be able to load OAS with security schemes defined in logical AND or OR combination`() {
        val oasFile = File("src/test/resources/openapi/has_composite_security/api.yaml")
        val feature = Flags.using("bearerAuth" to "API-SECRET", "apiKeyQuery" to "1234") {
            OpenApiSpecification.fromFile(oasFile.canonicalPath).toFeature()
        }

        val (secure, partial, overlap, insecure) = feature.scenarios
        val apiKey = APIKeyInQueryParamSecurityScheme(name = "apiKey", apiKey = "1234", schemeName = "apiKeyQuery")
        val bearer = BearerSecurityScheme(
            configuredToken = "API-SECRET",
            authentication = BearerAuthentication.HttpBearer(schemeName = "bearerAuth"),
        )

        assertThat(secure.httpRequestPattern.securitySchemes)
            .isEqualTo(listOf(CompositeSecurityScheme(listOf(bearer, apiKey))))

        assertThat(overlap.httpRequestPattern.securitySchemes)
            .isEqualTo(listOf(CompositeSecurityScheme(listOf(bearer, apiKey)), bearer))

        assertThat(partial.httpRequestPattern.securitySchemes)
            .isEqualTo(listOf(bearer, apiKey))

        assertThat(insecure.httpRequestPattern.securitySchemes)
            .isEqualTo(listOf(NoSecurityScheme()))
    }

    @Test
    fun `should pass checkSpecValidity with valid openapi file`() {
        assertThatCode {
            OpenApiSpecification.checkSpecValidity("openApiTest.yaml")
        }.doesNotThrowAnyException()
    }

    @Test
    fun `checkSpecValidity should throw ContractException with invalid openapi file`(@TempDir tempDir: File) {
        val invalidOpenApiContent = """
            invalid yaml content
            this is not valid yaml: [
        """.trimIndent()

        val invalidOpenApiFile = tempDir.resolve(File("invalidOpenApi.yaml"))
        invalidOpenApiFile.createNewFile()
        invalidOpenApiFile.writeText(invalidOpenApiContent)

        try {
            assertThatThrownBy {
                OpenApiSpecification.checkSpecValidity(invalidOpenApiFile.canonicalPath)
            }.isInstanceOf(ContractException::class.java)
                .hasMessageContaining("Could not parse contract")
                .hasMessageContainingAll("Could not parse contract", invalidOpenApiFile.name)
        } finally {
            invalidOpenApiFile.delete()
        }
    }

    @Test
    fun `checkSpecValidity should throw ContractException when a valid openapi file gets parsed with issues`(@TempDir tempDir: File) {
        val invalidOpenApiContent = """
            openapi: 3.0.1
            servers:
              - url: "http://localhost:3000"
            paths:
              "/products/{id}":
                get:
                  summary: Get a product by ID
                  parameters:
                    - name: id
                      in: path
                      required: true
                      schema:
                        type: integer
                  responses:
                    '200':
                      description: Successful response
                      content:
                        application/json:
                          schema:
                            type: object
                            properties:
                              id:
                                type: integer
                              name:
                                type: string
        """.trimIndent()

        val invalidOpenApiFile = tempDir.resolve(File("invalidOpenApi.yaml"))
        invalidOpenApiFile.createNewFile()
        invalidOpenApiFile.writeText(invalidOpenApiContent)

        try {
            assertThatThrownBy {
                OpenApiSpecification.checkSpecValidity(invalidOpenApiFile.canonicalPath)
            }.isInstanceOf(ContractException::class.java)
                .hasMessageContaining("attribute info is missing")
        } finally {
            invalidOpenApiFile.delete()
        }
    }

    @Test
    fun `checkSpecValidity defers parser warning reporting to specification loading`(@TempDir tempDir: File) {
        val source = """
        openapi: 3.0.1
        info: { title: API }
        paths: {}
        """.trimIndent()
        val openApiFile = tempDir.resolve("warnings.yaml").apply { writeText(source) }

        val (output, _) = captureStandardOutput {
            OpenApiSpecification.checkSpecValidity(openApiFile.canonicalPath, lenientMode = true)
            OpenApiSpecification.fromYAML(source, openApiFile.canonicalPath, lenientMode = true).toFeature()
        }

        assertThat(output.split("WARNING: The OpenAPI file ").size - 1).isEqualTo(1)
        assertThat(output).contains("info.version")
    }

    @ParameterizedTest(name = "OpenAPI version {0}")
    @MethodSource("componentsPathItemsOpenApiVersions")
    fun `checkSpecValidity should accept components pathItems references`(openApiVersion: String, @TempDir tempDir: File) {
        val openApiContent = """
            openapi: $openApiVersion
            info:
              title: User API
              version: "1.0.0"
            paths:
              /api/users/{id}:
                ${"$"}ref: "#/components/pathItems/GetUserById"
            components:
              pathItems:
                GetUserById:
                  get:
                    summary: Get user by id
                    parameters:
                      - name: id
                        in: path
                        required: true
                        schema:
                          type: integer
                    responses:
                      "200":
                        description: User found
                        content:
                          application/json:
                            schema:
                              ${"$"}ref: "#/components/schemas/User"
              schemas:
                User:
                  type: object
                  required: [id, name]
                  properties:
                    id:
                      type: integer
                    name:
                      type: string
        """.trimIndent()

        val openApiFile = tempDir.resolve("components-path-items-${openApiVersion.replace(".", "_")}.yaml")
        openApiFile.writeText(openApiContent)

        assertThatCode {
            OpenApiSpecification.checkSpecValidity(openApiFile.canonicalPath)
        }.doesNotThrowAnyException()

        val (output, feature) = captureStandardOutput {
            OpenApiSpecification.fromYAML(openApiContent, openApiFile.canonicalPath).toFeature()
        }

        assertThat(output).contains("API Paths: 1, API Operations: 1")
        assertThat(output).doesNotContain("attribute components.pathItems is unexpected")
        assertThat(feature.scenarios).hasSize(1)
    }

    @Test
    fun `OpenAPI version 3 schema references resolve against the overlaid document`(@TempDir tempDir: File) {
        val contract = tempDir.resolve("api.yaml")
        contract.writeText(
            """
            openapi: 3.1.0
            info: { title: Overlay test, version: "1.0" }
            paths:
              /message:
                get:
                  responses:
                    '200':
                      description: Message
                      content:
                        application/json:
                          schema:
                            ${'$'}ref: '#/components/schemas/Message'
            components:
              schemas:
                Message:
                  type: object
                  required: [text, external]
                  properties:
                    text: { type: string, minLength: 1 }
                    external:
                      ${'$'}ref: './external.yaml'
            """.trimIndent()
        )
        tempDir.resolve("external.yaml").writeText("type: string\nminLength: 2")
        val overlay = """
            overlay: 1.0.0
            actions:
              - target: $.components.schemas.Message.properties.text.minLength
                remove: true
        """.trimIndent()

        val feature = OpenApiSpecification.fromYAML(
            contract.readText(), contract.absolutePath, overlayContent = overlay
        ).toFeature()
        val scenario = feature.scenarios.single()
        val body = resolvedHop(scenario.httpResponsePattern.body, scenario.resolver) as JSONObjectPattern
        val text = resolvedHop(body.pattern.getValue("text"), scenario.resolver) as StringPattern
        val external = resolvedHop(body.pattern.getValue("external"), scenario.resolver) as StringPattern

        assertThat(text.minLength).isNull()
        assertThat(external.minLength).isEqualTo(2)
    }

    @Test
    fun `getImplicitOverlayContent should return empty string when OpenAPI file does not exist`(@TempDir tempDir: File) {
        val nonExistentOpenApiFile = tempDir.resolve("non_existent_api.yaml")

        val result = OpenApiSpecification.getImplicitOverlayContent(nonExistentOpenApiFile.canonicalPath)

        assertThat(result).isEmpty()
    }

    @Test
    fun `getImplicitOverlayContent should return empty string when OpenAPI file exists but overlay file does not exist`(@TempDir tempDir: File) {
        val openApiContent = """
            openapi: 3.0.0
            info:
              title: Test API
              version: 1.0.0
            paths:
              /test:
                get:
                  responses:
                    '200':
                      description: Success
        """.trimIndent()

        val openApiFile = tempDir.resolve("test_api.yaml")
        openApiFile.writeText(openApiContent)

        val result = OpenApiSpecification.getImplicitOverlayContent(openApiFile.canonicalPath)

        assertThat(result).isEmpty()
    }

    @Test
    fun `getImplicitOverlayContent should return overlay content when both OpenAPI file and overlay file exist`(@TempDir tempDir: File) {
        val openApiContent = """
            openapi: 3.0.0
            info:
              title: Test API
              version: 1.0.0
            paths:
              /test:
                get:
                  responses:
                    '200':
                      description: Success
        """.trimIndent()

        val overlayContent = """
            overlay: 1.0.0
            info:
              title: Test API with Overlay
              version: 1.0.1
            actions:
              - target: $.info.description
                update: "API with overlay applied"
        """.trimIndent()

        val openApiFile = tempDir.resolve("test_api.yaml")
        openApiFile.writeText(openApiContent)

        val overlayFile = tempDir.resolve("test_api_overlay.yaml")
        overlayFile.writeText(overlayContent)

        val result = OpenApiSpecification.getImplicitOverlayContent(openApiFile.canonicalPath)

        assertThat(result).isEqualTo(overlayContent)
    }

    @Test
    fun `getServers should return the list of servers from the OpenAPI spec`() {
        val openApiContent = """
            openapi: 3.0.3
            info:
              title: Test API
              version: 1.0.0
            servers:
              - url: https://api.example.com/v1
                description: Production server
              - url: https://staging.example.com/v1
                description: Staging server
            paths: {}
        """.trimIndent()

        val spec = OpenApiSpecification.fromYAML(openApiContent, "")
        val servers = spec.getServers()

        assertThat(servers).hasSize(2)
        assertThat(servers[0].url).isEqualTo("https://api.example.com/v1")
        assertThat(servers[0].description).isEqualTo("Production server")
        assertThat(servers[1].url).isEqualTo("https://staging.example.com/v1")
        assertThat(servers[1].description).isEqualTo("Staging server")
    }

    @Test
    fun `parseUnreferencedSchemas should return schemas not referenced in any API`() {
        val specContent = """
            openapi: 3.0.3
            info:
              title: Test API
              version: 1.0.0
            paths:
              /test:
                get:
                  responses:
                    '200':
                      description: Success
                      content:
                        application/json:
                          schema:
                            type: object
                            properties:
                              id:
                                type: string
            components:
              schemas:
                UnreferencedSchema:
                  type: object
                  properties:
                    value:
                      type: string
                AnotherUnreferenced:
                  type: string
        """.trimIndent()

        val spec = OpenApiSpecification.fromYAML(specContent, "")
        val unreferenced = spec.parseUnreferencedSchemas()

        assertThat(unreferenced.keys).containsExactlyInAnyOrder("(UnreferencedSchema)", "(AnotherUnreferenced)")
    }

    @Test
    fun `HEAD method should be supported in OpenAPI specification parsing`() {
        val openApiContent = """
            openapi: 3.0.0
            info:
              title: HEAD Method Test API
              version: 1.0.0
            paths:
              /status:
                head:
                  summary: Check resource status
                  responses:
                    200:
                      description: Resource exists
                      headers:
                        Last-Modified:
                          schema:
                            type: string
                    404:
                      description: Resource not found
        """.trimIndent()

        val spec = OpenApiSpecification.fromYAML(openApiContent, "")
        val feature = spec.toFeature()

        // Verify that HEAD scenarios are created
        val headScenarios = feature.scenarios.filter { it.httpRequestPattern.method == "HEAD" }
        assertThat(headScenarios).isNotEmpty

        // Verify the HEAD scenario details
        val headScenario = headScenarios.first()
        assertThat(headScenario.httpRequestPattern.httpPathPattern?.toInternalPath()).isEqualTo("/status")
        assertThat(headScenario.httpResponsePattern.status).isIn(200, 404)
    }

    @Test
    fun `HEAD method with internal examples should be loaded successfully for stub mode`() {
        val openApiContent = """
            openapi: 3.0.0
            info:
              title: HEAD Method with Internal Examples Test API
              version: 1.0.0
            paths:
              /resource/{id}:
                head:
                  summary: Check resource by ID
                  parameters:
                    - name: id
                      in: path
                      required: true
                      schema:
                        type: integer
                      examples:
                        SUCCESS:
                          value: "10"
                  responses:
                    200:
                      description: Resource exists
                      headers:
                        X-Resource-Status:
                          schema:
                            type: string
                          examples:
                            SUCCESS:
                              value: "found"
        """.trimIndent()

        val spec = OpenApiSpecification.fromYAML(openApiContent, "")
        val feature = spec.toFeature()

        // Test with HttpClient that stub works for HEAD method
        HttpStub(feature, port = testPort()).use { stub ->
            val response = stub.client.execute(
                HttpRequest("HEAD", "/resource/10"),
            )

            assertThat(response.status).isEqualTo(200)
            // Verify headers are present (values might be generated randomly)
            assertThat(response.headers).containsEntry("X-Resource-Status", "found")
        }
    }

    @Test
    fun `HEAD method with internal examples should show validation warning when example is invalid`() {
        // Simplified test without examples that cause parsing issues
        val openApiContent = """
            openapi: 3.0.0
            info:
              title: HEAD Method Validation Test
              version: 1.0.0
            paths:
              /resource/{id}:
                head:
                  summary: Check resource by ID
                  parameters:
                    - name: id
                      in: path
                      required: true
                      schema:
                        type: integer
                      examples:
                        BAD_EXAMPLE:
                          value: "not-an-integer"
                  responses:
                    200:
                      description: Resource exists
                      headers:
                        X-Resource-Status:
                          schema:
                            type: string
                          examples:
                            BAD_EXAMPLE:
                              value: "found"
        """.trimIndent()

        val spec = OpenApiSpecification.fromYAML(openApiContent, "")
        val feature = spec.toFeature()

        assertThatThrownBy {
            feature.validateExamplesOrException()
        }.satisfies({
            assertThat(it.message).contains("REQUEST.PARAMETERS.PATH.id")
        })

        val (output, _) =
            captureStandardOutput {
                HttpStub(feature, port = testPort()).use { stub ->
                }
            }

        assertThat(output).contains("REQUEST.PARAMETERS.PATH.id")
    }

    @Test
    fun `HEAD method scenarios should work in test mode`() {
        val openApiContent = """
            openapi: 3.0.0
            info:
              title: HEAD Method Test Mode API
              version: 1.0.0
            paths:
              /health:
                head:
                  summary: Health check
                  responses:
                    200:
                      description: Service is healthy
                      headers:
                        X-Health-Status:
                          schema:
                            type: string
        """.trimIndent()

        val spec = OpenApiSpecification.fromYAML(openApiContent, "")
        val feature = spec.toFeature()

        val results = feature.executeTests(object : TestExecutor {
            override fun execute(request: HttpRequest): HttpResponse {
                assertThat(request.method).isEqualTo("HEAD")
                assertThat(request.path).isEqualTo("/health")

                return HttpResponse(200, mapOf("X-Health-Status" to "healthy"), EmptyString)
            }
        })

        assertThat(results.success()).isTrue()
        assertThat(results.testCount).isGreaterThan(0)
    }

    @Test
    fun `HEAD method with internal examples and path params should run tests successfully`() {
        val openApiContent = """
            openapi: 3.0.0
            info:
              title: HEAD Method Test Mode with Internal Examples
              version: 1.0.0
            paths:
              /resource/{id}:
                head:
                  summary: Check resource by ID
                  parameters:
                    - name: id
                      in: path
                      required: true
                      schema:
                        type: integer
                      examples:
                        SUCCESS:
                          value: "42"
                  responses:
                    200:
                      description: Resource exists
                      headers:
                        X-Resource-Status:
                          schema:
                            type: string
                          examples:
                            SUCCESS:
                              value: "found"
        """.trimIndent()

        val spec = OpenApiSpecification.fromYAML(openApiContent, "")
        val feature = spec.toFeature()

        val results =
            feature.executeTests(object : TestExecutor {
                override fun execute(request: HttpRequest): HttpResponse {
                    assertThat(request.method).isEqualTo("HEAD")
                    assertThat(request.path).matches("/resource/\\d+")

                    return HttpResponse(200, mapOf("X-Resource-Status" to "found"), EmptyString)
                }
            })

        // Check that the contract tests passed
        assertThat(results.success()).isTrue()
        assertThat(results.testCount).isGreaterThan(0)
    }

    private fun ignoreButLogException(function: () -> OpenApiSpecification) {
        try {
            function()
        } catch (e: Throwable) {
            println(exceptionCauseMessage(e))
        }
    }

    @Test
    fun `openapi 3_1 recursive anyOf refs should not report missing schema`() {
        val spec =
            """
            openapi: 3.1.0
            info:
              title: AnyOf + Ref Example API
              version: 1.0.0
            paths:
              /items:
                post:
                  summary: Create an item that can be one of multiple shapes
                  requestBody:
                    required: true
                    content:
                      application/json:
                        schema:
                          anyOf:
                            - ${"$"}ref: '#/components/schemas/Book'
                            - ${"$"}ref: '#/components/schemas/Movie'
                  responses:
                    '201':
                      description: Item created
                      content:
                        application/json:
                          schema:
                            ${"$"}ref: '#/components/schemas/ItemResponse'
            components:
              schemas:
                Book:
                  type: object
                  required:
                    - type
                    - title
                    - author
                  properties:
                    type:
                      const: book
                    title:
                      type: string
                    author:
                      type: string
                    pages:
                      type: integer
                      minimum: 1
                    relatedItem:
                      description: Reference to another item, creating a cycle
                      anyOf:
                        - ${"$"}ref: '#/components/schemas/ItemResponse'
                        - type: "null"
                Movie:
                  type: object
                  required:
                    - type
                    - title
                    - director
                  properties:
                    type:
                      const: movie
                    title:
                      type: string
                    director:
                      type: string
                    durationMinutes:
                      type: integer
                      minimum: 1
                ItemResponse:
                  type: object
                  properties:
                    id:
                      type: string
                    item:
                      anyOf:
                        - ${"$"}ref: '#/components/schemas/Book'
                        - ${"$"}ref: '#/components/schemas/Movie'
            """.trimIndent()

        val (output, _) = captureStandardOutput { OpenApiSpecification.fromYAML(spec, "spec.yaml").toFeature() }

        assertThat(output).doesNotContain("Type (ItemResponse) does not exist")
        assertThat(output).doesNotContain("Failed to convert schema to internal representation")
    }

    @Test
    fun `parser errors should be printed as a WARNING statement on the console`() {
        val yaml =
            """
            openapi: 3.0.3
            info:
              title: Simple API
              version: 1.0.0
            paths:
              /data:
                post:
                  requestBody:
                    required: true
                    content:
                      application/json:
                        schema:
                          type: object
                          additionalProperties: []
                  responses:
                    '200':
                      description: Success
            """.trimIndent()

        val (output, _) = captureStandardOutput { OpenApiSpecification.fromYAML(yaml, "spec.yaml") }

        assertThat(output).contains("WARNING: The OpenAPI file spec.yaml was read successfully but with some issues")
        assertThat(output).contains("additionalProperties is not of type")
    }

    @Test
    fun `should warn when a request example has no matching response example during conversion`() {
        val (output, _) = captureStandardOutput {
            OpenApiSpecification.fromFile(
                "src/test/resources/openapi/inline_response_example_without_request.yaml",
            ).toFeature()
        }

        assertThat(output)
            .contains(missingResponseExampleErrorMessageForTest("complete_onboarding"))
    }

    @Test
    fun `should warn for unused request example per operation even when another operation reuses the same name`() {
        val spec = """
            openapi: 3.0.0
            info:
              title: Per operation unused warning
              version: 1.0.0
            paths:
              /abc/{id}:
                get:
                  parameters:
                    - in: path
                      name: id
                      required: true
                      schema:
                        type: integer
                      examples:
                        SUCCESS:
                          value: 10
                  responses:
                    '200':
                      description: OK
                      content:
                        application/json:
                          schema:
                            type: object
                            properties:
                              id:
                                type: integer
              /def/{id}:
                get:
                  parameters:
                    - in: path
                      name: id
                      required: true
                      schema:
                        type: integer
                      examples:
                        SUCCESS:
                          value: 20
                  responses:
                    '200':
                      description: OK
                      content:
                        application/json:
                          schema:
                            type: object
                            properties:
                              id:
                                type: integer
                          examples:
                            SUCCESS:
                              value:
                                id: 20
        """.trimIndent()

        val (output, _) = captureStandardOutput {
            OpenApiSpecification.fromYAML(spec, "per-operation-warning.yaml").toFeature()
        }

        assertThat(output).contains(missingResponseExampleErrorMessageForTest("SUCCESS"))
    }

    @Test
    fun `duplicate inline example names across operations should all be validated`() {
        val spec = """
            openapi: 3.0.0
            info:
              title: Duplicate Inline Example Names
              version: 1.0.0
            paths:
              /products:
                post:
                  requestBody:
                    required: true
                    content:
                      application/json:
                        schema:
                          ${"$"}ref: '#/components/schemas/Product'
                        examples:
                          SUCCESS:
                            value:
                              inventory: hundred
                  responses:
                    '200':
                      description: OK
                      content:
                        application/json:
                          schema:
                            ${"$"}ref: '#/components/schemas/Product'
                          examples:
                            SUCCESS:
                              value:
                                inventory: 100
              /orders:
                post:
                  requestBody:
                    required: true
                    content:
                      application/json:
                        schema:
                          ${"$"}ref: '#/components/schemas/Product'
                        examples:
                          SUCCESS:
                            value:
                              inventory: 200
                  responses:
                    '200':
                      description: OK
                      content:
                        application/json:
                          schema:
                            ${"$"}ref: '#/components/schemas/Product'
                          examples:
                            SUCCESS:
                              value:
                                inventory: 200
            components:
              schemas:
                Product:
                  type: object
                  required:
                    - inventory
                  properties:
                    inventory:
                      type: integer
        """.trimIndent()

        val feature = OpenApiSpecification.fromYAML(spec, "duplicate-inline-examples.yaml").toFeature()
        assertThat(feature.inlineNamedStubs.count { it.name == "SUCCESS" }).isEqualTo(2)

        val validationResults = ExampleValidationModule(specmaticConfig = SpecmaticConfig())
            .validateInlineExamples(feature = feature, examples = feature.inlineNamedStubs)

        val successExampleResult = validationResults.getValue("SUCCESS")
        assertThat(successExampleResult).isInstanceOf(Result.Failure::class.java)
    }

    @Test
    fun `contract tests should pick up both inline examples when names are duplicated across operations`() {
        val feature = OpenApiSpecification.fromYAML(
            duplicateExampleNameAcrossOperationsSpec(),
            "duplicate-inline-examples-contract-tests.yaml"
        ).toFeature()

        val seenPaths = mutableListOf<String>()
        val seenInventories = mutableListOf<Int>()
        val results = feature.executeTests(object : TestExecutor {
            override fun execute(request: HttpRequest): HttpResponse {
                seenPaths.add(request.path.orEmpty())
                val body = request.body as JSONObjectValue
                seenInventories.add(body.getInt("inventory"))
                return when (request.path) {
                    "/products" -> HttpResponse(200, parsedJSONObject("""{"inventory":100}"""))
                    "/orders" -> HttpResponse(200, parsedJSONObject("""{"inventory":200}"""))
                    else -> HttpResponse(500)
                }
            }
        })

        assertThat(results.success()).withFailMessage(results.report()).isTrue()
        assertThat(seenPaths).containsExactlyInAnyOrder("/products", "/orders")
        assertThat(seenInventories).containsExactlyInAnyOrder(100, 200)
    }

    @Test
    fun `stub should pick up both inline examples when names are duplicated across operations`() {
        val feature = OpenApiSpecification.fromYAML(
            duplicateExampleNameAcrossOperationsSpec(),
            "duplicate-inline-examples-stub.yaml"
        ).toFeature()

        HttpStub(feature, port = testPort()).use { stub ->
            val productResponse = stub.client.execute(
                HttpRequest(
                    method = "POST",
                    path = "/products",
                    body = parsedJSONObject("""{"inventory":100}""")
                )
            )

            val orderResponse = stub.client.execute(
                HttpRequest(
                    method = "POST",
                    path = "/orders",
                    body = parsedJSONObject("""{"inventory":200}""")
                )
            )

            assertThat(productResponse.status).isEqualTo(200)
            assertThat(productResponse.body).isEqualTo(parsedJSONObject("""{"inventory":100}"""))
            assertThat(orderResponse.status).isEqualTo(200)
            assertThat(orderResponse.body).isEqualTo(parsedJSONObject("""{"inventory":200}"""))
        }
    }

    @Test
    fun `duplicate inline example names across request media types should all be used`() {
        val feature = OpenApiSpecification.fromYAML(
            duplicateExampleNameAcrossRequestMediaTypesSpec(),
            "duplicate-inline-examples-request-media-types.yaml"
        ).toFeature()

        assertThat(feature.inlineNamedStubs.count { it.name == "SUCCESS" }).isEqualTo(3)

        val seenInventories = mutableListOf<Int>()
        val results = feature.executeTests(object : TestExecutor {
            override fun execute(request: HttpRequest): HttpResponse {
                val body = request.body as JSONObjectValue
                seenInventories.add(body.getInt("inventory"))
                return HttpResponse(200, parsedJSONObject("""{"result":"ok"}"""))
            }
        })

        assertThat(results.success()).withFailMessage(results.report()).isTrue()
        assertThat(seenInventories).containsExactlyInAnyOrder(100, 200, 300)
    }

    @Test
    fun `should throw an error when a response example has no matching request example during conversion in strict mode`() {
        val specPath = "src/test/resources/openapi/inline_response_example_without_request.yaml"
        val error = assertThrows<ContractException> {
            OpenApiSpecification.fromYAML(yamlContent= File(specPath).readText(), openApiFilePath = specPath, strictMode = true).toFeature()
        }

        assertThat(error.message)
            .isEqualTo(missingRequestExampleErrorMessage("success_response"))
    }



    @Test
    fun `should handle stringified json in response header value`() {
        val spec = OpenApiSpecification.fromFile("src/test/resources/openapi/specification/proxy_generated.yaml")
        val feature = spec.toFeature()
        HttpStub(feature, port = testPort()).use { stub ->
            stub.setExpectation(
                ScenarioStub(
                    HttpRequest("GET", "/todos/1"),
                    HttpResponse(
                        status = 200,
                        headers = mapOf(
                            "Nel" to """{"success_fraction":0.0,"report_to":"default","max_age":604800}"""
                        ),
                        body = JSONObjectValue(mapOf(
                            "id" to NumberValue(1)
                        ))
                    )
            ))
            val response = stub.client.execute(HttpRequest("GET", "/todos/1"))
            assertThat(response.headers["Nel"]).isNotNull
        }
    }

    @Test
    fun `should generate tests with different combinations of the query params`() {
        val spec = OpenApiSpecification.fromFile("src/test/resources/openapi/spec_with_query_params.yaml")
        val feature = spec.toFeature().enableGenerativeTesting()
        val testDescriptions = mutableListOf<String>()

        val results = feature.executeTests(object : TestExecutor {
            override fun execute(request: HttpRequest): HttpResponse {
                return HttpResponse(200, parsedJSONObject("""{ "id": 10 }"""))
            }

            override fun preExecuteScenario(scenario: Scenario, request: HttpRequest) {
                println(scenario.testDescription())
                println(request.toLogString())

                testDescriptions.add(scenario.testDescription())
            }
        })

        assertThat(testDescriptions).containsExactlyInAnyOrder(
            "+ve  Scenario: GET /orders -> 200 with a request where REQUEST.PARAMETERS.QUERY contains the params 'productId', 'status', 'quantity' AND status is set to 'fulfilled' from enum",
            "+ve  Scenario: GET /orders -> 200 with a request where REQUEST.PARAMETERS.QUERY contains the params 'productId', 'status', 'quantity' AND status is set to 'pending' from enum",
            "+ve  Scenario: GET /orders -> 200 with a request where REQUEST.PARAMETERS.QUERY contains the param 'quantity'",
            "+ve  Scenario: GET /orders -> 200 with a request where REQUEST.PARAMETERS.QUERY contains the params 'status', 'quantity' AND status is set to 'fulfilled' from enum",
            "+ve  Scenario: GET /orders -> 200 with a request where REQUEST.PARAMETERS.QUERY contains the params 'status', 'quantity' AND status is set to 'pending' from enum",
            "+ve  Scenario: GET /orders -> 200 with a request where REQUEST.PARAMETERS.QUERY contains the params 'productId', 'quantity'",
            "-ve  Scenario: GET /orders -> 4xx with a request where REQUEST.PARAMETERS.QUERY contains the params 'productId', 'status', 'quantity' AND productId is mutated from number to boolean AND status is set to 'fulfilled' from enum",
            "-ve  Scenario: GET /orders -> 4xx with a request where REQUEST.PARAMETERS.QUERY contains the params 'productId', 'status', 'quantity' AND productId is mutated from number to string AND status is set to 'pending' from enum",
            "-ve  Scenario: GET /orders -> 4xx with a request where REQUEST.PARAMETERS.QUERY contains the params 'productId', 'status', 'quantity' AND productId is mutated from number to boolean AND status is set to 'pending' from enum",
            "-ve  Scenario: GET /orders -> 4xx with a request where REQUEST.PARAMETERS.QUERY contains the params 'productId', 'status', 'quantity' AND productId is mutated from number to string AND status is set to 'fulfilled' from enum",
            "-ve  Scenario: GET /orders -> 4xx with a request where REQUEST.PARAMETERS.QUERY contains the params 'productId', 'status', 'quantity' AND status is mutated from (\"fulfilled\" or \"pending\") to \"fulfilled_\"",
            "-ve  Scenario: GET /orders -> 4xx with a request where REQUEST.PARAMETERS.QUERY contains the params 'productId', 'status', 'quantity' AND status is mutated from (\"fulfilled\" or \"pending\") to number",
            "-ve  Scenario: GET /orders -> 4xx with a request where REQUEST.PARAMETERS.QUERY contains the params 'productId', 'status', 'quantity' AND status is mutated from (\"fulfilled\" or \"pending\") to boolean",
            "-ve  Scenario: GET /orders -> 4xx with a request where REQUEST.PARAMETERS.QUERY contains the params 'productId', 'status', 'quantity' AND status is set to 'fulfilled' from enum AND quantity is mutated from number to boolean",
            "-ve  Scenario: GET /orders -> 4xx with a request where REQUEST.PARAMETERS.QUERY contains the params 'productId', 'status', 'quantity' AND status is set to 'pending' from enum AND quantity is mutated from number to string",
            "-ve  Scenario: GET /orders -> 4xx with a request where REQUEST.PARAMETERS.QUERY contains the params 'productId', 'status', 'quantity' AND status is set to 'fulfilled' from enum AND quantity is mutated from number to string",
            "-ve  Scenario: GET /orders -> 4xx with a request where REQUEST.PARAMETERS.QUERY contains the params 'productId', 'status', 'quantity' AND status is set to 'pending' from enum AND quantity is mutated from number to boolean",
            "-ve  Scenario: GET /orders -> 4xx with a request where REQUEST.PARAMETERS.QUERY contains the param 'quantity' AND quantity is mutated from number to boolean",
            "-ve  Scenario: GET /orders -> 4xx with a request where REQUEST.PARAMETERS.QUERY contains the param 'quantity' AND quantity is mutated from number to string",
            "-ve  Scenario: GET /orders -> 4xx with a request where REQUEST.PARAMETERS.QUERY contains the params 'productId', 'status' AND quantity which is a mandatory query param, is not sent"
        )
    }

    @Test
    fun `should generate tests with different combinations of the headers`() {
        val spec = OpenApiSpecification.fromFile("src/test/resources/openapi/spec_with_headers.yaml")
        val feature = spec.toFeature().enableGenerativeTesting()
        val testDescriptions = mutableListOf<String>()

        val results = feature.executeTests(object : TestExecutor {
            override fun execute(request: HttpRequest): HttpResponse {
                return HttpResponse(200, parsedJSONObject("""{ "id": 10 }"""))
            }

            override fun preExecuteScenario(scenario: Scenario, request: HttpRequest) {
                println(scenario.testDescription())
                println(request.toLogString())

                testDescriptions.add(scenario.testDescription())
            }
        })

        assertThat(testDescriptions).containsExactlyInAnyOrder(
            "+ve  Scenario: GET /orders -> 200 with a request where REQUEST.PARAMETERS.HEADER contains the headers 'X-Product-Id', 'X-Order-Status', 'X-Quantity', 'X-Request-Source' AND X-Order-Status is set to 'fulfilled' from enum",
            "+ve  Scenario: GET /orders -> 200 with a request where REQUEST.PARAMETERS.HEADER contains the headers 'X-Product-Id', 'X-Order-Status', 'X-Quantity', 'X-Request-Source' AND X-Order-Status is set to 'pending' from enum",
            "+ve  Scenario: GET /orders -> 200 with a request where REQUEST.PARAMETERS.HEADER contains the headers 'X-Product-Id', 'X-Quantity'",
            "+ve  Scenario: GET /orders -> 200 with a request where REQUEST.PARAMETERS.HEADER contains the headers 'X-Product-Id', 'X-Quantity', 'X-Request-Source'",
            "+ve  Scenario: GET /orders -> 200 with a request where REQUEST.PARAMETERS.HEADER contains the headers 'X-Product-Id', 'X-Order-Status', 'X-Quantity' AND X-Order-Status is set to 'fulfilled' from enum",
            "+ve  Scenario: GET /orders -> 200 with a request where REQUEST.PARAMETERS.HEADER contains the headers 'X-Product-Id', 'X-Order-Status', 'X-Quantity' AND X-Order-Status is set to 'pending' from enum",
            "-ve  Scenario: GET /orders -> 4xx with a request where REQUEST.PARAMETERS.HEADER contains the headers 'X-Product-Id', 'X-Order-Status', 'X-Quantity', 'X-Request-Source' AND X-Product-Id is mutated from number to boolean AND X-Order-Status is set to 'fulfilled' from enum",
            "-ve  Scenario: GET /orders -> 4xx with a request where REQUEST.PARAMETERS.HEADER contains the headers 'X-Product-Id', 'X-Order-Status', 'X-Quantity', 'X-Request-Source' AND X-Product-Id is mutated from number to string AND X-Order-Status is set to 'pending' from enum",
            "-ve  Scenario: GET /orders -> 4xx with a request where REQUEST.PARAMETERS.HEADER contains the headers 'X-Product-Id', 'X-Order-Status', 'X-Quantity', 'X-Request-Source' AND X-Product-Id is mutated from number to boolean AND X-Order-Status is set to 'pending' from enum",
            "-ve  Scenario: GET /orders -> 4xx with a request where REQUEST.PARAMETERS.HEADER contains the headers 'X-Product-Id', 'X-Order-Status', 'X-Quantity', 'X-Request-Source' AND X-Product-Id is mutated from number to string AND X-Order-Status is set to 'fulfilled' from enum",
            "-ve  Scenario: GET /orders -> 4xx with a request where REQUEST.PARAMETERS.HEADER contains the headers 'X-Product-Id', 'X-Order-Status', 'X-Quantity', 'X-Request-Source' AND X-Order-Status is mutated from (\"fulfilled\" or \"pending\") to \"fulfilled_\"",
            "-ve  Scenario: GET /orders -> 4xx with a request where REQUEST.PARAMETERS.HEADER contains the headers 'X-Product-Id', 'X-Order-Status', 'X-Quantity', 'X-Request-Source' AND X-Order-Status is mutated from (\"fulfilled\" or \"pending\") to number",
            "-ve  Scenario: GET /orders -> 4xx with a request where REQUEST.PARAMETERS.HEADER contains the headers 'X-Product-Id', 'X-Order-Status', 'X-Quantity', 'X-Request-Source' AND X-Order-Status is mutated from (\"fulfilled\" or \"pending\") to boolean",
            "-ve  Scenario: GET /orders -> 4xx with a request where REQUEST.PARAMETERS.HEADER contains the headers 'X-Product-Id', 'X-Order-Status', 'X-Quantity', 'X-Request-Source' AND X-Order-Status is set to 'fulfilled' from enum AND X-Quantity is mutated from number to boolean",
            "-ve  Scenario: GET /orders -> 4xx with a request where REQUEST.PARAMETERS.HEADER contains the headers 'X-Product-Id', 'X-Order-Status', 'X-Quantity', 'X-Request-Source' AND X-Order-Status is set to 'pending' from enum AND X-Quantity is mutated from number to string",
            "-ve  Scenario: GET /orders -> 4xx with a request where REQUEST.PARAMETERS.HEADER contains the headers 'X-Product-Id', 'X-Order-Status', 'X-Quantity', 'X-Request-Source' AND X-Order-Status is set to 'fulfilled' from enum AND X-Quantity is mutated from number to string",
            "-ve  Scenario: GET /orders -> 4xx with a request where REQUEST.PARAMETERS.HEADER contains the headers 'X-Product-Id', 'X-Order-Status', 'X-Quantity', 'X-Request-Source' AND X-Order-Status is set to 'pending' from enum AND X-Quantity is mutated from number to boolean",
            "-ve  Scenario: GET /orders -> 4xx with a request where REQUEST.PARAMETERS.HEADER contains the headers 'X-Product-Id', 'X-Quantity' AND X-Product-Id is mutated from number to boolean",
            "-ve  Scenario: GET /orders -> 4xx with a request where REQUEST.PARAMETERS.HEADER contains the headers 'X-Product-Id', 'X-Quantity' AND X-Product-Id is mutated from number to string",
            "-ve  Scenario: GET /orders -> 4xx with a request where REQUEST.PARAMETERS.HEADER contains the headers 'X-Product-Id', 'X-Quantity' AND X-Quantity is mutated from number to boolean",
            "-ve  Scenario: GET /orders -> 4xx with a request where REQUEST.PARAMETERS.HEADER contains the headers 'X-Product-Id', 'X-Quantity' AND X-Quantity is mutated from number to string",
            "-ve  Scenario: GET /orders -> 4xx with a request where REQUEST.PARAMETERS.HEADER contains the headers 'X-Order-Status', 'X-Quantity', 'X-Request-Source' AND X-Product-Id which is a mandatory header, is not sent",
            "-ve  Scenario: GET /orders -> 4xx with a request where REQUEST.PARAMETERS.HEADER contains the headers 'X-Product-Id', 'X-Order-Status', 'X-Request-Source' AND X-Quantity which is a mandatory header, is not sent"
        )
    }

    @Test
    fun `should generate tests with different combinations of the request body`() {
        val spec = OpenApiSpecification.fromFile("src/test/resources/openapi/spec_with_simple_request_body.yaml")
        val feature = spec.toFeature().enableGenerativeTesting()
        val testDescriptions = mutableListOf<String>()

        val results = feature.executeTests(object : TestExecutor {
            override fun execute(request: HttpRequest): HttpResponse {
                return HttpResponse(200, parsedJSONObject("""{ "id": 10 }"""))
            }

            override fun preExecuteScenario(scenario: Scenario, request: HttpRequest) {
                println(scenario.testDescription())
                println(request.toLogString())

                testDescriptions.add(scenario.testDescription())
            }
        })

        assertThat(testDescriptions).containsExactlyInAnyOrder(
            "+ve  Scenario: POST /orders -> 200 with a request where REQUEST.BODY contains all the keys AND the key status is set to 'fulfilled' from enum",
            "+ve  Scenario: POST /orders -> 200 with a request where REQUEST.BODY contains all the keys AND the key status is set to 'pending' from enum",
            "+ve  Scenario: POST /orders -> 200 with a request where REQUEST.BODY contains only the mandatory keys",
            "-ve  Scenario: POST /orders -> 4xx with a request where REQUEST.BODY has been omitted",
            "-ve  Scenario: POST /orders -> 4xx with a request where REQUEST.BODY contains all the keys AND the key productId is mutated from number to null AND status is set to 'fulfilled' from enum",
            "-ve  Scenario: POST /orders -> 4xx with a request where REQUEST.BODY contains all the keys AND the key productId is mutated from number to boolean AND status is set to 'pending' from enum",
            "-ve  Scenario: POST /orders -> 4xx with a request where REQUEST.BODY contains all the keys AND the key productId is mutated from number to string AND status is set to 'fulfilled' from enum",
            "-ve  Scenario: POST /orders -> 4xx with a request where REQUEST.BODY contains all the keys AND the key productId is mutated from number to null AND status is set to 'pending' from enum",
            "-ve  Scenario: POST /orders -> 4xx with a request where REQUEST.BODY contains all the keys AND the key productId is mutated from number to boolean AND status is set to 'fulfilled' from enum",
            "-ve  Scenario: POST /orders -> 4xx with a request where REQUEST.BODY contains all the keys AND the key productId is mutated from number to string AND status is set to 'pending' from enum",
            "-ve  Scenario: POST /orders -> 4xx with a request where REQUEST.BODY contains all the keys AND the key status is mutated from (\"fulfilled\" or \"pending\") to \"fulfilled_\"",
            "-ve  Scenario: POST /orders -> 4xx with a request where REQUEST.BODY contains all the keys AND the key status is mutated from (\"fulfilled\" or \"pending\") to null",
            "-ve  Scenario: POST /orders -> 4xx with a request where REQUEST.BODY contains all the keys AND the key status is mutated from (\"fulfilled\" or \"pending\") to number",
            "-ve  Scenario: POST /orders -> 4xx with a request where REQUEST.BODY contains all the keys AND the key status is mutated from (\"fulfilled\" or \"pending\") to boolean",
            "-ve  Scenario: POST /orders -> 4xx with a request where REQUEST.BODY contains all the keys AND the key status is set to 'fulfilled' from enum AND quantity is mutated from number to null",
            "-ve  Scenario: POST /orders -> 4xx with a request where REQUEST.BODY contains all the keys AND the key status is set to 'pending' from enum AND quantity is mutated from number to boolean",
            "-ve  Scenario: POST /orders -> 4xx with a request where REQUEST.BODY contains all the keys AND the key status is set to 'fulfilled' from enum AND quantity is mutated from number to string",
            "-ve  Scenario: POST /orders -> 4xx with a request where REQUEST.BODY contains all the keys AND the key status is set to 'fulfilled' from enum AND quantity is mutated from number to boolean",
            "-ve  Scenario: POST /orders -> 4xx with a request where REQUEST.BODY contains all the keys AND the key status is set to 'pending' from enum AND quantity is mutated from number to null",
            "-ve  Scenario: POST /orders -> 4xx with a request where REQUEST.BODY contains all the keys AND the key status is set to 'pending' from enum AND quantity is mutated from number to string",
            "-ve  Scenario: POST /orders -> 4xx with a request where REQUEST.BODY contains only the mandatory keys AND the key quantity is mutated from number to null",
            "-ve  Scenario: POST /orders -> 4xx with a request where REQUEST.BODY contains only the mandatory keys AND the key quantity is mutated from number to boolean",
            "-ve  Scenario: POST /orders -> 4xx with a request where REQUEST.BODY contains only the mandatory keys AND the key quantity is mutated from number to string"
        )
    }

    @Test
    fun `should parse two levels of anonymous oneOf objects`() {
        val spec =
            """
            openapi: 3.0.3
            paths:
              /order:
                post:
                  summary: Create a payment order
                  requestBody:
                    content:
                      application/json:
                        schema:
                          ${"$"}ref: '#/components/schemas/OrderInfo'
                  responses:
                    '200':
                      description: Payment order created successfully
            components:
              schemas:
                Details:
                  oneOf:
                    - type: object
                      required:
                      - id
                      properties:
                        id:
                          type: string
                      required:
                        - id
                    - type: object
                      required:
                        - ref_id
                      properties:
                        ref_id:
                          type: string
                      required:
                        - ref_id
                OrderInfo:
                  type: object
                  required:
                  - orderInfo
                  properties:
                    orderInfo:
                      oneOf:
                        - type: object
                          required:
                          - orderRef
                          properties:
                            orderRef:
                              type: string
                        - type: object
                          properties:
                            order:
                              type: object
                              properties:
                                details:
                                  ${"$"}ref: '#/components/schemas/Details'
                OrderRef:
                  type: object
                  required:
                  - orderRef
                  properties:
                    orderRef:
                      type: string
                Order:
                  type: object
                  properties:
                    order:
                      type: object
                      properties:
                        details:
                          ${"$"}ref: '#/components/schemas/Details'
            """.trimIndent()

        val feature = OpenApiSpecification.fromYAML(spec, "").toFeature()
        val anyPattern = feature.scenarios.first().resolver.getPattern("(Details)") as? AnyPattern ?: fail("Expected AnyPattern")

        assertThat(anyPattern.pattern).doesNotHaveAnyElementsOfTypes(DeferredPattern::class.java)
    }

    @Test
    fun `contract test generation should drop combinations where accept and response content types do not match`() {
        val spec = """
            openapi: 3.1.0
            info:
              title: Sample API with Accept Header
              version: 1.0.0
            paths:
              /products:
                get:
                  parameters:
                    - name: Accept
                      in: header
                      required: true
                      schema:
                        type: string
                        enum:
                          - application/json
                          - text/plain
                  responses:
                    '200':
                      description: Successful response
                      content:
                        application/json:
                          schema:
                            type: object
                        text/plain:
                          schema:
                            type: string
        """.trimIndent()

        val testCount = OpenApiSpecification.fromYAML(spec, "").toFeature().generateContractTests().toList().size

        assertThat(testCount).isEqualTo(2)
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("formExplodedObjectQueryExampleCases")
    fun `inline form exploded object query examples are serialized to wire keys`(case: FormExplodedObjectQueryExampleCase) {
        val feature = OpenApiSpecification.fromFile(case.specPath).toFeature()

        val request = feature.inlineNamedStubs.single { it.name == "SUCCESS" }.stub.request
        val validationResults = ExampleValidationModule(specmaticConfig = SpecmaticConfig())
            .validateInlineExamples(feature = feature, examples = feature.inlineNamedStubs)
        val queryParams = request.queryParams.asMap()

        assertThat(queryParams).containsAllEntriesOf(case.expectedQueryParams)
        case.unexpectedQueryParams.forEach { queryParamKey ->
            assertThat(queryParams).doesNotContainKey(queryParamKey)
        }
        assertThat(validationResults.getValue("SUCCESS")).isInstanceOf(Result.Success::class.java)
    }

    @Test
    fun `inline examples validate same-pattern query parameter collisions using serialized wire key`() {
        val spec = """
            openapi: 3.0.0
            info:
              title: Same Pattern Query Param Collision Inline Example
              version: 1.0.0
            paths:
              /data:
                get:
                  parameters:
                    - in: query
                      name: info
                      required: false
                      style: form
                      explode: true
                      schema:
                        type: object
                        required:
                          - name
                        properties:
                          age:
                            type: integer
                          name:
                            type: string
                      examples:
                        SUCCESS:
                          value:
                            age: 45
                            name: Jane
                    - in: query
                      name: age
                      required: false
                      schema:
                        type: integer
                  responses:
                    '200':
                      description: OK
                      content:
                        application/json:
                          schema:
                            type: object
                            required:
                              - id
                            properties:
                              id:
                                type: integer
                          examples:
                            SUCCESS:
                              value:
                                id: 10
        """.trimIndent()

        val feature = OpenApiSpecification.fromYAML(spec, "").toFeature()

        val request = feature.inlineNamedStubs.single { it.name == "SUCCESS" }.stub.request
        val validationResults = ExampleValidationModule(specmaticConfig = SpecmaticConfig())
            .validateInlineExamples(feature = feature, examples = feature.inlineNamedStubs)

        assertThat(request.queryParams.asMap()).containsExactlyEntriesOf(mapOf("age" to "45", "name" to "Jane"))
        assertThat(validationResults.getValue("SUCCESS")).isInstanceOf(Result.Success::class.java)
    }

    @Test
    fun `inline examples validate execute and mock through scalar declared last collision owner in lenient mode`() {
        val spec = """
            openapi: 3.0.0
            info:
              title: Scalar Last Query Param Collision Inline Example
              version: 1.0.0
            paths:
              /data:
                get:
                  parameters:
                    - in: query
                      name: info
                      required: false
                      style: form
                      explode: true
                      schema:
                        type: object
                        properties:
                          age:
                            type: integer
                      examples:
                        SUCCESS:
                          value:
                            age: abc
                    - in: query
                      name: age
                      required: false
                      schema:
                        type: string
                  responses:
                    '200':
                      description: OK
                      content:
                        application/json:
                          schema:
                            type: object
                            required:
                              - id
                            properties:
                              id:
                                type: integer
                          examples:
                            SUCCESS:
                              value:
                                id: 10
        """.trimIndent()
        val feature = OpenApiSpecification.fromYAML(spec, "", lenientMode = true).toFeature()
        val validationResults = ExampleValidationModule(specmaticConfig = SpecmaticConfig())
            .validateInlineExamples(feature = feature, examples = feature.inlineNamedStubs)
        val seenQueryParams = mutableListOf<Map<String, String>>()

        val results = feature.executeTests(object : TestExecutor {
            override fun execute(request: HttpRequest): HttpResponse {
                seenQueryParams.add(request.queryParams.asMap())
                return HttpResponse(200, parsedJSONObject("""{"id": 10}"""))
            }
        })

        assertThat(validationResults.getValue("SUCCESS")).isInstanceOf(Result.Success::class.java)
        assertThat(results.success()).withFailMessage(results.report()).isTrue()
        assertThat(seenQueryParams).anySatisfy(Consumer { queryParams ->
            assertThat(queryParams).containsEntry("age", "abc")
            assertThat(queryParams).doesNotContainKey("info")
        })

        HttpStub(feature, port = freePort()).use { stub ->
            val response = stub.client.execute(
                HttpRequest("GET", "/data", queryParams = QueryParameters(mapOf("age" to "abc")))
            )

            assertThat(response.status).isEqualTo(200)
            assertThat(response.body).isEqualTo(parsedJSONObject("""{"id": 10}"""))
        }
    }

    @Test
    fun `inline examples fail validation through object property declared last collision owner in lenient mode`() {
        val spec = """
            openapi: 3.0.0
            info:
              title: Object Last Query Param Collision Invalid Inline Example
              version: 1.0.0
            paths:
              /data:
                get:
                  parameters:
                    - in: query
                      name: age
                      required: false
                      schema:
                        type: string
                    - in: query
                      name: info
                      required: false
                      style: form
                      explode: true
                      schema:
                        type: object
                        required:
                          - name
                        properties:
                          age:
                            type: integer
                          name:
                            type: string
                      examples:
                        SUCCESS:
                          value:
                            age: abc
                            name: Jane
                  responses:
                    '200':
                      description: OK
                      content:
                        application/json:
                          schema:
                            type: object
                            required:
                              - id
                            properties:
                              id:
                                type: integer
                          examples:
                            SUCCESS:
                              value:
                                id: 10
        """.trimIndent()
        val feature = OpenApiSpecification.fromYAML(spec, "", lenientMode = true).toFeature()

        val validationResults = ExampleValidationModule(specmaticConfig = SpecmaticConfig())
            .validateInlineExamples(feature = feature, examples = feature.inlineNamedStubs)
        val validationResult = validationResults.getValue("SUCCESS")

        assertThat(validationResult).isInstanceOf(Result.Failure::class.java)
        assertThat(validationResult.reportString()).contains("REQUEST.PARAMETERS.QUERY.age")
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("formExplodedObjectQueryExampleCases")
    fun `contract tests use serialized query property keys from inline examples`(case: FormExplodedObjectQueryExampleCase) {
        val feature = OpenApiSpecification.fromFile(case.specPath).toFeature()
        val seenQueryParams = mutableListOf<Map<String, String>>()

        val results = feature.executeTests(object : TestExecutor {
            override fun execute(request: HttpRequest): HttpResponse {
                seenQueryParams.add(request.queryParams.asMap())
                return HttpResponse(200, parsedJSONObject("""{"id": 10}"""))
            }
        })

        assertThat(results.success()).withFailMessage(results.report()).isTrue()
        assertThat(seenQueryParams).anySatisfy(Consumer { queryParams ->
            assertThat(queryParams).containsAllEntriesOf(case.expectedQueryParams)
            case.unexpectedQueryParams.forEach { queryParamKey ->
                assertThat(queryParams).doesNotContainKey(queryParamKey)
            }
        })
    }

    @Test
    fun `contract tests use inferred nested object query syntax from parameter examples`() {
        val spec = """
            openapi: 3.0.0
            info:
              title: Nested Object Query Example
              version: 1.0.0
            paths:
              /people:
                get:
                  parameters:
                    - in: query
                      name: details
                      required: true
                      schema:
                        type: object
                        required:
                          - name
                          - address
                        properties:
                          name:
                            type: string
                          address:
                            type: array
                            items:
                              type: object
                              required:
                                - street
                                - city
                              properties:
                                street:
                                  type: string
                                city:
                                  type: string
                      example: name=Jack&address[0].street=Baker Street&address[0].city=London
                  responses:
                    '200':
                      description: OK
                      content:
                        application/json:
                          schema:
                            type: object
                            required:
                              - id
                            properties:
                              id:
                                type: integer
                          examples:
                            SUCCESS:
                              value:
                                id: 10
        """.trimIndent()

        val seenQueryParams = mutableListOf<Map<String, String>>()
        val feature = OpenApiSpecification.fromYAML(spec, "").toFeature()

        val results = feature.executeTests(object : TestExecutor {
            override fun execute(request: HttpRequest): HttpResponse {
                seenQueryParams.add(request.queryParams.asMap())
                return HttpResponse(200, parsedJSONObject("""{"id": 10}"""))
            }
        })

        assertThat(results.success()).withFailMessage(results.report()).isTrue()
        assertThat(seenQueryParams).anySatisfy(Consumer { queryParams ->
            assertThat(queryParams).containsKey("name")
            assertThat(queryParams).containsKey("address[0].street")
            assertThat(queryParams).containsKey("address[0].city")
            assertThat(queryParams).doesNotContainKey("details")
        })
    }

    @Test
    fun `contract tests use parameter dot-wrapped nested object query syntax from parameter examples`() {
        val spec = """
            openapi: 3.0.0
            info:
              title: Nested Object Query Parameter Dot Wrapped Example
              version: 1.0.0
            paths:
              /products/search:
                get:
                  parameters:
                    - in: query
                      name: filter
                      required: true
                      schema:
                        type: object
                        required:
                          - price
                        properties:
                          price:
                            type: object
                            required:
                              - min
                              - max
                            properties:
                              min:
                                type: string
                              max:
                                type: string
                      example: filter.price.min=50&filter.price.max=150
                  responses:
                    '200':
                      description: OK
                      content:
                        application/json:
                          schema:
                            type: object
                            required:
                              - id
                            properties:
                              id:
                                type: integer
                          examples:
                            SUCCESS:
                              value:
                                id: 10
        """.trimIndent()

        val seenQueryParams = mutableListOf<Map<String, String>>()
        val feature = OpenApiSpecification.fromYAML(spec, "").toFeature()

        val results = feature.executeTests(object : TestExecutor {
            override fun execute(request: HttpRequest): HttpResponse {
                seenQueryParams.add(request.queryParams.asMap())
                return HttpResponse(200, parsedJSONObject("""{"id": 10}"""))
            }
        })

        assertThat(results.success()).withFailMessage(results.report()).isTrue()
        assertThat(seenQueryParams).anySatisfy(Consumer { queryParams ->
            assertThat(queryParams).containsKeys("filter.price.min", "filter.price.max")
            assertThat(queryParams).doesNotContainKey("filter")
            assertThat(queryParams).doesNotContainKey("price.min")
        })
    }

    @Test
    fun `named nested object query parameter examples are used as concrete contract test requests`() {
        val spec = """
            openapi: 3.0.0
            info:
              title: Nested Object Query Named Example
              version: 1.0.0
            paths:
              /people:
                get:
                  parameters:
                    - in: query
                      name: details
                      required: true
                      schema:
                        type: object
                        required:
                          - name
                          - address
                        properties:
                          name:
                            type: string
                          address:
                            type: array
                            items:
                              type: object
                              required:
                                - street
                                - city
                              properties:
                                street:
                                  type: string
                                city:
                                  type: string
                      examples:
                        SUCCESS:
                          value: name=Jack&address[0].street=Baker Street&address[0].city=London
                  responses:
                    '200':
                      description: OK
                      content:
                        application/json:
                          schema:
                            type: object
                            required:
                              - id
                            properties:
                              id:
                                type: integer
                          examples:
                            SUCCESS:
                              value:
                                id: 10
        """.trimIndent()

        val seenQueryParams = mutableListOf<Map<String, String>>()
        val feature = OpenApiSpecification.fromYAML(spec, "").toFeature()

        val results = feature.executeTests(object : TestExecutor {
            override fun execute(request: HttpRequest): HttpResponse {
                seenQueryParams.add(request.queryParams.asMap())
                return HttpResponse(200, parsedJSONObject("""{"id": 10}"""))
            }
        })

        assertThat(results.success()).withFailMessage(results.report()).isTrue()
        assertThat(seenQueryParams).anySatisfy(Consumer { queryParams ->
            assertThat(queryParams).containsEntry("name", "Jack")
            assertThat(queryParams).containsEntry("address[0].street", "Baker Street")
            assertThat(queryParams).containsEntry("address[0].city", "London")
            assertThat(queryParams).doesNotContainKey("details")
        })
    }

    @Test
    fun `positive generated contract tests preserve inferred nested object and array query syntax`() {
        val feature = OpenApiSpecification.fromYAML(nestedObjectAndArrayQuerySpec(), "").toFeature()

        val queryParams = generatedPositiveRequests(feature).single().queryParams.asMap()

        assertThat(queryParams).containsKey("category")
        assertThat(queryParams).containsKey("price.min")
        assertThat(queryParams).containsKey("price.max")
        assertThat(queryParams.keys).anyMatch { it.matches(Regex("variants\\[[0-9]+]\\.color")) }
        assertThat(queryParams.keys).anyMatch { it.matches(Regex("variants\\[[0-9]+]\\.sizes\\[[0-9]+]")) }
        assertThat(queryParams).doesNotContainKey("filter")
    }

    @Test
    fun `positive generated contract tests encode nested array query keys in request URLs`() {
        val feature = OpenApiSpecification.fromYAML(nestedObjectAndArrayQuerySpec(), "").toFeature()

        val url = generatedPositiveRequests(feature).single().getURL("http://localhost")

        assertThat(url).contains("variants%5B")
        assertThat(url).doesNotContain("variants[")
    }

    @Test
    fun `negative generated contract tests preserve inferred nested object and array query syntax`() {
        val feature = OpenApiSpecification.fromYAML(nestedObjectAndArrayQuerySpec(), "").toFeature()
        val nonEmptyNegativeRequests = generatedNegativeRequests(feature).filter { it.queryParams.paramPairs.isNotEmpty() }

        assertThat(nonEmptyNegativeRequests).isNotEmpty
        assertThat(nonEmptyNegativeRequests).allSatisfy { request ->
            val queryParams = request.queryParams.asMap()

            assertThat(queryParams.keys).doesNotContain("filter")
            assertThat(queryParams.keys).allSatisfy { queryKey ->
                assertThat(queryKey).matches("category|price\\.min|price\\.max|variants\\[[0-9]+]\\.color|variants\\[[0-9]+]\\.sizes\\[[0-9]+]")
            }
        }
        assertThat(nonEmptyNegativeRequests).anySatisfy(Consumer { request ->
            val queryKeys = request.queryParams.keys

            assertThat(queryKeys).contains("price.min")
            assertThat(queryKeys).anyMatch { it.matches(Regex("variants\\[[0-9]+]\\.sizes\\[[0-9]+]")) }
        })
    }

    @Test
    fun `external nested object query examples are loaded and run as concrete contract tests`(@TempDir(cleanup = CleanupMode.ALWAYS) tempDir: File) {
        val examplesDir = tempDir.resolve("examples").also(File::mkdirs)
        examplesDir.resolve("nested-object-query.json").writeText(
            nestedQueryExternalExample(
                queryParams = mapOf(
                    "price.min" to "50",
                    "price.max" to "150"
                )
            )
        )
        val seenQueryParams = mutableListOf<Map<String, String>>()
        val feature = OpenApiSpecification.fromYAML(
            nestedObjectOnlyQuerySpec(includeParameterExample = false),
            "",
            exampleDirPaths = listOf(examplesDir.canonicalPath)
        ).toFeature().loadExternalisedExamples()

        val results = feature.executeTests(object : TestExecutor {
            override fun execute(request: HttpRequest): HttpResponse {
                seenQueryParams.add(request.queryParams.asMap())
                return HttpResponse(200, parsedJSONObject("""{"id": 10}"""))
            }
        })

        assertThat(results.success()).withFailMessage(results.report()).isTrue()
        assertThat(seenQueryParams).anySatisfy(Consumer { queryParams ->
            assertThat(queryParams).containsEntry("price.min", "50")
            assertThat(queryParams).containsEntry("price.max", "150")
            assertThat(queryParams).doesNotContainKey("filter")
        })
    }

    @Test
    fun `external nested array query examples are loaded and run as concrete contract tests`(@TempDir(cleanup = CleanupMode.ALWAYS) tempDir: File) {
        val examplesDir = tempDir.resolve("examples").also(File::mkdirs)
        examplesDir.resolve("nested-array-query.json").writeText(
            nestedQueryExternalExample(
                queryParams = mapOf(
                    "variants[0].color" to "black",
                    "variants[0].sizes[0]" to "9"
                )
            )
        )
        val seenQueryParams = mutableListOf<Map<String, String>>()
        val feature = OpenApiSpecification.fromYAML(
            nestedArrayOnlyQuerySpec(includeParameterExample = false),
            "",
            exampleDirPaths = listOf(examplesDir.canonicalPath)
        ).toFeature().loadExternalisedExamples()

        val results = feature.executeTests(object : TestExecutor {
            override fun execute(request: HttpRequest): HttpResponse {
                seenQueryParams.add(request.queryParams.asMap())
                return HttpResponse(200, parsedJSONObject("""{"id": 10}"""))
            }
        })

        assertThat(results.success()).withFailMessage(results.report()).isTrue()
        assertThat(seenQueryParams).anySatisfy(Consumer { queryParams ->
            assertThat(queryParams).containsEntry("variants[0].color", "black")
            assertThat(queryParams).containsEntry("variants[0].sizes[0]", "9")
            assertThat(queryParams).doesNotContainKey("filter")
        })
    }

    @Test
    fun `inline examples can use empty nested object and array query markers`() {
        val cases = listOf(
            Triple(nestedEmptyObjectQuerySpec(), "filter.data", true),
            Triple(nestedEmptyArrayQuerySpec(), "filter.data", false)
        )

        cases.forEach { (spec, expectedQueryKey, generatedContractTestShouldPreserveEmptyMarker) ->
            val seenQueryParams = mutableListOf<Map<String, String>>()
            val feature = OpenApiSpecification.fromYAML(spec, "").toFeature()
            val validationResults = ExampleValidationModule(specmaticConfig = SpecmaticConfig())
                .validateInlineExamples(feature = feature, examples = feature.inlineNamedStubs)

            val results = feature.executeTests(object : TestExecutor {
                override fun execute(request: HttpRequest): HttpResponse {
                    seenQueryParams.add(request.queryParams.asMap())
                    return HttpResponse(200, parsedJSONObject("""{"id": 10}"""))
                }
            })

            assertThat(validationResults.values).allSatisfy { result ->
                assertThat(result).isInstanceOf(Result.Success::class.java)
            }
            assertThat(results.success()).withFailMessage(results.report()).isTrue()

            if (generatedContractTestShouldPreserveEmptyMarker) {
                assertThat(seenQueryParams).anySatisfy(Consumer { queryParams ->
                    assertThat(queryParams).containsEntry(expectedQueryKey, "")
                })
            }
        }
    }

    @Test
    fun `external examples can use empty nested object and array query markers`(@TempDir(cleanup = CleanupMode.ALWAYS) tempDir: File) {
        val cases = listOf(
            nestedEmptyObjectQuerySpec(),
            nestedEmptyArrayQuerySpec()
        )

        cases.forEachIndexed { index, spec ->
            val exampleFile = tempDir.resolve("empty-container-query-$index.json").apply {
                writeText(nestedQueryExternalExample(queryParams = mapOf("filter.data" to "")))
            }
            val feature = OpenApiSpecification.fromYAML(spec, "").toFeature()

            val validationResult = ExampleValidationModule(specmaticConfig = SpecmaticConfig()).validateExample(feature, exampleFile)

            assertThat(validationResult).isInstanceOf(Result.Success::class.java)
        }
    }

    @Test
    fun `generated contract tests use default syntax for nested object query params when examples are absent`() {
        val feature = OpenApiSpecification.fromYAML(nestedObjectOnlyQuerySpec(includeParameterExample = false), "").toFeature()
        val positiveQueryParams = generatedPositiveRequests(feature).single().queryParams.asMap()
        val nonEmptyNegativeRequests = generatedNegativeRequests(feature).filter { it.queryParams.paramPairs.isNotEmpty() }

        assertThat(positiveQueryParams.keys).contains("price.min", "price.max")
        assertThat(positiveQueryParams).doesNotContainKey("filter")
        assertThat(nonEmptyNegativeRequests).isNotEmpty
        assertThat(nonEmptyNegativeRequests).allSatisfy { request ->
            assertThat(request.queryParams.keys).allSatisfy { queryKey ->
                assertThat(queryKey).matches("price\\.min|price\\.max")
            }
        }
    }

    @Test
    fun `generated contract tests use default syntax for nested array query params when examples are absent`() {
        val feature = OpenApiSpecification.fromYAML(nestedArrayOnlyQuerySpec(includeParameterExample = false), "").toFeature()
        val positiveQueryParams = generatedPositiveRequests(feature).single().queryParams.asMap()
        val nonEmptyNegativeRequests = generatedNegativeRequests(feature).filter { it.queryParams.paramPairs.isNotEmpty() }

        assertThat(positiveQueryParams.keys).anyMatch { it.matches(Regex("variants\\[[0-9]+]\\.color")) }
        assertThat(positiveQueryParams.keys).anyMatch { it.matches(Regex("variants\\[[0-9]+]\\.sizes\\[[0-9]+]")) }
        assertThat(positiveQueryParams).doesNotContainKey("filter")
        assertThat(nonEmptyNegativeRequests).isNotEmpty
        assertThat(nonEmptyNegativeRequests).allSatisfy { request ->
            assertThat(request.queryParams.keys).allSatisfy { queryKey ->
                assertThat(queryKey).matches("variants\\[[0-9]+]\\.color|variants\\[[0-9]+]\\.sizes\\[[0-9]+]")
            }
        }
    }

    @Test
    fun `external examples do not establish nested object query syntax when inline examples are absent`(@TempDir(cleanup = CleanupMode.ALWAYS) tempDir: File) {
        val examplesDir = tempDir.resolve("examples").also(File::mkdirs)
        val exampleFile = examplesDir.resolve("nested-query.json").apply {
            writeText(nestedObjectAndArrayExternalExample(
                queryParams = mapOf(
                    "category" to "shoes",
                    "price[min]" to "50",
                    "price[max]" to "150",
                    "variants[0][color]" to "black",
                    "variants[0][sizes][0]" to "9"
                )
            ))
        }
        val feature = OpenApiSpecification.fromYAML(
            nestedObjectAndArrayQuerySpec(includeParameterExample = false),
            "",
            exampleDirPaths = listOf(examplesDir.canonicalPath)
        ).toFeature().loadExternalisedExamples()

        val nestedObjectQueryParam = feature.scenarios.single().httpRequestPattern.httpQueryParamPattern.nestedObjectQueryParams.single()
        val validationResult = ExampleValidationModule(specmaticConfig = SpecmaticConfig()).validateExample(feature, exampleFile)

        assertThat(nestedObjectQueryParam.syntax).isEqualTo(
            ObjectQuerySyntax(ObjectQueryRoot.Unwrapped, QueryPropertyStyle.Dot, QueryArrayIndexStyle.Bracket)
        )
        assertThat(validationResult).isInstanceOf(Result.Failure::class.java)
        assertThat((validationResult as Result.Failure).reportString()).contains("does not match inferred dot property syntax")
    }

    @Test
    fun `external examples conflicting with inline nested query syntax are rejected`(@TempDir(cleanup = CleanupMode.ALWAYS) tempDir: File) {
        val exampleFile = tempDir.resolve("conflicting-nested-query.json").apply {
            writeText(nestedObjectAndArrayExternalExample(
                queryParams = mapOf(
                    "category" to "shoes",
                    "price[min]" to "50",
                    "price[max]" to "150",
                    "variants[0][color]" to "black",
                    "variants[0][sizes][0]" to "9"
                )
            ))
        }
        val feature = OpenApiSpecification.fromYAML(nestedObjectAndArrayQuerySpec(), "").toFeature()

        val validationResult = ExampleValidationModule(specmaticConfig = SpecmaticConfig()).validateExample(feature, exampleFile)

        assertThat(validationResult).isInstanceOf(Result.Failure::class.java)
        assertThat((validationResult as Result.Failure).reportString()).contains("does not match inferred dot property syntax")
    }

    @Test
    fun `invalid inline nested query parameter example reports an OpenAPI lint violation with a source path`() {
        val report = nestedQuerySpecLoadFailureReport(
            nestedObjectOnlyQuerySpec().replace(
                "example: price.min=50&price.max=150",
                "example: prize.min=50"
            )
        )

        assertThat(report).contains(OpenApiLintViolations.INVALID_NESTED_QUERY_PARAMETER_EXAMPLE.id)
        assertThat(report).contains("parameters[0].example")
        assertThat(report).contains("No example of query parameter filter demonstrates how nested properties should be serialized as query parameters.")
    }

    @Test
    fun `invalid named nested query parameter example reports an OpenAPI lint violation with a source path`() {
        val report = nestedQuerySpecLoadFailureReport(invalidNamedNestedQueryExampleSpec())

        assertThat(report).contains(OpenApiLintViolations.INVALID_NESTED_QUERY_PARAMETER_EXAMPLE.id)
        assertThat(report).contains("parameters[0].examples.SUCCESS.value")
        assertThat(report).contains("Unknown query object property \"prize\" at root")
    }

    @Test
    fun `inline nested query parameter examples parse scalar leaves before validation`() {
        val feature = OpenApiSpecification.fromYAML(invalidNestedQueryScalarExampleSpec(), "").toFeature()
        val (_, validationResult) = feature.validateAndFilterExamples()
        val report = (validationResult as Result.Failure).reportString()

        assertThat(report).contains("REQUEST.PARAMETERS.QUERY.filter.price.min")
        assertThat(report).contains("""example "SUCCESS" contained value "50EUR" of type string""")
        assertThat(report).doesNotContain("REQUEST.PARAMETERS.QUERY.filter.price.max")
        assertThat(report).doesNotContain("""example "SUCCESS" contained value "150" of type string""")
    }

    @Test
    fun `inline nested query parameter examples parse top level scalar leaves before validation`() {
        val feature = OpenApiSpecification.fromYAML(nestedQueryTopLevelScalarExampleSpec(), "").toFeature()
        val (_, validationResult) = feature.validateAndFilterExamples()

        assertThat(validationResult.isSuccess()).withFailMessage(validationResult.reportString()).isTrue()
    }

    @Test
    fun `unsupported composed nested query parameter schema reports an OpenAPI lint violation with a source path`() {
        val report = nestedQuerySpecLoadFailureReport(unsupportedComposedNestedQuerySchemaSpec())

        assertThat(report).contains(OpenApiLintViolations.UNSUPPORTED_NESTED_QUERY_PARAMETER_SCHEMA.id)
        assertThat(report).contains("parameters[0].schema.properties.price")
        assertThat(report).contains("Composed object query schemas are not supported")
    }

    @Test
    fun `mock matches nested object query params and coerces numeric leaves`() {
        val feature = OpenApiSpecification.fromYAML(nestedObjectAndArrayQuerySpec(), "").toFeature()

        HttpStub(feature, port = freePort()).use { stub ->
            val response = stub.client.execute(
                HttpRequest(
                    "GET",
                    "/products/search",
                    queryParams = QueryParameters(
                        listOf(
                            "category" to "shoes",
                            "price.min" to "50",
                            "price.max" to "150",
                            "variants[0].color" to "black",
                            "variants[0].sizes[0]" to "9"
                        )
                    )
                )
            )

            assertThat(response.status).isEqualTo(200)
        }
    }

    @Test
    fun `contract tests with nested object and array query params pass against real mock`() {
        val feature = OpenApiSpecification.fromYAML(nestedObjectAndArrayQuerySpec(), "").toFeature()

        HttpStub(feature, port = freePort()).use { stub ->
            val results = feature.executeTests(stub.client)

            assertThat(results.success()).withFailMessage(results.report()).isTrue()
        }
    }

    @Test
    fun `mock rejects nested object query params using syntax different from inline example`() {
        val feature = OpenApiSpecification.fromYAML(nestedObjectAndArrayQuerySpec(), "").toFeature()

        HttpStub(feature, port = freePort()).use { stub ->
            val response = stub.client.execute(
                HttpRequest(
                    "GET",
                    "/products/search",
                    queryParams = QueryParameters(
                        listOf(
                            "category" to "shoes",
                            "price[min]" to "50",
                            "price[max]" to "150",
                            "variants[0][color]" to "black",
                            "variants[0][sizes][0]" to "9"
                        )
                    )
                )
            )

            assertThat(response.status).isEqualTo(400)
        }
    }

    @Test
    fun `mock matches empty nested object and array query markers`() {
        val cases = listOf(
            nestedEmptyObjectQuerySpec(),
            nestedEmptyArrayQuerySpec()
        )

        cases.forEach { spec ->
            val feature = OpenApiSpecification.fromYAML(spec, "").toFeature()

            HttpStub(feature, port = freePort()).use { stub ->
                val response = stub.client.execute(
                    HttpRequest(
                        "GET",
                        "/products/search",
                        queryParams = QueryParameters(mapOf("filter.data" to ""))
                    )
                )

                assertThat(response.status).isEqualTo(200)
            }
        }
    }

    @Test
    fun `mock matches loaded external nested object query examples`(@TempDir(cleanup = CleanupMode.ALWAYS) tempDir: File) {
        val examplesDir = tempDir.resolve("examples").also(File::mkdirs)
        val exampleFile = examplesDir.resolve("nested-object-query.json").apply {
            writeText(
                nestedQueryExternalExample(
                    queryParams = mapOf(
                        "price.min" to "50",
                        "price.max" to "150"
                    )
                )
            )
        }
        val feature = OpenApiSpecification.fromYAML(
            nestedObjectOnlyQuerySpec(includeParameterExample = false),
            "",
            exampleDirPaths = listOf(examplesDir.canonicalPath)
        ).toFeature().loadExternalisedExamples()

        HttpStub(feature, listOf(ScenarioStub.readFromFile(exampleFile)), port = freePort()).use { stub ->
            val response = stub.client.execute(
                HttpRequest(
                    "GET",
                    "/products/search",
                    queryParams = QueryParameters(
                        mapOf(
                            "price.min" to "50",
                            "price.max" to "150"
                        )
                    )
                )
            )

            assertThat(response.status).isEqualTo(200)
            assertThat(response.body).isEqualTo(parsedJSONObject("""{"id": 10}"""))
        }
    }

    @Test
    fun `external nested object query examples preserve numeric query leaf values during validation`(@TempDir(cleanup = CleanupMode.ALWAYS) tempDir: File) {
        val examplesDir = tempDir.resolve("examples").also(File::mkdirs)
        examplesDir.resolve("nested-object-query.json").writeText(
            """
            {
              "http-request": {
                "method": "GET",
                "path": "/products/search",
                "query": {
                  "category": "shoes",
                  "price.min": 50,
                  "price.max": 150,
                  "variants[0].color": "black",
                  "variants[0].sizes[0]": 9
                }
              },
              "http-response": {
                "status": 200,
                "body": {
                  "id": 10
                }
              }
            }
            """.trimIndent()
        )
        val feature = OpenApiSpecification.fromYAML(
            nestedObjectAndArrayQuerySpec(),
            "",
            exampleDirPaths = listOf(examplesDir.canonicalPath)
        ).toFeature().loadExternalisedExamples()

        val (_, validationResult) = feature.validateAndFilterExamples()

        assertThat(validationResult.isSuccess()).withFailMessage(validationResult.reportString()).isTrue()
    }

    @Test
    fun `external nested object query examples preserve numeric unwrapped root leaves during validation`(@TempDir(cleanup = CleanupMode.ALWAYS) tempDir: File) {
        val examplesDir = tempDir.resolve("examples").also(File::mkdirs)
        examplesDir.resolve("my-day-details_200.json").writeText(
            """
            {
              "http-request": {
                "method": "GET",
                "path": "/my-day-details",
                "query": {
                  "mydayId": "TAAC041761259272ZSPB",
                  "status": 200,
                  "code": 200,
                  "method.status": "GET",
                  "errors[0].code": "ERROR",
                  "data": "",
                  "request": "",
                  "header": ""
                }
              },
              "http-response": {
                "status": 200,
                "body": {
                  "status": 200,
                  "code": 0
                }
              }
            }
            """.trimIndent()
        )
        val feature = OpenApiSpecification.fromYAML(
            telstraStyleNestedResponseQuerySpec().replace(
                """
                MicroserviceError:
                  type: object
                  properties:
                    code:
                      type: string
                """.trimIndent(),
                """
                MicroserviceError:
                  type: object
                  properties:
                    code:
                      type: integer
                """.trimIndent()
            ),
            "",
            exampleDirPaths = listOf(examplesDir.canonicalPath)
        ).toFeature().loadExternalisedExamples()

        val (_, validationResult) = feature.validateAndFilterExamples()

        assertThat(validationResult.isSuccess()).withFailMessage(validationResult.reportString()).isTrue()
    }

    fun `external nested object query example reports missing required key inside level two object`(@TempDir(cleanup = CleanupMode.ALWAYS) tempDir: File) {
        val report = nestedObjectAndArrayExternalExampleValidationReport(
            tempDir,
            queryParams = mapOf(
                "category" to "shoes",
                "price.min" to 50,
                "variants[0].color" to "black",
                "variants[0].sizes[0]" to 9
            )
        )

        assertThat(report).contains("REQUEST.PARAMETERS.QUERY.price.max")
        assertThat(report).contains("R2001: Missing required property")
    }

    @Test
    fun `external nested object query example reports missing required key inside level two array item`(@TempDir(cleanup = CleanupMode.ALWAYS) tempDir: File) {
        val report = nestedObjectAndArrayExternalExampleValidationReport(
            tempDir,
            queryParams = mapOf(
                "category" to "shoes",
                "price.min" to 50,
                "price.max" to 150,
                "variants[0].sizes[0]" to 9
            )
        )

        assertThat(report).contains("REQUEST.PARAMETERS.QUERY.variants[0].color")
        assertThat(report).contains("R2001: Missing required property")
    }

    @Test
    fun `external nested object query example reports scalar type mismatch inside level two object`(@TempDir(cleanup = CleanupMode.ALWAYS) tempDir: File) {
        val report = nestedObjectAndArrayExternalExampleValidationReport(
            tempDir,
            queryParams = mapOf(
                "category" to "shoes",
                "price.min" to "abc",
                "price.max" to 150,
                "variants[0].color" to "black",
                "variants[0].sizes[0]" to 9
            )
        )

        assertThat(report).contains("REQUEST.PARAMETERS.QUERY.price.min")
        assertThat(report).contains("Specification expected type number")
        assertThat(report).doesNotContain("REQUEST.PARAMETERS.QUERY.price.max")
    }

    @Test
    fun `external bracket-wrapped nested object query example reports serialized query key breadcrumb`(@TempDir(cleanup = CleanupMode.ALWAYS) tempDir: File) {
        val examplesDir = tempDir.resolve("examples").also(File::mkdirs)
        examplesDir.resolve("my-day-details_200.json").writeText(
            """
            {
              "http-request": {
                "method": "GET",
                "path": "/my-day-details",
                "query": {
                  "mydayId": "TAAC041761259272ZSPB",
                  "msResponse[status]": 200,
                  "msResponse[errors][0][code]": "ERROR"
                }
              },
              "http-response": {
                "status": 200,
                "body": {
                  "status": 200
                }
              }
            }
            """.trimIndent()
        )
        val spec = """
            openapi: 3.0.1
            info:
              title: Bracket Wrapped Nested Query Breadcrumb
              version: 1.0.0
            paths:
              /my-day-details:
                get:
                  parameters:
                    - name: mydayId
                      in: query
                      required: true
                      schema:
                        type: string
                    - name: msResponse
                      in: query
                      required: true
                      schema:
                        ${"$"}ref: '#/components/schemas/MicroserviceResponse'
                      example: msResponse[status]=200&msResponse[errors][0][message]=ERROR
                  responses:
                    '200':
                      description: OK
                      content:
                        application/json:
                          schema:
                            ${"$"}ref: '#/components/schemas/MicroserviceResponse'
            components:
              schemas:
                MicroserviceError:
                  type: object
                  properties:
                    message:
                      type: string
                MicroserviceResponse:
                  type: object
                  required:
                    - status
                  properties:
                    status:
                      type: integer
                    errors:
                      type: array
                      items:
                        ${"$"}ref: '#/components/schemas/MicroserviceError'
        """.trimIndent()
        val feature = OpenApiSpecification.fromYAML(
            spec,
            "",
            exampleDirPaths = listOf(examplesDir.canonicalPath)
        ).toFeature().loadExternalisedExamples()

        val (_, validationResult) = feature.validateAndFilterExamples()
        val report = validationResult.reportString()

        assertThat(validationResult).isInstanceOf(Result.Failure::class.java)
        assertThat(report).contains("REQUEST.PARAMETERS.QUERY.msResponse[errors][0][code]")
        assertThat(report).contains("Unknown query object property \"code\"")
        assertThat(report).doesNotContain("REQUEST.PARAMETERS.QUERY.msResponse.errors[0].code")
    }

    @Test
    fun `external nested object query example reports scalar type mismatch inside level two array item`(@TempDir(cleanup = CleanupMode.ALWAYS) tempDir: File) {
        val report = nestedObjectAndArrayExternalExampleValidationReport(
            tempDir,
            queryParams = mapOf(
                "category" to "shoes",
                "price.min" to 50,
                "price.max" to 150,
                "variants[0].color" to "black",
                "variants[0].sizes[0]" to "abc"
            )
        )

        assertThat(report).contains("REQUEST.PARAMETERS.QUERY.variants[0].sizes[0]")
        assertThat(report).contains("Specification expected type number")
    }

    @Test
    fun `external nested query empty container marker fails when level two container cannot be empty`(@TempDir(cleanup = CleanupMode.ALWAYS) tempDir: File) {
        val objectReport = emptyContainerExternalExampleValidationReport(tempDir, nestedEmptyObjectWithRequiredChildQuerySpec())
        val arrayReport = emptyContainerExternalExampleValidationReport(
            tempDir,
            nestedEmptyArrayItemWithRequiredChildQuerySpec(),
            queryParams = mapOf("filter.data[0]" to "")
        )

        assertThat(objectReport).contains("REQUEST.PARAMETERS.QUERY.filter.data.name")
        assertThat(objectReport).contains("R2001: Missing required property")
        assertThat(arrayReport).contains("REQUEST.PARAMETERS.QUERY.filter.data[0].name")
        assertThat(arrayReport).contains("R2001: Missing required property")
    }

    @Test
    fun `mock matches loaded external nested array query examples`(@TempDir(cleanup = CleanupMode.ALWAYS) tempDir: File) {
        val examplesDir = tempDir.resolve("examples").also(File::mkdirs)
        val exampleFile = examplesDir.resolve("nested-array-query.json").apply {
            writeText(
                nestedQueryExternalExample(
                    queryParams = mapOf(
                        "variants[0].color" to "black",
                        "variants[0].sizes[0]" to "9"
                    )
                )
            )
        }
        val feature = OpenApiSpecification.fromYAML(
            nestedArrayOnlyQuerySpec(includeParameterExample = false),
            "",
            exampleDirPaths = listOf(examplesDir.canonicalPath)
        ).toFeature().loadExternalisedExamples()

        HttpStub(feature, listOf(ScenarioStub.readFromFile(exampleFile)), port = freePort()).use { stub ->
            val response = stub.client.execute(
                HttpRequest(
                    "GET",
                    "/products/search",
                    queryParams = QueryParameters(
                        mapOf(
                            "variants[0].color" to "black",
                            "variants[0].sizes[0]" to "9"
                        )
                    )
                )
            )

            assertThat(response.status).isEqualTo(200)
            assertThat(response.body).isEqualTo(parsedJSONObject("""{"id": 10}"""))
        }
    }

    @Test
    fun `mock recognizes nested object query params with default syntax when examples are absent`() {
        val feature = OpenApiSpecification.fromYAML(nestedObjectOnlyQuerySpec(includeParameterExample = false), "").toFeature()

        HttpStub(feature, port = freePort()).use { stub ->
            val response = stub.client.execute(
                HttpRequest(
                    "GET",
                    "/products/search",
                    queryParams = QueryParameters(
                        mapOf(
                            "price.min" to "50",
                            "price.max" to "150"
                        )
                    )
                )
            )

            assertThat(response.status).isEqualTo(200)
        }
    }

    @Test
    fun `mock recognizes nested array query params with default syntax when examples are absent`() {
        val feature = OpenApiSpecification.fromYAML(nestedArrayOnlyQuerySpec(includeParameterExample = false), "").toFeature()

        HttpStub(feature, port = freePort()).use { stub ->
            val response = stub.client.execute(
                HttpRequest(
                    "GET",
                    "/products/search",
                    queryParams = QueryParameters(
                        mapOf(
                            "variants[0].color" to "black",
                            "variants[0].sizes[0]" to "9"
                        )
                    )
                )
            )

            assertThat(response.status).isEqualTo(200)
        }
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("formExplodedObjectQueryExampleCases")
    fun `mock uses serialized query property keys from inline object query examples`(case: FormExplodedObjectQueryExampleCase) {
        val feature = OpenApiSpecification.fromFile(case.specPath).toFeature()

        HttpStub(feature, port = freePort()).use { stub ->
            val response = stub.client.execute(
                HttpRequest("GET", "/data", queryParams = QueryParameters(case.expectedQueryParams))
            )

            assertThat(response.status).isEqualTo(200)
            assertThat(response.body).isEqualTo(parsedJSONObject("""{"id": 10}"""))
        }
    }

    @Test
    fun `should use path item parameter examples for path query and header when generating example driven tests`() {
        val spec = """
            openapi: 3.0.0
            info:
              title: Path Item Parameter Examples
              version: 1.0.0
            paths:
              /orders/{orderId}:
                parameters:
                  - in: path
                    name: orderId
                    required: true
                    schema:
                      type: integer
                    examples:
                      SUCCESS:
                        value: 42
                  - in: query
                    name: includeDetails
                    required: true
                    schema:
                      type: boolean
                    examples:
                      SUCCESS:
                        value: true
                  - in: header
                    name: X-Tenant-Id
                    required: true
                    schema:
                      type: string
                    examples:
                      SUCCESS:
                        value: tenant-123
                get:
                  responses:
                    '200':
                      description: OK
                      content:
                        application/json:
                          schema:
                            type: object
                            required:
                              - status
                            properties:
                              status:
                                type: string
                          examples:
                            SUCCESS:
                              value:
                                status: ok
        """.trimIndent()

        var seenRequestPath: String? = null
        var seenQueryValue: String? = null
        var seenHeaderValue: String? = null

        val feature = OpenApiSpecification.fromYAML(spec, "").toFeature()
        val results = feature.executeTests(object : TestExecutor {
            override fun execute(request: HttpRequest): HttpResponse {
                if (request.path == "/orders/42") {
                    seenRequestPath = request.path
                    seenQueryValue = request.queryParams.asMap()["includeDetails"]
                    seenHeaderValue = request.headers["X-Tenant-Id"]
                }

                return HttpResponse(200, parsedJSONObject("""{"status":"ok"}"""))
            }
        })

        assertThat(results.success()).withFailMessage(results.report()).isTrue()
        assertThat(seenRequestPath).isEqualTo("/orders/42")
        assertThat(seenQueryValue).isEqualTo("true")
        assertThat(seenHeaderValue).isEqualTo("tenant-123")
    }

    @Test
    fun `should use path item parameter examples when request example exists but response has no body`() {
        val spec = """
            openapi: 3.0.0
            info:
              title: Path Item Parameters With No Body Response
              version: 1.0.0
            paths:
              /tasks/{taskId}:
                parameters:
                  - in: path
                    name: taskId
                    required: true
                    schema:
                      type: string
                    examples:
                      COMPLETE:
                        value: task-10
                  - in: query
                    name: dryRun
                    required: true
                    schema:
                      type: boolean
                    examples:
                      COMPLETE:
                        value: false
                  - in: header
                    name: X-Mode
                    required: true
                    schema:
                      type: string
                    examples:
                      COMPLETE:
                        value: batch
                delete:
                  responses:
                    '204':
                      description: Deleted
        """.trimIndent()

        var matchedExampleRequest = false
        val feature = OpenApiSpecification.fromYAML(spec, "").toFeature()
        val results = feature.executeTests(object : TestExecutor {
            override fun execute(request: HttpRequest): HttpResponse {
                if (request.method == "DELETE" && request.path == "/tasks/task-10" && request.queryParams.asMap()["dryRun"] == "false" && request.headers["X-Mode"] == "batch") {
                    matchedExampleRequest = true
                }
                return HttpResponse(204)
            }
        })

        assertThat(results.success()).withFailMessage(results.report()).isTrue()
        assertThat(matchedExampleRequest).isTrue()
    }

    private fun duplicateExampleNameAcrossOperationsSpec(): String {
        return """
            openapi: 3.0.0
            info:
              title: Duplicate Inline Example Names
              version: 1.0.0
            paths:
              /products:
                post:
                  requestBody:
                    required: true
                    content:
                      application/json:
                        schema:
                          ${"$"}ref: '#/components/schemas/Product'
                        examples:
                          SUCCESS:
                            value:
                              inventory: 100
                  responses:
                    '200':
                      description: OK
                      content:
                        application/json:
                          schema:
                            ${"$"}ref: '#/components/schemas/Product'
                          examples:
                            SUCCESS:
                              value:
                                inventory: 100
              /orders:
                post:
                  requestBody:
                    required: true
                    content:
                      application/json:
                        schema:
                          ${"$"}ref: '#/components/schemas/Product'
                        examples:
                          SUCCESS:
                            value:
                              inventory: 200
                  responses:
                    '200':
                      description: OK
                      content:
                        application/json:
                          schema:
                            ${"$"}ref: '#/components/schemas/Product'
                          examples:
                            SUCCESS:
                              value:
                                inventory: 200
            components:
              schemas:
                Product:
                  type: object
                  required:
                    - inventory
                  properties:
                    inventory:
                      type: integer
        """.trimIndent()
    }

    private fun duplicateExampleNameAcrossRequestMediaTypesSpec(): String {
        return """
            openapi: 3.0.0
            info:
              title: Duplicate Example Names Across Request Media Types
              version: 1.0.0
            paths:
              /products:
                post:
                  requestBody:
                    required: true
                    content:
                      application/json:
                        schema:
                          ${"$"}ref: '#/components/schemas/Product'
                        examples:
                          SUCCESS:
                            value:
                              inventory: 100
                      application/problem+json:
                        schema:
                          ${"$"}ref: '#/components/schemas/Product'
                        examples:
                          SUCCESS:
                            value:
                              inventory: 200
                      application/merge-patch+json:
                        schema:
                          ${"$"}ref: '#/components/schemas/Product'
                        examples:
                          SUCCESS:
                            value:
                              inventory: 300
                  responses:
                    '200':
                      description: OK
                      content:
                        application/json:
                          schema:
                            type: object
                            required:
                              - result
                            properties:
                              result:
                                type: string
                          examples:
                            SUCCESS:
                              value:
                                result: ok
            components:
              schemas:
                Product:
                  type: object
                  required:
                    - inventory
                  properties:
                    inventory:
                      type: integer
        """.trimIndent()
    }

    private fun nestedObjectAndArrayQuerySpec(includeParameterExample: Boolean = true): String {
        val parameterExample = if (includeParameterExample) {
            "                      example: category=shoes&price.min=50&price.max=150&variants[0].color=black&variants[0].sizes[0]=9"
        } else {
            ""
        }

        return """
            openapi: 3.0.0
            info:
              title: Nested Object And Array Query
              version: 1.0.0
            paths:
              /products/search:
                get:
                  parameters:
                    - in: query
                      name: filter
                      required: true
                      schema:
                        type: object
                        required:
                          - category
                          - price
                          - variants
                        properties:
                          category:
                            type: string
                          price:
                            type: object
                            required:
                              - min
                              - max
                            properties:
                              min:
                                type: number
                              max:
                                type: number
                          variants:
                            type: array
                            items:
                              type: object
                              required:
                                - color
                                - sizes
                              properties:
                                color:
                                  type: string
                                sizes:
                                  type: array
                                  items:
                                    type: number
$parameterExample
                  responses:
                    '200':
                      description: OK
                      content:
                        application/json:
                          schema:
                            type: object
                            required:
                              - id
                            properties:
                              id:
                                type: integer
                          examples:
                            SUCCESS:
                              value:
                                id: 10
        """.trimIndent()
    }

    private fun telstraStyleNestedResponseQuerySpec(): String {
        return """
            openapi: 3.0.1
            info:
              title: Telstra Style Nested Response Query
              version: 1.0.0
            paths:
              /my-day-details:
                get:
                  parameters:
                    - name: mydayId
                      in: query
                      required: true
                      schema:
                        type: string
                    - name: msResponse
                      in: query
                      required: true
                      schema:
                        ${"$"}ref: '#/components/schemas/MicroserviceResponse'
                      example: method.status=GET&errors[0].code=ERROR
                  responses:
                    '200':
                      description: OK
                      content:
                        application/json:
                          schema:
                            ${"$"}ref: '#/components/schemas/MicroserviceResponse'
            components:
              schemas:
                HttpMethod:
                  type: object
                MicroserviceError:
                  type: object
                  properties:
                    code:
                      type: string
                MicroserviceResponse:
                  type: object
                  required:
                    - status
                  properties:
                    status:
                      type: integer
                      format: int32
                    code:
                      type: integer
                      format: int32
                      deprecated: true
                    method:
                      ${"$"}ref: '#/components/schemas/HttpMethod'
                    errors:
                      type: array
                      items:
                        ${"$"}ref: '#/components/schemas/MicroserviceError'
                    data:
                      type: object
                    request:
                      type: object
                    header:
                      type: object
                      additionalProperties:
                        type: string
        """.trimIndent()
    }

    private fun nestedQuerySpecLoadFailureReport(spec: String): String {
        var report = ""

        assertThatThrownBy {
            OpenApiSpecification.fromYAML(spec, "spec.yaml").toFeature()
        }.isInstanceOf(ContractException::class.java)
            .satisfies(Consumer { exception ->
                report = (exception as ContractException).report()
            })

        return report
    }

    private fun invalidNamedNestedQueryExampleSpec(): String {
        return """
            openapi: 3.0.0
            info:
              title: Invalid Named Nested Query Example
              version: 1.0.0
            paths:
              /products/search:
                get:
                  parameters:
                    - in: query
                      name: filter
                      required: true
                      schema:
                        type: object
                        required:
                          - price
                        properties:
                          price:
                            type: object
                            properties:
                              min:
                                type: string
                              max:
                                type: string
                      examples:
                        SUCCESS:
                          value: prize[min]=50&price[max]=150
                  responses:
                    '200':
                      description: OK
                      content:
                        application/json:
                          schema:
                            type: object
                            properties:
                              id:
                                type: integer
                          examples:
                            SUCCESS:
                              value:
                                id: 10
        """.trimIndent()
    }

    private fun invalidNestedQueryScalarExampleSpec(): String {
        return """
            openapi: 3.0.0
            info:
              title: Invalid Nested Query Scalar Example
              version: 1.0.0
            paths:
              /products/search:
                get:
                  parameters:
                    - in: query
                      name: filter
                      required: true
                      schema:
                        type: object
                        required:
                          - price
                        properties:
                          price:
                            type: object
                            properties:
                              min:
                                type: integer
                              max:
                                type: integer
                      examples:
                        SUCCESS:
                          value: price[min]=50EUR&price[max]=150
                  responses:
                    '200':
                      description: OK
                      content:
                        application/json:
                          schema:
                            type: object
                            required:
                              - id
                            properties:
                              id:
                                type: integer
                          examples:
                            SUCCESS:
                              value:
                                id: 10
        """.trimIndent()
    }

    private fun nestedQueryTopLevelScalarExampleSpec(): String {
        return """
            openapi: 3.0.0
            info:
              title: Nested Query Top Level Scalar Example
              version: 1.0.0
            paths:
              /my-day-details:
                get:
                  parameters:
                    - name: mydayId
                      in: query
                      required: true
                      schema:
                        type: string
                      examples:
                        SUCCESS:
                          value: abc123
                    - name: msResponse
                      in: query
                      required: true
                      schema:
                        ${"$"}ref: '#/components/schemas/MicroserviceResponse'
                      examples:
                        SUCCESS:
                          value: status=10&method.status=10&errors[0].code=10
                  responses:
                    '200':
                      description: OK
                      content:
                        application/json:
                          schema:
                            ${"$"}ref: '#/components/schemas/MicroserviceResponse'
                          examples:
                            SUCCESS:
                              value:
                                status: 10
                                method:
                                  status: 10
                                errors:
                                  - code: "10"
            components:
              schemas:
                HttpMethod:
                  type: object
                MicroserviceError:
                  type: object
                  properties:
                    code:
                      type: string
                MicroserviceResponse:
                  type: object
                  required:
                    - status
                  properties:
                    status:
                      type: integer
                    method:
                      ${"$"}ref: '#/components/schemas/HttpMethod'
                    errors:
                      type: array
                      items:
                        ${"$"}ref: '#/components/schemas/MicroserviceError'
        """.trimIndent()
    }

    private fun unsupportedComposedNestedQuerySchemaSpec(): String {
        return """
            openapi: 3.0.0
            info:
              title: Unsupported Composed Nested Query Schema
              version: 1.0.0
            paths:
              /products/search:
                get:
                  parameters:
                    - in: query
                      name: filter
                      required: true
                      schema:
                        type: object
                        properties:
                          price:
                            oneOf:
                              - type: object
                                properties:
                                  min:
                                    type: string
                              - type: object
                                properties:
                                  max:
                                    type: string
                      example: price.min=50
                  responses:
                    '200':
                      description: OK
                      content:
                        application/json:
                          schema:
                            type: object
                            properties:
                              id:
                                type: integer
        """.trimIndent()
    }

    private fun nestedObjectOnlyQuerySpec(includeParameterExample: Boolean = true): String {
        val parameterExample = if (includeParameterExample) {
            "                      example: price.min=50&price.max=150"
        } else {
            ""
        }

        return """
            openapi: 3.0.0
            info:
              title: Nested Object Query
              version: 1.0.0
            paths:
              /products/search:
                get:
                  parameters:
                    - in: query
                      name: filter
                      required: true
                      schema:
                        type: object
                        required:
                          - price
                        properties:
                          price:
                            type: object
                            required:
                              - min
                              - max
                            properties:
                              min:
                                type: string
                              max:
                                type: string
$parameterExample
                  responses:
                    '200':
                      description: OK
                      content:
                        application/json:
                          schema:
                            type: object
                            required:
                              - id
                            properties:
                              id:
                                type: integer
                          examples:
                            SUCCESS:
                              value:
                                id: 10
        """.trimIndent()
    }

    private fun nestedArrayOnlyQuerySpec(includeParameterExample: Boolean = true): String {
        val parameterExample = if (includeParameterExample) {
            "                      example: variants[0].color=black&variants[0].sizes[0]=9"
        } else {
            ""
        }

        return """
            openapi: 3.0.0
            info:
              title: Nested Array Query
              version: 1.0.0
            paths:
              /products/search:
                get:
                  parameters:
                    - in: query
                      name: filter
                      required: true
                      schema:
                        type: object
                        required:
                          - variants
                        properties:
                          variants:
                            type: array
                            items:
                              type: object
                              required:
                                - color
                                - sizes
                              properties:
                                color:
                                  type: string
                                sizes:
                                  type: array
                                  items:
                                    type: string
$parameterExample
                  responses:
                    '200':
                      description: OK
                      content:
                        application/json:
                          schema:
                            type: object
                            required:
                              - id
                            properties:
                              id:
                                type: integer
                          examples:
                            SUCCESS:
                              value:
                                id: 10
        """.trimIndent()
    }

    private fun nestedEmptyObjectQuerySpec(): String {
        return """
            openapi: 3.0.0
            info:
              title: Nested Empty Object Query
              version: 1.0.0
            paths:
              /products/search:
                get:
                  parameters:
                    - in: query
                      name: details
                      required: true
                      schema:
                        type: object
                        required:
                          - filter
                        properties:
                          filter:
                            type: object
                            required:
                              - data
                            properties:
                              data:
                                type: object
                                properties:
                                  name:
                                    type: string
                      example: filter.data=
                  responses:
                    '200':
                      description: OK
                      content:
                        application/json:
                          schema:
                            type: object
                            required:
                              - id
                            properties:
                              id:
                                type: integer
                          examples:
                            SUCCESS:
                              value:
                                id: 10
        """.trimIndent()
    }

    private fun nestedEmptyArrayQuerySpec(): String {
        return """
            openapi: 3.0.0
            info:
              title: Nested Empty Array Query
              version: 1.0.0
            paths:
              /products/search:
                get:
                  parameters:
                    - in: query
                      name: details
                      required: true
                      schema:
                        type: object
                        required:
                          - filter
                        properties:
                          filter:
                            type: object
                            required:
                              - data
                            properties:
                              data:
                                type: array
                                items:
                                  type: object
                                  properties:
                                    name:
                                      type: string
                      example: filter.data=
                  responses:
                    '200':
                      description: OK
                      content:
                        application/json:
                          schema:
                            type: object
                            required:
                              - id
                            properties:
                              id:
                                type: integer
                          examples:
                            SUCCESS:
                              value:
                                id: 10
        """.trimIndent()
    }

    private fun nestedEmptyObjectWithRequiredChildQuerySpec(): String {
        return """
            openapi: 3.0.0
            info:
              title: Nested Empty Object Query
              version: 1.0.0
            paths:
              /products/search:
                get:
                  parameters:
                    - in: query
                      name: details
                      required: true
                      schema:
                        type: object
                        required:
                          - filter
                        properties:
                          filter:
                            type: object
                            required:
                              - data
                            properties:
                              data:
                                type: object
                                required:
                                  - name
                                properties:
                                  name:
                                    type: string
                      example: filter.data=
                  responses:
                    '200':
                      description: OK
                      content:
                        application/json:
                          schema:
                            type: object
                            required:
                              - id
                            properties:
                              id:
                                type: integer
                          examples:
                            SUCCESS:
                              value:
                                id: 10
        """.trimIndent()
    }

    private fun nestedEmptyArrayItemWithRequiredChildQuerySpec(): String {
        return """
            openapi: 3.0.0
            info:
              title: Nested Empty Array Query
              version: 1.0.0
            paths:
              /products/search:
                get:
                  parameters:
                    - in: query
                      name: details
                      required: true
                      schema:
                        type: object
                        required:
                          - filter
                        properties:
                          filter:
                            type: object
                            required:
                              - data
                            properties:
                              data:
                                type: array
                                items:
                                  type: object
                                  required:
                                    - name
                                  properties:
                                    name:
                                      type: string
                      example: filter.data[0]=
                  responses:
                    '200':
                      description: OK
                      content:
                        application/json:
                          schema:
                            type: object
                            required:
                              - id
                            properties:
                              id:
                                type: integer
                          examples:
                            SUCCESS:
                              value:
                                id: 10
        """.trimIndent()
    }

    private fun nestedQueryExternalExample(queryParams: Map<String, String>): String {
        return ScenarioStub(
            request = HttpRequest(
                method = "GET",
                path = "/products/search",
                queryParams = QueryParameters(queryParams)
            ),
            response = HttpResponse(200, parsedJSONObject("""{"id": 10}"""))
        ).toJSON().toStringLiteral()
    }

    private fun nestedObjectAndArrayExternalExample(queryParams: Map<String, Any?>): String {
        val objectMapper = ObjectMapper()
        val queryParamJson = queryParams.entries.joinToString(",\n") { (key, value) ->
            "            \"$key\": ${objectMapper.writeValueAsString(value)}"
        }

        return """
            {
              "http-request": {
                "method": "GET",
                "path": "/products/search",
                "query": {
$queryParamJson
                }
              },
              "http-response": {
                "status": 200,
                "body": {
                  "id": 10
                }
              }
            }
        """.trimIndent()
    }

    private fun nestedObjectAndArrayExternalExampleValidationReport(tempDir: File, queryParams: Map<String, Any?>): String {
        val examplesDir = tempDir.resolve("examples").also(File::mkdirs)
        examplesDir.resolve("nested-query.json").writeText(nestedObjectAndArrayExternalExample(queryParams))
        val feature = OpenApiSpecification.fromYAML(
            nestedObjectAndArrayQuerySpec(),
            "",
            exampleDirPaths = listOf(examplesDir.canonicalPath)
        ).toFeature().loadExternalisedExamples()
        val (_, validationResult) = feature.validateAndFilterExamples()

        assertThat(validationResult).isInstanceOf(Result.Failure::class.java)
        return validationResult.reportString()
    }

    private fun emptyContainerExternalExampleValidationReport(
        tempDir: File,
        spec: String,
        queryParams: Map<String, String> = mapOf("filter.data" to "")
    ): String {
        val examplesDir = tempDir.resolve("examples-${UUID.randomUUID()}").also(File::mkdirs)
        examplesDir.resolve("empty-container-query.json").writeText(nestedQueryExternalExample(queryParams = queryParams))
        val feature = OpenApiSpecification.fromYAML(
            spec,
            "",
            exampleDirPaths = listOf(examplesDir.canonicalPath)
        ).toFeature().loadExternalisedExamples()
        val (_, validationResult) = feature.validateAndFilterExamples()

        assertThat(validationResult).isInstanceOf(Result.Failure::class.java)
        return validationResult.reportString()
    }

    private fun generatedPositiveRequests(feature: Feature): List<HttpRequest> {
        return feature.generateContractTestScenarios().toList().map { it.second.value.generateHttpRequest() }
    }

    private fun generatedNegativeRequests(feature: Feature): List<HttpRequest> {
        return feature.negativeTestScenarios().toList().map { it.second.value.generateHttpRequest() }
    }

    private fun freePort(): Int = ServerSocket(0).use { it.localPort }
}
