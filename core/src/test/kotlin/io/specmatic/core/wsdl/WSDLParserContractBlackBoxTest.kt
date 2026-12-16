package io.specmatic.core.wsdl

import io.specmatic.conversions.wsdlContentToFeature
import io.specmatic.testPort
import io.ktor.http.ContentType
import io.specmatic.core.CONTENT_TYPE
import io.specmatic.core.HttpRequest
import io.specmatic.core.HttpResponse
import io.specmatic.core.SPECMATIC_RESULT_HEADER
import io.specmatic.core.parseContractFileToFeature
import io.specmatic.core.pattern.parsedValue
import io.specmatic.core.testBackwardCompatibility
import io.specmatic.reporter.commands.InsightsReportOptions
import io.specmatic.stub.HttpStub
import io.specmatic.stub.RequestContext
import io.specmatic.test.TestExecutor
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import java.io.File

class WSDLParserContractBlackBoxTest {
    @Test
    fun `contract test without examples exercises all scalar choice branches`() {
        val feature = parseContractFileToFeature(File("src/test/resources/wsdl/state_machine/scalar_choice.wsdl"))

        assertThat(feature.scenarios).hasSize(1)

        val seenRequestBodies = mutableListOf<String>()

        val result = HttpStub(feature, port = testPort()).use { stub ->
            feature.executeTests(object : TestExecutor {
                override fun execute(request: HttpRequest): HttpResponse {
                    seenRequestBodies += request.body.toStringLiteral()
                    return stub.client.execute(request)
                }
            })
        }

        assertThat(result.success()).withFailMessage(result.report()).isTrue()
        assertThat(result.successCount).isEqualTo(2)
        assertThat(seenRequestBodies.map(::scalarRequestBranch)).containsExactlyInAnyOrder("customerNumber", "loginId")
    }

    @Test
    fun `scenario generation for scalar choice only emits valid single-branch payloads`() {
        val feature = parseContractFileToFeature(File("src/test/resources/wsdl/state_machine/scalar_choice.wsdl"))

        val generatedScenarios = feature.scenarios.single()
            .generateTestScenarios(feature.flagsBased)
            .map { it.value }
            .toList()

        assertThat(generatedScenarios).hasSize(2)
        assertThat(generatedScenarios.map { it.generateHttpRequest(feature.flagsBased).body.toStringLiteral() })
            .allSatisfy { body ->
                assertThat(body.contains("CustomerNumber")).isNotEqualTo(body.contains("LoginId"))
            }
    }

    @Test
    fun `contract test without examples exercises all complex choice branches`() {
        val feature = parseContractFileToFeature(File("src/test/resources/wsdl/state_machine/complex_choice.wsdl"))

        assertThat(feature.scenarios).hasSize(1)

        val seenRequestBodies = mutableListOf<String>()

        val result = HttpStub(feature, port = testPort()).use { stub ->
            feature.executeTests(object : TestExecutor {
                override fun execute(request: HttpRequest): HttpResponse {
                    seenRequestBodies += request.body.toStringLiteral()
                    return stub.client.execute(request)
                }
            })
        }

        assertThat(result.success()).withFailMessage(result.report()).isTrue()
        assertThat(result.successCount).isEqualTo(2)
        assertThat(seenRequestBodies.map(::complexRequestBranch)).containsExactlyInAnyOrder("customerByPermId", "customerByLogin")
    }

    @Test
    fun `scenario generation for complex choice only emits valid single-branch payloads`() {
        val feature = parseContractFileToFeature(File("src/test/resources/wsdl/state_machine/complex_choice.wsdl"))

        val generatedScenarios = feature.scenarios.single()
            .generateTestScenarios(feature.flagsBased)
            .map { it.value }
            .toList()

        assertThat(generatedScenarios).hasSize(2)
        assertThat(generatedScenarios.map { it.generateHttpRequest(feature.flagsBased).body.toStringLiteral() })
            .allSatisfy { body ->
                assertThat(body.contains("CustomerByPermId")).isNotEqualTo(body.contains("CustomerByLogin"))
            }
    }

