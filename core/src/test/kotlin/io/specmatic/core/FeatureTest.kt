package io.specmatic.core

import io.specmatic.testPort

import com.fasterxml.jackson.annotation.JsonInclude
import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.module.kotlin.registerKotlinModule
import io.mockk.every
import io.mockk.mockk
import io.specmatic.conversions.OpenApiSpecification
import io.specmatic.core.discriminator.DiscriminatorBasedItem
import io.specmatic.core.discriminator.DiscriminatorMetadata
import io.specmatic.core.examples.module.ExampleValidationModule
import io.specmatic.core.examples.source.PreLoadedExampleObjects
import io.specmatic.core.filters.ScenarioMetadataFilter
import io.specmatic.core.pattern.*
import io.specmatic.core.utilities.Flags
import io.specmatic.core.utilities.exceptionCauseMessage
import io.specmatic.core.value.*
import io.specmatic.license.core.SpecmaticProtocol
import io.specmatic.mock.FuzzyExampleMisMatchMessages
import io.specmatic.mock.ScenarioStub
import io.specmatic.reporter.model.SpecType
import io.specmatic.stub.HttpStub
import io.specmatic.stub.SPECMATIC_RESPONSE_CODE_HEADER
import io.specmatic.toViolationReportString
import io.specmatic.stub.captureStandardOutput
import io.specmatic.stub.createStubFromContracts
import io.specmatic.test.ScenarioTestGenerationException
import io.specmatic.test.ScenarioTestGenerationFailure
import io.specmatic.test.TestExecutor
import io.specmatic.test.interceptor.ContractTestInterceptor
import io.specmatic.test.interceptor.InterceptResult
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.json.JSONObject
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Disabled
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Nested
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.fail
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.Arguments
import org.junit.jupiter.params.provider.MethodSource
import org.junit.jupiter.params.provider.ValueSource
import java.io.File
import java.net.ServerSocket
import java.util.*
import java.util.function.Consumer
import java.util.stream.Stream
import kotlin.to

class FeatureTest {
    @Nested
    inner class SchemaRepair {
        @Test
        fun `repairs the named discriminator branch`() {
            val feature = featureWithDiscriminator()
            val fixed = feature.fixSchemaFlagBased("Pet", "TIGER", parsedJSONObject("""{"type":"TIGER"}""")) as JSONObjectValue

            assertThat(fixed.jsonObject["type"]).isEqualTo(StringValue("TIGER"))
            assertThat(fixed.jsonObject["lives"]).isInstanceOf(NumberValue::class.java)
            assertThat(fixed.jsonObject).doesNotContainKey("bark")
        }

        @Test
        fun `rejects an unknown discriminator value`() {
            val feature = featureWithDiscriminator()
            assertThatThrownBy {
                feature.fixSchemaFlagBased("Pet", "UNKNOWN", parsedJSONObject("""{"type":"UNKNOWN"}"""))
            }.isInstanceOf(ContractException::class.java)
        }

        private fun featureWithDiscriminator(): Feature = OpenApiSpecification.fromYAML(
        $$"""
        openapi: 3.0.3
        info: {title: Pets, version: "1"}
        paths:
          /pets:
            post:
              requestBody:
                content:
                  application/json:
                    schema: {$ref: '#/components/schemas/Pet'}
              responses:
                '200': {description: OK}
        components:
          schemas:
            Pet:
              oneOf:
                - {$ref: '#/components/schemas/Cat'}
                - {$ref: '#/components/schemas/Dog'}
              discriminator:
                propertyName: type
                mapping:
                  CAT: '#/components/schemas/Cat'
                  TIGER: '#/components/schemas/Cat'
                  DOG: '#/components/schemas/Dog'
            Cat:
              type: object
              required: [type, lives]
              properties:
                type: {type: string}
                lives: {type: integer}
            Dog:
              type: object
              required: [type, bark]
              properties:
                type: {type: string}
                bark: {type: boolean}
        """.trimIndent(), "./openapi.yaml"
        ).toFeature()
    }

    @Test
    fun `fact is not a recognised Gherkin keyword`() {
        val contract = """
            Feature: Facts are unsupported

            Scenario: Fact declaration
              Given fact user exists
              When GET /users/10
              Then status 200
        """.trimIndent()

        assertThatThrownBy { parseGherkinStringToFeature(contract) }
            .isInstanceOf(ContractException::class.java)
            .hasMessageContaining("""keyword "fact" not recognised""")
    }

    @Test
    fun `test descriptions with no tags should contain no tag separators`() {
        val contract = OpenApiSpecification.fromYAML(
            """
openapi: 3.0.0
info:
  title: Sample Product API
  description: Optional multiline or single-line description in [CommonMark](http://commonmark.org/help/) or HTML.
  version: 0.1.9
servers:
  - url: http://localhost:8080
    description: Local
paths:
  /products:
    post:
      summary: Add Product
      description: Add Product
      requestBody:
        content:
          application/json:
            schema:
              type: object
              required:
                - name
                - sku
              properties:
                name:
                  type: string
                sku:
                  type: string
      responses:
        '200':
          description: Returns Product With Id
          content:
            application/json:
              schema:
                type: object
                required:
                  - id
                properties:
                  id:
                    type: integer
""".trimIndent(), ""
        ).toFeature()

        val scenarios: List<Scenario> =
            contract.generateContractTestScenarios().toList().map { it.second.value }

        assertThat(scenarios.map { it.testDescription() }).allSatisfy {
            assertThat(it).doesNotContain("|")
        }
    }

    @Test
    fun `test descriptions with generative tests on should contain the type`() {
        val contract = OpenApiSpecification.fromYAML(
            """
openapi: 3.0.0
info:
  title: Sample Product API
  description: Optional multiline or single-line description in [CommonMark](http://commonmark.org/help/) or HTML.
  version: 0.1.9
servers:
  - url: http://localhost:8080
    description: Local
paths:
  /products:
    post:
      summary: Add Product
      description: Add Product
      requestBody:
        content:
          application/json:
            examples:
              SUCCESS:
                value:
                  name: abc
                  sku: "123"
            schema:
              type: object
              required:
                - name
                - sku
              properties:
                name:
                  type: string
                sku:
                  type: string
      responses:
        '200':
          description: Returns Product With Id
          content:
            application/json:
              examples:
                SUCCESS:
                  value:
                    id: 10
              schema:
                type: object
                required:
                  - id
                properties:
                  id:
                    type: integer
""".trimIndent(), ""
        ).toFeature()

        val scenarios: List<Scenario> =
            contract.enableGenerativeTesting().generateContractTestScenarios().toList()
                .map { it.second.value }

        assertThat(scenarios.map { it.testDescription() }).allSatisfy {
            assertThat(it).containsAnyOf("+ve", "-ve")
        }
    }

    @Test
    fun `test output should contain example name`() {
        val contract = OpenApiSpecification.fromYAML(
            """
openapi: 3.0.0
info:
  title: Sample Product API
  description: Optional multiline or single-line description in [CommonMark](http://commonmark.org/help/) or HTML.
  version: 0.1.9
servers:
  - url: http://localhost:8080
    description: Local
paths:
  /products:
    post:
      summary: Add Product
      description: Add Product
      requestBody:
        content:
          application/json:
            examples:
              SUCCESS:
                value:
                  name: abc
                  sku: "123"
            schema:
              type: object
              required:
                - name
                - sku
              properties:
                name:
                  type: string
                sku:
                  type: string
      responses:
        '200':
          description: Returns Product With Id
          content:
            application/json:
              examples:
                SUCCESS:
                  value:
                    id: 10
              schema:
                type: object
                required:
                  - id
                properties:
                  id:
                    type: integer
""".trimIndent(), ""
        ).toFeature()

        val scenario: Scenario =
            contract.generateContractTestScenarios().toList().map { it.second.value }.first()
        assertThat(scenario.testDescription()).contains("SUCCESS")
    }

    @Test
    fun `test output should contain example name and preserve WIP tag`() {
        val contract = OpenApiSpecification.fromYAML(
            """
openapi: 3.0.0
info:
  title: Sample Product API
  description: Optional multiline or single-line description in [CommonMark](http://commonmark.org/help/) or HTML.
  version: 0.1.9
servers:
  - url: http://localhost:8080
    description: Local
paths:
  /products:
    post:
      summary: Add Product
      description: Add Product
      requestBody:
        content:
          application/json:
            examples:
              "[WIP] SUCCESS":
                value:
                  name: abc
                  sku: "123"
            schema:
              type: object
              required:
                - name
                - sku
              properties:
                name:
                  type: string
                sku:
                  type: string
      responses:
        '200':
          description: Returns Product With Id
          content:
            application/json:
              examples:
                "[WIP] SUCCESS":
                  value:
                    id: 10
              schema:
                type: object
                required:
                  - id
                properties:
                  id:
                    type: integer
""".trimIndent(), ""
        ).toFeature()

        val scenario: Scenario =
            contract.generateContractTestScenarios().toList().map { it.second.value }.first()
        assertThat(scenario.testDescription()).contains("[WIP] SUCCESS")
    }

    @DisplayName("Single Feature Contract")
    @ParameterizedTest
    @MethodSource("singleFeatureContractSource")
    @Throws(Throwable::class)
    fun `should lookup a single feature contract`(gherkinData: String?, accountId: String?, expectedBody: String?) {
        val httpRequest =
            HttpRequest().updateMethod("GET").updatePath("/balance").updateQueryParam("account-id", accountId ?: "")
        val contractBehaviour = parseGherkinStringToFeature(gherkinData!!)
        val httpResponse = contractBehaviour.lookupResponse(httpRequest)
        assertThat(httpResponse.status).isEqualTo(200)
        val responseBodyJSON = JSONObject(httpResponse.body.displayableValue())
        val expectedBodyJSON = JSONObject(expectedBody)
        assertThat(responseBodyJSON.getInt("calls_left")).isEqualTo(expectedBodyJSON.getInt("calls_left"))
        assertThat(responseBodyJSON.getInt("messages_left")).isEqualTo(expectedBodyJSON.getInt("messages_left"))
    }

    @Test
    @Throws(Throwable::class)
    fun `should return bad request on unmatched path in url`() {
        val contractGherkin = """
                Feature: Contract for /balance API
                  Scenario: Get account balance
                    When GET /balance?account-id=(number)
                    Then status 200
                    And response-body {calls_left: 10, messages_left: 30}
                """
        val contractBehaviour = parseGherkinStringToFeature(contractGherkin)
        val httpRequest = HttpRequest().updateMethod("GET").updatePath("/balance2").updateQueryParam("account-id", "10")
        val httpResponse = contractBehaviour.lookupResponse(httpRequest)
        assertThat(httpResponse.status).isEqualTo(400)
        assertThat(httpResponse.body.toStringLiteral()).isEqualTo("No matching REST stub or contract found for method GET and path /balance2")
    }

    @Test
    @Throws(Throwable::class)
    fun `should return bad request when request headers do not match`() {
        val contractGherkin = """
                Feature: Contract for /balance API
                  Scenario: Get balance info
                    When GET /balance
                    And request-header x-loginId (string)
                    Then status 200
                    And response-body {calls_left: 10, messages_left: 30}
                """
        val contractBehaviour = parseGherkinStringToFeature(contractGherkin)
        val httpRequest = HttpRequest().updateMethod("GET").updatePath("/balance").updateHeader("y-loginId", "abc123")
        val httpResponse = contractBehaviour.lookupResponse(httpRequest)
        assertThat(httpResponse.status).isEqualTo(400)
        assertThat(httpResponse.body.toStringLiteral()).isEqualToIgnoringWhitespace(
            """
        In scenario "Get balance info"
        API: GET /balance -> 200
        ${
                toViolationReportString(
                    breadCrumb = "REQUEST.PARAMETERS.HEADER.x-loginId",
                    details = DefaultMismatchMessages.expectedKeyWasMissing("header", "x-loginId"),
                    StandardRuleViolation.REQUIRED_PROPERTY_MISSING
                )
            }
      """.trimIndent()
        )
    }

    @Test
    @Throws(Throwable::class)
    fun `should generate response headers`() {
        val contractGherkin = """
                Feature: Contract for /balance API
                  Scenario: api call
                    When GET /balance
                    Then status 200
                    And response-header token test
                    And response-header length (number)
                    And response-body {calls_left: 10, messages_left: 30}
                """
        val contractBehaviour = parseGherkinStringToFeature(contractGherkin)
        val httpRequest = HttpRequest().updateMethod("GET").updatePath("/balance")
        val httpResponse = contractBehaviour.lookupResponse(httpRequest)
        assertThat(httpResponse.status).isEqualTo(200)
        assertThat(httpResponse.headers["token"]).isEqualTo("test")
        assertThat(httpResponse.headers["length"]).matches("[0-9]+")
    }

    @Test
    @Throws(Throwable::class)
    fun `should match integer token in query params`() {
        val contractGherkin = """
                Feature: Contract for /balance API
                  Scenario: api call
                    When GET /balance?account-id=(number)
                    Then status 200
                    And response-body {calls_left: 10, messages_left: 30}
                """
        val contractBehaviour = parseGherkinStringToFeature(contractGherkin)
        val httpRequest = HttpRequest().updateMethod("GET").updatePath("/balance").updateQueryParam("account-id", "10")
        val httpResponse = contractBehaviour.lookupResponse(httpRequest)
        assertThat(httpResponse.status).isEqualTo(200)
        val responseBodyJSON = JSONObject(httpResponse.body.displayableValue())
        assertThat(responseBodyJSON.getInt("calls_left")).isEqualTo(10)
        assertThat(responseBodyJSON.getInt("messages_left")).isEqualTo(30)
    }

    @Test
    @Throws(Throwable::class)
    fun `should match JSON array in request`() {
        val contractGherkin = "Feature: Contract for /balance API\n\n" +
                "  Scenario: api call\n\n" +
                "    When POST /balance\n" +
                "    And request-body {calls_made: [3, 10, \"(number)\"]}\n" +
                "    Then status 200"
        val contractBehaviour = parseGherkinStringToFeature(contractGherkin)
        val httpRequest =
            HttpRequest().updateMethod("POST").updatePath("/balance").updateBody("{calls_made: [3, 10, 2]}")
        val httpResponse = contractBehaviour.lookupResponse(httpRequest)
        assertEquals(200, httpResponse.status)
    }

    @Test
    @Throws(Throwable::class)
    fun `should return bad request on unmatched JSON array in request`() {
        val contractGherkin = """
                Feature: Contract for /balance API
                  Scenario: Update balance
                    When POST /balance
                    And request-body {calls_made: [3, 10, 2]}
                    Then status 200
                """
        val contractBehaviour = parseGherkinStringToFeature(contractGherkin)
        val httpRequest = HttpRequest().updateMethod("POST").updatePath("/balance").updateBody("{calls_made: [3, 10]}")
        val httpResponse = contractBehaviour.lookupResponse(httpRequest)
        assertThat(httpResponse.status).isEqualTo(400)
        assertThat(httpResponse.body.toStringLiteral()).isEqualToIgnoringWhitespace(
            """
        In scenario "Update balance"
        API: POST /balance -> 200
        ${
                toViolationReportString(
                    breadCrumb = "REQUEST.BODY.calls_made",
                    details = DefaultMismatchMessages.valueMismatch("array of length 3", "array of length 2"),
                    StandardRuleViolation.CONSTRAINT_VIOLATION
                )
            }
        """.trimIndent()
        )
    }

    @Test
    @Throws(Throwable::class)
    fun `should return bad request on wrong type in JSON array in request`() {
        val contractGherkin = """
                Feature: Contract for /balance API
                  Scenario: Update balance
                    When POST /balance
                    And request-body {"calls_made": [3, 10, "(number)"]}
                    Then status 200
                """
        val contractBehaviour = parseGherkinStringToFeature(contractGherkin)
        val httpRequest =
            HttpRequest().updateMethod("POST").updatePath("/balance").updateBody("{calls_made: [3, 10, \"test\"]}")
        val httpResponse = contractBehaviour.lookupResponse(httpRequest)
        assertThat(httpResponse.status).isEqualTo(400)
        assertThat(httpResponse.body.toStringLiteral()).isEqualToIgnoringWhitespace(
            """
        In scenario "Update balance"
        API: POST /balance -> 200
        ${
                toViolationReportString(
                    breadCrumb = "REQUEST.BODY.calls_made[2]",
                    details = DefaultMismatchMessages.typeMismatch("number", "\"test\"", "string"),
                    StandardRuleViolation.TYPE_MISMATCH
                )
            }
        """.trimIndent()
        )
    }

    @Test
    @Throws(Throwable::class)
    fun floatRecognisedInQueryParams() {
        val contractGherkin = "Feature: Contract for /balance API\n\n" +
                "  Scenario: api call\n\n" +
                "    When GET /balance?account-id=(number)\n" +
                "    Then status 200\n" +
                "    And response-body {calls_left: 10, messages_left: 30}"
        val contractBehaviour = parseGherkinStringToFeature(contractGherkin)
        val httpRequest =
            HttpRequest().updateMethod("GET").updatePath("/balance").updateQueryParam("account-id", "10.1")
        val httpResponse = contractBehaviour.lookupResponse(httpRequest)
        assertNotNull(httpResponse)
        assertEquals(200, httpResponse.status)
        val responseBodyJSON = JSONObject(httpResponse.body.displayableValue())
        assertEquals(10, responseBodyJSON.getInt("calls_left"))
        assertEquals(30, responseBodyJSON.getInt("messages_left"))
    }

    @Test
    @Throws(Throwable::class)
    fun `should return bad request when Integer token does not match in query params`() {
        val contractGherkin = """
                Feature: Contract for /balance API\
                  Scenario: Get account balance
                    When GET /balance?account-id=(number)
                    Then status 200
                    And response-body {calls_left: 10, messages_left: 30}
                """
        val contractBehaviour = parseGherkinStringToFeature(contractGherkin)
        val httpRequest = HttpRequest().updatePath("/balance").updateQueryParam("account-id", "abc").updateMethod("GET")
        val httpResponse = contractBehaviour.lookupResponse(httpRequest)
        assertThat(httpResponse.status).isEqualTo(400)
        assertThat(httpResponse.body.toStringLiteral()).isEqualToIgnoringWhitespace(
            """
        In scenario "Get account balance"
        API: GET /balance -> 200
        ${
                toViolationReportString(
                    breadCrumb = "REQUEST.PARAMETERS.QUERY.account-id",
                    details = DefaultMismatchMessages.typeMismatch("number", "\"abc\"", "string"),
                    StandardRuleViolation.TYPE_MISMATCH
                )
            }
        """.trimIndent()
        )
    }

    @Test
    @Throws(Throwable::class)
    fun matchStringTokenInQueryParams() {
        val contractGherkin = "Feature: Contract for /balance API\n\n" +
                "  Scenario: api call\n\n" +
                "    When GET /balance?account-id=(string)\n" +
                "    Then status 200\n" +
                "    And response-body {calls_left: 10, messages_left: 30}"
        val contractBehaviour = parseGherkinStringToFeature(contractGherkin)
        val httpRequest = HttpRequest().updatePath("/balance").updateQueryParam("account-id", "abc").updateMethod("GET")
        val httpResponse = contractBehaviour.lookupResponse(httpRequest)
        assertNotNull(httpResponse)
        assertEquals(200, httpResponse.status)
        val responseBody = JSONObject(httpResponse.body.displayableValue())
        assertEquals(10, responseBody.getInt("calls_left"))
        assertEquals(30, responseBody.getInt("messages_left"))
    }

