package io.specmatic.core

import io.specmatic.testPort
import io.specmatic.conversions.OpenApiSpecification
import io.specmatic.conversions.apiKeyParamName
import io.specmatic.core.pattern.ContractException
import io.specmatic.core.pattern.NumberPattern
import io.specmatic.core.pattern.parsedJSON
import io.specmatic.core.pattern.parsedJSONObject
import io.specmatic.core.pattern.parsedValue
import io.specmatic.core.utilities.parseXML
import io.specmatic.core.value.JSONObjectValue
import io.specmatic.core.value.NullValue
import io.specmatic.core.value.NumberValue
import io.specmatic.core.value.StringValue
import io.specmatic.core.examples.server.ExampleMismatchMessages
import io.specmatic.toViolationReportString
import io.specmatic.mock.NoMatchingScenario
import io.specmatic.mock.ScenarioStub
import io.specmatic.stub.HttpStub
import io.specmatic.stub.SpecificationAndRequestMismatchMessages
import org.springframework.http.MediaType
import org.apache.http.HttpHeaders.AUTHORIZATION
import org.assertj.core.api.Assertions.assertThat
import org.json.JSONObject
import org.junit.jupiter.api.*
import org.springframework.http.*
import org.springframework.util.LinkedMultiValueMap
import org.springframework.util.MultiValueMap
import org.springframework.http.client.SimpleClientHttpRequestFactory
import org.springframework.web.client.RestClient
import org.springframework.web.client.HttpClientErrorException
import org.w3c.dom.Node
import java.io.File
import java.net.URI
import java.util.*
import java.util.Map.entry

class HttpStubTests {
    private val contractGherkin = """
Feature: Contract for the balance service

Scenario: JSON API to get list of locations
  Given pattern Location {"id": "(number)", "name": "(string)"}
  When GET /locations
  Then status 200
  And response-body {"locations": "(Location*)"}
  And response-header Content-Type application/json

Scenario: JSON API to get list of special locations
  Given pattern Location {"id": "(number)", "name": "(string)"}
  And pattern Locations {"locations": "(Location*)"}
  When GET /special_locations
  Then status 200
  And response-header Content-Type application/json
  And response-body (Locations)

Scenario: JSON API to create list of locations
  Given pattern Location {"id": "(number)", "name": "(string)"}
  And pattern Locations {"locations": "(Location*)"}
  When POST /locations
  And request-body (Locations)
  Then status 200
  And response-header Content-Type application/json

Scenario: JSON API to get account details
  When GET /account_json?userid=(number)
  Then status 200
  And response-body {"name": "(string)"}
  And response-header Content-Type application/json"""

    private val queryParamJsonContract = """
            Feature: Contract for the balance service
              Scenario: JSON API to get the balance for an individual
                When GET /balance_json?userid=(number)
                Then status 200
                And response-body {"call-mins-left": "(number)", "sms-messages-left": "(number)"}
                And response-header Content-Type application/json
    """

    private val pathParametersJsonContract = """
            Feature: Contract for the balance service
              Scenario: JSON API to get the balance for an individual
                When GET /balance_json/(userid:number)
                Then status 200
                And response-body {"call-mins-left": "(number)", "sms-messages-left": "(number)"}
                And response-header Content-Type application/json
            """

    private val pathParametersXmlContract = """
            Feature: Contract for the balance service
              Scenario: XML API to get the balance for an individual 
                When GET /balance_xml/(userid:number) 
                Then status 200 
                And response-body <balance><calls_left>100</calls_left><sms_messages_left>(number)</sms_messages_left></balance>
                And response-header Content-Type application/xml
            """

    private val queryParameterXmlContract = """
            Feature: Contract for the balance service
              Scenario: XML API to get the balance for an individual
                When GET /balance_xml?userid=(number)
                Then status 200
                And response-body <balance><calls_left>100</calls_left><sms_messages_left>(number)</sms_messages_left></balance>
                And response-header Content-Type application/xml
            """

    @TestFactory
    fun `mock should validate expectations and serve json`() = listOf(
        queryParamJsonContract to HttpRequest().updateMethod("GET").updatePath("/balance_json")
            .updateQueryParam("userid", "10"),
        pathParametersJsonContract to HttpRequest().updateMethod("GET").updatePath("/balance_json/10")
    ).map { (contractGherkinString, httpRequest) ->
        DynamicTest.dynamicTest("when url is ${httpRequest.getURL("")}") {
            val httpResponse = HttpResponse.jsonResponse("{call-mins-left: 100, sms-messages-left: 200}")
            val response = validateAndRespond(contractGherkinString, httpRequest, httpResponse)
            val jsonResponse = JSONObject(Objects.requireNonNull(response.body))
            Assertions.assertEquals(200, response.statusCode.value())
            Assertions.assertEquals(100, jsonResponse["call-mins-left"])
            Assertions.assertEquals(200, jsonResponse["sms-messages-left"])
        }
    }