    @Test
    fun `scenario generation for repeating scalar choice only emits valid repeated occurrence payloads`() {
        val feature = parseContractFileToFeature(File("src/test/resources/wsdl/state_machine/scalar_choice_repeating.wsdl"))

        val generatedBodies = feature.scenarios.single()
            .generateTestScenarios(feature.flagsBased)
            .map { it.value.generateHttpRequest(feature.flagsBased).body.toStringLiteral() }
            .toList()

        assertThat(generatedBodies).isNotEmpty()
        assertThat(generatedBodies).allSatisfy { body ->
            val customerCount = soapElementCount(body, "http://choice-scalar-repeating", "CustomerNumber")
            val loginCount = soapElementCount(body, "http://choice-scalar-repeating", "LoginId")
            assertThat(customerCount + loginCount).isBetween(1, 2)
        }
    }

    @Test
    fun `scenario generation for sequential choices emits every valid branch combination`() {
        val feature = choiceWsdlFeature(
            requestName = "SequentialChoiceRequest",
            requestBodySchema = """
                <xsd:choice>
                    <xsd:element name="FirstA" type="xsd:string"/>
                    <xsd:element name="FirstB" type="xsd:string"/>
                </xsd:choice>
                <xsd:choice>
                    <xsd:element name="SecondA" type="xsd:string"/>
                    <xsd:element name="SecondB" type="xsd:string"/>
                </xsd:choice>
            """.trimIndent(),
            path = "/choice-edge-sequential",
            operation = "sequentialChoice",
        )

        val generatedBodies = generatedRequestBodies(feature)
        val generatedBranchPairs = generatedBodies.map { body ->
            assertThat(body.contains("FirstA")).isNotEqualTo(body.contains("FirstB"))
            assertThat(body.contains("SecondA")).isNotEqualTo(body.contains("SecondB"))

            "${selectedBranch(body, listOf("FirstA", "FirstB"))}/${selectedBranch(body, listOf("SecondA", "SecondB"))}"
        }

        assertThat(generatedBodies).hasSize(4)
        assertThat(generatedBranchPairs).containsExactlyInAnyOrder(
            "FirstA/SecondA",
            "FirstA/SecondB",
            "FirstB/SecondA",
            "FirstB/SecondB",
        )
    }

    @Test
    fun `scenario generation for shared-prefix choice emits valid multi-node branches`() {
        val feature = choiceWsdlFeature(
            requestName = "SharedPrefixChoiceRequest",
            requestBodySchema = """
                <xsd:choice>
                    <xsd:sequence>
                        <xsd:element name="Common" type="xsd:string"/>
                        <xsd:element name="BranchB" type="xsd:string"/>
                    </xsd:sequence>
                    <xsd:sequence>
                        <xsd:element name="Common" type="xsd:string"/>
                        <xsd:element name="BranchC" type="xsd:string"/>
                    </xsd:sequence>
                </xsd:choice>
            """.trimIndent(),
            path = "/choice-edge-shared-prefix",
            operation = "sharedPrefixChoice",
        )

        val generatedBodies = generatedRequestBodies(feature)
        val generatedBranches = generatedBodies.map { body ->
            assertThat(body).contains("Common")
            assertThat(body.contains("BranchB")).isNotEqualTo(body.contains("BranchC"))

            selectedBranch(body, listOf("BranchB", "BranchC"))
        }

        assertThat(generatedBodies).hasSize(2)
        assertThat(generatedBranches).containsExactlyInAnyOrder("BranchB", "BranchC")
    }