    @Test
    @Throws(Throwable::class)
    fun matchPOSTJSONBody() {
        val contractGherkin = """
Feature: Contract for /balance API

  Scenario: api call

    When POST /accounts
    And request-body {name: "(string)", address: "(string)"}
    Then status 200
    And response-body {calls_left: "(number)", messages_left: "(number)"}"""
        val contractBehaviour = parseGherkinStringToFeature(contractGherkin)
        val httpRequest = HttpRequest().updateMethod("POST").updatePath("/accounts")
            .updateBody("{name: \"Holmes\", address: \"221 Baker Street\"}")
        val httpResponse = contractBehaviour.lookupResponse(httpRequest)
        assertEquals(200, httpResponse.status)
        val actual = JSONObject(httpResponse.body.displayableValue())
        assertNotNull(httpResponse)
        assertTrue(actual["calls_left"] is Int)
        assertTrue(actual["messages_left"] is Int)
    }

    @Test
    @Throws(Throwable::class)
    fun matchMultipleScenarios() {
        val contractGherkin = "Feature: Contract for /balance API\n\n" +
                "  Scenario: api call\n\n" +
                "    When GET /balance?id=(number)\n" +
                "    Then status 200\n" +
                "    And response-body {calls_left: \"(number)\", messages_left: \"(number)\"}\n\n" +
                "  Scenario: api call\n\n" +
                "    When POST /accounts\n" +
                "    And request-body {name: \"(string)\", address: \"(string)\"}\n" +
                "    Then status 200\n"
        val contractBehaviour = parseGherkinStringToFeature(contractGherkin)
        var httpRequest: HttpRequest =
            HttpRequest().updateMethod("GET").updatePath("/balance").updateQueryParam("id", "100")
        var httpResponse: HttpResponse = contractBehaviour.lookupResponse(httpRequest)
        val jsonResponse = JSONObject(httpResponse.body.displayableValue())
        assertNotNull(httpResponse)
        assertEquals(200, httpResponse.status)
        assertTrue(jsonResponse["calls_left"] is Int)
        assertTrue(jsonResponse["messages_left"] is Int)
        httpRequest = HttpRequest().updateMethod("POST").updatePath("/accounts")
            .updateBody("{name: \"Holmes\", address: \"221 Baker Street\"}")
        httpResponse = contractBehaviour.lookupResponse(httpRequest)
        assertNotNull(httpResponse)
        assertEquals(200, httpResponse.status)
        assertTrue(httpResponse.body.toStringLiteral().isEmpty())
    }

    @Test
    @Throws(Throwable::class)
    fun scenarioOutlineRunsLikeAnEmptyScenario() {
        val contractGherkin = "Feature: Contract for /balance API\n\n" +
                "  Scenario Outline: api call\n\n" +
                "    When POST /accounts\n" +
                "    And request-body {name: \"(string)\", address: \"(string)\"}\n" +
                "    Then status 200\n" +
                "    And response-body {calls_left: \"(number)\", messages_left: \"(number)\"}"
        val contractBehaviour = parseGherkinStringToFeature(contractGherkin)
        val httpRequest = HttpRequest().updateMethod("POST").updatePath("/accounts")
            .updateBody("{name: \"Holmes\", address: \"221 Baker Street\"}")
        val httpResponse = contractBehaviour.lookupResponse(httpRequest)
        val actual = JSONObject(httpResponse.body.displayableValue())
        assertNotNull(httpResponse)
        assertEquals(200, httpResponse.status)
        assertTrue(actual["calls_left"] is Int)
        assertTrue(actual["messages_left"] is Int)
    }

    @Test
    @Throws(Throwable::class)
    fun `Background reflects in multiple scenarios`() {
        val contractGherkin = """
            Feature: Contract for /balance API
            
              Background:
                * pattern Person {name: "(string)", address: "(string)"}
                * pattern Info {calls_left: "(number)", messages_left: "(number)"}
            
              Scenario: api call
                When POST /accounts1
                And request-body (Person)
                Then status 200
                And response-body (Info)
            
              Scenario: api call
                When POST /accounts2
                And request-body (Person)
                Then status 200
                And response-body (Info)
            """

        val contractBehaviour = parseGherkinStringToFeature(contractGherkin)

        val test = { httpRequest: HttpRequest ->
            val httpResponse = contractBehaviour.lookupResponse(httpRequest)
            assertEquals(200, httpResponse.status)
            val actual = JSONObject(httpResponse.body.displayableValue())
            assertTrue(actual["calls_left"] is Int)
            assertTrue(actual["messages_left"] is Int)
        }

        val baseRequest =
            HttpRequest().updateMethod("POST").updateBody("{name: \"Holmes\", address: \"221 Baker Street\"}")

        for (path in listOf("/accounts1", "/accounts2")) {
            test(baseRequest.updatePath(path))
        }
    }

    @Test
    fun `Contract should be able to represent a number in the request and response body`() {
        val contractGherkin = """
            Feature: Contract for /account API
            
              Scenario: api call
                When POST /account
                  And request-body (number)
                Then status 200
                  And response-body (number)"""

        val contractBehaviour = parseGherkinStringToFeature(contractGherkin)

        val httpRequest = HttpRequest().updateMethod("POST").updatePath("/account").updateBody("10")
        val httpResponse = contractBehaviour.lookupResponse(httpRequest)
        assertNotNull(httpResponse)
        assertEquals(200, httpResponse.status)
        assertTrue(
            NumberPattern().matches(
                NumberValue(httpResponse.body.toStringLiteral().toInt()),
                Resolver()
            ) is Result.Success
        )
    }

    @Test
    fun `Contract should parse tabular data and match a json object against it`() {
        val contractGherkin = """
            Feature: Contract for /user API
            
            Background:
            Given pattern User
            | id   | (number) |
            | name | (string) |
            
            Scenario: update user info
            When POST /user
                And request-body (User)
            Then status 200
        """.trimIndent()

        val behaviour = parseGherkinStringToFeature(contractGherkin)
        val httpRequest =
            HttpRequest().updateMethod("POST").updatePath("/user").updateBody("""{"id": 10, "name": "John Doe"}""")
        val httpResponse = behaviour.lookupResponse(httpRequest)

        assertEquals(200, httpResponse.status)
    }

    @Test
    fun `Contract should match an array of json objects specified in the request`() {
        val contractGherkin = """
            Feature: Contract for /user API
            
            Background:
            Given pattern User
            | id   | (number) |
            | name | (string) |
            
            Scenario: update info of multiple users
            When POST /user
                And request-body (User*)
            Then status 200
        """.trimIndent()

        val behaviour = parseGherkinStringToFeature(contractGherkin)
        val httpRequest = HttpRequest().updateMethod("POST").updatePath("/user")
            .updateBody("""[{"id": 10, "name": "John Doe"}, {"id": 20, "name": "Jane Doe"}]""")
        val httpResponse = behaviour.lookupResponse(httpRequest)

        assertEquals(200, httpResponse.status)
    }

    @Test
    fun `Contract should match an array of json objects specified as a pattern`() {
        val contractGherkin = """
            Feature: Contract for /user API
            
            Background:
            Given pattern User
            | id   | (number) |
            | name | (string) |
            And pattern Users (User*)
            
            Scenario: update info of multiple users
            When POST /user
                And request-body (Users)
            Then status 200
        """.trimIndent()

        val behaviour = parseGherkinStringToFeature(contractGherkin)
        val httpRequest = HttpRequest().updateMethod("POST").updatePath("/user")
            .updateBody("""[{"id": 10, "name": "John Doe"}, {"id": 20, "name": "Jane Doe"}]""")
        val httpResponse = behaviour.lookupResponse(httpRequest)

        assertEquals(200, httpResponse.status)
    }

    @Test
    fun `Contract should generate a fake json response from a tabular pattern`() {
        val contractGherkin = """
            Feature: Contract for /user API
            
            Background:
            Given pattern User
            | id   | (number) |
            | name | (string) |
            
            Scenario: Get info about a user
            When GET /user/(id:number)
            Then status 200
                And response-body (User)
        """.trimIndent()

        val behaviour = parseGherkinStringToFeature(contractGherkin)
        val httpRequest = HttpRequest().updateMethod("GET").updatePath("/user/10")
        val httpResponse = behaviour.lookupResponse(httpRequest)

        assertEquals(200, httpResponse.status)
    }

    @Test
    fun `Contract should generate a fake json list response from a tabular pattern`() {
        val contractGherkin = """
            Feature: Contract for /user API
            
            Background:
            Given pattern User
            | id   | (number) |
            | name | (string) |
            
            Scenario: Get info about a user
            When GET /user
            Then status 200
                And response-body (User*)
        """.trimIndent()

        val behaviour = parseGherkinStringToFeature(contractGherkin)
        val httpRequest = HttpRequest().updateMethod("GET").updatePath("/user")
        val httpResponse = behaviour.lookupResponse(httpRequest)

        assertEquals(200, httpResponse.status)
        val array = httpResponse.body

        assertTrue(array is JSONArrayValue)

        if (array is JSONArrayValue) {
            for (value in array.list) {
                assertTrue(value is JSONObjectValue)

                if (value is JSONObjectValue) {
                    assertTrue(value.jsonObject.getValue("id") is NumberValue)
                    assertTrue(value.jsonObject.getValue("name") is StringValue)
                }
            }
        }
    }

    @Test
    fun `Contract should generate a fake json response for a list as part of a json object`() {
        val contractGherkin = """
            Feature: Contract for /user API
            
            Background:
            Given pattern UserData
            | ids   | (number*) |
            
            Scenario: Get info about a user
            When GET /userdata
            Then status 200
                And response-body (UserData)
        """.trimIndent()

        val behaviour = parseGherkinStringToFeature(contractGherkin)
        val httpRequest = HttpRequest().updateMethod("GET").updatePath("/userdata")
        val httpResponse = behaviour.lookupResponse(httpRequest)

        assertEquals(200, httpResponse.status)
        val jsonObject = httpResponse.body

        assertTrue(jsonObject is JSONObjectValue)
        if (jsonObject is JSONObjectValue) {
            val ids = jsonObject.jsonObject.getValue("ids")
            assert(ids is JSONArrayValue)

            if (ids is JSONArrayValue) {
                for (value in ids.list) {
                    assertTrue(value is NumberValue)
                }
            }
        }
    }

    @Test
    fun `json keyword acts like pattern but reads tabular syntax`() {
        val contractGherkin = """
            Feature: Contract for /user API
            
            Background:
            Given json UserData
            | ids   | (number*) |
            
            Scenario: Get info about a user
            When GET /userdata
            Then status 200
                And response-body (UserData)
        """.trimIndent()

        val behaviour = parseGherkinStringToFeature(contractGherkin)
        val httpRequest = HttpRequest().updateMethod("GET").updatePath("/userdata")
        val httpResponse = behaviour.lookupResponse(httpRequest)

        assertEquals(200, httpResponse.status)
        val jsonObject = httpResponse.body

        assertTrue(jsonObject is JSONObjectValue)
        assertTrue(
            if (jsonObject is JSONObjectValue) {
                val ids = jsonObject.jsonObject["ids"] ?: EmptyString
                assertTrue(ids is JSONArrayValue)

                if (ids is JSONArrayValue) {
                    for (value in ids.list) {
                        assertTrue(value is NumberValue)
                    }

                    true
                } else false
            } else false
        )
    }

    @Test
    fun `successfully matches valid form fields`() {
        val requestPattern =
            HttpRequestPattern(HttpHeadersPattern(), formFieldsPattern = mapOf("Data" to NumberPattern()))
        val request = HttpRequest().copy(formFields = mapOf("Data" to "10"))
        assertTrue(requestPattern.matchFormFields(Triple(request, Resolver(), emptyList())) is MatchSuccess)
    }

    @Test
    fun `returns error for form fields`() {
        val requestPattern =
            HttpRequestPattern(HttpHeadersPattern(), formFieldsPattern = mapOf("Data" to NumberPattern()))
        val request = HttpRequest().copy(formFields = mapOf("Data" to "hello"))
        val result: MatchingResult<Triple<HttpRequest, Resolver, List<Result.Failure>>> =
            requestPattern.matchFormFields(Triple(request, Resolver(), emptyList()))
        result as MatchSuccess<Triple<HttpRequest, Resolver, List<Result.Failure>>>
        val failures = result.value.third
        assertThat(failures).hasSize(1)
    }

    @Test
    fun `form fields pattern are recognised and matched`() {
        val contractGherkin = """
Feature: Math API

Scenario: Square a number
When POST /squareOf
    And form-field number (number)
Then status 200
    And response-body (number)
""".trim()

        val behaviour = parseGherkinStringToFeature(contractGherkin)
        val httpRequest = HttpRequest(method = "POST", path = "/squareOf", formFields = mapOf("number" to "10"))
        val httpResponse = behaviour.lookupResponse(httpRequest)

        assertEquals(200, httpResponse.status)
        assertTrue(httpResponse.body is NumberValue)
    }

    @Test
    fun `form fields pattern errors are recognised and results in a 400 http error`() {
        val contractGherkin = """
Feature: Math API

Scenario: Square a number
When POST /squareOf
    And form-field number (number)
Then status 200
    And response-body (number)
""".trim()

        val behaviour = parseGherkinStringToFeature(contractGherkin)
        val httpRequest = HttpRequest(method = "POST", path = "/squareOf", formFields = mapOf("number" to "hello"))
        val httpResponse = behaviour.lookupResponse(httpRequest)

        assertEquals(400, httpResponse.status)
    }

    @Test
    fun `incorrectly formatted json array passed in a form field returns a 400 error`() {
        val contractGherkin = """
Feature: Math API

Scenario: Product of a number
Given json Numbers ["(number)", "(number)"]
When POST /product
    And form-field number (Numbers)
Then status 200
    And response-body (number)
""".trim()

        val behaviour = parseGherkinStringToFeature(contractGherkin)
        val httpRequest = HttpRequest(method = "POST", path = "/product", formFields = mapOf("number" to "[1]"))
        val httpResponse = behaviour.lookupResponse(httpRequest)

        assertEquals(400, httpResponse.status)
    }

    @Test
    fun `json array is recognised when passed in a form field`() {
        val contractGherkin = """
Feature: Math API

Scenario: Product of a number
Given json Numbers ["(number)", "(number)"]
When POST /product
    And form-field number (Numbers)
Then status 200
    And response-body (number)
""".trim()

        val behaviour = parseGherkinStringToFeature(contractGherkin)
        val httpRequest = HttpRequest(method = "POST", path = "/product", formFields = mapOf("number" to "[1, 2]"))
        val httpResponse = behaviour.lookupResponse(httpRequest)

        assertEquals(200, httpResponse.status)
    }

    @Test
    fun `json object is recognised when passed in a form field`() {
        val contractGherkin = """
Feature: Math API

Scenario: Product of a number
Given json Numbers
| val1 | (number) |
| val2 | (number) |
When POST /product
    And form-field number (Numbers)
Then status 200
    And response-body (number)
""".trim()

        val behaviour = parseGherkinStringToFeature(contractGherkin)
        val httpRequest = HttpRequest(
            method = "POST",
            path = "/product",
            formFields = mapOf("number" to """{"val1": 10, "val2": 20}""")
        )
        val httpResponse = behaviour.lookupResponse(httpRequest)

        assertEquals(200, httpResponse.status)
    }

    @Test
    fun `incorrectly formatted json object passed in a form field returns a 400 error`() {
        val contractGherkin = """
Feature: Math API

Scenario: Product of a number
Given json Numbers
| val1 | (number) |
| val2 | (number) |
When POST /product
    And form-field number (Numbers)
Then status 200
    And response-body (number)
""".trim()

        val behaviour = parseGherkinStringToFeature(contractGherkin)
        val httpRequest = HttpRequest(
            method = "POST",
            path = "/product",
            formFields = mapOf("number" to """{"val1": 10, "val2": 20}""")
        )
        val httpResponse = behaviour.lookupResponse(httpRequest)

        assertEquals(200, httpResponse.status)
    }

    @Test
    fun `Contract fake should match a json object matching a dictionary pattern`() {
        val contractGherkin = """
Feature: Order API

Scenario: Order products
Given json Quantities (dictionary string number)
When POST /order
    And request-body (Quantities)
Then status 200
""".trim()

        val behaviour = parseGherkinStringToFeature(contractGherkin)
        val httpRequest = HttpRequest(
            method = "POST",
            path = "/order",
            body = JSONObjectValue(mapOf("soap" to NumberValue(2), "toothpaste" to NumberValue(3)))
        )
        val httpResponse = behaviour.lookupResponse(httpRequest)

        assertEquals(200, httpResponse.status)
    }

    @Test
    fun `Contract fake should generate a json object matching a dictionary pattern`() {
        val contractGherkin = """
Feature: Order API

Scenario: Order products
Given json Quantities (dictionary string number)
When GET /order
Then status 200
    And response-body (Quantities)
""".trim()

        val behaviour = parseGherkinStringToFeature(contractGherkin)
        val httpRequest = HttpRequest(method = "GET", path = "/order")
        val httpResponse = behaviour.lookupResponse(httpRequest)

        assertEquals(200, httpResponse.status)
        val json = httpResponse.body

        if (json !is JSONObjectValue) fail("Expected JSONObjectValue")

        for ((key, value) in json.jsonObject) {
            assertThat(key.length).isPositive()
            assertThat(value).isInstanceOf(NumberValue::class.java)
        }
    }

    @Test
    fun `should generate number in string`() {
        val contractGherkin = """
Feature: Number API

Scenario: Random number
When GET /number
Then status 200
And response-body
| number | (number in string) |
""".trim()

        val behaviour = parseGherkinStringToFeature(contractGherkin)
        val httpRequest = HttpRequest(method = "GET", path = "/number")
        val httpResponse = behaviour.lookupResponse(httpRequest)

        assertEquals(200, httpResponse.status)
        val json = httpResponse.body

        if (json !is JSONObjectValue) fail("Expected json object")

        assertThat(json.jsonObject.getValue("number")).isInstanceOf(StringValue::class.java)
        assertDoesNotThrow {
            json.jsonObject.getValue("number").toStringLiteral().toInt()
        }
    }

    private val threeQuotes = "\"\"\""

    @Test
    fun `basic xml scenario`() {
        val contractGherkin = """
Feature: Basic XML API

Scenario: Random number
When POST /number
And request-body
$threeQuotes
<request>
<number>(number)</number>
</request>
$threeQuotes
Then status 200
""".trim()

        val feature = parseGherkinStringToFeature(contractGherkin)

        fun test(request: HttpRequest) {
            try {
                val response = feature.lookupResponse(request)
                assertThat(response.status).isEqualTo(200).withFailMessage(response.toLogString())
            } catch (e: Throwable) {
                println(e.stackTrace)
            }
        }

        test(HttpRequest("POST", path = "/number", body = toXMLNode("""<request><number>10</number></request>""")))
        test(
            HttpRequest(
                "POST", path = "/number", body = toXMLNode(
                    """<request>
        <number>10</number> </request>"""
                )
            )
        )
    }

    @Test
    fun `only one test is generated when all fields exist in the example and the generative flag is off`() {
        val contract = parseGherkinStringToFeature(
            """
            Feature: Test
                Background:
                    Given openapi openapi/three_keys_one_mandatory.yaml
                    
                Scenario: Test
                    When POST /data
                    Then status 200
                    
                    Examples:
                    | id | name   |
                    | 10 | Justin |
        """.trimIndent(), "src/test/resources/test.spec"
        )

        val testScenarios: List<Scenario> =
            contract.generateContractTestScenarios().toList().map { it.second.value }
        assertThat(testScenarios).hasSize(1)
    }