    @TestFactory
    fun `mock should validate expectations and serve xml`() = listOf(
        queryParameterXmlContract to HttpRequest().updateMethod("GET").updatePath("/balance_xml")
            .updateQueryParam("userid", "10"),
        pathParametersXmlContract to HttpRequest().updateMethod("GET").updatePath("/balance_xml/10")
    ).map { (contractGherkinString, httpRequest) ->
        DynamicTest.dynamicTest("when url is ${httpRequest.getURL("")}") {
            val expectedResponse =
                HttpResponse.xmlResponse("<balance><calls_left>100</calls_left><sms_messages_left>200</sms_messages_left></balance>")
            val response = validateAndRespond(contractGherkinString, httpRequest, expectedResponse)

            response.body?.let {
                val xmlResponse = parseXML(it)
                val root: Node = xmlResponse.documentElement
                Assertions.assertEquals("balance", root.nodeName)
                Assertions.assertEquals("calls_left", root.firstChild.nodeName)
                Assertions.assertEquals("100", root.firstChild.firstChild.nodeValue)
            } ?: fail("Expected a response body")
        }
    }

    @Test
    @Throws(Throwable::class)
    fun `contract mock should fail to match invalid body`() {
        HttpStub(queryParamJsonContract, port = testPort()).use { stub ->
            val expectedRequest =
                HttpRequest().updateMethod("GET").updatePath("/balance_json").updateQueryParam("userid", "10")
            val expectedResponse = HttpResponse.jsonResponse("{call-mins-left: 100, smses-left: 200}")
            Assertions.assertThrows(NoMatchingScenario::class.java) {
                stub.setExpectation(
                    ScenarioStub(
                        expectedRequest,
                        expectedResponse
                    )
                )
            }
        }
    }

    @Test
    @Throws(Throwable::class)
    fun `contract mock should validate expectations and serve generated json`() {
        val expectedRequest =
            HttpRequest().updateMethod("GET").updatePath("/balance_json").updateQueryParam("userid", "10")
        val expectedResponse = HttpResponse.jsonResponse("{call-mins-left: \"(number)\", sms-messages-left: 200}")
        val response = validateAndRespond(queryParamJsonContract, expectedRequest, expectedResponse)
        val jsonResponse = JSONObject(Objects.requireNonNull(response.body))
        Assertions.assertEquals(200, response.statusCode.value())
        assertThat(jsonResponse.get("call-mins-left")).isInstanceOf(Number::class.java)
        Assertions.assertEquals(200, jsonResponse["sms-messages-left"])
    }

    @Test
    @Throws(Throwable::class)
    fun `contract mock should validate and serve response headers`() {
        val expectedRequest =
            HttpRequest().updateMethod("GET").updatePath("/balance_json").updateQueryParam("userid", "10")
        val expectedResponse = HttpResponse.jsonResponse("{call-mins-left: \"(number)\", sms-messages-left: 200}")
            .let { it.copy(headers = it.headers.plus("token" to "test")) }
        val response = validateAndRespond(
            """
                Feature: Contract for the balance service
                  Scenario: JSON API to get the balance for an individual
                    When GET /balance_json?userid=(number)
                    Then status 200
                    And response-body {"call-mins-left": "(number)", "sms-messages-left": "(number)"}
                    And response-header token test
                    And response-header Content-Type application/json
        """, expectedRequest, expectedResponse
        )
        val jsonResponse = JSONObject(Objects.requireNonNull(response.body))
        assertThat(response.statusCode.value()).isEqualTo(200)
        assertThat(jsonResponse.get("call-mins-left")).isInstanceOf(Number::class.java)
        assertThat(jsonResponse["sms-messages-left"]).isEqualTo(200)
        assertThat(response.headers["token"]).contains("test")
    }

    @Test
    @Throws(Throwable::class)
    fun `contract mock should validate expectations and serve generated xml`() {
        val expectedRequest =
            HttpRequest().updateMethod("GET").updatePath("/balance_xml").updateQueryParam("userid", "10")
        val expectedResponse =
            HttpResponse.xmlResponse("<balance><calls_left>100</calls_left><sms_messages_left>10</sms_messages_left></balance>")
        val response = validateAndRespond(queryParameterXmlContract, expectedRequest, expectedResponse)

        response.body?.let {
            val xmlResponse = parseXML(it)
            val root: Node = xmlResponse.documentElement
            Assertions.assertEquals("balance", root.nodeName)
            Assertions.assertEquals("sms_messages_left", root.lastChild.nodeName)
            Assertions.assertTrue(
                NumberPattern().matches(
                    NumberValue(root.firstChild.lastChild.nodeValue.toInt()),
                    Resolver()
                ) is Result.Success
            )
        } ?: fail("Expected body in the response")
    }