    @Test
    fun `scenario generation for optional middle choice emits omitted and branch-present requests`() {
        val feature = choiceWsdlFeature(
            requestName = "OptionalMiddleChoiceRequest",
            requestBodySchema = """
                <xsd:element name="Before" type="xsd:string"/>
                <xsd:choice minOccurs="0">
                    <xsd:element name="OptionalA" type="xsd:string"/>
                    <xsd:element name="OptionalB" type="xsd:string"/>
                </xsd:choice>
                <xsd:element name="After" type="xsd:string"/>
            """.trimIndent(),
            path = "/choice-edge-optional-middle",
            operation = "optionalMiddleChoice",
        )

        val generatedBodies = generatedRequestBodies(feature)
        val generatedBranches = generatedBodies.map { body ->
            assertThat(body).contains("Before", "After")
            assertThat(body.indexOf("Before")).isLessThan(body.indexOf("After"))
            assertThat(body.contains("OptionalA") && body.contains("OptionalB")).isFalse()

            selectedOptionalBranch(body, listOf("OptionalA", "OptionalB"))
        }

        assertThat(generatedBodies).hasSize(3)
        assertThat(generatedBranches).containsExactlyInAnyOrder("omitted", "OptionalA", "OptionalB")
    }

    @Test
    fun `scenario generation for nested choice emits direct and nested branches without mixing them`() {
        val feature = choiceWsdlFeature(
            requestName = "NestedChoiceRequest",
            requestBodySchema = """
                <xsd:choice>
                    <xsd:element name="DirectId" type="xsd:string"/>
                    <xsd:choice>
                        <xsd:element name="NestedA" type="xsd:string"/>
                        <xsd:element name="NestedB" type="xsd:string"/>
                    </xsd:choice>
                </xsd:choice>
            """.trimIndent(),
            path = "/choice-edge-nested",
            operation = "nestedChoice",
        )

        val generatedBodies = generatedRequestBodies(feature)
        val generatedBranches = generatedBodies.map { body ->
            assertThat(body.contains("DirectId") && body.contains("NestedA")).isFalse()
            assertThat(body.contains("DirectId") && body.contains("NestedB")).isFalse()
            assertThat(body.contains("NestedA") && body.contains("NestedB")).isFalse()

            selectedBranch(body, listOf("DirectId", "NestedA", "NestedB"))
        }

        assertThat(generatedBodies).hasSize(3)
        assertThat(generatedBranches).containsExactlyInAnyOrder("DirectId", "NestedA", "NestedB")
    }

    @Test
    fun `backward compatibility for wsdl request choice tracks branch additions and removals`() {
        val oldFeature = choiceWsdlFeature(
            requestName = "ChoiceRequest",
            requestBodySchema = customerChoiceSchema("CustomerNumber", "LoginId"),
            path = "/choice-edge-bcc-request",
            operation = "requestChoiceBcc",
        )
        val featureWithAddedBranch = choiceWsdlFeature(
            requestName = "ChoiceRequest",
            requestBodySchema = customerChoiceSchema("CustomerNumber", "LoginId", "Email"),
            path = "/choice-edge-bcc-request",
            operation = "requestChoiceBcc",
        )
        val featureWithRemovedBranch = choiceWsdlFeature(
            requestName = "ChoiceRequest",
            requestBodySchema = customerChoiceSchema("CustomerNumber"),
            path = "/choice-edge-bcc-request",
            operation = "requestChoiceBcc",
        )

        assertThat(testBackwardCompatibility(oldFeature, oldFeature, InsightsReportOptions()).success()).isTrue()
        assertThat(testBackwardCompatibility(oldFeature, featureWithAddedBranch, InsightsReportOptions()).success()).isTrue()
        assertThat(testBackwardCompatibility(oldFeature, featureWithRemovedBranch, InsightsReportOptions()).success()).isFalse()
    }