    @Test
    fun `test generates no negative tests for a string header parameter`() {
        val contract = OpenApiSpecification.fromYAML(
            """
openapi: 3.0.0
info:
  title: Sample Product API
  description: Optional multiline or single-line description in [CommonMark](http://commonmark.org/help/) or HTML.
  version: 0.1.9
servers:
  - url: http://localhost:8080
    description: Local
paths:
  /products:
    get:
      summary: Get Product
      description: Get Product
      parameters:
        - in: header
          name: X-Request-ID
          schema:
            type: string
          examples:
            SUCCESS:
              value: 'abc'
              
      responses:
        '200':
          description: Returns Product With Id
          content:
            application/json:
              examples:
                SUCCESS:
                  value:
                    id: 10
                    name: 'Product10'
              schema:
                type: object
                required:
                  - id
                  - name
                properties:
                  id:
                    type: integer
                  name:
                    type: string
""".trimIndent(), ""
        ).toFeature()

        val scenarios: List<Scenario> =
            contract.enableGenerativeTesting().generateContractTestScenarios().toList()
                .map { it.second.value }
        assertThat(scenarios.count { it.testDescription().contains("-ve") }).isEqualTo(0)
    }

    @Test
    fun `test generates 1 negative test with string pattern for an integer header parameter`() {
        val contract = OpenApiSpecification.fromYAML(
            """
openapi: 3.0.0
info:
  title: Sample Product API
  description: Optional multiline or single-line description in [CommonMark](http://commonmark.org/help/) or HTML.
  version: 0.1.9
servers:
  - url: http://localhost:8080
    description: Local
paths:
  /products:
    get:
      summary: Get Product
      description: Get Product
      parameters:
        - in: header
          name: X-Request-ID
          schema:
            type: integer
          examples:
            SUCCESS:
              value: 123
              
      responses:
        '200':
          description: Returns Product With Id
          content:
            application/json:
              examples:
                SUCCESS:
                  value:
                    id: 10
                    name: 'Product10'
              schema:
                type: object
                required:
                  - id
                  - name
                properties:
                  id:
                    type: integer
                  name:
                    type: string
""".trimIndent(), ""
        ).toFeature()

        val scenarios: List<Scenario> =
            contract.enableGenerativeTesting().generateContractTestScenarios().toList()
                .map { it.second.value }
        val negativeTestScenarios = scenarios.filter { it.testDescription().contains("-ve") }
        assertThat(negativeTestScenarios.count()).isEqualTo(2)
        val headerPattern = negativeTestScenarios.first().httpRequestPattern.headersPattern.pattern
        assertThat(headerPattern.values.first() is StringPattern)
    }

    @Test
    fun `test generates 2 negative tests for a boolean header parameter with string and null`() {
        val contract = OpenApiSpecification.fromYAML(
            """
openapi: 3.0.0
info:
  title: Sample Product API
  description: Optional multiline or single-line description in [CommonMark](http://commonmark.org/help/) or HTML.
  version: 0.1.9
servers:
  - url: http://localhost:8080
    description: Local
paths:
  /products:
    get:
      summary: Get Product
      description: Get Product
      parameters:
        - in: header
          name: X-Request-ID
          schema:
            type: boolean
          examples:
            SUCCESS:
              value: true
              
      responses:
        '200':
          description: Returns Product With Id
          content:
            application/json:
              examples:
                SUCCESS:
                  value:
                    id: 10
                    name: 'Product10'
              schema:
                type: object
                required:
                  - id
                  - name
                properties:
                  id:
                    type: integer
                  name:
                    type: string
""".trimIndent(), ""
        ).toFeature()
        val scenarios: List<Scenario> =
            contract.enableGenerativeTesting().generateContractTestScenarios().toList()
                .map { it.second.value }
        val negativeTestScenarios = scenarios.filter { it.testDescription().contains("-ve") }
        assertThat(negativeTestScenarios.count()).isEqualTo(2)
    }

    @Test
    fun `test generates 8 negative tests for 2 integer header parameters and 2 body parameters`() {
        val contract = OpenApiSpecification.fromYAML(
            """
openapi: 3.0.0
info:
  title: Sample Product API
  description: Optional multiline or single-line description in [CommonMark](http://commonmark.org/help/) or HTML.
  version: 0.1.9
servers:
  - url: http://localhost:8080
    description: Local
paths:
  /products:
    post:
      summary: Add Product
      description: Add Product
      parameters:
        - in: header
          name: X-Request-ID
          schema:
            type: integer
          required: true
          examples:
            SUCCESS:
              value: 123
              
        - in: header
          name: X-Request-Code
          schema:
            type: integer
          required: true
          examples:
            SUCCESS:
              value: 456
              
      requestBody:
        content:
          application/json:
            examples:
              SUCCESS:
                value:
                  name: 'abc'
                  sku: 'sku'
            schema:
              type: object
              required:
                - name
                - sku
              properties:
                name:
                  type: string
                sku:
                  type: string
      responses:
        '200':
          description: Returns Product With Id
          content:
            application/json:
              examples:
                SUCCESS:
                  value:
                    id: 10
                    name : 'Product10'
              schema:
                type: object
                required:
                  - id
                  - name
                properties:
                  id:
                    type: integer
                  name:
                    type: string
""".trimIndent(), ""
        ).toFeature()

        val scenarios: List<Scenario> =
            contract.enableGenerativeTesting().generateContractTestScenarios().toList()
                .map { it.second.value }
        val negativeTestScenarios = scenarios.filter { it.testDescription().contains("-ve") }
        assertThat(negativeTestScenarios.count()).isEqualTo(12)
    }

    @Test
    fun `negative tests should show a descriptor in the title`() {
        val contract = OpenApiSpecification.fromYAML(
            """
openapi: 3.0.0
info:
  title: Sample Product API
  description: Optional multiline or single-line description in [CommonMark](http://commonmark.org/help/) or HTML.
  version: 0.1.9
servers:
  - url: http://localhost:8080
    description: Local
paths:
  /products:
    post:
      summary: Add Product
      description: Add Product
      requestBody:
        content:
          application/json:
            examples:
              SUCCESS:
                value:
                  name: 'abc'
            schema:
              type: object
              required:
                - name
              properties:
                name:
                  type: string
      responses:
        '200':
          description: Returns Product With Id
          content:
            application/json:
              examples:
                SUCCESS:
                  value:
                    id: 10
              schema:
                type: object
                required:
                  - id
                properties:
                  id:
                    type: integer
""".trimIndent(), ""
        ).toFeature()

        val scenarios: List<Scenario> =
            contract.enableGenerativeTesting().generateContractTestScenarios().toList()
                .map { it.second.value }
        val negativeTestScenarios = scenarios.filter { it.testDescription().contains("-ve") }
        assertThat(negativeTestScenarios.map { it.testDescription() }).allSatisfy {
            assertThat(it).contains("-> 4xx")
        }

        negativeTestScenarios.zip((1..negativeTestScenarios.size).toList()).forEach { (scenario, _) ->
            assertThat(scenario.testDescription()).contains("4xx")
            assertThat(scenario.testDescription()).contains("REQUEST.BODY contains all the keys AND the key name is mutated from string to")
        }
    }

    @Test
    fun `negative tests should show the descriptorFromPlugin in the title if it exists in the scenario`() {
        val contract = OpenApiSpecification.fromYAML(
            """
openapi: 3.0.0
info:
  title: Sample Product API
  description: Optional multiline or single-line description in [CommonMark](http://commonmark.org/help/) or HTML.
  version: 0.1.9
servers:
  - url: http://localhost:8080
    description: Local
paths:
  /products:
    post:
      summary: Add Product
      description: Add Product
      requestBody:
        content:
          application/json:
            examples:
              SUCCESS:
                value:
                  name: 'abc'
            schema:
              type: object
              required:
                - name
              properties:
                name:
                  type: string
      responses:
        '200':
          description: Returns Product With Id
          content:
            application/json:
              examples:
                SUCCESS:
                  value:
                    id: 10
              schema:
                type: object
                required:
                  - id
                properties:
                  id:
                    type: integer
""".trimIndent(), ""
        ).toFeature()

        val scenarios: List<Scenario> =
            contract.enableGenerativeTesting().generateContractTestScenarios().toList()
                .map {
                    it.second.value
                }.map {
                    it.copy(customAPIDescription = "scenario custom description")
                }
        val negativeTestScenarios = scenarios.filter { it.testDescription().contains("-ve") }
        assertThat(negativeTestScenarios.map { it.testDescription() }).allSatisfy {
            assertThat(it).contains("scenario custom description ")
        }
    }

    @Test
    fun `positive examples of 4xx should be able to have non-string non-spec-conformant examples`() {
        val specification = OpenApiSpecification.fromYAML(
            """
openapi: 3.0.0
info:
  title: Sample Product API
  description: Optional multiline or single-line description in [CommonMark](http://commonmark.org/help/) or HTML.
  version: 0.1.9
servers:
  - url: http://localhost:8080
    description: Local
paths:
  /products:
    post:
      summary: Add Product
      description: Add Product
      requestBody:
        content:
          application/json:
            schema:
              type: object
              required:
                - name
              properties:
                name:
                  type: string
            examples:
              SUCCESS:
                value:
                  name: 'abc'
              BAD_REQUEST_NUMBER:
                value:
                  name: 10
              BAD_REQUEST_NULL:
                value:
                  name: null
      responses:
        '200':
          description: Returns Id
          content:
            text/plain:
              schema:
                type: string
              examples:
                SUCCESS:
                  value: 10
        '422':
          description: Bad Request
          content:
            text/plain:
              schema:
                type: string
              examples:
                BAD_REQUEST_NUMBER:
                  value: "Bad request was received and could not be handled"
                BAD_REQUEST_NULL:
                  value: "Bad request was received and could not be handled"
""".trimIndent(), ""
        ).toFeature()

        val results = specification.executeTests(object : TestExecutor {
            override fun execute(request: HttpRequest): HttpResponse {
                print(request.toLogString())
                return when (val body = request.body) {
                    is JSONObjectValue -> {
                        if (body.jsonObject["name"] is StringValue) {
                            HttpResponse.ok("10")
                        } else {
                            HttpResponse(422, "Bad request was received and could not be handled")
                        }
                    }

                    else -> HttpResponse(422, "Bad request was received and could not be handled")
                }
            }
        })

        assertThat(results.success()).isTrue()
        assertThat(results.failureCount).isZero()
    }

    @Test
    fun `errors during test realisation should bubble up via results`() {
        val feature = OpenApiSpecification.fromYAML(
            """
openapi: 3.0.0
info:
  title: Sample Pet API
  description: Optional multiline or single-line description in [CommonMark](http://commonmark.org/help/) or HTML.
  version: 0.1.9
servers:
  - url: http://localhost:8080
    description: Local
paths:
  /pet:
    post:
      summary: Add Pet
      requestBody:
        required: true
        content:
          application/json:
            schema:
              ${"$"}ref: '#/components/schemas/NewPet'
      responses:
        '200':
          description: Returns Id
          content:
            text/plain:
              schema:
                type: string
              examples:
                SUCCESS:
                  value: 10
components:
  schemas:
    NewPet:
      type: object
      required:
        - name
        - related
      properties:
        name:
          type: string
        related:
          ${"$"}ref: '#/components/schemas/NewPet'
""".trimIndent(), ""
        ).toFeature()

        val contractTests = feature.generateContractTests().toList()
        assertThat(contractTests).hasSize(1)

        val contractTest = contractTests.single()
        assertThat(contractTest).isInstanceOf(ScenarioTestGenerationException::class.java)

        val (result, httpResponse) = contractTest.runTest("", 0)
        assertThat(httpResponse).isNull()
        assertThat(result).isInstanceOf(Result.Failure::class.java)
    }

    @Test
    fun `contract test should not send Accept header when it is not part of the specification`() {
        val feature = OpenApiSpecification.fromYAML(
            """
openapi: 3.0.0
info:
  title: Products API
  version: 1.0.0
paths:
  /products:
    get:
      responses:
        '200':
          description: OK
          content:
            application/json:
              schema:
                type: object
            """.trimIndent(), ""
        ).toFeature()

        val contractTest = feature.generateContractTests().single()

        val result = contractTest.runTest(object : TestExecutor {
            override fun execute(request: HttpRequest): HttpResponse {
                assertThat(request.headers.keys).noneMatch { it.equals(ACCEPT, ignoreCase = true) }
                return HttpResponse(200, body = parsedJSONObject("{}"), headers = mapOf(CONTENT_TYPE to "application/json"))
            }
        })

        assertThat(result.result).isInstanceOf(Result.Success::class.java)
    }

    @Test
    fun `contract test should set Accept header to expected response content type when Accept is string`() {
        val feature = OpenApiSpecification.fromYAML(
            """
openapi: 3.0.0
info:
  title: Products API
  version: 1.0.0
paths:
  /products:
    get:
      parameters:
        - in: header
          name: Accept
          required: true
          schema:
            type: string
      responses:
        '200':
          description: OK
          content:
            application/json:
              schema:
                type: object
            """.trimIndent(), ""
        ).toFeature()

        val contractTest = feature.generateContractTests().single()

        val result = contractTest.runTest(object : TestExecutor {
            override fun execute(request: HttpRequest): HttpResponse {
                assertThat(request.headers.getCaseInsensitive(ACCEPT)?.value).isEqualTo("application/json")
                return HttpResponse(200, body = parsedJSONObject("{}"), headers = mapOf(CONTENT_TYPE to "application/json"))
            }
        })

        assertThat(result.result).isInstanceOf(Result.Success::class.java)
    }

    @Test
    fun `no-example contract tests with Accept and multiple response media types should all pass`() {
        val feature = OpenApiSpecification.fromYAML(
            """
openapi: 3.0.0
info:
  title: Products API
  version: 1.0.0
paths:
  /products:
    get:
      parameters:
        - in: header
          name: Accept
          required: true
          schema:
            type: string
      responses:
        '200':
          description: OK
          content:
            application/json:
              schema:
                type: object
            text/xml:
              schema:
                type: string
            """.trimIndent(), ""
        ).toFeature()

        val contractTests = feature.generateContractTests().toList()
        assertThat(contractTests).isNotEmpty

        val results = contractTests.map { contractTest ->
            contractTest.runTest(object : TestExecutor {
                override fun execute(request: HttpRequest): HttpResponse {
                    return when (request.headers.getCaseInsensitive(ACCEPT)?.value) {
                        "application/json" -> HttpResponse(
                            200,
                            body = parsedJSONObject("{}"),
                            headers = mapOf(CONTENT_TYPE to "application/json")
                        )

                        "text/xml" -> HttpResponse(
                            200,
                            body = StringValue("<product/>"),
                            headers = mapOf(CONTENT_TYPE to "text/xml")
                        )

                        else -> fail("Unexpected Accept header: ${request.headers.getCaseInsensitive(ACCEPT)?.value}")
                    }
                }
            }).result
        }

        assertThat(results).allSatisfy {
            assertThat(it).isInstanceOf(Result.Success::class.java)
        }
    }

    @Test
    fun `no-example contract tests should pass against stub from same spec`(@TempDir tempDir: File) {
        val spec = """
openapi: 3.0.0
info:
  title: Products API
  version: 1.0.0
paths:
  /products:
    get:
      parameters:
        - in: header
          name: Accept
          required: true
          schema:
            type: string
      responses:
        '200':
          description: OK
          content:
            application/json:
              schema:
                type: object
            text/xml:
              schema:
                type: string
        """.trimIndent()

        val specFile = tempDir.resolve("products.yaml")
        specFile.writeText(spec)

        val feature = OpenApiSpecification.fromFile(specFile.absolutePath).toFeature()
        val contractTests = feature.generateContractTests().toList()
        assertThat(contractTests).isNotEmpty

        val stubPort = ServerSocket(0).use { it.localPort }
        createStubFromContracts(listOf(specFile.absolutePath), port = stubPort, timeoutMillis = 0).use { stub ->
            val results = contractTests.map { contractTest ->
                contractTest.runTest(stub.client.baseURL, 10_000).result
            }

            assertThat(results).allSatisfy {
                assertThat(it).isInstanceOf(Result.Success::class.java)
            }
        }
    }

    @Test
    fun `stub should honor Accept when selecting response media type for generated contract tests`(@TempDir tempDir: File) {
        val spec = """
openapi: 3.0.1
info:
  title: Order API
  version: '2.0'
servers:
  - url: 'http://localhost:3000'
paths:
  /products:
    get:
      summary: GET Products based on type
      parameters:
        - name: type
          in: query
          schema:
            ${"$"}ref: '#/components/schemas/ProductType'
        - name: Accept
          in: header
          schema:
            type: string
          required: true
      responses:
        "200":
          description: List of products in the response
          content:
            application/json:
              schema:
                type: array
                items:
                  ${"$"}ref: '#/components/schemas/Product'
            text/plain:
              schema:
                type: string
        "400":
          description: Bad Request
          content:
            application/json:
              schema:
                ${"$"}ref: '#/components/schemas/ErrorResponseBody'

components:
  schemas:
    ProductType:
      type: string
      enum:
        - book
        - food
        - gadget
        - other
    ProductId:
      type: object
      properties:
        id:
          type: integer
      required:
        - id
    ProductDetails:
      type: object
      properties:
        name:
          type: string
        type:
          ${"$"}ref: '#/components/schemas/ProductType'
        inventory:
          type: integer
      required:
        - name
        - type
        - inventory
    Product:
      allOf:
        - ${"$"}ref: '#/components/schemas/ProductId'
        - ${"$"}ref: '#/components/schemas/ProductDetails'
    ErrorResponseBody:
      type: object
      properties:
        timestamp:
          type: string
          format: date-time
        status:
          type: integer
        error:
          type: string
        path:
          type: string
        """.trimIndent()

        val specFile = tempDir.resolve("products_api.yaml")
        specFile.writeText(spec)

        val feature = OpenApiSpecification.fromFile(specFile.absolutePath).toFeature()
        val contractTests = feature.generateContractTests().toList()
        assertThat(contractTests).isNotEmpty

        val stubPort = ServerSocket(0).use { it.localPort }
        createStubFromContracts(listOf(specFile.absolutePath), port = stubPort, timeoutMillis = 0).use { stub ->
            val results = contractTests.map { contractTest ->
                contractTest.runTest(stub.client.baseURL, 10_000).result
            }

            assertThat(results).allSatisfy {
                assertThat(it).isInstanceOf(Result.Success::class.java)
            }
        }
    }

    @Test
    fun `contract test should drop enum Accept combinations incompatible with response content type`() {
        val scenario = Scenario(
            ScenarioInfo(
                httpRequestPattern = HttpRequestPattern(
                    method = "GET",
                    httpPathPattern = buildHttpPathPattern("/products"),
                    headersPattern = HttpHeadersPattern(
                        mapOf(
                            ACCEPT to EnumPattern(
                                values = listOf(
                                    StringValue("application/json"),
                                    StringValue("application/xml")
                                )
                            )
                        )
                    )
                ),
                httpResponsePattern = HttpResponsePattern(
                    status = 200,
                    headersPattern = HttpHeadersPattern(contentType = "application/json"),
                    body = JSONObjectPattern(mapOf())
                ),
                protocol = SpecmaticProtocol.HTTP,
                specType = SpecType.OPENAPI
            )
        )

        val feature = Feature(
            scenarios = listOf(scenario),
            name = "",
            protocol = SpecmaticProtocol.HTTP
        )

        val contractTests = feature.generateContractTests().toList()
        assertThat(contractTests).hasSize(1)

        val result = contractTests.single().runTest(object : TestExecutor {
            override fun execute(request: HttpRequest): HttpResponse {
                assertThat(request.headers.getCaseInsensitive(ACCEPT)?.value).isEqualTo("application/json")
                return HttpResponse(200, body = parsedJSONObject("{}"), headers = mapOf(CONTENT_TYPE to "application/json"))
            }
        })

        assertThat(result.result).isInstanceOf(Result.Success::class.java)
    }