    @Test
    @Throws(Throwable::class)
    fun `contract should return a matching JSON response`() {
        val expectedRequest =
            HttpRequest().updateMethod("GET").updatePath("/account_json").updateQueryParam("userid", "10")
        val expectedResponse = HttpResponse.jsonResponse("{\"name\": \"John Doe\"}")
        val response = validateAndRespond(contractGherkin, expectedRequest, expectedResponse)
        val jsonResponse = JSONObject(Objects.requireNonNull(response.body))
        Assertions.assertEquals(200, response.statusCode.value())
        assertThat(jsonResponse["name"]).isInstanceOf(String::class.java)
    }

    @Test
    @Throws(Throwable::class)
    fun `contract should mock multi valued arrays in request body`() {
        HttpStub(contractGherkin, port = testPort()).use { mock ->
            val expectedRequest = HttpRequest().updateMethod("GET").updatePath("/locations")
            val responseBody =
                "{\"locations\": [{\"id\": 123, \"name\": \"Mumbai\"}, {\"id\": 123, \"name\": \"Mumbai\"}]}"
            val expectedResponse = HttpResponse.jsonResponse(responseBody)
            mock.setExpectation(ScenarioStub(expectedRequest, expectedResponse))
        }
    }

    @Test
    @Throws(Throwable::class)
    fun `contract should mock multi valued arrays using pattern in request body`() {
        HttpStub(contractGherkin, port = testPort()).use { mock ->
            val expectedRequest = HttpRequest().updateMethod("GET").updatePath("/special_locations")
            val responseBody =
                "{\"locations\": [{\"id\": 123, \"name\": \"Mumbai\"}, {\"id\": 123, \"name\": \"Mumbai\"}]}"
            val expectedResponse = HttpResponse.jsonResponse(responseBody)
            mock.setExpectation(ScenarioStub(expectedRequest, expectedResponse))
        }
    }

    @Test
    @Throws(Throwable::class)
    fun `contract should mock multi valued arrays using pattern in response body`() {
        HttpStub(contractGherkin, port = testPort()).use { mock ->
            val requestBody =
                "{\"locations\": [{\"id\": 123, \"name\": \"Mumbai\"}, {\"id\": 123, \"name\": \"Mumbai\"}]}"
            val expectedRequest = HttpRequest().updateMethod("POST").updatePath("/locations").updateBody(requestBody)
            val expectedResponse =
                HttpResponse.OK.let { it.copy(headers = it.headers.plus("Content-Type" to "application/json")) }
            mock.setExpectation(ScenarioStub(expectedRequest, expectedResponse))
        }
    }

    @Throws(Throwable::class)
    private fun validateAndRespond(
        contractGherkinString: String,
        httpRequest: HttpRequest,
        httpResponse: HttpResponse
    ): ResponseEntity<String> {
        HttpStub(contractGherkinString, port = testPort()).use { mock ->
            mock.setExpectation(ScenarioStub(httpRequest, httpResponse))
            val restClient = RestClient.builder()
                .requestFactory(SimpleClientHttpRequestFactory())
                .build()

            return restClient
                .method(HttpMethod.GET)
                .uri(URI.create(httpRequest.getURL("http://localhost:${testPort()}")))
                .retrieve()
                .toEntity(String::class.java)
        }
    }

    @Test
    fun `contract mock should be able to match integer in request and response bodies`() {
        val contractGherkin = """Feature: Contract for /number API
  Scenario Outline: api call
    When POST /number
    And request-body (number)
    Then status 200
    And response-body (number)
""".trimIndent()

        HttpStub(contractGherkin, port = testPort()).use { mock ->
            val expectedRequest = HttpRequest().updateMethod("POST").updatePath("/number").updateBody("10")
            val expectedResponse = HttpResponse(200, "10")
            mock.setExpectation(ScenarioStub(expectedRequest, expectedResponse))
        }
    }

    @Test
    fun `contract mock should be able to match enum in request and response bodies`() {
        val contractGherkin = """
          Feature: Contract for employees API
            Scenario: api call
              Given enum EmployeeType (string) values contract,permanent,trainee
              And enum Rating (number) values 1,2,3
              And enum Organisation (string) values hr,tech,admin
              And pattern Employee
              | name   | (string)       |
              | id     | (number)       |
              | type   | (EmployeeType) |
              | rating | (Rating?)       |
              When GET /(organisation:Organisation)/employees/?empType=(EmployeeType)
              Then status 200
              And response-body (Employee*)
""".trimIndent()

        HttpStub(contractGherkin, port = testPort()).use { mock ->
            val expectedRequest = HttpRequest().updateMethod("GET").updatePath("/tech/employees?empType=contract")
            val expectedResponse = HttpResponse(200, """[{name: "emp1", id: 1, type: "contract", rating: null}]""")
            mock.setExpectation(ScenarioStub(expectedRequest, expectedResponse))
        }
    }