    @Test
    fun `contract test for choice wsdl sends both example soap payload variants`() {
        val fixture = loadWsdlExampleFixture(
            "src/test/resources/wsdl/state_machine/choice_ref.wsdl",
            "src/test/resources/wsdl/state_machine/choice_ref_examples",
        )

        assertThat(fixture.feature.scenarios).hasSize(1)
        assertThat(fixture.feature.scenarios.single().examples.flatMap { it.rows }).hasSize(2)

        val seenRequestBodies = mutableListOf<String>()

        val result = HttpStub(fixture.feature, fixture.scenarioStubs, port = testPort()).use { stub ->
            fixture.feature.executeTests(object : TestExecutor {
                override fun execute(request: HttpRequest): HttpResponse {
                    assertThat(request.path).isEqualTo("/choice-ref")
                    assertThat(request.headers["SOAPAction"]).isIn("\"/choice-ref/signonCustId\"", "/choice-ref/signonCustId")
                    seenRequestBodies += request.body.toStringLiteral()
                    return stub.client.execute(request)
                }
            })
        }

        assertThat(result.success()).withFailMessage(result.report()).isTrue()
        assertThat(result.successCount).isEqualTo(2)
        assertThat(seenRequestBodies).hasSize(2)
        assertThat(seenRequestBodies).anySatisfy {
            assertThat(it).contains("SignonCustId").contains("PrimaryName").contains("CustId").contains("CP-123")
            assertThat(it).doesNotContain("CustLoginId>login-123<")
        }
        assertThat(seenRequestBodies).anySatisfy {
            assertThat(it).contains("SignonCustId").contains("PrimaryName").contains("CustLoginId>login-123<")
            assertThat(it).doesNotContain("CustPermId")
        }
    }

    @Test
    fun `contract test with scalar choice example and resiliency off sends only the example selected branch`() {
        val fixture = loadWsdlExampleFixture(
            "src/test/resources/wsdl/state_machine/scalar_choice.wsdl",
            "src/test/resources/wsdl/state_machine/scalar_choice_examples",
        )

        assertThat(fixture.feature.scenarios).hasSize(1)
        assertThat(fixture.feature.scenarios.single().examples.flatMap { it.rows }).hasSize(1)

        val seenRequestBodies = mutableListOf<String>()

        val result = HttpStub(fixture.feature, port = testPort()).use { stub ->
            fixture.feature.executeTests(object : TestExecutor {
                override fun execute(request: HttpRequest): HttpResponse {
                    seenRequestBodies += request.body.toStringLiteral()
                    return stub.client.execute(request)
                }
            })
        }

        assertThat(result.success()).withFailMessage(result.report()).isTrue()
        assertThat(result.successCount).isEqualTo(1)
        assertThat(seenRequestBodies.single()).contains("LoginId>login-123<")
        assertThat(seenRequestBodies.single()).doesNotContain("CustomerNumber")
    }

    @Test
    fun `contract test with complex choice example and resiliency off sends only the example selected branch`() {
        val fixture = loadWsdlExampleFixture(
            "src/test/resources/wsdl/state_machine/complex_choice.wsdl",
            "src/test/resources/wsdl/state_machine/complex_choice_examples",
        )

        assertThat(fixture.feature.scenarios).hasSize(1)
        assertThat(fixture.feature.scenarios.single().examples.flatMap { it.rows }).hasSize(1)

        val seenRequestBodies = mutableListOf<String>()

        val result = HttpStub(fixture.feature, port = testPort()).use { stub ->
            fixture.feature.executeTests(object : TestExecutor {
                override fun execute(request: HttpRequest): HttpResponse {
                    seenRequestBodies += request.body.toStringLiteral()
                    return stub.client.execute(request)
                }
            })
        }

        assertThat(result.success()).withFailMessage(result.report()).isTrue()
        assertThat(result.successCount).isEqualTo(1)
        assertThat(seenRequestBodies.single()).contains("CustomerByPermId").contains("PermId>CP-123<")
        assertThat(seenRequestBodies.single()).doesNotContain("CustomerByLogin")
    }

    @Test
    fun `contract test with all resiliency tests runs only positive soap tests`() {
        val feature = parseContractFileToFeature(File("src/test/resources/wsdl/hello.wsdl")).enableGenerativeTesting()
        val seenRequestBodies = mutableListOf<String>()

        val result = HttpStub(feature, port = testPort()).use { stub ->
            feature.executeTests(object : TestExecutor {
                override fun execute(request: HttpRequest): HttpResponse {
                    seenRequestBodies += request.body.toStringLiteral()
                    return stub.client.execute(request)
                }
            })
        }

        assertThat(result.success()).withFailMessage(result.report()).isTrue()
        assertThat(result.successCount).isEqualTo(1)
        assertThat(seenRequestBodies.single()).contains("SimpleRequest")
    }