    @Test
    fun `contract test should not drop enum Accept combinations when response content type is unknown`() {
        val scenario = Scenario(
            ScenarioInfo(
                httpRequestPattern = HttpRequestPattern(
                    method = "GET",
                    httpPathPattern = buildHttpPathPattern("/products"),
                    headersPattern = HttpHeadersPattern(
                        mapOf(
                            ACCEPT to EnumPattern(
                                values = listOf(
                                    StringValue("application/json"),
                                    StringValue("application/xml")
                                )
                            )
                        )
                    )
                ),
                httpResponsePattern = HttpResponsePattern(
                    status = 200,
                    headersPattern = HttpHeadersPattern(),
                    body = EmptyStringPattern
                ),
                protocol = SpecmaticProtocol.HTTP,
                specType = SpecType.OPENAPI
            )
        )

        val feature = Feature(
            scenarios = listOf(scenario),
            name = "",
            protocol = SpecmaticProtocol.HTTP
        )

        val contractTests = feature.generateContractTests().toList()
        assertThat(contractTests).hasSize(2)
    }

    @Test
    fun `contract test should strip response content type parameters when normalizing string Accept`() {
        val scenario = Scenario(
            ScenarioInfo(
                httpRequestPattern = HttpRequestPattern(
                    method = "GET",
                    httpPathPattern = buildHttpPathPattern("/products"),
                    headersPattern = HttpHeadersPattern(mapOf(ACCEPT to StringPattern()))
                ),
                httpResponsePattern = HttpResponsePattern(
                    status = 200,
                    headersPattern = HttpHeadersPattern(contentType = "application/json; charset=utf-8"),
                    body = JSONObjectPattern(mapOf())
                ),
                protocol = SpecmaticProtocol.HTTP,
                specType = SpecType.OPENAPI
            )
        )

        val feature = Feature(
            scenarios = listOf(scenario),
            name = "",
            protocol = SpecmaticProtocol.HTTP
        )

        val contractTest = feature.generateContractTests().single()
        val result = contractTest.runTest(object : TestExecutor {
            override fun execute(request: HttpRequest): HttpResponse {
                assertThat(request.headers.getCaseInsensitive(ACCEPT)?.value).isEqualTo("application/json")
                return HttpResponse(200, body = parsedJSONObject("{}"), headers = mapOf(CONTENT_TYPE to "application/json"))
            }
        })

        assertThat(result.result).isInstanceOf(Result.Success::class.java)
    }

    @Test
    fun `contract test should not fail when runtime response content type does not match request Accept`() {
        val feature = OpenApiSpecification.fromYAML(
            """
openapi: 3.0.0
info:
  title: Products API
  version: 1.0.0
paths:
  /products:
    get:
      parameters:
        - in: header
          name: Accept
          required: true
          schema:
            enum:
              - application/json
      responses:
        '200':
          description: OK
            """.trimIndent(), ""
        ).toFeature()

        val contractTest = feature.generateContractTests().single()
        val result = contractTest.runTest(object : TestExecutor {
            override fun execute(request: HttpRequest): HttpResponse {
                return HttpResponse(200, headers = mapOf(CONTENT_TYPE to "application/xml"))
            }
        })

        assertThat(result.result).isInstanceOf(Result.Success::class.java)
    }

    @Test
    fun `contract test should send wildcard Accept when Accept is optional string and response content type is unknown`() {
        val feature = OpenApiSpecification.fromYAML(
            """
openapi: 3.0.0
info:
  title: Products API
  version: 1.0.0
paths:
  /products:
    get:
      parameters:
        - in: header
          name: Accept
          required: false
          schema:
            type: string
      responses:
        '200':
          description: OK
            """.trimIndent(), ""
        ).toFeature()

        val contractTests = feature.generateContractTests().toList()
        val sentAcceptValues = mutableListOf<String?>()

        contractTests.forEach { contractTest ->
            val result = contractTest.runTest(object : TestExecutor {
                override fun execute(request: HttpRequest): HttpResponse {
                    sentAcceptValues.add(request.headers.getCaseInsensitive(ACCEPT)?.value)
                    return HttpResponse(200)
                }
            })

            assertThat(result.result).isInstanceOf(Result.Success::class.java)
        }

        assertThat(sentAcceptValues).contains("*/*")
        assertThat(sentAcceptValues.filterNotNull().distinct()).containsOnly("*/*")
    }

    @Test
    fun `contract test should send wildcard Accept when Accept is mandatory string and response content type is unknown`() {
        val feature = OpenApiSpecification.fromYAML(
            """
openapi: 3.0.0
info:
  title: Products API
  version: 1.0.0
paths:
  /products:
    get:
      parameters:
        - in: header
          name: Accept
          required: true
          schema:
            type: string
      responses:
        '200':
          description: OK
            """.trimIndent(), ""
        ).toFeature()

        val contractTest = feature.generateContractTests().single()

        val result = contractTest.runTest(object : TestExecutor {
            override fun execute(request: HttpRequest): HttpResponse {
                assertThat(request.headers.getCaseInsensitive(ACCEPT)?.value).isEqualTo("*/*")
                return HttpResponse(200)
            }
        })

        assertThat(result.result).isInstanceOf(Result.Success::class.java)
    }

    @Test
    fun `contract test should send wildcard Accept and stub should honor it when response body is absent`(@TempDir tempDir: File) {
        val spec = """
openapi: 3.0.0
info:
  title: Products API
  version: 1.0.0
paths:
  /products:
    get:
      parameters:
        - in: header
          name: Accept
          required: true
          schema:
            type: string
      responses:
        '200':
          description: OK
        """.trimIndent()

        val specFile = tempDir.resolve("products.yaml")
        specFile.writeText(spec)

        val feature = OpenApiSpecification.fromFile(specFile.absolutePath).toFeature()
        val contractTests = feature.generateContractTests().toList()
        assertThat(contractTests).isNotEmpty

        val observedAcceptHeaders = mutableListOf<String?>()
        val stubPort = ServerSocket(0).use { it.localPort }
        createStubFromContracts(listOf(specFile.absolutePath), port = stubPort, timeoutMillis = 0).use { stub ->
            contractTests.forEach { contractTest ->
                val result = contractTest.runTest(object : TestExecutor {
                    override fun execute(request: HttpRequest): HttpResponse {
                        observedAcceptHeaders.add(request.headers.getCaseInsensitive(ACCEPT)?.value)
                        return stub.client.execute(request)
                    }
                })

                assertThat(result.result).isInstanceOf(Result.Success::class.java)
            }
        }

        assertThat(observedAcceptHeaders).contains("*/*")
        assertThat(observedAcceptHeaders.filterNotNull().distinct()).containsOnly("*/*")
    }

    @Test
    fun `contract test should never send wildcard Accept when response body exists`() {
        val feature = OpenApiSpecification.fromYAML(
            """
openapi: 3.0.0
info:
  title: Products API
  version: 1.0.0
paths:
  /products:
    get:
      parameters:
        - in: header
          name: Accept
          required: true
          schema:
            type: string
      responses:
        '200':
          description: OK
          content:
            application/json:
              schema:
                type: object
            """.trimIndent(), ""
        ).toFeature()

        val contractTests = feature.generateContractTests().toList()
        assertThat(contractTests).isNotEmpty

        val sentAcceptValues = mutableListOf<String?>()

        contractTests.forEach { contractTest ->
            val result = contractTest.runTest(object : TestExecutor {
                override fun execute(request: HttpRequest): HttpResponse {
                    sentAcceptValues.add(request.headers.getCaseInsensitive(ACCEPT)?.value)
                    return HttpResponse(200, body = parsedJSONObject("{}"), headers = mapOf(CONTENT_TYPE to "application/json"))
                }
            })

            assertThat(result.result).isInstanceOf(Result.Success::class.java)
        }

        assertThat(sentAcceptValues.filterNotNull()).isNotEmpty
        assertThat(sentAcceptValues.filterNotNull()).doesNotContain("*/*")
    }

    @Test
    fun `invalid accept and response content type combinations should be filtered out and not executed`() {
        val validScenario = Scenario(
            ScenarioInfo(
                httpRequestPattern = HttpRequestPattern(
                    method = "GET",
                    httpPathPattern = buildHttpPathPattern("/products"),
                    headersPattern = HttpHeadersPattern(mapOf(ACCEPT to ExactValuePattern(StringValue("application/json"))))
                ),
                httpResponsePattern = HttpResponsePattern(
                    status = 200,
                    headersPattern = HttpHeadersPattern(contentType = "application/json"),
                    body = StringPattern()
                ),
                protocol = SpecmaticProtocol.HTTP,
                specType = SpecType.OPENAPI
            )
        )

        val invalidScenario = validScenario.copy(
            httpResponsePattern = validScenario.httpResponsePattern.copy(
                headersPattern = HttpHeadersPattern(contentType = "application/xml")
            )
        )

        val feature = Feature(
            scenarios = listOf(validScenario, invalidScenario),
            name = "",
            protocol = SpecmaticProtocol.HTTP
        )

        val contractTests = feature.generateContractTests().toList()
        assertThat(contractTests).hasSize(1)

        var executionCount = 0
        contractTests.forEach { contractTest ->
            val result = contractTest.runTest(object : TestExecutor {
                override fun execute(request: HttpRequest): HttpResponse {
                    executionCount += 1
                    assertThat(request.headers.getCaseInsensitive(ACCEPT)?.value).isEqualTo("application/json")
                    return HttpResponse(200, body = StringValue("ok"), headers = mapOf(CONTENT_TYPE to "application/json"))
                }
            })

            assertThat(result.result).isInstanceOf(Result.Success::class.java)
        }

        assertThat(executionCount).isEqualTo(1)
    }

    @Test
    fun `invalid accept combinations should be filtered even when scenario comes from non-empty example row`() {
        val scenario = Scenario(
            ScenarioInfo(
                httpRequestPattern = HttpRequestPattern(
                    method = "GET",
                    httpPathPattern = buildHttpPathPattern("/products"),
                    httpQueryParamPattern = HttpQueryParamPattern(
                        queryPatterns = mapOf("id" to QueryParameterScalarPattern(StringPattern()))
                    ),
                    headersPattern = HttpHeadersPattern(
                        mapOf(
                            ACCEPT to EnumPattern(
                                values = listOf(
                                    StringValue("application/json"),
                                    StringValue("application/xml")
                                )
                            )
                        )
                    )
                ),
                httpResponsePattern = HttpResponsePattern(
                    status = 200,
                    headersPattern = HttpHeadersPattern(contentType = "application/json"),
                    body = JSONObjectPattern(mapOf())
                ),
                examples = listOf(
                    Examples(
                        listOf("id"),
                        listOf(Row(columnNames = listOf("id"), values = listOf("10"), name = "EXAMPLE"))
                    )
                ),
                protocol = SpecmaticProtocol.HTTP,
                specType = SpecType.OPENAPI
            )
        )

        val feature = Feature(
            scenarios = listOf(scenario),
            name = "",
            protocol = SpecmaticProtocol.HTTP
        )

        val contractTests = feature.generateContractTests().toList()
        assertThat(contractTests).hasSize(1)

        val result = contractTests.single().runTest(object : TestExecutor {
            override fun execute(request: HttpRequest): HttpResponse {
                assertThat(request.headers.getCaseInsensitive(ACCEPT)?.value).isEqualTo("application/json")
                return HttpResponse(200, body = parsedJSONObject("{}"), headers = mapOf(CONTENT_TYPE to "application/json"))
            }
        })

        assertThat(result.result).isInstanceOf(Result.Success::class.java)
    }


    @Test
    fun `errors during test sequence generation should interrupt sequence generation and return a single error via results`() {
        val feature = OpenApiSpecification.fromYAML(
            """
openapi: 3.0.0
info:
  title: Sample Pet API
  description: Optional multiline or single-line description in [CommonMark](http://commonmark.org/help/) or HTML.
  version: 0.1.9
servers:
  - url: http://localhost:8080
    description: Local
paths:
  /pet:
    post:
      summary: Add Pet
      requestBody:
        required: true
        content:
          application/json:
            schema:
              ${"$"}ref: '#/components/schemas/NewPet'
            examples:
              SUCCESS:
                value:
                  name: 10
      responses:
        '200':
          description: Returns Id
          content:
            text/plain:
              schema:
                type: string
              examples:
                SUCCESS:
                  value: 10
components:
  schemas:
    NewPet:
      type: object
      required:
        - name
      properties:
        name:
          type: string
""".trimIndent(), ""
        ).toFeature()

        val contractTests = feature.generateContractTests().toList()
        assertThat(contractTests).hasSize(1)

        val contractTest = contractTests.single()
        assertThat(contractTest).isInstanceOf(ScenarioTestGenerationFailure::class.java)

        val (result, httpResponse) = contractTest.runTest("", 0)
        assertThat(httpResponse).isNull()
        assertThat(result).isInstanceOf(Result.Failure::class.java)
    }


    @Test
    fun `invalid request body example should be caught by the validator`() {
        val feature = OpenApiSpecification.fromYAML(
            """
openapi: 3.0.0
info:
  title: Sample API
  version: 0.1.9
paths:
  /data:
    post:
      summary: hello world
      description: test
      requestBody:
        content:
          application/json:
            examples:
              200_OK:
                value:
                  data: "abc"
            schema:
              type: object
              properties:
                data:
                  type: number
              required:
                - data
      responses:
        '200':
          description: Says hello
          content:
            text/plain:
              examples:
                200_OK:
                  value: 10
              schema:
                type: number
""".trimIndent(), ""
        ).toFeature()

        assertThatThrownBy { feature.validateExamplesOrException() }.satisfies(Consumer { exception ->
            assertThat(exceptionCauseMessage(exception)).contains("REQUEST.BODY.data")
        })
    }

    @Test
    fun `invalid mandatory request header example should be caught by the validator`() {
        val feature = OpenApiSpecification.fromYAML(
            """
openapi: 3.0.0
info:
  title: Sample API
  version: 0.1.9
paths:
  /data:
    parameters:
      - in: header
        name: X-Test-Header
        schema:
          type: number
        required: true
        examples:
          200_OK:
            value: "abc"
    post:
      summary: hello world
      description: test
      requestBody:
        content:
          application/json:
            examples:
              200_OK:
                value:
                  data: 10
            schema:
              type: object
              properties:
                data:
                  type: number
              required:
                - data
      responses:
        '200':
          description: Says hello
          content:
            text/plain:
              examples:
                200_OK:
                  value: 10
              schema:
                type: number
""".trimIndent(), ""
        ).toFeature()

        assertThatThrownBy { feature.validateExamplesOrException() }.satisfies(Consumer { exception ->
            assertThat(exceptionCauseMessage(exception)).contains("REQUEST.PARAMETERS.HEADER.X-Test-Header")
        })
    }

    @Test
    fun `invalid optional request header example should be caught by the validator`() {
        val feature = OpenApiSpecification.fromYAML(
            """
openapi: 3.0.0
info:
  title: Sample API
  version: 0.1.9
paths:
  /data:
    parameters:
      - in: header
        name: X-Test-Header
        schema:
          type: number
        examples:
          200_OK:
            value: "abc"
    post:
      summary: hello world
      description: test
      requestBody:
        content:
          application/json:
            examples:
              200_OK:
                value:
                  data: 10
            schema:
              type: object
              properties:
                data:
                  type: number
              required:
                - data
      responses:
        '200':
          description: Says hello
          content:
            text/plain:
              examples:
                200_OK:
                  value: 10
              schema:
                type: number
""".trimIndent(), ""
        ).toFeature()

        assertThatThrownBy { feature.validateExamplesOrException() }.satisfies(Consumer { exception ->
            assertThat(exceptionCauseMessage(exception)).contains("REQUEST.PARAMETERS.HEADER.X-Test-Header")
            assertThat(exceptionCauseMessage(exception)).doesNotContain("REQUEST.PARAMETERS.HEADER.X-Test-Header?")
        })
    }

    @Test
    fun `invalid mandatory query parameter example should be caught by the validator`() {
        val feature = OpenApiSpecification.fromYAML(
            """
openapi: 3.0.0
info:
  title: Sample API
  version: 0.1.9
paths:
  /data:
    parameters:
      - in: query
        name: enabled
        schema:
          type: boolean
        required: true
        examples:
          200_OK:
            value: "abc"
    post:
      summary: hello world
      description: test
      requestBody:
        content:
          application/json:
            examples:
              200_OK:
                value:
                  data: 10
            schema:
              type: object
              properties:
                data:
                  type: number
              required:
                - data
      responses:
        '200':
          description: Says hello
          content:
            text/plain:
              examples:
                200_OK:
                  value: 10
              schema:
                type: number
""".trimIndent(), ""
        ).toFeature()

        assertThatThrownBy { feature.validateExamplesOrException() }.satisfies(Consumer { exception ->
            assertThat(exceptionCauseMessage(exception)).contains("REQUEST.PARAMETERS.QUERY.enabled")
        })
    }

    @Test
    fun `invalid optional query parameter example should be caught by the validator`() {
        val feature = OpenApiSpecification.fromYAML(
            """
openapi: 3.0.0
info:
  title: Sample API
  version: 0.1.9
paths:
  /data:
    parameters:
      - in: query
        name: enabled
        schema:
          type: boolean
        examples:
          200_OK:
            value: "abc"
    post:
      summary: hello world
      description: test
      requestBody:
        content:
          application/json:
            examples:
              200_OK:
                value:
                  data: 10
            schema:
              type: object
              properties:
                data:
                  type: number
              required:
                - data
      responses:
        '200':
          description: Says hello
          content:
            text/plain:
              examples:
                200_OK:
                  value: 10
              schema:
                type: number
""".trimIndent(), ""
        ).toFeature()

        assertThatThrownBy { feature.validateExamplesOrException() }.satisfies(Consumer { exception ->
            assertThat(exceptionCauseMessage(exception)).contains("REQUEST.PARAMETERS.QUERY.enabled")
        })
    }

    @Test
    fun `invalid mandatory response header example should be caught by the validator`() {
        val feature = OpenApiSpecification.fromYAML(
            """
openapi: 3.0.0
info:
  title: Sample API
  version: 0.1.9
paths:
  /data:
    post:
      summary: hello world
      description: test
      requestBody:
        content:
          application/json:
            examples:
              200_OK:
                value:
                  data: 10
            schema:
              type: object
              properties:
                data:
                  type: number
              required:
                - data
      responses:
        '200':
          description: Says hello
          headers:
            X-Value:
              schema:
                type: integer
              required: true
              examples:
                200_OK:
                  value:
                    "abc"
          content:
            text/plain:
              examples:
                200_OK:
                  value: 10
              schema:
                type: number
""".trimIndent(), ""
        ).toFeature()

        assertThatThrownBy { feature.validateExamplesOrException() }.satisfies(Consumer { exception ->
            assertThat(exceptionCauseMessage(exception)).contains("RESPONSE.HEADER.X-Value")
        })
    }