    @Test
    fun `contract mock should be able to match strings and numbers with restrictions`() {
        val contractGherkin = """
          Feature: Contract for /employees API
            Scenario: api call
              Given type EmployeeName (string) minLength 6 maxLength 12
              And type EmployeeId (number) minLength 8 maxLength 11
              And type Employee
              | name   | (EmployeeName) |
              | id     | (EmployeeId)   |
              When GET /employees
              Then status 200
              And response-body (Employee*)
""".trimIndent()

        HttpStub(contractGherkin, port = testPort()).use { mock ->
            val expectedRequest = HttpRequest().updateMethod("GET").updatePath("/employees")
            val expectedResponse = HttpResponse(200, """[{name: "123123123", id: 123123123}]""")
            mock.setExpectation(ScenarioStub(expectedRequest, expectedResponse))
        }
    }

    @Test
    fun `contract mock should not allow nullable enum datatype`() {
        val contractGherkin = """
          Feature: Contract for /number API
            Scenario: api call
              And enum NumberType (string?) values real,imaginary
              And pattern Number
              | numberType | (NumberType) |
              When GET /numbers
              Then status 200
""".trimIndent()

        val exception = assertThrows<ContractException>({ "Should throw Contract Exception" }) {
            HttpStub(contractGherkin, port = testPort())
        }
        assertThat(exception.message).isEqualTo("Enums NumberType type (string?) cannot be nullable. To mark the enum nullable please use it with nullable syntax. Suggested Usage: (NumberType?)")
    }

    @Test
    fun `contract mock should generate error messages on enum in request and response bodies`() {
        val contractGherkin = """
          Feature: Contract for /number API
            Scenario: api call
              Given enum EmployeeType (string) values contract,permanent,trainee
              And enum Rating (number) values 1,2,3
              And enum Organisation (string) values hr,tech,admin
              And pattern Employee
              | name   | (string)       |
              | id     | (number)       |
              | type   | (EmployeeType) |
              | rating | (Rating)       |
              When GET /(organisation:Organisation)/employees/?empType=(EmployeeType)
              Then status 200
              And response-body (Employee*)
""".trimIndent()

        HttpStub(contractGherkin, port = testPort()).use { mock ->
            val expectedRequest = HttpRequest().updateMethod("GET").updatePath("/tech/employees?empType=contract")
            val expectedResponse = HttpResponse(200, """[{name: "emp1", id: 1, type: "contract", rating: 4}]""")
            try {
                mock.setExpectation(ScenarioStub(expectedRequest, expectedResponse))
                throw AssertionError("Should not allow unexpected values in enums")
            } catch (e: Exception) {
                assertThat(e.toString()).isEqualToNormalizingWhitespace("""
                io.specmatic.mock.NoMatchingScenario: In scenario "api call"
                API: GET /(organisation:Organisation)/employees/ -> 200
                ${
                    toViolationReportString(
                        breadCrumb = "RESPONSE.BODY[0].rating",
                        details = ExampleMismatchMessages.mismatchMessage("(1 or 2 or 3)", "4 (number)"),
                        StandardRuleViolation.VALUE_MISMATCH
                    )
                }
                """.trimIndent())
            }
        }
    }

    @Test
    fun `should be able to mock out a number in the request for AnyPattern with number or null`() {
        val contractGherkin = """Feature: Contract for /number API
  Scenario Outline: api call
    When POST /number
    And request-body (number?)
    Then status 200
""".trimIndent()

        HttpStub(contractGherkin, port = testPort()).use { mock ->
            val expectedRequest = HttpRequest().updateMethod("POST").updatePath("/number").updateBody(NumberValue(10))
            val expectedResponse = HttpResponse.OK
            mock.setExpectation(ScenarioStub(expectedRequest, expectedResponse))
        }
    }

    @Test
    fun `should be able to mock out a null in the request for AnyPattern with number or null`() {
        val contractGherkin = """Feature: Contract for /number API
  Scenario Outline: api call
    When POST /number
    And request-body (number?)
    Then status 200
""".trimIndent()

        HttpStub(contractGherkin, port = testPort()).use { mock ->
            val expectedRequest = HttpRequest().updateMethod("POST").updatePath("/number").updateBody(NullValue)
            val expectedResponse = HttpResponse.OK
            mock.setExpectation(ScenarioStub(expectedRequest, expectedResponse))
        }
    }

    @Test
    fun `should be able to mock out a number in the response for AnyPattern with number or null`() {
        val contractGherkin = """Feature: Contract for /number API
  Scenario Outline: api call
    When GET /number
    Then status 200
    And response-body (number)
""".trimIndent()

        HttpStub(contractGherkin, port = testPort()).use { mock ->
            val expectedRequest = HttpRequest().updateMethod("GET").updatePath("/number")
            val expectedResponse = HttpResponse(200, "10")
            mock.setExpectation(ScenarioStub(expectedRequest, expectedResponse))
        }
    }