    @Test
    fun `contract test for no input wsdl sends no request body`() {
        val feature = parseContractFileToFeature(File("src/test/resources/wsdl/state_machine/no_input.wsdl"))

        val result = HttpStub(feature, port = testPort()).use { stub ->
            feature.executeTests(object : TestExecutor {
                override fun execute(request: HttpRequest): HttpResponse {
                    assertThat(request.path).isEqualTo("/no-input")
                    assertThat(request.headers["SOAPAction"]).isIn("\"/no-input/ping\"", "/no-input/ping")
                    assertThat(request.body.toStringLiteral()).isEmpty()
                    return stub.client.execute(request)
                }
            })
        }

        assertThat(result.success()).withFailMessage(result.report()).isTrue()
        assertThat(result.successCount).isEqualTo(1)
    }

    @Test
    fun `contract test for empty message part sends empty soap payload`() {
        val feature = parseContractFileToFeature(File("src/test/resources/wsdl/state_machine/empty_part.wsdl"))

        val result = HttpStub(feature, port = testPort()).use { stub ->
            feature.executeTests(object : TestExecutor {
                override fun execute(request: HttpRequest): HttpResponse {
                    assertThat(request.path).isEqualTo("/empty-part")
                    assertThat(request.headers["SOAPAction"]).isIn("\"/empty-part/ping\"", "/empty-part/ping")
                    assertEmptySoapEnvelope(request.body.toStringLiteral())
                    return stub.client.execute(request)
                }
            })
        }

        assertThat(result.success()).withFailMessage(result.report()).isTrue()
        assertThat(result.successCount).isEqualTo(1)
    }

    @Test
    fun `contract test for element ref wsdl sends the example soap payload`() {
        val fixture = loadWsdlExampleFixture(
            "src/test/resources/wsdl/state_machine/element_ref.wsdl",
            "src/test/resources/wsdl/state_machine/element_ref_examples",
        )

        val result = HttpStub(fixture.feature, fixture.scenarioStubs, port = testPort()).use { stub ->
            fixture.feature.executeTests(object : TestExecutor {
                override fun execute(request: HttpRequest): HttpResponse {
                    assertHttpRequestMatches(request, fixture.scenarioStub.request)
                    assertThat(request.headers["Content-Type"]).isEqualTo(ContentType.Text.Xml.toString())
                    return stub.client.execute(request)
                }
            })
        }

        assertThat(result.success()).withFailMessage(result.report()).isTrue()
        assertThat(result.successCount).isEqualTo(1)
    }

    @Test
    fun `contract test for type ref wsdl sends the example soap payload`() {
        val fixture = loadWsdlExampleFixture(
            "src/test/resources/wsdl/state_machine/type_ref.wsdl",
            "src/test/resources/wsdl/state_machine/type_ref_examples",
        )

        val result = HttpStub(fixture.feature, fixture.scenarioStubs, port = testPort()).use { stub ->
            fixture.feature.executeTests(object : TestExecutor {
                override fun execute(request: HttpRequest): HttpResponse {
                    assertHttpRequestMatches(request, fixture.scenarioStub.request)
                    assertThat(request.headers["Content-Type"]).isEqualTo(ContentType.Text.Xml.toString())
                    return stub.client.execute(request)
                }
            })
        }

        assertThat(result.success()).withFailMessage(result.report()).isTrue()
        assertThat(result.successCount).isEqualTo(1)
    }