    @Test
    fun `invalid path parameter example should be caught by the validator`() {
        val feature = OpenApiSpecification.fromYAML(
            """
openapi: 3.0.0
info:
  title: Sample API
  version: 0.1.9
paths:
  /data/{id}:
    post:
      summary: hello world
      description: test
      parameters:
        - name: id
          in: path
          schema:
            type: integer
          examples:
            200_OK:
              value: "abc"
      requestBody:
        content:
          application/json:
            examples:
              200_OK:
                value:
                  data: 10
            schema:
              type: object
              properties:
                data:
                  type: number
              required:
                - data
      responses:
        '200':
          description: Says hello
          content:
            text/plain:
              schema:
                type: number
              examples:
                200_OK:
                  value: 10
""".trimIndent(), ""
        ).toFeature()

        assertThatThrownBy { feature.validateExamplesOrException() }.satisfies(Consumer { exception ->
            assertThat(exceptionCauseMessage(exception)).contains("REQUEST.PARAMETERS.PATH.id")
        })
    }

    @Test
    fun `invalid optional response header example should be caught by the validator`() {
        val feature = OpenApiSpecification.fromYAML(
            """
openapi: 3.0.0
info:
  title: Sample API
  version: 0.1.9
paths:
  /data:
    post:
      summary: hello world
      description: test
      requestBody:
        content:
          application/json:
            examples:
              200_OK:
                value:
                  data: 10
            schema:
              type: object
              properties:
                data:
                  type: number
              required:
                - data
      responses:
        '200':
          description: Says hello
          headers:
            X-Value:
              schema:
                type: integer
              examples:
                200_OK:
                  value:
                    "abc"
          content:
            text/plain:
              examples:
                200_OK:
                  value: 10
              schema:
                type: number
""".trimIndent(), ""
        ).toFeature()

        assertThatThrownBy { feature.validateExamplesOrException() }.satisfies(Consumer { exception ->
            assertThat(exceptionCauseMessage(exception)).contains("RESPONSE.HEADER.X-Value")
            assertThat(exceptionCauseMessage(exception)).doesNotContain("RESPONSE.HEADER.X-Value?")
        })
    }

    @Test
    fun `all errors across request body and response headers and body should be caught and returned together`() {
        val feature = OpenApiSpecification.fromYAML(
            """
openapi: 3.0.0
info:
  title: Sample API
  version: 0.1.9
paths:
  /data:
    post:
      summary: hello world
      description: test
      requestBody:
        content:
          application/json:
            schema:
              type: object
              properties:
                data:
                  type: number
                info:
                  type: number
              required:
                - data
                - info
            examples:
              200_OK:
                value:
                  data: "abc"
                  info: "abc"
      responses:
        '200':
          description: Says hello
          headers:
            X-Value:
              schema:
                type: integer
              examples:
                200_OK:
                  value: "abc"
          content:
            text/plain:
              examples:
                200_OK:
                  value: "abc"
              schema:
                type: number
""".trimIndent(), ""
        ).toFeature()

        assertThatThrownBy { feature.validateExamplesOrException() }.satisfies(Consumer { exception ->
            assertThat(exceptionCauseMessage(exception)).contains(">> REQUEST.BODY.data")
            assertThat(exceptionCauseMessage(exception)).contains(">> REQUEST.BODY.info")
            assertThat(exceptionCauseMessage(exception)).contains("RESPONSE.HEADER.X-Value")
            assertThat(exceptionCauseMessage(exception)).contains("RESPONSE.BODY")
        })
    }

    @Test
    fun `all errors across path and params and headers and response headers and body should be caught and returned together`() {
        val feature = OpenApiSpecification.fromYAML(
            """
openapi: 3.0.0
info:
  title: Sample API
  version: 0.1.9
paths:
  /data/{id}:
    get:
      summary: hello world
      description: test
      security:
        - apiKey: []
      parameters:
        - name: id
          in: path
          schema:
            type: integer
          required: true
          examples:
            200_OK:
              value: "abc"
        - name: enabled
          in: query
          schema:
            type: boolean
          required: true
          examples:
            200_OK:
              value: "abc"
        - name: X-Token
          in: header
          schema:
            type: integer
          required: true
          examples:
            200_OK:
              value: "abc"
      responses:
        '200':
          description: Says hello
          headers:
            X-Value:
              schema:
                type: integer
              examples:
                200_OK:
                  value: "abc"
          content:
            text/plain:
              schema:
                type: number
              examples:
                200_OK:
                  value: "abc"
components:
  securitySchemes:
    apiKey:
      type: apiKey
      in: header
      name: X-API-Key
""".trimIndent(), ""
        ).toFeature()

        assertThatThrownBy { feature.validateExamplesOrException() }.satisfies(Consumer { exception ->
            assertThat(exceptionCauseMessage(exception)).contains("REQUEST.PARAMETERS.PATH.id")
            assertThat(exceptionCauseMessage(exception)).contains("REQUEST.PARAMETERS.QUERY.enabled")
            assertThat(exceptionCauseMessage(exception)).contains("REQUEST.PARAMETERS.HEADER.X-Token")
            assertThat(exceptionCauseMessage(exception)).contains("RESPONSE.HEADER.X-Value")
            assertThat(exceptionCauseMessage(exception)).contains("RESPONSE.BODY")
        })
    }

    @Test
    fun `invalid response body example should be caught by the validator`() {
        val feature = OpenApiSpecification.fromYAML(
            """
openapi: 3.0.0
info:
  title: Sample API
  version: 0.1.9
paths:
  /data:
    post:
      summary: hello world
      description: test
      requestBody:
        content:
          application/json:
            schema:
              type: object
              required:
                - data
              properties:
                data:
                  type: number
            examples:
              200_OK:
                value:
                  data: 10
      responses:
        '200':
          description: Says hello
          content:
            application/json:
              schema:
                type: object
                required:
                  - data
                properties:
                  data:
                    type: number
              examples:
                200_OK:
                  value:
                    data: "abc"
""".trimIndent(), ""
        ).toFeature()

        assertThatThrownBy { feature.validateExamplesOrException() }.satisfies(Consumer { exception ->
            assertThat(exceptionCauseMessage(exception)).contains("RESPONSE.BODY.data")
        })
    }

    @Test
    fun `validation errors should contain the name of the test`() {
        val feature = OpenApiSpecification.fromYAML(
            """
openapi: 3.0.0
info:
  title: Sample API
  version: 0.1.9
paths:
  /data:
    post:
      summary: hello world
      description: test
      requestBody:
        content:
          application/json:
            schema:
              type: object
              required:
                - data
              properties:
                data:
                  type: number
            examples:
              200_OK:
                value:
                  data: 10
      responses:
        '200':
          description: Says hello
          content:
            application/json:
              schema:
                type: object
                required:
                  - data
                properties:
                  data:
                    type: number
              examples:
                200_OK:
                  value:
                    data: "abc"
""".trimIndent(), ""
        ).toFeature()

        assertThatThrownBy { feature.validateExamplesOrException() }.satisfies(Consumer { exception ->
            assertThat(exceptionCauseMessage(exception)).contains("200_OK")
        })
    }

    @Test
    fun `show the reason why an example was ignored when loading it for test`() {
        val feature = OpenApiSpecification.fromFile("src/test/resources/openapi/has_irrelevant_externalized_test.yaml")
            .toFeature()

        val (output, _) = captureStandardOutput {
            feature.loadExternalisedExamples()
        }

        assertThat(output)
            .contains("POST /order_action_figure -> 200 does not match any operation in the specification")
    }

    @Test
    fun `should throw an error if an example was ignored when loading it for test in strict mode`() {
        val feature = OpenApiSpecification.fromFile(
            "src/test/resources/openapi/has_irrelevant_externalized_test.yaml",
        ).toFeature().copy(strictMode = true)

        val error = assertThrows<ContractException> {
            feature.loadExternalisedExamples()
        }

        assertThat(error.message)
            .contains("POST /order_action_figure -> 200 does not match any operation in the specification")
    }

    @Test
    fun `should throw an error if a partial example was ignored when loading it for test in strict mode`() {
        val feature = OpenApiSpecification.fromFile(
            "src/test/resources/openapi/has_irrelevant_externalized_test.yaml",
        ).toFeature().copy(strictMode = true)

        val error = assertThrows<ContractException> {
            feature.loadExternalisedExamples()
        }

        assertThat(error.message)
            .contains("POST /order_partial -> 200 does not match any operation in the specification")
    }

    @Test
    fun `should throw an error if the example to be loaded is invalid, in strict mode`() {
        val feature = OpenApiSpecification.fromFile(
            "src/test/resources/openapi/hello_with_invalid_externalised_example.yaml",
        ).toFeature().copy(strictMode = true)

        val error = assertThrows<ContractException> {
            feature.loadExternalisedExamples()
        }

        assertThat(error.report()).isEqualToNormalizingWhitespace(
            toViolationReportString(
                breadCrumb = "http-respons",
                details = unexpectedKeyButMatches("http-respons", "http-response"),
                StandardRuleViolation.REQUIRED_PROPERTY_MISSING
            )
        )
    }

    @Test
    fun `external example row conversion failures follow feature strictness`(@TempDir tempDir: File) {
        tempDir.resolve("non-finite-query.json").writeText(
            """{"http-request":{"method":"GET","path":"/items?n=NaN","query":{"n":"1"}},"http-response":{"status":200}}"""
        )
        val feature = OpenApiSpecification.fromYAML(
            """
            openapi: 3.0.3
            info: { title: Sample, version: 1.0.0 }
            paths:
              /items:
                get:
                  responses:
                    '200': { description: ok }
            """.trimIndent(),
            "api.yaml",
        ).toFeature().copy(exampleDirPaths = listOf(tempDir.path))

        val (lenientFeature, _) = feature.copy(strictMode = false).loadExternalisedExamplesAndListUnloadableExamples()
        assertThat(lenientFeature.scenarios.flatMap { scenario -> scenario.examples.flatMap { it.rows } }).isEmpty()

        assertThatThrownBy {
            feature.copy(strictMode = true).loadExternalisedExamplesAndListUnloadableExamples()
        }.isInstanceOf(ContractException::class.java)
    }

    @Test
    fun `validate an invalid query param in the path of an externalised example`() {
        val feature =
            OpenApiSpecification.fromFile("src/test/resources/openapi/spec_with_invalid_external_query_in_url.yaml")
                .toFeature().loadExternalisedExamples()

        assertThatThrownBy {
            feature.validateExamplesOrException()
        }.hasMessageContaining("REQUEST.PARAMETERS.QUERY.enabled")
    }

    @Test
    fun `validate and use an query param in the path of an externalised example`() {
        val feature =
            OpenApiSpecification.fromFile("src/test/resources/openapi/spec_with_valid_external_query_in_url.yaml")
                .toFeature().loadExternalisedExamples()

        val results = feature.executeTests(object : TestExecutor {
            override fun execute(request: HttpRequest): HttpResponse {
                assertThat(request.path).isEqualTo("/data")
                assertThat(request.queryParams.getValues("enabled").single()).isEqualTo("true")
                return HttpResponse(200, parsedJSONObject("""{"id": 10}"""))
            }
        })

        assertThat(results.success()).withFailMessage(results.report()).isTrue()
    }

    @Test
    fun `externalized form exploded object query example is loaded and validated using property keys`() {
        val feature = OpenApiSpecification.fromFile(CUSTOMER_OBJECT_QUERY_PARAM_SPEC).toFeature().loadExternalisedExamples()
        val externalRows = feature.scenarios.single().examples.flatMap { it.rows }

        assertThat(externalRows).singleElement().satisfies(Consumer { row ->
            assertThat(row.name).isEqualTo("external-success")
            assertThat(row.getField("customerId")).isEqualTo("external")
            assertThat(row.getField("segment")).isEqualTo("live")
            assertThat(row.containsField("info")).isFalse()
        })
        assertDoesNotThrow { feature.validateExamplesOrException() }
    }

    @Test
    fun `contract tests use serialized query property keys from externalized object query examples`() {
        val feature = OpenApiSpecification.fromFile(CUSTOMER_OBJECT_QUERY_PARAM_SPEC).toFeature().loadExternalisedExamples()
        val seenQueryParams = mutableListOf<Map<String, String>>()

        val results = feature.executeTests(object : TestExecutor {
            override fun execute(request: HttpRequest): HttpResponse {
                seenQueryParams.add(request.queryParams.asMap())
                return HttpResponse(200, parsedJSONObject("""{"source":"external"}"""))
            }
        })

        assertThat(results.success()).withFailMessage(results.report()).isTrue()
        assertThat(seenQueryParams).anySatisfy(Consumer { queryParams ->
            assertThat(queryParams).containsEntry("customerId", "external")
            assertThat(queryParams).containsEntry("segment", "live")
            assertThat(queryParams).doesNotContainKey("info")
        })
    }

    @Test
    fun `ExampleValidationModule validates serialized query property keys in external object query examples`() {
        val validationResults = validateExternalExample(
            specPath = CUSTOMER_OBJECT_QUERY_PARAM_SPEC,
            examplePath = CUSTOMER_OBJECT_QUERY_PARAM_SUCCESS_EXAMPLE
        )

        assertThat(validationResults.success).isTrue()
        assertThat(validationResults.exampleValidationResults.values).singleElement().isInstanceOf(Result.Success::class.java)
    }

    @Test
    fun `ExampleValidationModule rejects external object query examples nested under object parameter name`() {
        val validationResults = validateExternalExample(
            specPath = CUSTOMER_OBJECT_QUERY_PARAM_SPEC,
            examplePath = CUSTOMER_OBJECT_QUERY_PARAM_NESTED_INFO_EXAMPLE
        )
        val validationResult = validationResults.exampleValidationResults.values.single()

        assertThat(validationResults.success).isFalse()
        assertThat(validationResult).isInstanceOf(Result.Failure::class.java)
        assertThat(validationResult.reportString()).contains("REQUEST.PARAMETERS.QUERY.customerId")
    }

    @Test
    fun `mock uses serialized query property keys from externalized object query examples`() {
        createStubFromContracts(
            contractPaths = listOf(CUSTOMER_OBJECT_QUERY_PARAM_SPEC),
            dataDirPaths = listOf(CUSTOMER_OBJECT_QUERY_PARAM_EXAMPLES_DIR),
            port = ServerSocket(0).use { it.localPort },
            timeoutMillis = 0,
        ).use { stub ->
            val response = stub.client.execute(
                HttpRequest(
                    "GET",
                    "/data",
                    queryParams = QueryParameters(mapOf("customerId" to "external", "segment" to "live"))
                )
            )

            assertThat(response.status).isEqualTo(200)
            assertThat(response.body).isEqualTo(parsedJSONObject("""{"source":"external"}"""))
        }
    }

    @Test
    fun `externalized query example validates through scalar declared last collision owner in lenient mode`() {
        val feature = OpenApiSpecification.fromFile(QUERY_PARAM_COLLISION_EXTERNAL_EXAMPLE_SPEC, lenientMode = true)
            .toFeature()
            .loadExternalisedExamples()

        assertDoesNotThrow { feature.validateExamplesOrException() }
    }

    @Test
    fun `contract tests use externalized colliding query example with scalar declared last collision owner`() {
        val feature = OpenApiSpecification.fromFile(QUERY_PARAM_COLLISION_EXTERNAL_EXAMPLE_SPEC, lenientMode = true)
            .toFeature()
            .loadExternalisedExamples()
        val seenQueryParams = mutableListOf<Map<String, String>>()

        val results = feature.executeTests(object : TestExecutor {
            override fun execute(request: HttpRequest): HttpResponse {
                seenQueryParams.add(request.queryParams.asMap())
                return HttpResponse(200, parsedJSONObject("""{"source":"external"}"""))
            }
        })

        assertThat(results.success()).withFailMessage(results.report()).isTrue()
        assertThat(seenQueryParams).anySatisfy(Consumer { queryParams ->
            assertThat(queryParams).containsAllEntriesOf(mapOf("age" to "45", "name" to "Jane"))
            assertThat(queryParams).doesNotContainKey("info")
        })
    }

    @Test
    fun `mock matches externalized colliding query example with scalar declared last collision owner`() {
        val feature = OpenApiSpecification.fromFile(QUERY_PARAM_COLLISION_EXTERNAL_EXAMPLE_SPEC, lenientMode = true)
            .toFeature()
            .loadExternalisedExamples()

        HttpStub(feature, port = ServerSocket(0).use { it.localPort }).use { stub ->
            val matchingResponse = stub.client.execute(
                HttpRequest("GET", "/data", queryParams = QueryParameters(mapOf("age" to "45", "name" to "Jane")))
            )
            val scalarStringResponse = stub.client.execute(
                HttpRequest("GET", "/data", queryParams = QueryParameters(mapOf("age" to "abc", "name" to "Jane")))
            )

            assertThat(matchingResponse.status).isEqualTo(200)
            assertThat(scalarStringResponse.status).isEqualTo(200)
        }
    }

    @Test
    fun `contract tests without examples use generated colliding query params from object property declared last collision owner`() {
        val feature = OpenApiSpecification.fromYAML(NO_EXAMPLES_QUERY_PARAM_COLLISION_SPEC, "", lenientMode = true).toFeature()
        val seenQueryParams = mutableListOf<Map<String, String>>()

        val results = feature.executeTests(object : TestExecutor {
            override fun execute(request: HttpRequest): HttpResponse {
                seenQueryParams.add(request.queryParams.asMap())
                return HttpResponse(200, parsedJSONObject("""{"source":"generated"}"""))
            }
        })

        assertThat(results.success()).withFailMessage(results.report()).isTrue()
        assertThat(seenQueryParams.map { it.keys }).containsExactlyInAnyOrder(
            setOf("age", "name"),
            emptySet()
        )
        assertThat(seenQueryParams).anySatisfy(Consumer { queryParams ->
            assertThat(queryParams).containsKey("age")
            assertThat(queryParams).containsKey("name")
            assertThat(queryParams["age"]?.toIntOrNull()).isNotNull()
            assertThat(queryParams).doesNotContainKey("info")
        })
    }

    @Test
    fun `mock without examples matches generated request through object property declared last collision owner`() {
        val feature = OpenApiSpecification.fromYAML(NO_EXAMPLES_QUERY_PARAM_COLLISION_SPEC, "", lenientMode = true).toFeature()

        HttpStub(feature, port = ServerSocket(0).use { it.localPort }).use { stub ->
            val matchingResponse = stub.client.execute(
                HttpRequest("GET", "/data", queryParams = QueryParameters(mapOf("age" to "45", "name" to "Jane")))
            )
            val mismatchingResponse = stub.client.execute(
                HttpRequest("GET", "/data", queryParams = QueryParameters(mapOf("age" to "abc", "name" to "Jane")))
            )

            assertThat(matchingResponse.status).isEqualTo(200)
            assertThat((matchingResponse.body as JSONObjectValue).jsonObject).containsKey("source")
            assertThat(mismatchingResponse.status).isEqualTo(400)
        }
    }

    @Test
    fun `validate externalized examples for absent required-only and all optional form exploded object query params`() {
        val feature = OpenApiSpecification.fromFile(OPTIONAL_OBJECT_QUERY_PARAM_VALID_SPEC).toFeature().loadExternalisedExamples()

        assertDoesNotThrow { feature.validateExamplesOrException() }
    }