    @Test
    fun `should be able to mock out an empty response for AnyPattern with number or null`() {
        val contractGherkin = """Feature: Contract for /number API
  Scenario Outline: api call
    When GET /number
    Then status 200
    And response-body (number?)
""".trimIndent()

        HttpStub(contractGherkin, port = testPort()).use { mock ->
            val expectedRequest = HttpRequest().updateMethod("GET").updatePath("/number")
            val expectedResponse = HttpResponse(200, "")
            mock.setExpectation(ScenarioStub(expectedRequest, expectedResponse))
        }
    }

    @Test
    fun `should be able to mock out an object matching the dictionary type in the request`() {
        val contractGherkin = """Feature: Contract for /store API
  Scenario Outline: api call
    When POST /variables
    And request-body (dictionary string number)
    Then status 200
""".trimIndent()

        HttpStub(contractGherkin, port = testPort()).use { mock ->
            val expectedRequest = HttpRequest().updateMethod("POST").updatePath("/variables")
                .updateBody(JSONObjectValue(mapOf("one" to NumberValue(1), "two" to NumberValue(2))))
            val expectedResponse = HttpResponse.OK
            mock.setExpectation(ScenarioStub(expectedRequest, expectedResponse))

            try {
                val request =
                    HttpRequest(
                        method = "POST",
                        headers = mapOf("Content-Type" to "application/json"),
                        path = "/variables",
                        body = parsedJSONObject("""{"one": 1, "two": 2}"""),
                    )

                val response = mock.client.execute(request)

                assertThat(response.status).isEqualTo(200)
            } catch (e: HttpClientErrorException) {
                fail("Throw exception: ${e.localizedMessage}")
            }
        }
    }

    @Test
    fun `should be able to mock out an object matching the dictionary type in the response`() {
        val contractGherkin = """Feature: Contract for /store API
  Scenario Outline: api call
    When GET /variables
    Then status 200
    And response-body (dictionary string number)
""".trimIndent()

        HttpStub(contractGherkin, port = testPort()).use { mock ->
            val expectedRequest = HttpRequest().updateMethod("GET").updatePath("/variables")
            val expectedResponse = HttpResponse(200, """{"one": 1, "two": 2}""")
            mock.setExpectation(ScenarioStub(expectedRequest, expectedResponse))
            val restClient = RestClient.builder()
                .requestFactory(SimpleClientHttpRequestFactory())
                .build()

            try {
                val response = restClient
                .get()
                    .uri(URI.create("${mock.endPoint}/variables"))
                    .retrieve()
                    .toEntity(String::class.java)
                assertThat(response.statusCode.value()).isEqualTo(200)
                val responseBody = parsedJSON(response.body ?: "")
                if (responseBody !is JSONObjectValue) fail("Expected JSONObjectValue")

                assertThat(responseBody.jsonObject.getValue("one")).isEqualTo(NumberValue(1))
                assertThat(responseBody.jsonObject.getValue("two")).isEqualTo(NumberValue(2))

            } catch (e: HttpClientErrorException) {
                fail("Throw exception: ${e.localizedMessage}")
            }
        }
    }

    @Test
    fun `should be able to mock out number in string in request and response`() {
        val contractGherkin = """Feature: Contract for /store API
  Scenario Outline: api call
    When POST /variables
    And request-body
      | number | (number in string) |
    Then status 200
    And response-body
      | number | (number in string) |
""".trimIndent()

        HttpStub(contractGherkin, port = testPort()).use { mock ->
            val expectedRequest =
                HttpRequest().updateMethod("POST").updatePath("/variables").updateBody("""{"number": "10"}""")
            val expectedResponse = HttpResponse(200, """{"number": "20"}""")
            mock.setExpectation(ScenarioStub(expectedRequest, expectedResponse))

            try {
                val request =
                    HttpRequest(
                        method = "POST",
                        headers = mapOf("Content-Type" to "application/json"),
                        path = "/variables",
                        body = parsedJSONObject("""{"number": "10"}"""),
                    )
                val response = mock.client.execute(request)

                assertThat(response.status).isEqualTo(200)
                val responseBody = response.body
                if (responseBody !is JSONObjectValue) fail("Expected json object")

                assertThat(responseBody.jsonObject.getValue("number")).isEqualTo(StringValue("20"))
            } catch (e: HttpClientErrorException) {
                fail("Throw exception: ${e.localizedMessage}")
            } catch (e: Throwable) {
                fail("Excpetion thrown: ${e.localizedMessage}")
            }
        }
    }