    @Test
    fun `contract test for soap version_1_2 wsdl uses example request and content-type`() {
        val wsdlSpecPath = "src/test/resources/wsdl/cdata_test_soap12/data_api.wsdl"
        val examplesPath = "src/test/resources/wsdl/cdata_test_soap12/data_api_examples"
        val fixture = loadWsdlExampleFixture(wsdlSpecPath, examplesPath)

        val result = fixture.feature.executeTests(object : TestExecutor {
            override fun execute(request: HttpRequest): HttpResponse {
                assertThat(request.body).isEqualTo(fixture.scenarioStub.request.body)
                assertThat(request.headers[CONTENT_TYPE]).startsWith("application/soap+xml")
                return fixture.scenarioStub.response
            }
        })

        assertThat(result.success()).withFailMessage(result.report()).isTrue()
        assertThat(result.successCount).isEqualTo(1)
    }

    @Test
    fun `contract test for soap version_1_2 wsdl generated request uses content-type`() {
        val wsdlSpecPath = "src/test/resources/wsdl/cdata_test_soap12/data_api.wsdl"
        val feature = parseContractFileToFeature(File(wsdlSpecPath))
        val generatedResponse = feature.scenarios.single().generateHttpResponse()

        val result = feature.executeTests(object : TestExecutor {
            override fun execute(request: HttpRequest): HttpResponse {
                assertThat(request.headers[CONTENT_TYPE]).startsWith("application/soap+xml")
                return generatedResponse
            }
        })

        assertThat(result.success()).withFailMessage(result.report()).isTrue()
        assertThat(result.successCount).isEqualTo(1)
    }

    @Test
    fun `contract test for wsdl header part exercises present and omitted blocks`() {
        val feature = parseContractFileToFeature(File("src/test/resources/wsdl/state_machine/header_part.wsdl"))

        val blockCounts = mutableListOf<Int>()
        val result = HttpStub(feature, port = testPort()).use { stub ->
            feature.executeTests(object : TestExecutor {
                override fun execute(request: HttpRequest): HttpResponse {
                    assertThat(request.path).isEqualTo("/header-part")
                    assertThat(request.body.toStringLiteral())
                        .contains("soapenv:Body")
                        .contains("HeaderPartRequest")
                    blockCounts.add(soapElementCount(request.body.toStringLiteral(), "", "ClientHeader"))
                    return stub.client.execute(request)
                }
            })
        }

        assertThat(result.success()).withFailMessage(result.report()).isTrue()
        assertThat(blockCounts).containsExactlyInAnyOrder(0, 1)
    }

    @Test
    fun `wsdl stub response matches soap request with headers out of wsdl order`() {
        val feature = parseContractFileToFeature(File("src/test/resources/wsdl/state_machine/multiple_header_parts.wsdl"))
        val request = HttpRequest(
            method = "POST",
            path = "/multiple-header-parts",
            headers = mapOf(
                CONTENT_TYPE to ContentType.Text.Xml.toString(),
                "SOAPAction" to "\"/multiple-header-parts/operation\""
            ),
            body = parsedValue(
                """
                <soapenv:Envelope xmlns:soapenv="http://schemas.xmlsoap.org/soap/envelope/" xmlns:tns="http://specmatic.io/multiple-header-parts" xmlns:mh="http://specmatic.io/multiple-header-parts/headers">
                    <soapenv:Header>
                        <mh:TraceHeader>trace-123</mh:TraceHeader>
                        <mh:ClientHeader>client-123</mh:ClientHeader>
                    </soapenv:Header>
                    <soapenv:Body>
                        <tns:MultipleHeaderRequest>hello</tns:MultipleHeaderRequest>
                    </soapenv:Body>
                </soapenv:Envelope>
                """.trimIndent()
            )
        )

        val stubResponse = feature.stubResponse(request)

        assertThat(stubResponse.second.success()).withFailMessage(stubResponse.second.report()).isTrue()

        val response = stubResponse.first!!.build(RequestContext(request))!!

        assertThat(response.status).isEqualTo(200)
        assertThat(response.headers[SPECMATIC_RESULT_HEADER]).isEqualTo("success")
    }