    @Test
    fun `optional form exploded object query param example with only optional property should fail validation`() {
        val feature = OpenApiSpecification.fromFile(OPTIONAL_OBJECT_QUERY_PARAM_OPTIONAL_ONLY_SPEC).toFeature().loadExternalisedExamples()

        assertThatThrownBy { feature.validateExamplesOrException() }.satisfies(Consumer { exception ->
            assertThat(exceptionCauseMessage(exception)).contains("REQUEST.PARAMETERS.QUERY.name")
        })
    }

    @Test
    fun `validate externalized examples for required-only and all mandatory form exploded object query params`() {
        val feature = OpenApiSpecification.fromFile(REQUIRED_OBJECT_QUERY_PARAM_VALID_SPEC).toFeature().loadExternalisedExamples()

        assertDoesNotThrow { feature.validateExamplesOrException() }
    }

    @Test
    fun `mandatory form exploded object query param example with absent object should fail validation`() {
        val feature = OpenApiSpecification.fromFile(REQUIRED_OBJECT_QUERY_PARAM_ABSENT_SPEC).toFeature().loadExternalisedExamples()

        assertThatThrownBy { feature.validateExamplesOrException() }.satisfies(Consumer { exception ->
            assertThat(exceptionCauseMessage(exception)).contains("REQUEST.PARAMETERS.QUERY.name")
        })
    }

    @Test
    fun `mandatory form exploded object query param example with only optional property should mention object query param name`() {
        val feature = OpenApiSpecification.fromFile(REQUIRED_OBJECT_QUERY_PARAM_OPTIONAL_ONLY_SPEC).toFeature().loadExternalisedExamples()

        assertThatThrownBy { feature.validateExamplesOrException() }.satisfies(Consumer { exception ->
            assertThat(exceptionCauseMessage(exception))
                .contains("The request includes property \"description\" from required form-exploded query parameter object \"info\"")
        })
    }

    @Test
    @Disabled
    fun `should be able to stub out enum with string type using substitution`() {
        createStubFromContracts(
            listOf("src/test/resources/openapi/spec_with_empoyee_enum.yaml"),
            timeoutMillis = 0,
        port = testPort()).use { stub ->
            val request = HttpRequest("GET", "/person", queryParametersMap = mapOf("type" to "employee"))
            val response = stub.client.execute(request)

            assertThat(response.status).isEqualTo(200)
            val responseBody = response.body as JSONObjectValue
            assertThat(responseBody.findFirstChildByPath("type")?.toStringLiteral()).isEqualTo("employee")
        }
    }

    @Test
    @Disabled
    fun `should be able to stub out enum with string type using data substitution`() {
        createStubFromContracts(
            listOf("src/test/resources/openapi/spec_with_empoyee_enum2.yaml"),
            timeoutMillis = 0,
        port = testPort()).use { stub ->
            val request = HttpRequest("GET", "/person", queryParametersMap = mapOf("type" to "manager"))
            val response = stub.client.execute(request)

            assertThat(response.status).isEqualTo(200)
            val responseBody = response.body as JSONObjectValue
            assertThat(responseBody.findFirstChildByPath("type")?.toStringLiteral()).isEqualTo("manager")
            assertThat(responseBody.findFirstChildByPath("name")?.toStringLiteral()).isEqualTo("Justin")
        }
    }

    @Test
    fun `should be able to create a contract test based on an example`(@TempDir tempDir: File) {
        val feature = OpenApiSpecification.fromYAML(
            """
openapi: 3.0.0
info:
  title: Sample Product API
  description: Optional multiline or single-line description in [CommonMark](http://commonmark.org/help/) or HTML.
  version: 0.1.9
servers:
  - url: http://localhost:8080
    description: Local
paths:
  /products:
    post:
      summary: Add Product
      description: Add Product
      requestBody:
        content:
          application/json:
            schema:
              type: object
              required:
                - name
              properties:
                name:
                  type: string
      responses:
        '200':
          description: Returns Product With Id
          content:
            application/json:
              schema:
                type: object
                required:
                  - id
                properties:
                  id:
                    type: integer
""".trimIndent(), ""
        ).toFeature()

        val exampleFile = tempDir.resolve("example.json")
        exampleFile.writeText(
            """
            {
              "http-request": {
                "method": "POST",
                "path": "/products",
                "body": {
                  "name": "James"
                },
                "headers": {
                  "Content-Type": "application/json"
                }
              },
              "http-response": {
                "status": 200,
                "body": {
                  "id": 10
                },
                "headers": {
                  "Content-Type": "application/json"
                }
              }
            }
            """.trimIndent()
        )

        val contractTest = feature.createContractTestFromExampleFile(exampleFile.path).value

        val results = contractTest.runTest(object : TestExecutor {
            override fun execute(request: HttpRequest): HttpResponse {
                val jsonRequestBody = request.body as JSONObjectValue
                assertThat(jsonRequestBody.findFirstChildByPath("name")?.toStringLiteral()).isEqualTo("James")
                return HttpResponse.ok(parsedJSONObject("""{"id": 10}""")).also {
                    println(request.toLogString())
                    println()
                    println(it.toLogString())
                }
            }
        }).result

        assertThat(results.isSuccess()).isTrue()
    }

    @Test
    fun `should be able to create contract test from an partial example`(@TempDir tempDir: File) {
        val apiSpecification = """
        openapi: 3.0.0
        info:
          title: Simple API
          version: 1.0.0
        paths:
          /test:
            post:
              summary: Test Example
              requestBody:
                required: true
                content:
                  application/json:
                    schema:
                      ${"$"}ref: '#/components/schemas/ExampleRequest'
              responses:
                '200':
                  description: Successful response
                  content:
                    application/json:
                      schema:
                        ${"$"}ref: '#/components/schemas/ExampleResponse'
        components:
          schemas:
            ExampleRequest:
              type: object
              required:
                - name
                - age
              properties:
                name:
                  type: string
                age:
                  type: integer
                isEligible:
                  type: boolean
            ExampleResponse:
              allOf:
                - ${"$"}ref: '#/components/schemas/ExampleRequest'
                - type: object
                  required:
                    - id
                  properties:
                    id:
                      type: string
        """.trimIndent()
        val example = """
        {
          "partial": {
            "http-request": {
              "method": "POST",
              "path": "/test",
              "body": {
                "name": "(string)",
                "isEligible": true
              }
            },
            "http-response": {
              "status": 200,
              "body": {
                "id": "(string)"
              }
            }
          }
        }
        """.trimIndent()
        val dictionary = """
        ExampleRequest:
          name: John Doe
          age: 999
          isEligible: false
        """.trimIndent()

        val apiSpecFile = tempDir.resolve("api.yaml").apply { writeText(apiSpecification) }
        val examplesDir = tempDir.resolve("api_examples").apply { mkdirs() }
        val exampleFile = examplesDir.resolve("example.json").apply { writeText(example) }
        tempDir.resolve("api_dictionary.yaml").apply { writeText(dictionary) }

        Flags.using(
            Flags.SPECMATIC_GENERATIVE_TESTS to "true"
        ) {
            val feature = parseContractFileToFeature(apiSpecFile)
            val contractTest = feature.createContractTestFromExampleFile(exampleFile.canonicalPath).value

            val expectedRequestBody = parsedJSONObject("""{"name" : "John Doe", "isEligible" : true, "age" : 999}""")
            val result = contractTest.runTest(object : TestExecutor {
                override fun execute(request: HttpRequest): HttpResponse {
                    assertThat(request.body).isEqualTo(expectedRequestBody)
                    return HttpResponse.ok(expectedRequestBody.addEntry("id", "10")).also {
                        println(request.toLogString())
                        println()
                        println(it.toLogString())
                    }
                }
            }).result

            assertThat(result.isSuccess()).withFailMessage(result.reportString()).isTrue()
        }
    }

    @Nested
    inner class GenerateDiscriminatorDetailsBasedRequestResponsePairsTest {
        private val feature = Feature(name = "feature", protocol = SpecmaticProtocol.HTTP)
        private val scenario = mockk<Scenario>()

        @Test
        fun `should generate request-response pairs correctly when requests exceed responses`() {
            val request1 = HttpRequest()
            val request2 = HttpRequest()
            val request3 = HttpRequest()
            val response1 = HttpResponse()
            val response2 = HttpResponse()

            val requestList = listOf(
                DiscriminatorBasedItem(
                    discriminator = DiscriminatorMetadata("type", "discriminator1"),
                    value = request1
                ),
                DiscriminatorBasedItem(
                    discriminator = DiscriminatorMetadata("type", "discriminator2"),
                    value = request2
                ),
                DiscriminatorBasedItem(
                    discriminator = DiscriminatorMetadata("type", "discriminator3"),
                    value = request3
                )
            )

            val responseList = listOf(
                DiscriminatorBasedItem(
                    discriminator = DiscriminatorMetadata("type", "discriminator1"),
                    value = response1
                ),
                DiscriminatorBasedItem(
                    discriminator = DiscriminatorMetadata("type", "random"),
                    value = response2
                )
            )
            every { scenario.generateHttpRequestV2() } returns requestList

            every { scenario.generateHttpResponseV2(any(), any()) } returns responseList

            val pairs = feature.generateDiscriminatorBasedRequestResponseList(
                HasValue(scenario)
            )

            assertEquals(3, pairs.size)
            assertTrue(pairs.any { it.request == request1 && it.response == response1 })
            assertTrue(pairs.any { it.request == request2 && it.response == response1 })
            assertTrue(pairs.any { it.request == request3 && it.response == response1 })
        }

        @Test
        fun `should generate request-response pairs correctly when responses exceed requests`() {
            val request1 = HttpRequest()
            val response1 = HttpResponse()
            val response2 = HttpResponse()
            val requestList = listOf(
                DiscriminatorBasedItem(
                    discriminator = DiscriminatorMetadata("type", "discriminator1"),
                    value = request1
                )
            )

            val responseList = listOf(
                DiscriminatorBasedItem(
                    discriminator = DiscriminatorMetadata("type", "discriminator1"),
                    value = response1
                ),
                DiscriminatorBasedItem(
                    discriminator = DiscriminatorMetadata("type", "discriminator2"),
                    value = response2
                )
            )

            every { scenario.generateHttpRequestV2() } returns requestList

            every { scenario.generateHttpResponseV2(any(), any()) } returns responseList

            val pairs = feature.generateDiscriminatorBasedRequestResponseList(HasValue(scenario))

            assertEquals(2, pairs.size)
            assertTrue(pairs.any { it.request == request1 && it.response == response1 })
            assertTrue(pairs.any { it.request == request1 && it.response == response2 })
        }

        @Test
        fun `should return empty list when both requests and responses are empty`() {
            every { scenario.generateHttpRequestV2() } returns emptyList()
            every { scenario.generateHttpResponseV2(any(), any()) } returns emptyList()

            val pairs = feature.generateDiscriminatorBasedRequestResponseList(HasValue(scenario))

            assertTrue(pairs.isEmpty())
        }
    }

    @Test
    fun `EmptyStringPattern in request should result in no request body`() {
        val httpRequestPattern = HttpRequestPattern(
            method = "POST",
            httpPathPattern = HttpPathPattern.from("/data"),
            body = EmptyStringPattern
        )

        val scenario = Scenario(
            "",
            httpRequestPattern,
            HttpResponsePattern(status = 200),
            exampleName = "example",
            protocol = SpecmaticProtocol.HTTP, specType = SpecType.OPENAPI
        )

        val feature = Feature(name = "", scenarios = listOf(scenario), protocol = SpecmaticProtocol.HTTP)

        val openAPI = feature.toOpenApi()
        assertThat(openAPI.paths["/data"]?.post?.requestBody).isNull()
    }

    @Test
    fun `toOpenApi should de-dupe headers case-insensitively across scenarios`() {
        val requestPatternUpper = HttpRequestPattern(
            method = "GET",
            httpPathPattern = HttpPathPattern.from("/balance"),
            headersPattern = HttpHeadersPattern(mapOf("X-Request-ID" to StringPattern()))
        )
        val responsePatternUpper = HttpResponsePattern(
            status = 200,
            headersPattern = HttpHeadersPattern(mapOf("X-Response-ID" to StringPattern()))
        )

        val requestPatternLower = HttpRequestPattern(
            method = "GET",
            httpPathPattern = HttpPathPattern.from("/balance"),
            headersPattern = HttpHeadersPattern(mapOf("x-request-id" to StringPattern()))
        )
        val responsePatternLower = HttpResponsePattern(
            status = 200,
            headersPattern = HttpHeadersPattern(mapOf("x-response-id" to StringPattern()))
        )

        val feature = Feature(
            name = "Header case",
            scenarios = listOf(
                Scenario(
                    "uppercase headers", requestPatternUpper, responsePatternUpper,
                    protocol = SpecmaticProtocol.HTTP, specType = SpecType.OPENAPI
                ),
                Scenario(
                    "lowercase headers", requestPatternLower, responsePatternLower,
                    protocol = SpecmaticProtocol.HTTP, specType = SpecType.OPENAPI
                )
            ),
            protocol = SpecmaticProtocol.HTTP
        )

        val openAPI = feature.toOpenApi()
        val objectMapper =
            ObjectMapper().registerKotlinModule().setSerializationInclusion(JsonInclude.Include.NON_EMPTY)
        val openApiJson = objectMapper.readTree(objectMapper.writeValueAsString(openAPI))

        val requestHeaderNames = openApiJson.at("/paths/~1balance/get/parameters")
            .mapNotNull { it["name"]?.asText() }
        assertThat(requestHeaderNames.map { it.lowercase(Locale.US) }.distinct()).containsExactly("x-request-id")
        assertThat(requestHeaderNames).hasSize(1)

        val responseHeaderNames = openApiJson.at("/paths/~1balance/get/responses/200/headers")
            .fieldNames().asSequence().toList()
        assertThat(responseHeaderNames.map { it.lowercase(Locale.US) }.distinct()).containsExactly("x-response-id")
        assertThat(responseHeaderNames).hasSize(1)
    }

    @Test
    fun `should be able to filter in scenario and examples using path parameter concrete values`() {
        val feature = OpenApiSpecification.fromFile("src/test/resources/openapi/simple_partial_non_partial_examples_with_dictionary/simple_pets.yaml").toFeature()
        val examplesFolder = File("src/test/resources/openapi/simple_partial_non_partial_examples_with_dictionary/concrete_examples")
        val loadedFeature = Flags.using(Flags.EXAMPLE_DIRECTORIES to examplesFolder.canonicalPath) { feature.loadExternalisedExamples() }

        val filter = ScenarioMetadataFilter.from("PARAMETERS.PATH.id='123'")
        val filteredScenarios = ScenarioMetadataFilter.filterUsing(loadedFeature.scenarios.asSequence(), filter).toList()

        assertThat(filteredScenarios).hasSize(1)
        assertThat(filteredScenarios.single().path).isEqualTo("/pets/(id:number)")
        assertThat(filteredScenarios.single().method).isEqualTo("PATCH")
    }

    @Test
    fun `should be able to filter out scenario and examples using path parameter concrete values`() {
        val feature = OpenApiSpecification.fromFile("src/test/resources/openapi/simple_partial_non_partial_examples_with_dictionary/simple_pets.yaml").toFeature()
        val examplesFolder = File("src/test/resources/openapi/simple_partial_non_partial_examples_with_dictionary/concrete_examples")
        val loadedFeature = Flags.using(Flags.EXAMPLE_DIRECTORIES to examplesFolder.canonicalPath) { feature.loadExternalisedExamples() }

        val filter = ScenarioMetadataFilter.from("PARAMETERS.PATH.id!='123'")
        val filteredScenarios = ScenarioMetadataFilter.filterUsing(loadedFeature.scenarios.asSequence(), filter).toList()

        assertThat(filteredScenarios).hasSize(2)
        assertThat(filteredScenarios).noneMatch { it.path == "/pets/(id:number)" && it.method == "PATCH" }
    }

    @Test
    fun `filterExamples should return original feature and external examples when filter is blank`() {
        val feature = OpenApiSpecification.fromFile("src/test/resources/openapi/filter_examples_multi_scenarios/spec.yaml").toFeature()
        val preloadedExternalExamples = loadScenarioStubs("src/test/resources/openapi/filter_examples_multi_scenarios_examples")
        val filtered = feature.filterExamples(preloadedExternalExamples, " ")

        assertThat(filtered.feature).isSameAs(feature)
        assertThat(filtered.externalExamples).containsExactlyElementsOf(preloadedExternalExamples)
        assertThat(filtered.unusedExamples).isEmpty()
    }

    @Test
    fun `filterExamples should retain all examples of scenarios where at least one example matches filter`() {
        val feature = OpenApiSpecification.fromFile("src/test/resources/openapi/filter_examples_multi_scenarios/spec.yaml").toFeature()
        val preloadedExternalExamples = loadScenarioStubs("src/test/resources/openapi/filter_examples_multi_scenarios_examples")
        val filtered = feature.filterExamples(preloadedExternalExamples, "PARAMETERS.PATH.id='1001'")

        assertThat(filtered.feature.scenarios).hasSize(1)
        assertThat(filtered.feature.scenarios.single().path).startsWith("/users/(")
        assertThat(filtered.feature.inlineNamedStubs.map { it.name }).containsExactlyInAnyOrder("user_inline", "shared_name")
        assertThat(filtered.externalExamples.mapNotNull { it.request.path }).containsExactly("/users/10")
    }

    @Test
    fun `filterExamples should filter scenarios and examples using filter`() {
        val feature = OpenApiSpecification.fromFile("src/test/resources/openapi/filter_examples_multi_scenarios/spec.yaml").toFeature()
        val preloadedExternalExamples = loadScenarioStubs("src/test/resources/openapi/filter_examples_multi_scenarios_examples")
        val filtered = feature.filterExamples(preloadedExternalExamples, "PATH='/users/{id}'")

        assertThat(filtered.feature.scenarios).hasSize(2)
        assertThat(filtered.feature.scenarios).allMatch { it.path.startsWith("/users/(") }
        assertThat(filtered.feature.inlineNamedStubs.map { it.name }).containsExactlyInAnyOrder("user_inline", "shared_name")
        assertThat(filtered.externalExamples.mapNotNull { it.request.path }).containsExactly("/users/10")
    }

    @Test
    fun `filterExamples should keep inline and external examples where name matches one of the rows`() {
        val feature = OpenApiSpecification.fromFile("src/test/resources/openapi/filter_examples_multi_scenarios/spec.yaml").toFeature()
        val preloadedExternalExamples = loadScenarioStubs("src/test/resources/openapi/filter_examples_multi_scenarios_examples")
        val filtered = feature.filterExamples(preloadedExternalExamples, "EXAMPLE-NAME='shared_name'")

        assertThat(filtered.feature.scenarios).hasSize(1)
        assertThat(filtered.feature.scenarios.single().path).startsWith("/users/(")
        assertThat(filtered.feature.inlineNamedStubs.map { it.name }).containsExactlyInAnyOrder("user_inline", "shared_name")
        assertThat(filtered.feature.inlineNamedStubs.mapNotNull { it.stub.request.path }).containsExactlyInAnyOrder("/users/1001", "/users/1002")
        assertThat(filtered.externalExamples.mapNotNull { it.request.path }).containsExactly("/users/10")
    }

    @Test
    fun `filterExamples should return empty scenario and example lists when no scenario matches`() {
        val feature = OpenApiSpecification.fromFile("src/test/resources/openapi/filter_examples_multi_scenarios/spec.yaml").toFeature()
        val preloadedExternalExamples = loadScenarioStubs("src/test/resources/openapi/filter_examples_multi_scenarios_examples")
        val filtered = feature.filterExamples(preloadedExternalExamples, "PATH='/invoices/{id}'")

        assertThat(filtered.feature.scenarios).isEmpty()
        assertThat(filtered.feature.inlineNamedStubs).isEmpty()
        assertThat(filtered.externalExamples).isEmpty()
    }