    @Test
    fun `should be able to stub out form fields in the request`() {
        val contractGherkin = """Feature: Contract for /store API
  Scenario Outline: api call
    When POST /variables
    And form-field Data (number)
    Then status 200
""".trimIndent()

        HttpStub(contractGherkin, port = testPort()).use { mock ->
            val expectedRequest =
                HttpRequest().updateMethod("POST").updatePath("/variables").copy(formFields = mapOf("Data" to "10"))

            val expectedResponse = HttpResponse.OK
            mock.setExpectation(ScenarioStub(expectedRequest, expectedResponse))

            try {
                val headers = HttpHeaders()
                headers.contentType = MediaType.APPLICATION_FORM_URLENCODED

                val map: MultiValueMap<String, String> = LinkedMultiValueMap()
                map.add("Data", "10")

                val response = RestClient.builder()
                    .requestFactory(SimpleClientHttpRequestFactory())
                    .build()
                    .post()
                    .uri(URI.create("${mock.endPoint}/variables"))
                    .headers { it.addAll(headers) }
                    .body(map)
                    .retrieve()
                    .toEntity(String::class.java)

                assertThat(response.statusCode.value()).isEqualTo(200)
            } catch (e: HttpClientErrorException) {
                fail("Threw exception: ${e.localizedMessage}")
            }
        }
    }

    @Test
    fun `should be able to stub out a json request body`() {
        val contractGherkin = """Feature: Contract for /store API
  Scenario Outline: api call
    When POST /variables
    And request-body
      | name | (string) |
      | age  | (number) |
    Then status 200
""".trimIndent()

        HttpStub(contractGherkin, port = testPort()).use { mock ->
            val expectedRequest = HttpRequest(
                method = "POST",
                path = "/variables",
                body = parsedValue("""{"name": "John Doe", "age": 10}""")
            )

            val expectedResponse = HttpResponse.OK
            mock.setExpectation(ScenarioStub(expectedRequest, expectedResponse))

            try {
                val headers = HttpHeaders()
                headers.contentType = MediaType.APPLICATION_JSON

                val response = RestClient.builder()
                    .requestFactory(SimpleClientHttpRequestFactory())
                    .build()
                    .post()
                    .uri(URI.create("${mock.endPoint}/variables"))
                    .headers { it.addAll(headers) }
                    .body("""{"name": "John Doe", "age": 10}""")
                    .retrieve()
                    .toEntity(String::class.java)

                assertThat(response.statusCode.value()).isEqualTo(200)
            } catch (e: HttpClientErrorException) {
                fail("Threw exception: ${e.localizedMessage}")
            }
        }
    }

    @Test
    fun `should retain serialized JSON values as strings in response when responding to requests`() {
        val apiFile = File("src/test/resources/openapi/has_serialized_json_field/api.yaml")
        val feature = OpenApiSpecification.fromFile(apiFile.canonicalPath).toFeature()
        val examplesDir = apiFile.resolveSibling("api_examples")
        val examples = examplesDir.listFiles()?.map(ScenarioStub::readFromFile).orEmpty()

        HttpStub(feature, examples, port = testPort()).use {
            val request = HttpRequest(
                "POST", "/example",
                body = JSONObjectValue(mapOf(
                    "json" to StringValue("{\"value\": [\"string\", 1, false, null], \"location\": \"request\"}")
                )),
            )
            val response = it.client.execute(request)
            val returnedValue = (response.body as JSONObjectValue).jsonObject["json"] as StringValue

            assertThat(response.status).isEqualTo(200)
            assertThat(returnedValue.nativeValue).isEqualTo("{\"value\": [\"string\", 1, false, null], \"location\": \"response\"}")
        }
    }