    @Test
    fun `contract test for wsdl element backed header parts supports response soap header`() {
        val feature = parseContractFileToFeature(File("src/test/resources/wsdl/state_machine/response_header_part.wsdl"))
        val responseWithSoapHeader = HttpResponse(
            200,
            body = parsedValue(
                """
                <soapenv:Envelope xmlns:soapenv="http://schemas.xmlsoap.org/soap/envelope/" xmlns:xsd="http://www.w3.org/2001/XMLSchema" xmlns:tns="http://specmatic.io/response-header-part" xmlns:rh="http://specmatic.io/response-header-part/headers">
                    <soapenv:Header>
                        <rh:ResponseHeader>
                            <rh:Headers>tracking-id</rh:Headers>
                        </rh:ResponseHeader>
                    </soapenv:Header>
                    <soapenv:Body>
                        <tns:HeaderPartResponse>done</tns:HeaderPartResponse>
                    </soapenv:Body>
                </soapenv:Envelope>
                """.trimIndent()
            )
        )

        val blockCounts = mutableListOf<Int>()
        val result = feature.executeTests(object : TestExecutor {
            override fun execute(request: HttpRequest): HttpResponse {
                assertThat(request.path).isEqualTo("/response-header-part")
                assertThat(request.body.toStringLiteral())
                    .contains("soapenv:Body")
                    .contains("HeaderPartRequest")
                blockCounts.add(soapElementCount(request.body.toStringLiteral(), "http://specmatic.io/response-header-part/headers", "ClientHeader"))
                return responseWithSoapHeader
            }
        })

        assertThat(result.success()).withFailMessage(result.report()).isTrue()
        assertThat(blockCounts).containsExactlyInAnyOrder(0, 1)
    }

    @Test
    fun `contract test fails when mandatory wsdl response soap header is missing`() {
        val wsdl = File("src/test/resources/wsdl/state_machine/response_header_part.wsdl").readText().replace(
            """<wsdl:port name="ResponseHeaderPartPort" binding="tns:ResponseHeaderPartBinding">""",
            """<wsdl:port name="ResponseHeaderPartPort" binding="tns:ResponseHeaderPartBinding">${profileClaim()}"""
        )
        val feature = wsdlContentToFeature(wsdl, "required-response-header.wsdl")
        val responseWithoutSoapHeader = HttpResponse(
            200,
            body = parsedValue(
                """
                <soapenv:Envelope xmlns:soapenv="http://schemas.xmlsoap.org/soap/envelope/" xmlns:xsd="http://www.w3.org/2001/XMLSchema" xmlns:tns="http://specmatic.io/response-header-part">
                    <soapenv:Body>
                        <tns:HeaderPartResponse>done</tns:HeaderPartResponse>
                    </soapenv:Body>
                </soapenv:Envelope>
                """.trimIndent()
            )
        )

        val result = feature.executeTests(object : TestExecutor {
            override fun execute(request: HttpRequest): HttpResponse {
                return responseWithoutSoapHeader
            }
        })

        assertThat(result.success()).isFalse()
        assertThat(result.failureCount).isEqualTo(1)
    }

    private fun scalarRequestBranch(body: String): String {
        return when {
            "CustomerNumber" in body -> "customerNumber"
            "LoginId" in body -> "loginId"
            else -> error("No scalar choice branch found in request body: $body")
        }
    }

    private fun complexRequestBranch(body: String): String {
        return when {
            "CustomerByPermId" in body -> "customerByPermId"
            "CustomerByLogin" in body -> "customerByLogin"
            else -> error("No complex choice branch found in request body: $body")
        }
    }

    private fun selectedBranch(body: String, branches: List<String>): String {
        return branches.singleOrNull { it in body }
            ?: error("Expected exactly one of $branches in request body: $body")
    }

    private fun selectedOptionalBranch(body: String, branches: List<String>): String {
        return branches.singleOrNull { it in body } ?: "omitted"
    }

    private fun customerChoiceSchema(vararg branchNames: String): String {
        return branchNames.joinToString(
            separator = "\n",
            prefix = "<xsd:choice>\n",
            postfix = "\n</xsd:choice>",
        ) { branchName ->
            """<xsd:element name="$branchName" type="xsd:string"/>"""
        }
    }
}