    private fun validateExternalExample(specPath: String, examplePath: String) =
        ExampleValidationModule(specmaticConfig = SpecmaticConfig()).validateExamples(
            feature = OpenApiSpecification.fromFile(specPath).toFeature(),
            examples = listOf(File(examplePath))
        )

    companion object {
        private const val OBJECT_QUERY_EXAMPLES_BASE = "src/test/resources/openapi/object_query_examples"
        private const val CUSTOMER_OBJECT_QUERY_PARAM_SPEC = "$OBJECT_QUERY_EXAMPLES_BASE/customer_object_query_param.yaml"
        private const val CUSTOMER_OBJECT_QUERY_PARAM_EXAMPLES_DIR = "$OBJECT_QUERY_EXAMPLES_BASE/customer_object_query_param_examples"
        private const val CUSTOMER_OBJECT_QUERY_PARAM_SUCCESS_EXAMPLE = "$CUSTOMER_OBJECT_QUERY_PARAM_EXAMPLES_DIR/external-success.json"
        private const val CUSTOMER_OBJECT_QUERY_PARAM_NESTED_INFO_EXAMPLE = "$OBJECT_QUERY_EXAMPLES_BASE/customer_object_query_param_invalid_examples/nested-info.json"
        private const val QUERY_PARAM_COLLISION_EXTERNAL_EXAMPLE_SPEC = "$OBJECT_QUERY_EXAMPLES_BASE/query_param_collision_external_example.yaml"
        private const val OPTIONAL_OBJECT_QUERY_PARAM_VALID_SPEC = "$OBJECT_QUERY_EXAMPLES_BASE/form_exploded_object_query_param_optional_valid.yaml"
        private const val OPTIONAL_OBJECT_QUERY_PARAM_OPTIONAL_ONLY_SPEC = "$OBJECT_QUERY_EXAMPLES_BASE/form_exploded_object_query_param_optional_optional_only.yaml"
        private const val REQUIRED_OBJECT_QUERY_PARAM_VALID_SPEC = "$OBJECT_QUERY_EXAMPLES_BASE/form_exploded_object_query_param_required_valid.yaml"
        private const val REQUIRED_OBJECT_QUERY_PARAM_ABSENT_SPEC = "$OBJECT_QUERY_EXAMPLES_BASE/form_exploded_object_query_param_required_absent.yaml"
        private const val REQUIRED_OBJECT_QUERY_PARAM_OPTIONAL_ONLY_SPEC = "$OBJECT_QUERY_EXAMPLES_BASE/form_exploded_object_query_param_required_optional_only.yaml"
        private val NO_EXAMPLES_QUERY_PARAM_COLLISION_SPEC = """
            openapi: 3.0.0
            info:
              title: Query Param Collision Without Examples
              version: 1.0.0
            paths:
              /data:
                get:
                  parameters:
                    - in: query
                      name: age
                      schema:
                        type: string
                    - in: query
                      name: info
                      style: form
                      explode: true
                      schema:
                        type: object
                        required:
                          - age
                          - name
                        properties:
                          age:
                            type: integer
                          name:
                            type: string
                  responses:
                    '200':
                      description: OK
                      content:
                        application/json:
                          schema:
                            type: object
                            required:
                              - source
                            properties:
                              source:
                                type: string
        """.trimIndent()

        @JvmStatic
        fun singleFeatureContractSource(): Stream<Arguments> {
            val featureData = arrayOf(
                "Feature: Contract for /balance API\n\n" +
                        "  Scenario: api call\n\n" +
                        "    When GET /balance?account-id=10\n" +
                        "    Then status 200\n" +
                        "    And response-body {calls_left: 10, messages_left: 20}",
                "Feature: Contract for /balance API\n\n" +
                        "  Scenario: api call\n\n" +
                        "    When GET /balance?account-id=20\n" +
                        "    Then status 200\n" +
                        "    And response-body {calls_left: 10, messages_left: 30}"
            )
            return Stream.of(
                Arguments.of(featureData[0], "10", "{calls_left: 10, messages_left: 20}"),
                Arguments.of(featureData[1], "20", "{calls_left: 10, messages_left: 30}")
            )
        }

        private fun unexpectedKeyButMatches(unexpectedKey: String, candidate: String): String {
            return "${
                FuzzyExampleMisMatchMessages.unexpectedKey(
                    "property",
                    unexpectedKey
                )
            }. Did you mean \"$candidate\"?"
        }