    @Test
    fun `should respond with 4xx if request does not match the security scheme defined in the contract`() {
        val openApiFile = File("src/test/resources/openapi/has_composite_security/api.yaml")
        val feature = OpenApiSpecification.fromFile(openApiFile.canonicalPath).toFeature()

        val validRequestBody = JSONObjectValue(mapOf("message" to StringValue("Hello")))
        val headersWithAuth = mapOf(AUTHORIZATION to "Bearer API-TOKEN")

        HttpStub(feature, port = testPort()).use {
            val secureInvalidRequest = HttpRequest("POST", "/secure", body = validRequestBody, headers = headersWithAuth)
            val secureResponse = it.client.execute(secureInvalidRequest)

            assertThat(secureResponse.status).isEqualTo(400)
            assertThat(secureResponse.body.toStringLiteral()).isEqualToNormalizingWhitespace("""
            Error from contract ${feature.path}
            In scenario "Secure endpoint requiring Bearer token and query API key. Response: Success"
            API: POST /secure -> 200
            ${
                toViolationReportString(
                    breadCrumb = "REQUEST.PARAMETERS.QUERY.apiKey",
                    details = SpecificationAndRequestMismatchMessages.expectedKeyWasMissing(apiKeyParamName, "apiKey"),
                    StandardRuleViolation.REQUIRED_PROPERTY_MISSING
                )
            }
            """.trimIndent())

            val partialInvalidRequest = HttpRequest("POST", "/partial", body = validRequestBody)
            val partialResponse = it.client.execute(partialInvalidRequest)

            assertThat(partialResponse.status).isEqualTo(400)
            assertThat(partialResponse.body.toStringLiteral()).isEqualToNormalizingWhitespace("""
            Error from contract ${feature.path}
            In scenario "Partially secure endpoint requiring either Bearer token or query API key. Response: Success"
            API: POST /partial -> 200
            ${
                toViolationReportString(
                    breadCrumb = "REQUEST.PARAMETERS.HEADER.Authorization",
                    details = SpecificationAndRequestMismatchMessages.expectedKeyWasMissing("header", "Authorization"),
                    StandardRuleViolation.REQUIRED_PROPERTY_MISSING
                )
            }
            ${
                toViolationReportString(
                    breadCrumb = "REQUEST.PARAMETERS.QUERY.apiKey",
                    details = SpecificationAndRequestMismatchMessages.expectedKeyWasMissing(apiKeyParamName, "apiKey"),
                    StandardRuleViolation.REQUIRED_PROPERTY_MISSING
                )
            }
            """.trimIndent())

            val overlapInvalidRequest = HttpRequest("POST", "/overlap", body = validRequestBody)
            val overlapResponse = it.client.execute(overlapInvalidRequest)

            assertThat(overlapResponse.status).isEqualTo(400)
            assertThat(overlapResponse.body.toStringLiteral()).isEqualToNormalizingWhitespace("""
            Error from contract ${feature.path}
            In scenario "overlap endpoint requiring either Bearer token and query API key or Bearer token only. Response: Success"
            API: POST /overlap -> 200
            ${
                toViolationReportString(
                    breadCrumb = "REQUEST.PARAMETERS.HEADER.Authorization",
                    details = SpecificationAndRequestMismatchMessages.expectedKeyWasMissing("header", "Authorization"),
                    StandardRuleViolation.REQUIRED_PROPERTY_MISSING
                )
            }
            ${
                toViolationReportString(
                    breadCrumb = "REQUEST.PARAMETERS.QUERY.apiKey",
                    details = SpecificationAndRequestMismatchMessages.expectedKeyWasMissing(apiKeyParamName, "apiKey"),
                    StandardRuleViolation.REQUIRED_PROPERTY_MISSING
                )
            }
            ${
                toViolationReportString(
                    breadCrumb = "REQUEST.PARAMETERS.HEADER.Authorization",
                    details = SpecificationAndRequestMismatchMessages.expectedKeyWasMissing("header", "Authorization"),
                    StandardRuleViolation.REQUIRED_PROPERTY_MISSING
                )
            }
            """.trimIndent())

            val insecureValidRequest = HttpRequest("POST", "/insecure", body = validRequestBody)
            val insecureResponse = it.client.execute(insecureValidRequest)
            assertThat(insecureResponse.status).isEqualTo(200)
        }
    }

    @Test
    fun `should respond with 2xx if request matches the security scheme defined in the contract`() {
        val openApiFile = File("src/test/resources/openapi/has_composite_security/api.yaml")
        val feature = OpenApiSpecification.fromFile(openApiFile.canonicalPath).toFeature()

        val validRequestBody = JSONObjectValue(mapOf("message" to StringValue("Hello")))
        val headersWithAuth = mapOf(AUTHORIZATION to "Bearer API-TOKEN")
        val queryWithAuth = QueryParameters(mapOf("apiKey" to "1234"))

        HttpStub(feature, port = testPort()).use {
            val secureInvalidRequest = HttpRequest("POST", "/secure", body = validRequestBody, headers = headersWithAuth, queryParams = queryWithAuth)
            val secureResponse = it.client.execute(secureInvalidRequest)
            assertThat(secureResponse.status).isEqualTo(200)

            listOf(
                HttpRequest("POST", "/partial", body = validRequestBody, headers = headersWithAuth),
                HttpRequest("POST", "/partial", body = validRequestBody, queryParams = queryWithAuth)
            ).forEach { request ->
                val response = it.client.execute(request)
                assertThat(response.status).isEqualTo(200)
            }

            listOf(
                HttpRequest("POST", "/overlap", body = validRequestBody, headers = headersWithAuth),
                HttpRequest("POST", "/overlap", body = validRequestBody, queryParams = queryWithAuth, headers = headersWithAuth)
            ).forEach { request ->
                val response = it.client.execute(request)
                assertThat(response.status).isEqualTo(200)
            }
        }
    }

    @Test
    fun `should be able to respond with matching data substitution based partial example`() {
        val openApiFile = File("src/test/resources/openapi/partial_example_tests/simple.yaml")
        val examplesDir = openApiFile.resolveSibling("partial_substitution")
        val feature = OpenApiSpecification.fromFile(openApiFile.canonicalPath).toFeature()
        val stubs = examplesDir.listFiles().orEmpty().map(ScenarioStub::readFromFile)
        
        HttpStub(feature, stubs, port = testPort()).use { stub ->
            val request = feature.scenarios.first().generateHttpRequest()
            val requestBody = request.body as JSONObjectValue

            val response = stub.client.execute(request)
            val responseBody = response.body as JSONObjectValue

            assertThat(response.status).isEqualTo(201)
            assertThat(responseBody.jsonObject["creatorId"]).isEqualTo(requestBody.jsonObject["creatorId"])
            assertThat(responseBody.jsonObject["petId"]).isEqualTo(requestBody.jsonObject["petId"])
        }
    }

    @Test
    fun `should be able to set expectations using a partial example`() {
        val openApiFile = File("src/test/resources/openapi/partial_example_tests/simple.yaml")
        val feature = OpenApiSpecification.fromFile(openApiFile.canonicalPath).toFeature()
        val partialExample = ScenarioStub(
            partial = ScenarioStub(
                request = HttpRequest(path = "/creators/123/pets/456", method = "PATCH", body = parsedValue("{}")),
                response = HttpResponse(status = 201, body = parsedValue("""{"creatorId": 123, "petId": 456}"""))
            )
        )

        HttpStub(feature, port = testPort()).use { stub ->
            val expectationResponse = stub.client.execute(HttpRequest("POST", "/_specmatic/expectations", body = partialExample.toJSON()))
            assertThat(expectationResponse.status).isEqualTo(200)

            val response = stub.client.execute(HttpRequest(
                path = "/creators/123/pets/456?creatorId=123&petId=456", method = "PATCH", headers = mapOf("CREATOR-ID" to "123", "PET-ID" to "456"),
                body = parsedValue("""{"creatorId": 123, "petId": 456}""")
            ))
            assertThat(response.status).isEqualTo(201)
            assertThat((response.body as JSONObjectValue).jsonObject).contains(
                entry("creatorId", NumberValue(123)),
                entry("petId", NumberValue(456))
            )
        }
    }

    @Test
    fun `should return appropriate error when trying to set an invalid partial expectation`() {
        val openApiFile = File("src/test/resources/openapi/partial_example_tests/simple.yaml")
        val feature = OpenApiSpecification.fromFile(openApiFile.canonicalPath).toFeature()
        val partialExample = ScenarioStub(
            partial = ScenarioStub(
                request = HttpRequest(path = "/creators/ABC/pets/DEF?creatorId=ABC", headers = mapOf("PET-ID" to "DEF"), method = "PATCH", body = parsedJSONObject("""{"creatorId": "ABC"}""")),
                response = HttpResponse(status = 201, body = parsedJSONObject("""{"petId": "DEF"}"""))
            )
        )

        HttpStub(feature, port = testPort()).use { stub ->
            val expectationResponse = stub.client.execute(HttpRequest("POST", "/_specmatic/expectations", body = partialExample.toJSON()))
            assertThat(expectationResponse.status).isEqualTo(400)
            assertThat(expectationResponse.body.toStringLiteral()).containsIgnoringWhitespaces("""
            No match was found.
            Error from contract ${openApiFile.canonicalPath}
            In scenario "PATCH /creators/(creatorId:number)/pets/(petId:number). Response: pet response"
            API: PATCH /creators/(creatorId:number)/pets/(petId:number) -> 201
            ${
                toViolationReportString(
                    breadCrumb = "REQUEST.PARAMETERS.PATH.creatorId",
                    details = ExampleMismatchMessages.typeMismatch("number", "\"ABC\"", "string"),
                    StandardRuleViolation.TYPE_MISMATCH
                )
            }
            ${
                toViolationReportString(
                    breadCrumb = "REQUEST.PARAMETERS.PATH.petId",
                    details = ExampleMismatchMessages.typeMismatch("number", "\"DEF\"", "string"),
                    StandardRuleViolation.TYPE_MISMATCH
                )
            }
            
            ${
                toViolationReportString(
                    breadCrumb = "REQUEST.PARAMETERS.QUERY.creatorId",
                    details = ExampleMismatchMessages.typeMismatch("number", "\"ABC\"", "string"),
                    StandardRuleViolation.TYPE_MISMATCH
                )
            }
            ${
                toViolationReportString(
                    breadCrumb = "REQUEST.PARAMETERS.HEADER.PET-ID",
                    details = ExampleMismatchMessages.typeMismatch("number", "\"DEF\"", "string"),
                    StandardRuleViolation.TYPE_MISMATCH
                )
            }
            
            ${
                toViolationReportString(
                    breadCrumb = "REQUEST.BODY.creatorId",
                    details = ExampleMismatchMessages.typeMismatch("number", "\"ABC\"", "string"),
                    StandardRuleViolation.TYPE_MISMATCH
                )
            }
            ${
                toViolationReportString(
                    breadCrumb = "RESPONSE.BODY.petId",
                    details = ExampleMismatchMessages.typeMismatch("number", "\"DEF\"", "string"),
                    StandardRuleViolation.TYPE_MISMATCH
                )
            }
            """.trimIndent())
        }
    }
}