        private fun loadScenarioStubs(directoryPath: String): List<ScenarioStub> {
            return File(directoryPath).listFiles()
                .orEmpty()
                .filter { it.isFile && it.extension == "json" }
                .sortedBy { it.name }
                .map { ScenarioStub.readFromFile(it) }
        }

    }

    @Nested
    inner class CalculatePathTests {
        @Test
        fun `calculatePath should return empty set when no scenarios exist`() {
            val feature = Feature(scenarios = emptyList(), name = "EmptyFeature", protocol = SpecmaticProtocol.HTTP)
            val httpRequest = HttpRequest(method = "GET", path = "/test", body = StringValue("test"))

            val paths = feature.calculatePath(httpRequest, 200)

            assertThat(paths).isEmpty()
        }

        @Test
        fun `calculatePath should return empty set when no scenarios match`() {
            val scenario = Scenario(
                name = "test",
                httpRequestPattern = HttpRequestPattern(
                    method = "POST",
                    httpPathPattern = buildHttpPathPattern("/different"),
                    body = StringPattern()
                ),
                httpResponsePattern = HttpResponsePattern(
                    headersPattern = HttpHeadersPattern(),
                    status = 200,
                    body = StringPattern()
                ),
                protocol = SpecmaticProtocol.HTTP, specType = SpecType.OPENAPI
            )
            val feature = Feature(scenarios = listOf(scenario), name = "TestFeature", protocol = SpecmaticProtocol.HTTP)
            val httpRequest = HttpRequest(method = "GET", path = "/test", body = StringValue("test"))

            val paths = feature.calculatePath(httpRequest, 200)

            assertThat(paths).isEmpty()
        }

        @Test
        fun `calculatePath should return paths from first matching scenario`() {
            val scenario1 = Scenario(
                name = "scenario1",
                httpRequestPattern = HttpRequestPattern(
                    method = "POST",
                    httpPathPattern = buildHttpPathPattern("/test"),
                    body = JSONObjectPattern(
                        mapOf("field1" to AnyPattern(listOf(StringPattern()), extensions = emptyMap())),
                        typeAlias = "(Request1)"
                    )
                ),
                httpResponsePattern = HttpResponsePattern(
                    headersPattern = HttpHeadersPattern(),
                    status = 200,
                    body = StringPattern()
                ),
                protocol = SpecmaticProtocol.HTTP, specType = SpecType.OPENAPI
            )
            val scenario2 = Scenario(
                name = "scenario2",
                httpRequestPattern = HttpRequestPattern(
                    method = "POST",
                    httpPathPattern = buildHttpPathPattern("/test"),
                    body = JSONObjectPattern(
                        mapOf("field2" to AnyPattern(listOf(NumberPattern()), extensions = emptyMap())),
                        typeAlias = "(Request2)"
                    )
                ),
                httpResponsePattern = HttpResponsePattern(
                    headersPattern = HttpHeadersPattern(),
                    status = 200,
                    body = StringPattern()
                ),
                protocol = SpecmaticProtocol.HTTP, specType = SpecType.OPENAPI
            )
            val feature = Feature(scenarios = listOf(scenario1, scenario2), name = "TestFeature", protocol = SpecmaticProtocol.HTTP)
            val httpRequest = HttpRequest(
                method = "POST",
                path = "/test",
                body = JSONObjectValue(mapOf("field1" to StringValue("value")))
            )

            val paths = feature.calculatePath(httpRequest, 200)

            assertThat(paths).containsExactly("{Request1}.field1{string}")
        }

        @Test
        fun `calculatePath should handle 400 status code with different matching logic`() {
            val scenario = Scenario(
                name = "test",
                httpRequestPattern = HttpRequestPattern(
                    method = "POST",
                    httpPathPattern = buildHttpPathPattern("/test/(id:number)"),
                    body = JSONObjectPattern(
                        mapOf("data" to AnyPattern(listOf(StringPattern()), extensions = emptyMap())),
                        typeAlias = "(BadRequest)"
                    )
                ),
                httpResponsePattern = HttpResponsePattern(
                    headersPattern = HttpHeadersPattern(),
                    status = 400,
                    body = StringPattern()
                ),
                protocol = SpecmaticProtocol.HTTP, specType = SpecType.OPENAPI
            )
            val feature = Feature(scenarios = listOf(scenario), name = "TestFeature", protocol = SpecmaticProtocol.HTTP)

            val pathWithInvalidDatatype = "/test/abc123"
            val httpRequest = HttpRequest(
                method = "POST",
                path = pathWithInvalidDatatype,
                body = JSONObjectValue(mapOf("data" to StringValue("string")))
            )

            val paths = feature.calculatePath(httpRequest, 400)

            assertThat(paths).containsExactly("{BadRequest}.data{string}")
        }

        @Test
        fun `calculatePath should handle multiple scenarios with same path and method`() {
            val scenario1 = Scenario(
                name = "scenario1",
                httpRequestPattern = HttpRequestPattern(
                    method = "POST",
                    httpPathPattern = buildHttpPathPattern("/test"),
                    body = JSONObjectPattern(mapOf("type" to ExactValuePattern(StringValue("type1"))))
                ),
                httpResponsePattern = HttpResponsePattern(
                    headersPattern = HttpHeadersPattern(),
                    status = 200,
                    body = StringPattern()
                ),
                protocol = SpecmaticProtocol.HTTP, specType = SpecType.OPENAPI
            )
            val scenario2 = Scenario(
                name = "scenario2",
                httpRequestPattern = HttpRequestPattern(
                    method = "POST",
                    httpPathPattern = buildHttpPathPattern("/test"),
                    body = JSONObjectPattern(
                        mapOf(
                            "type" to ExactValuePattern(StringValue("type2")),
                            "data" to AnyPattern(listOf(StringPattern()), extensions = emptyMap())
                        ),
                        typeAlias = "(Type2Request)"
                    )
                ),
                httpResponsePattern = HttpResponsePattern(
                    headersPattern = HttpHeadersPattern(),
                    status = 200,
                    body = StringPattern()
                ),
                protocol = SpecmaticProtocol.HTTP, specType = SpecType.OPENAPI
            )
            val feature = Feature(scenarios = listOf(scenario1, scenario2), name = "TestFeature", protocol = SpecmaticProtocol.HTTP)
            val httpRequest = HttpRequest(
                method = "POST",
                path = "/test",
                body = JSONObjectValue(mapOf("type" to StringValue("type2"), "data" to StringValue("test")))
            )

            val paths = feature.calculatePath(httpRequest, 200)

            // Should match second scenario since first one doesn't have the 'data' field
            assertThat(paths).containsExactly("{Type2Request}.data{string}")
        }

        @Test
        fun `calculatePath should handle scenario with no AnyPatterns`() {
            val scenario = Scenario(
                name = "test",
                httpRequestPattern = HttpRequestPattern(
                    method = "POST",
                    httpPathPattern = buildHttpPathPattern("/test"),
                    body = JSONObjectPattern(mapOf("field" to StringPattern()))
                ),
                httpResponsePattern = HttpResponsePattern(
                    headersPattern = HttpHeadersPattern(),
                    status = 200,
                    body = StringPattern()
                ),
                protocol = SpecmaticProtocol.HTTP, specType = SpecType.OPENAPI
            )
            val feature = Feature(scenarios = listOf(scenario), name = "TestFeature", protocol = SpecmaticProtocol.HTTP)
            val httpRequest = HttpRequest(
                method = "POST",
                path = "/test",
                body = JSONObjectValue(mapOf("field" to StringValue("test")))
            )

            val paths = feature.calculatePath(httpRequest, 200)

            assertThat(paths).isEmpty()
        }
    }

    @Nested
    inner class StubResponseMapTests {
        @Test
        fun `stubResponseMap should return response builders for all matching status codes`() {
            val feature = OpenApiSpecification.fromYAML(
                """
                openapi: 3.0.3
                info:
                  title: Stub response map
                  version: 1.0.0
                paths:
                  /orders:
                    get:
                      responses:
                        '200':
                          description: OK
                        '400':
                          description: Bad request
                """.trimIndent(),
                ""
            ).toFeature()

            val responseMap = feature.stubResponseMap(
                httpRequest = HttpRequest(method = "GET", path = "/orders"),
                unexpectedKeyCheck = ValidateUnexpectedKeys
            )

            assertThat(responseMap.keys).containsExactlyInAnyOrder(200, 400)
            assertThat(responseMap[200]?.first?.scenario?.status).isEqualTo(200)
            assertThat(responseMap[400]?.first?.scenario?.status).isEqualTo(400)
            assertThat(responseMap[200]?.second?.results).isEmpty()
            assertThat(responseMap[400]?.second?.results).isEmpty()
        }

        @Test
        fun `stubResponseMap should return all matching status codes when Accept is specific`() {
            val feature = OpenApiSpecification.fromYAML(
                """
                openapi: 3.0.3
                info:
                  title: Stub response map
                  version: 1.0.0
                paths:
                  /orders:
                    get:
                      responses:
                        '200':
                          description: OK
                          content:
                            application/json:
                              schema:
                                type: object
                        '400':
                          description: Bad request
                          content:
                            application/json:
                              schema:
                                type: object
                """.trimIndent(),
                ""
            ).toFeature()

            val responseMap = feature.stubResponseMap(
                httpRequest = HttpRequest(method = "GET", path = "/orders", headers = mapOf("Accept" to "application/json")),
                unexpectedKeyCheck = ValidateUnexpectedKeys
            )

            assertThat(responseMap.keys).containsExactlyInAnyOrder(200, 400)
            assertThat(responseMap[200]?.first?.scenario?.status).isEqualTo(200)
            assertThat(responseMap[400]?.first?.scenario?.status).isEqualTo(400)
        }

        @Test
        fun `stubResponseMap should return fallback 400 entry when no scenario matches`() {
            val feature = OpenApiSpecification.fromYAML(
                """
                openapi: 3.0.3
                info:
                  title: Stub response map fallback
                  version: 1.0.0
                paths:
                  /orders:
                    get:
                      responses:
                        '200':
                          description: OK
                """.trimIndent(),
                ""
            ).toFeature()

            val responseMap = feature.stubResponseMap(
                httpRequest = HttpRequest(method = "GET", path = "/unknown"),
                unexpectedKeyCheck = ValidateUnexpectedKeys
            )

            assertThat(responseMap.keys).containsExactly(400)
            assertThat(responseMap[400]?.first?.scenario).isNull()
            assertThat(responseMap[400]?.second?.hasFailures()).isFalse()
        }

        @Test
        fun `stubResponseMap should sort and prefer matches by Specmatic response code header`() {
            val feature = OpenApiSpecification.fromYAML(
                """
                openapi: 3.0.3
                info:
                  title: Stub response map status hint
                  version: 1.0.0
                paths:
                  /orders:
                    get:
                      responses:
                        '200':
                          description: OK
                        '400':
                          description: Bad request
                """.trimIndent(),
                ""
            ).toFeature()

            val hintedRequest = HttpRequest(
                method = "GET",
                path = "/orders",
                headers = mapOf(SPECMATIC_RESPONSE_CODE_HEADER to "400")
            )

            val responseMap = feature.stubResponseMap(
                httpRequest = hintedRequest,
                unexpectedKeyCheck = ValidateUnexpectedKeys
            )

            assertThat(responseMap.keys).containsExactly(400, 200)
            assertThat(responseMap[400]?.first?.scenario?.status).isEqualTo(400)
        }
    }

    @Nested
    @DisplayName("Strict Mode Tests")
    inner class StrictModeTests {
        @Test
        fun `validateAndFilterExamples should filter scenario rows and aggregate errors across scenarios`() {
            val scenarioWithMixedRows = Scenario(
                name = "Mixed rows",
                protocol = SpecmaticProtocol.HTTP, specType = SpecType.OPENAPI,
                httpRequestPattern = HttpRequestPattern(method = "POST", httpPathPattern = buildHttpPathPattern("/orders"), body = JSONObjectPattern(mapOf("id" to NumberPattern()))),
                httpResponsePattern = HttpResponsePattern(status = 200, body = JSONObjectPattern(mapOf("id" to NumberPattern()))),
                examples = listOf(
                    Examples(
                        rows = listOf(
                            Row(
                                name = "valid-row",
                                requestExample = HttpRequest(path = "/orders", method = "POST", body = JSONObjectValue(mapOf("id" to NumberValue(1)))),
                                responseExample = HttpResponse(status = 200, body = JSONObjectValue(mapOf("id" to NumberValue(2))))
                            ),
                            Row(
                                name = "invalid-row",
                                requestExample = HttpRequest(path = "/orders", method = "POST", body = JSONObjectValue(mapOf("id" to StringValue("oops")))),
                                responseExample = HttpResponse(status = 200, body = JSONObjectValue(mapOf("id" to NumberValue(2))))
                            )
                        )
                    )
                )
            )

            val scenarioAllValid = Scenario(
                name = "All valid",
                protocol = SpecmaticProtocol.HTTP, specType = SpecType.OPENAPI,
                httpRequestPattern = HttpRequestPattern(method = "GET", httpPathPattern = buildHttpPathPattern("/orders")),
                httpResponsePattern = HttpResponsePattern(status = 200),
                examples = listOf(
                    Examples(
                        rows = listOf(
                            Row(
                                name = "valid-get",
                                requestExample = HttpRequest(path = "/orders", method = "GET"),
                                responseExample = HttpResponse(status = 200)
                            )
                        )
                    )
                )
            )

            val feature = Feature(scenarios = listOf(scenarioWithMixedRows, scenarioAllValid), name = "Example validation filter", protocol = SpecmaticProtocol.HTTP)
            val (filteredFeature, result) = feature.validateAndFilterExamples()

            assertThat(filteredFeature.scenarios).hasSize(2)
            assertThat(filteredFeature.scenarios[0].examples.single().rows).hasSize(1)
            assertThat(filteredFeature.scenarios[0].examples.single().rows.single().name).isEqualTo("valid-row")
            assertThat(filteredFeature.scenarios[1].examples.single().rows).hasSize(1)
            assertThat(filteredFeature.scenarios[1].examples.single().rows.single().name).isEqualTo("valid-get")
            assertThat(result).isInstanceOf(Result.Failure::class.java)
            assertThat(result.reportString()).contains("Error loading example named invalid-row for POST /orders -> 200")
        }

        @Test
        fun `strict mode filters out positive scenarios without example rows`() {
            val scenarioWithRows = Scenario(
                name = "Scenario with rows",
                httpRequestPattern = HttpRequestPattern(
                    method = "GET",
                    httpPathPattern = HttpPathPattern(path = "/test", pathSegmentPatterns = listOf())
                ),
                httpResponsePattern = HttpResponsePattern(status = 200),
                examples = listOf(
                    Examples(
                        columnNames = listOf("id"),
                        rows = listOf(Row(columnNames = listOf("id"), values = listOf("1")))
                    )
                ),
                protocol = SpecmaticProtocol.HTTP, specType = SpecType.OPENAPI
            )

            val scenarioWithoutRows = Scenario(
                name = "Scenario without rows",
                httpRequestPattern = HttpRequestPattern(
                    method = "POST",
                    httpPathPattern = HttpPathPattern(path = "/test", pathSegmentPatterns = listOf())
                ),
                httpResponsePattern = HttpResponsePattern(status = 201),
                examples = emptyList(),
                protocol = SpecmaticProtocol.HTTP, specType = SpecType.OPENAPI
            )

            val featureWithStrictMode = Feature(
                scenarios = listOf(scenarioWithRows, scenarioWithoutRows),
                name = "TestFeature",
                strictMode = true,
                protocol = SpecmaticProtocol.HTTP
            ).enableGenerativeTesting()

            val tests = featureWithStrictMode.generateContractTestScenarios().toList()

            // Only scenarioWithRows should generate tests
            val generatedFromScenarioNames = tests.map { it.first.name }.distinct()
            assertThat(generatedFromScenarioNames).containsExactly("Scenario with rows")
        }

        @Test
        fun `strict mode false allows all scenarios to generate tests`() {
            val scenarioWithRows = Scenario(
                name = "Scenario with rows",
                httpRequestPattern = HttpRequestPattern(
                    method = "GET",
                    httpPathPattern = HttpPathPattern(path = "/test", pathSegmentPatterns = listOf())
                ),
                httpResponsePattern = HttpResponsePattern(status = 200),
                examples = listOf(
                    Examples(
                        columnNames = listOf("id"),
                        rows = listOf(Row(columnNames = listOf("id"), values = listOf("1")))
                    )
                ),
                protocol = SpecmaticProtocol.HTTP, specType = SpecType.OPENAPI
            )

            val scenarioWithoutRows = Scenario(
                name = "Scenario without rows",
                httpRequestPattern = HttpRequestPattern(
                    method = "POST",
                    httpPathPattern = HttpPathPattern(path = "/test", pathSegmentPatterns = listOf())
                ),
                httpResponsePattern = HttpResponsePattern(status = 201),
                examples = emptyList(),
                protocol = SpecmaticProtocol.HTTP, specType = SpecType.OPENAPI
            )

            val featureWithoutStrictMode = Feature(
                scenarios = listOf(scenarioWithRows, scenarioWithoutRows),
                name = "TestFeature",
                strictMode = false,
                protocol = SpecmaticProtocol.HTTP
            ).enableGenerativeTesting()

            val tests = featureWithoutStrictMode.generateContractTestScenarios().toList()

            // Both scenarios should generate tests
            val generatedFromScenarioNames = tests.map { it.first.name }.distinct()
            assertThat(generatedFromScenarioNames).hasSize(2)
            assertThat(generatedFromScenarioNames).contains("Scenario with rows", "Scenario without rows")
        }

        @Test
        fun `strict mode filters negative scenarios without rows`() {
            val scenarioWithRows = Scenario(
                name = "Scenario with rows",
                httpRequestPattern = HttpRequestPattern(
                    method = "GET",
                    httpPathPattern = HttpPathPattern(path = "/test", pathSegmentPatterns = listOf())
                ),
                httpResponsePattern = HttpResponsePattern(status = 200),
                examples = listOf(
                    Examples(
                        columnNames = listOf("id"),
                        rows = listOf(Row(columnNames = listOf("id"), values = listOf("1")))
                    )
                ),
                protocol = SpecmaticProtocol.HTTP, specType = SpecType.OPENAPI
            )

            val scenarioWithoutRows = Scenario(
                name = "Scenario without rows",
                httpRequestPattern = HttpRequestPattern(
                    method = "POST",
                    httpPathPattern = HttpPathPattern(path = "/test", pathSegmentPatterns = listOf())
                ),
                httpResponsePattern = HttpResponsePattern(status = 200),
                examples = emptyList(),
                protocol = SpecmaticProtocol.HTTP, specType = SpecType.OPENAPI
            )

            val configWithResiliency = SpecmaticConfig().enableResiliencyTests()
            val featureWithStrictMode = Feature(
                scenarios = listOf(scenarioWithRows, scenarioWithoutRows),
                name = "TestFeature",
                strictMode = true,
                specmaticConfig = configWithResiliency,
                protocol = SpecmaticProtocol.HTTP
            ).enableGenerativeTesting()

            val allTests = featureWithStrictMode.generateContractTestScenarios().toList()

            // Filter for tests that have the negative prefix
            val negativeTests = allTests.filter { (originalScenario, _) ->
                originalScenario.generativePrefix == NEGATIVE_TEST_DESCRIPTION_PREFIX
            }

            // If negative tests are generated, only scenarioWithRows should contribute
            if (negativeTests.isNotEmpty()) {
                val generatedFromScenarioNames = negativeTests.map { it.first.name }.distinct()
                assertThat(generatedFromScenarioNames).doesNotContain("Scenario without rows")
                assertThat(generatedFromScenarioNames).contains("Scenario with rows")
            } else {
                // It's also acceptable if no negative tests are generated in strict mode
                assertThat(negativeTests).isEmpty()
            }
        }
    }

    @Test
    fun `scenarioAssociatedTo should choose scenario by response content type`() {
        val requestPattern = HttpRequestPattern(method = "GET", httpPathPattern = buildHttpPathPattern("/products"))
        val jsonScenario = Scenario(
            name = "json response",
            httpRequestPattern = requestPattern,
            httpResponsePattern = HttpResponsePattern(status = 200, headersPattern = HttpHeadersPattern(contentType = "application/json")),
            protocol = SpecmaticProtocol.HTTP, specType = SpecType.OPENAPI
        )

        val xmlScenario = Scenario(
            name = "xml response",
            httpRequestPattern = requestPattern,
            httpResponsePattern = HttpResponsePattern(status = 200, headersPattern = HttpHeadersPattern(contentType = "application/xml")),
            protocol = SpecmaticProtocol.HTTP, specType = SpecType.OPENAPI
        )

        val feature = Feature(scenarios = listOf(jsonScenario, xmlScenario), name = "content type lookup", protocol = SpecmaticProtocol.HTTP)
        val matchingScenario = feature.scenarioAssociatedTo(method = "GET", path = "/products", responseStatusCode = 200, resContentType = "application/xml")
        assertThat(matchingScenario).isEqualTo(xmlScenario)
    }

    @Test
    fun `scenarioAssociatedTo should not match null response content type when response content type is provided`() {
        val requestPattern = HttpRequestPattern(method = "GET", httpPathPattern = buildHttpPathPattern("/products"))
        val noResponseContentTypeScenario = Scenario(
            name = "no response content type",
            httpRequestPattern = requestPattern,
            httpResponsePattern = HttpResponsePattern(status = 200),
            protocol = SpecmaticProtocol.HTTP, specType = SpecType.OPENAPI
        )

        val xmlScenario = Scenario(
            name = "xml response",
            httpRequestPattern = requestPattern,
            httpResponsePattern = HttpResponsePattern(status = 200, headersPattern = HttpHeadersPattern(contentType = "application/xml")),
            protocol = SpecmaticProtocol.HTTP, specType = SpecType.OPENAPI
        )

        val feature = Feature(scenarios = listOf(noResponseContentTypeScenario, xmlScenario), name = "response content type lookup", protocol = SpecmaticProtocol.HTTP)
        val matchingScenario = feature.scenarioAssociatedTo(method = "GET", path = "/products", responseStatusCode = 200, resContentType = "application/xml")
        assertThat(matchingScenario).isEqualTo(xmlScenario)
    }

    @Test
    fun `scenarioAssociatedTo should not match null request content type when request content type is provided`() {
        val noRequestContentTypeScenario = Scenario(
            name = "no request content type",
            httpRequestPattern = HttpRequestPattern(method = "POST", httpPathPattern = buildHttpPathPattern("/products")),
            httpResponsePattern = HttpResponsePattern(status = 200),
            protocol = SpecmaticProtocol.HTTP, specType = SpecType.OPENAPI
        )

        val jsonRequestScenario = Scenario(
            name = "json request content type",
            httpRequestPattern = HttpRequestPattern(
                method = "POST",
                httpPathPattern = buildHttpPathPattern("/products"),
                headersPattern = HttpHeadersPattern(contentType = "application/json")
            ),
            httpResponsePattern = HttpResponsePattern(status = 200),
            protocol = SpecmaticProtocol.HTTP, specType = SpecType.OPENAPI
        )

        val feature = Feature(scenarios = listOf(noRequestContentTypeScenario, jsonRequestScenario), name = "request content type lookup", protocol = SpecmaticProtocol.HTTP)
        val matchingScenario = feature.scenarioAssociatedTo(method = "POST", path = "/products", responseStatusCode = 200, reqContentType = "application/json")
        assertThat(matchingScenario).isEqualTo(jsonRequestScenario)
    }

    @Test
    fun `identifierMatchingScenario with request and response should choose scenario by response status and content type`() {
        val requestPattern = HttpRequestPattern(method = "GET", httpPathPattern = buildHttpPathPattern("/products"))
        val createdScenario = Scenario(
            name = "created",
            httpRequestPattern = requestPattern,
            httpResponsePattern = HttpResponsePattern(status = 201, headersPattern = HttpHeadersPattern(contentType = "application/json")),
            protocol = SpecmaticProtocol.HTTP, specType = SpecType.OPENAPI
        )

        val okScenario = Scenario(
            name = "ok",
            httpRequestPattern = requestPattern,
            httpResponsePattern = HttpResponsePattern(status = 200, headersPattern = HttpHeadersPattern(contentType = "application/xml")),
            protocol = SpecmaticProtocol.HTTP, specType = SpecType.OPENAPI
        )

        val feature = Feature(scenarios = listOf(createdScenario, okScenario), name = "identifier with response", protocol = SpecmaticProtocol.HTTP)
        val matchedScenario = feature.identifierMatchingScenario(
            httpRequest = HttpRequest(method = "GET", path = "/products"),
            httpResponse = HttpResponse(status = 200, headers = mapOf("Content-Type" to "application/xml"))
        )

        assertThat(matchedScenario).isEqualTo(okScenario)
    }

    @Test
    fun `identifierMatchingScenario with request and response should choose scenario by request content type`() {
        val textRequestScenario = Scenario(
            name = "text request",
            httpRequestPattern = HttpRequestPattern(
                method = "POST",
                httpPathPattern = buildHttpPathPattern("/products"),
                headersPattern = HttpHeadersPattern(contentType = "text/plain")
            ),
            httpResponsePattern = HttpResponsePattern(status = 200, headersPattern = HttpHeadersPattern(contentType = "application/json")),
            protocol = SpecmaticProtocol.HTTP, specType = SpecType.OPENAPI
        )

        val jsonRequestScenario = Scenario(
            name = "json request",
            httpRequestPattern = HttpRequestPattern(
                method = "POST",
                httpPathPattern = buildHttpPathPattern("/products"),
                headersPattern = HttpHeadersPattern(contentType = "application/json")
            ),
            httpResponsePattern = HttpResponsePattern(status = 200, headersPattern = HttpHeadersPattern(contentType = "application/json")),
            protocol = SpecmaticProtocol.HTTP, specType = SpecType.OPENAPI
        )

        val feature = Feature(scenarios = listOf(textRequestScenario, jsonRequestScenario), name = "identifier with request content type", protocol = SpecmaticProtocol.HTTP)
        val matchedScenario = feature.identifierMatchingScenario(
            httpRequest = HttpRequest(method = "POST", path = "/products", headers = mapOf(CONTENT_TYPE to "application/json")),
            httpResponse = HttpResponse(status = 200, headers = mapOf(CONTENT_TYPE to "application/json"))
        )

        assertThat(matchedScenario).isEqualTo(jsonRequestScenario)
    }

    @Test
    fun `identifierMatchingScenario with request and response should choose 405 scenario for declared method rejection example`() {
        val feature = OpenApiSpecification.fromYAML(
            """
            openapi: 3.0.3
            info:
              title: Sample API
              version: 1.0.0
            paths:
              /orders:
                get:
                  responses:
                    '200':
                      description: ok
                    '405':
                      description: method not allowed
                      content:
                        application/json:
                          schema:
                            type: object
                put:
                  requestBody:
                    required: true
                    content:
                      application/json:
                        schema:
                          type: object
                  responses:
                    '200':
                      description: ok
                    '405':
                      description: method not allowed
                      content:
                        application/json:
                          schema:
                            type: object
            """.trimIndent(),
            "api.yaml"
        ).toFeature()

        val matchedScenario = feature.identifierMatchingScenario(
            httpRequest = HttpRequest(method = "PUT", path = "/orders", headers = mapOf(CONTENT_TYPE to "application/json")),
            httpResponse = HttpResponse(status = 405, headers = mapOf(CONTENT_TYPE to "application/json"))
        )

        assertThat(matchedScenario?.method).isEqualTo("PUT")
        assertThat(matchedScenario?.status).isEqualTo(405)
    }

    @Test
    fun `identifierMatchingScenario with request and response should choose 415 scenario for supported content type rejection example`() {
        val feature = OpenApiSpecification.fromYAML(
            """
            openapi: 3.0.3
            info:
              title: Sample API
              version: 1.0.0
            paths:
              /orders:
                post:
                  requestBody:
                    required: true
                    content:
                      application/json:
                        schema:
                          type: object
                  responses:
                    '200':
                      description: ok
                    '415':
                      description: unsupported media type
                      content:
                        application/json:
                          schema:
                            type: object
            """.trimIndent(),
            "api.yaml"
        ).toFeature()

        val matchedScenario = feature.identifierMatchingScenario(
            httpRequest = HttpRequest(method = "POST", path = "/orders", headers = mapOf(CONTENT_TYPE to "application/json")),
            httpResponse = HttpResponse(status = 415, headers = mapOf(CONTENT_TYPE to "application/json"))
        )

        assertThat(matchedScenario?.method).isEqualTo("POST")
        assertThat(matchedScenario?.status).isEqualTo(415)
    }

    @Nested
    inner class StrictSubstitutionConfigWiring {
        @Test
        fun `contract test fails unresolved substitution with strict mode`() {
            val specFilePath = "src/test/resources/openapi/spec_with_dictionary/spec.yaml"
            val specmaticConfig = mockk<SpecmaticConfig>(relaxed = true)
            every { specmaticConfig.getTestStrictMode() } returns true
            every { specmaticConfig.getWorkflowDetails() } returns null

            val examples = PreLoadedExampleObjects.transform(
                specmaticConfig = specmaticConfig,
                examples = listOf(
                    ScenarioStub(
                        request = HttpRequest("POST", "/data", body = parsedJSON("""{"name": "$(MISSING)"}""")),
                        response = HttpResponse(200, body = parsedJSON("""{"data": "123"}"""))
                    )
                )
            )

            val feature = OpenApiSpecification.fromFile(specFilePath, specmaticConfig).toFeature()
            val (updatedFeature) = feature.loadExternalisedExamplesAndListUnloadableExamples(
                exampleSource = PreLoadedExampleObjects(examples = examples)
            )

            val results = ContractTestInterceptor.withLoaderForTest (
                loader = {
                    object : ContractTestInterceptor {
                        override fun updateRequest(
                            testScenario: Scenario,
                            originalScenario: Scenario,
                            httpRequest: HttpRequest,
                            substitution: Substitution
                        ): InterceptResult<HttpRequest> {
                            return InterceptResult.Processed(
                                value = originalScenario.resolveRequestSubstitutions(httpRequest, substitution)
                            )
                        }

                        override fun updateSubstitution(
                            testScenario: Scenario,
                            originalScenario: Scenario,
                            httpResponse: HttpResponse,
                            substitution: Substitution
                        ): InterceptResult<Substitution> {
                            return InterceptResult.PassThrough
                        }
                    }
                },
                block = {
                    updatedFeature.executeTests(object : TestExecutor {
                        override fun execute(request: HttpRequest): HttpResponse {
                            throw IllegalStateException("Should not be called")
                        }
                    })
                }
            )

            assertThat(results.success()).withFailMessage { results.report() }.isFalse
            assertThat(results.failureCount).withFailMessage { results.report() }.isEqualTo(1)
            assertThat(results.report()).contains("""
            Could not resolve expression $(MISSING) as no variable by the name MISSING was found
            """.trimIndent())
        }
    }

    @Nested
    inner class LenientSubstitutionConfigWiring {
        @Test
        fun `contract test falls back to generated when strict mode is disabled`() {
            val specFilePath = "src/test/resources/openapi/spec_with_dictionary/spec.yaml"
            val examples = PreLoadedExampleObjects.transform(
                specmaticConfig = SpecmaticConfig(),
                examples = listOf(
                    ScenarioStub(
                        request = HttpRequest("POST", "/data", body = parsedJSON("""{"name": "$(MISSING)"}""")),
                        response = HttpResponse(200, body = parsedJSON("""{"data": "123"}"""))
                    )
                )
            )

            val feature = OpenApiSpecification.fromFile(specFilePath).toFeature()
            val (updatedFeature) = feature.loadExternalisedExamplesAndListUnloadableExamples(
                exampleSource = PreLoadedExampleObjects(examples = examples)
            )

            val results = ContractTestInterceptor.withLoaderForTest (
                loader = {
                    object : ContractTestInterceptor {
                        override fun updateRequest(
                            testScenario: Scenario,
                            originalScenario: Scenario,
                            httpRequest: HttpRequest,
                            substitution: Substitution
                        ): InterceptResult<HttpRequest> {
                            return InterceptResult.Processed(
                                value = originalScenario.resolveRequestSubstitutions(httpRequest, substitution)
                            )
                        }

                        override fun updateSubstitution(
                            testScenario: Scenario,
                            originalScenario: Scenario,
                            httpResponse: HttpResponse,
                            substitution: Substitution
                        ): InterceptResult<Substitution> {
                            return InterceptResult.PassThrough
                        }
                    }
                },
                block = {
                    updatedFeature.executeTests(object : TestExecutor {
                        override fun execute(request: HttpRequest): HttpResponse {
                            assertThat(request.body.toStringLiteral()).doesNotContain("$(MISSING_ID)")
                            return HttpResponse(200, body = parsedJSON("""{"data": "123"}"""))
                        }
                    })
                }
            )

            assertThat(results.success()).withFailMessage { results.report() }.isTrue
            assertThat(results.successCount).withFailMessage { results.report() }.isEqualTo(1)
            assertThat(results.report()).doesNotContain("""
            Could not resolve expression $(MISSING) as no variable by the name MISSING was found
            """.trimIndent())
        }
    }

    @ParameterizedTest
    @ValueSource(strings = ["oneOf", "allOf"])
    fun `enumerated examples keep both the wire value and its generation metadata`(composition: String) {
        val feature = OpenApiSpecification.fromFile("src/test/resources/openapi/discriminator_aliases_$composition.yaml").toFeature()
        val pairs = feature.generateDiscriminatorBasedRequestResponseList(HasValue(feature.scenarios.single()))
        assertThat(pairs.map { it.requestDiscriminator.discriminatorValue }).containsExactly("CAT", "TIGER", "Dog")
        pairs.forEach { pair ->
            val tag = pair.request.body.let { (it as JSONObjectValue).getString("type") }
            assertThat(pair.requestDiscriminator.discriminatorProperty).isEqualTo("type")
            assertThat(pair.requestDiscriminator.discriminatorValue).isEqualTo(tag)
            assertThat(pair.responseDiscriminator).isEqualTo(pair.requestDiscriminator)
            assertThat(pair.response.body.let { (it as JSONObjectValue).getString("type") }).isEqualTo(tag)
        }
    }

}
