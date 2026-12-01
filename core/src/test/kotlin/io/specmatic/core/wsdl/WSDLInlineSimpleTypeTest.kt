package io.specmatic.core.wsdl

import io.specmatic.core.CONTENT_TYPE
import io.specmatic.core.Feature
import io.specmatic.core.HttpRequest
import io.specmatic.core.HttpResponse
import io.specmatic.core.Scenario
import io.specmatic.core.backwardCompatibilityRecords
import io.specmatic.core.parseContractFileToFeature
import io.specmatic.core.pattern.ContractException
import io.specmatic.core.value.StringValue
import io.specmatic.stub.HttpStub
import io.specmatic.test.TestExecutor
import io.specmatic.testPort
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.Arguments
import org.junit.jupiter.params.provider.CsvSource
import org.junit.jupiter.params.provider.EnumSource
import org.junit.jupiter.params.provider.MethodSource
import org.w3c.dom.Element
import java.io.File
import java.io.StringReader
import javax.xml.XMLConstants
import javax.xml.parsers.DocumentBuilderFactory
import javax.xml.transform.dom.DOMSource
import javax.xml.transform.stream.StreamSource
import javax.xml.validation.SchemaFactory
import org.xml.sax.InputSource

class WSDLInlineSimpleTypeTest {
    @TempDir
    lateinit var directory: File

    @ParameterizedTest(name = "{0}, {1}")
    @MethodSource("inlineTypes")
    fun `inline simple types generate schema-valid SOAP messages`(placement: Placement, restriction: Restriction) {
        val schema = schema(
            declaration("Request", placement, restriction.definition),
            declaration("Response", placement, restriction.definition),
        )
        val feature = load(schema)
        val request = feature.scenarios.single().generateHttpRequest()

        assertThat(request.method).isEqualTo("POST")
        assertThat(request.path).isEqualTo("/inline")
        assertSchemaValidPayload(request.body.toStringLiteral(), schema, "Request", placement)

        HttpStub(feature, port = testPort()).use { stub ->
            val response = stub.client.execute(request)
            assertThat(response.status).isEqualTo(200)
            assertSchemaValidPayload(response.body.toStringLiteral(), schema, "Response", placement)
        }
    }

    @ParameterizedTest(name = "{0}, {1}")
    @MethodSource("inlineTypes")
    fun `mock validates inline simple type request values`(placement: Placement, restriction: Restriction) {
        val feature = load(schema(declaration("Request", placement, restriction.definition), control("Response")))

        HttpStub(feature, port = testPort()).use { stub ->
            restriction.validValues.forEach { value ->
                val response = stub.client.execute(request(soap("Request", placement, value)))
                assertThat(response.status).withFailMessage(response.body.toStringLiteral()).isEqualTo(200)
            }
            restriction.invalidValues.forEach { value ->
                val response = stub.client.execute(request(soap("Request", placement, value)))
                assertThat(response.status).withFailMessage("Accepted invalid value $value").isEqualTo(400)
                assertThat(response.body.toStringLiteral()).contains("Request", value)
            }
        }
    }

    @ParameterizedTest(name = "{0}, {1}")
    @MethodSource("inlineTypes")
    fun `contract tests validate inline simple type response values`(placement: Placement, restriction: Restriction) {
        val feature = load(schema(control("Request"), declaration("Response", placement, restriction.definition)))

        restriction.validValues.forEach { value ->
            val results = feature.executeTests(provider(soap("Response", placement, value)))
            assertThat(results.success()).withFailMessage(results.report()).isTrue()
        }
        restriction.invalidValues.forEach { value ->
            val results = feature.executeTests(provider(soap("Response", placement, value)))
            assertThat(results.success()).withFailMessage("Accepted invalid response value $value").isFalse()
            assertThat(results.report()).contains("RESPONSE", "Response", value)
        }
    }

    @ParameterizedTest
    @EnumSource(Placement::class)
    fun `unsupported inline list types remain rejected`(placement: Placement) {
        listOf("<xs:list itemType=\"xs:string\"/>").forEach { body ->
            assertThrows<ContractException> {
                load(schema(declaration("Request", placement, "<xs:simpleType>$body</xs:simpleType>"), control("Response")))
            }
        }
    }

    @ParameterizedTest
    @EnumSource(Placement::class)
    fun `unsatisfiable inherited enumeration fails during contract loading`(placement: Placement) {
        val definition = Restriction.ENUMERATION.definition.replace("value=\"4\"", "value=\"3\"")
        val failure = assertThrows<ContractException> {
            load(schema(declaration("Request", placement, definition), control("Response")))
        }

        val declaration = if (placement == Placement.GLOBAL) "Request" else "code"
        assertThat(failure.report()).contains("name=\"$declaration\"", "No enumerated values", "maxLength=3")
    }

    @ParameterizedTest
    @EnumSource(Placement::class)
    fun `deferred inline union member forms fail during contract loading`(placement: Placement) {
        mapOf("list" to """<xs:list itemType="xs:string"/>""",
            "union" to """<xs:union memberTypes="xs:int xs:string"/>""").forEach { (form, member) ->
            val definition = """<xs:simpleType><xs:union memberTypes="xs:boolean">
                <xs:simpleType>$member</xs:simpleType>
            </xs:union></xs:simpleType>"""
            val failure = assertThrows<ContractException> {
                load(schema(declaration("Request", placement, definition), control("Response")))
            }
            assertThat(failure.report()).contains("XSD union", "inline member 1", "unsupported XSD form '$form'")
        }
    }

    @ParameterizedTest
    @EnumSource(Placement::class)
    fun `anonymous union declarations keep independent restrictions and show positional errors`(placement: Placement) {
        val requestType = Restriction.INLINE_MEMBERS_UNION.definition
        val responseType = requestType.replace("[A-Z]", "[0-9]")
        val feature = load(schema(declaration("Request", placement, requestType), declaration("Response", placement, responseType)))

        HttpStub(feature, port = testPort()).use { stub ->
            val rejected = stub.client.execute(request(soap("Request", placement, "12")))
            assertThat(rejected.status).isEqualTo(400)
            assertThat(rejected.body.toStringLiteral()).contains("inline member 1")
            val accepted = stub.client.execute(request(soap("Request", placement, "AB")))
            assertThat(accepted.status).isEqualTo(200)
            assertSchemaValidPayload(accepted.body.toStringLiteral(), schema(
                declaration("Request", placement, requestType), declaration("Response", placement, responseType)
            ), "Response", placement)
        }
    }

    @ParameterizedTest
    @CsvSource(
        "xs:int,2.0,is invalid for xs:int",
        "xs:positiveInteger,0,number >= 1",
        "xs:float,INF,is non-finite",
        "xs:float,1e40,is non-finite",
        "xs:double,NaN,is non-finite",
        "tns:DecimalBase,3,outside the inherited enumeration",
    )
    fun `invalid declared members fail WSDL loading even with another valid member`(base: String, value: String, reason: String) {
        val definition = """<xs:simpleType><xs:restriction base="$base">
            <xs:enumeration value="01"/><xs:enumeration value="$value"/>
        </xs:restriction></xs:simpleType>"""
        val failure = assertThrows<ContractException> {
            load(schema(declaration("Request", Placement.GLOBAL, definition), control("Response")))
        }
        assertThat(failure.report()).contains("Invalid XSD enumeration member '$value'", base, "Request", reason)
    }

    @Test
    fun `numeric enum contract test variants use first spelling for each distinct value`() {
        val definition = """<xs:simpleType><xs:restriction base="xs:decimal">
            <xs:enumeration value="1.00"/><xs:enumeration value="01"/><xs:enumeration value="2"/>
        </xs:restriction></xs:simpleType>"""
        val feature = load(schema(declaration("Request", Placement.GLOBAL, definition), control("Response")))
        val generatedBodies = mutableListOf<String>()
        val executor = object : TestExecutor {
            override fun execute(request: HttpRequest): HttpResponse {
                generatedBodies.add(request.body.toStringLiteral())
                return provider(soap("Response", Placement.GLOBAL, "OK")).execute(request)
            }
        }
        val result = feature.executeTests(executor)
        assertThat(result.success()).withFailMessage(result.report()).isTrue()
        assertThat(generatedBodies).hasSize(2)
        assertThat(generatedBodies.count { it.contains(">1.00<") }).isEqualTo(1)
        assertThat(generatedBodies.count { it.contains(">2<") }).isEqualTo(1)
    }

    @Test
    fun `SOAP response compatibility compares same-base numeric enums by value`() {
        fun scenario(type: String, vararg values: String): Scenario {
            val literals = values.joinToString("") { """<xs:enumeration value="$it"/>""" }
            val definition = """<xs:simpleType><xs:restriction base="xs:$type">$literals</xs:restriction></xs:simpleType>"""
            return load(schema(control("Request"), declaration("Response", Placement.GLOBAL, definition))).scenarios.single()
        }

        val wider = scenario("decimal", "1.00", "2")
        val narrower = scenario("decimal", "01")
        val integer = scenario("int", "01")
        assertThat(wider.httpResponsePattern.encompasses(narrower.httpResponsePattern, wider.resolver, narrower.resolver).isSuccess()).isTrue()
        assertThat(narrower.httpResponsePattern.encompasses(wider.httpResponsePattern, narrower.resolver, wider.resolver).isSuccess()).isFalse()
        val crossBase = narrower.httpResponsePattern.encompasses(integer.httpResponsePattern, narrower.resolver, integer.resolver)
        assertThat(crossBase.reportString()).contains("Compatibility could not be established", "xs:decimal", "xs:int", "requires the same XSD base type")
    }

    @ParameterizedTest
    @EnumSource(Placement::class)
    fun `backward compatibility allows narrowing a numeric response to an enumeration`(placement: Placement) {
        val older = load(schema(control("Request"), declaration("Response", placement, numericRestriction("decimal"))))
        val newer = load(schema(control("Request"), declaration("Response", placement, numericRestriction("decimal", "1.00", "2"))))

        val results = backwardCompatibilityRecords(older, newer).first
        assertThat(results.success()).withFailMessage(results.report()).isTrue()
    }

    @ParameterizedTest
    @EnumSource(Placement::class)
    fun `backward compatibility reports different request enumeration bases even when the generated value matches`(placement: Placement) {
        val older = load(schema(declaration("Request", placement, numericRestriction("int", "1")), control("Response")))
        val newer = load(schema(declaration("Request", placement, numericRestriction("positiveInteger", "1")), control("Response")))

        val results = backwardCompatibilityRecords(older, newer).first
        assertThat(results.success()).isFalse()
        assertThat(results.report()).contains("REQUEST.BODY", "xs:int", "xs:positiveInteger", "requires the same XSD base type")
    }

    @Test
    fun `backward compatibility reports cross-base request enums inside a union`() {
        fun contract(base: String): Feature {
            val union = """<xs:simpleType><xs:union memberTypes="xs:boolean">
                ${numericRestriction(base, "2")}
            </xs:union></xs:simpleType>"""
            return load(schema(declaration("Request", Placement.NESTED, union), control("Response")))
        }

        val results = backwardCompatibilityRecords(contract("int"), contract("positiveInteger")).first
        assertThat(results.success()).isFalse()
        assertThat(results.report()).contains("REQUEST.BODY", "xs:int", "xs:positiveInteger", "requires the same XSD base type")
    }

    private fun numericRestriction(base: String, vararg members: String): String {
        val facets = members.joinToString("") { """<xs:enumeration value="$it"/>""" }
        return """<xs:simpleType><xs:restriction base="xs:$base">$facets</xs:restriction></xs:simpleType>"""
    }

    private fun load(schema: String): Feature {
        val file = directory.resolve("inline.wsdl").apply { writeText(wsdl(schema)) }
        return parseContractFileToFeature(file)
    }

    private fun provider(body: String): TestExecutor = object : TestExecutor {
        override fun execute(request: HttpRequest): HttpResponse =
            HttpResponse(status = 200, headers = mapOf(CONTENT_TYPE to "text/xml"), body = StringValue(body))
    }

    private fun request(body: String): HttpRequest = HttpRequest(
        method = "POST",
        path = "/inline",
        headers = mapOf(CONTENT_TYPE to "text/xml", "SOAPAction" to "\"/inline/submit\""),
        body = StringValue(body),
    )

    private fun assertSchemaValidPayload(body: String, schema: String, name: String, placement: Placement) {
        val factory = DocumentBuilderFactory.newInstance().apply { isNamespaceAware = true }
        val document = factory.newDocumentBuilder().parse(InputSource(StringReader(body)))
        val soapBody = document.getElementsByTagNameNS(SOAP_NAMESPACE, "Body").item(0)
        val payload = (0 until soapBody.childNodes.length)
            .map { soapBody.childNodes.item(it) }.filterIsInstance<Element>().single()

        assertThat(payload.localName).isEqualTo(name)
        assertThat(payload.namespaceURI).isEqualTo(NAMESPACE)
        if (placement == Placement.NESTED) {
            val code = payload.getElementsByTagNameNS(NAMESPACE, "code")
            assertThat(code.length).isEqualTo(1)
        }
        SchemaFactory.newInstance(XMLConstants.W3C_XML_SCHEMA_NS_URI)
            .newSchema(StreamSource(StringReader(schema)))
            .newValidator().validate(DOMSource(payload))
    }

    enum class Placement { NESTED, GLOBAL }

    enum class Restriction(val definition: String, val validValues: List<String>, val invalidValues: List<String>) {
        TOKEN(
            """<xs:simpleType><xs:restriction base="xs:token">
                <xs:minLength value="2"/><xs:maxLength value="4"/><xs:pattern value="[A-Z]+"/>
            </xs:restriction></xs:simpleType>""",
            listOf("AB", "ABCD"), listOf("A", "ABCDE", "12"),
        ),
        NAMED_BASE(
            """<xs:simpleType><xs:restriction base="tns:CodeBase">
                <xs:maxLength value="4"/><xs:pattern value="[A-Z]+"/>
            </xs:restriction></xs:simpleType>""",
            listOf("AB", "ABCD"), listOf("A", "ABCDE", "12"),
        ),
        REFERENCED_UNION(
            """<xs:simpleType><xs:union memberTypes="xs:boolean tns:CodeBase"/></xs:simpleType>""",
            listOf("true", "AB"), listOf("!", "1234567"),
        ),
        INLINE_MEMBERS_UNION(
            """<xs:simpleType><xs:union><xs:simpleType>
                <xs:restriction base="xs:string"><xs:pattern value="[A-Z]{2}"/></xs:restriction>
            </xs:simpleType></xs:union></xs:simpleType>""",
            listOf("AB"), listOf("true", "abc"),
        ),
        MIXED_UNION(
            """<xs:simpleType><xs:union memberTypes="xs:boolean"><xs:simpleType>
                <xs:restriction base="xs:string"><xs:pattern value="[A-Z]{2}"/></xs:restriction>
            </xs:simpleType></xs:union></xs:simpleType>""",
            listOf("true", "AB"), listOf("abc", "123"),
        ),
        EXACT_LENGTH(
            """<xs:simpleType><xs:restriction base="tns:CodeBase"><xs:length value="3"/></xs:restriction></xs:simpleType>""",
            listOf("ABC"), listOf("AB", "ABCD"),
        ),
        ZERO_LENGTH(
            """<xs:simpleType><xs:restriction base="xs:string"><xs:length value="0"/></xs:restriction></xs:simpleType>""",
            listOf(""), listOf("A"),
        ),
        ENUMERATION(
            """<xs:simpleType><xs:restriction base="tns:Mode">
                <xs:maxLength value="4"/>
            </xs:restriction></xs:simpleType>""",
            listOf("AUTO"), listOf("MANUAL", "TEST"),
        ),
        INTEGER_ENUMERATION(
            """<xs:simpleType><xs:restriction base="xs:int">
                <xs:enumeration value="1"/><xs:enumeration value="2"/>
            </xs:restriction></xs:simpleType>""",
            listOf("01", "2", "<![CDATA[01]]>"), listOf("1.0", "3", ""),
        ),
        DECIMAL_ENUMERATION(
            """<xs:simpleType><xs:restriction base="xs:decimal">
                <xs:enumeration value="1.00"/><xs:enumeration value="01"/>
            </xs:restriction></xs:simpleType>""",
            listOf("01", "1.000"), listOf("1e0", "2"),
        ),
        FLOAT_ENUMERATION(
            """<xs:simpleType><xs:restriction base="xs:float">
                <xs:enumeration value="16777216"/>
            </xs:restriction></xs:simpleType>""",
            listOf("16777217", "1.6777216e7"), listOf("16777218", "INF"),
        ),
        DOUBLE_ENUMERATION(
            """<xs:simpleType><xs:restriction base="xs:double">
                <xs:enumeration value="16777216"/>
            </xs:restriction></xs:simpleType>""",
            listOf("16777216.0", "1.6777216e7"), listOf("16777217", "NaN"),
        ),
        NUMERIC_UNION_MEMBER(
            """<xs:simpleType><xs:union memberTypes="xs:boolean">
                <xs:simpleType><xs:restriction base="xs:decimal"><xs:enumeration value="2.00"/></xs:restriction></xs:simpleType>
            </xs:union></xs:simpleType>""",
            listOf("true", "02", "<![CDATA[02]]>"), listOf("3", "2e0"),
        ),
        INHERITED_DECIMAL_ENUMERATION(
            """<xs:simpleType><xs:restriction base="tns:DecimalBase">
                <xs:enumeration value="01"/>
            </xs:restriction></xs:simpleType>""",
            listOf("1.00"), listOf("2", "3"),
        ),
        INHERITED_DECIMAL_WITHOUT_NEW_ENUMERATION(
            """<xs:simpleType><xs:restriction base="tns:DecimalBase"/></xs:simpleType>""",
            listOf("01", "2"), listOf("3"),
        ),
        TOKEN_ENUMERATION(
            """<xs:simpleType><xs:restriction base="xs:token">
                <xs:enumeration value="AUTO MODE"/>
            </xs:restriction></xs:simpleType>""",
            listOf("AUTO MODE", " AUTO  MODE "), listOf("AUTO", "AUTO OTHER"),
        ),
        XML_TEXT_ENUMERATION(
            """<xs:simpleType><xs:restriction base="xs:string">
                <xs:enumeration value="A&amp;B&#13;C"/>
            </xs:restriction></xs:simpleType>""",
            listOf("A&amp;B&#13;C"), listOf("AB"),
        ),
        UNICODE_ENUMERATION(
            """<xs:simpleType><xs:restriction base="xs:string">
                <xs:maxLength value="2"/><xs:enumeration value="🦉"/>
            </xs:restriction></xs:simpleType>""",
            listOf("🦉"), listOf("X", "🦉X"),
        ),
        ENUMERATED_UNION_MEMBER(
            """<xs:simpleType><xs:union memberTypes="xs:boolean">
                <xs:simpleType><xs:restriction base="xs:string"><xs:enumeration value="AUTO"/></xs:restriction></xs:simpleType>
            </xs:union></xs:simpleType>""",
            listOf("true", "AUTO"), listOf("MANUAL"),
        ),
        REGEX_GROUP(
            """<xs:simpleType><xs:restriction base="xs:string">
                <xs:pattern value="AB(C|D)"/>
            </xs:restriction></xs:simpleType>""",
            listOf("ABC", "ABD"), listOf("AB", "ABX"),
        ),
        REGEX_LITERAL(
            """<xs:simpleType><xs:restriction base="xs:string">
                <xs:pattern value="AB\)"/>
            </xs:restriction></xs:simpleType>""",
            listOf("AB)"), listOf("AB", "ABX"),
        ),
        NUMBER(
            """<xs:simpleType><xs:restriction base="xs:int"/></xs:simpleType>""",
            listOf("42"), listOf("not-a-number"),
        ),
    }

    companion object {
        private const val NAMESPACE = "http://example.com/inline-types"
        private const val SOAP_NAMESPACE = "http://schemas.xmlsoap.org/soap/envelope/"

        @JvmStatic
        fun inlineTypes(): List<Arguments> = Placement.entries.flatMap { placement ->
            Restriction.entries.map { restriction -> Arguments.of(placement, restriction) }
        }

        private fun control(name: String): String = """<xs:element name="$name" type="xs:string"/>"""

        private fun declaration(name: String, placement: Placement, definition: String): String = when (placement) {
            Placement.GLOBAL -> """<xs:element name="$name">$definition</xs:element>"""
            Placement.NESTED -> """<xs:element name="$name"><xs:complexType><xs:sequence>
                <xs:element name="code">$definition</xs:element>
            </xs:sequence></xs:complexType></xs:element>"""
        }

        private fun soap(name: String, placement: Placement, value: String): String {
            val content = when (placement) {
                Placement.GLOBAL -> value
                Placement.NESTED -> "<tns:code>$value</tns:code>"
            }
            return """<soap:Envelope xmlns:soap="$SOAP_NAMESPACE" xmlns:tns="$NAMESPACE">
                <soap:Body><tns:$name>$content</tns:$name></soap:Body>
            </soap:Envelope>"""
        }

        private fun schema(request: String, response: String): String = """
            <xs:schema xmlns:xs="http://www.w3.org/2001/XMLSchema" xmlns:tns="$NAMESPACE"
                       targetNamespace="$NAMESPACE" elementFormDefault="qualified">
                <xs:simpleType name="CodeBase"><xs:restriction base="xs:token">
                    <xs:minLength value="2"/><xs:maxLength value="6"/>
                </xs:restriction></xs:simpleType>
                <xs:simpleType name="Mode"><xs:restriction base="xs:string">
                    <xs:enumeration value="AUTO"/><xs:enumeration value="MANUAL"/>
                </xs:restriction></xs:simpleType>
                <xs:simpleType name="DecimalBase"><xs:restriction base="xs:decimal">
                    <xs:enumeration value="1.00"/><xs:enumeration value="2"/>
                </xs:restriction></xs:simpleType>
                $request
                $response
            </xs:schema>
        """.trimIndent()

        private fun wsdl(schema: String): String = """
            <wsdl:definitions xmlns:wsdl="http://schemas.xmlsoap.org/wsdl/"
                              xmlns:soap="http://schemas.xmlsoap.org/wsdl/soap/"
                              xmlns:tns="$NAMESPACE" targetNamespace="$NAMESPACE">
                <wsdl:types>$schema</wsdl:types>
                <wsdl:message name="Input"><wsdl:part name="body" element="tns:Request"/></wsdl:message>
                <wsdl:message name="Output"><wsdl:part name="body" element="tns:Response"/></wsdl:message>
                <wsdl:portType name="Port"><wsdl:operation name="submit">
                    <wsdl:input message="tns:Input"/><wsdl:output message="tns:Output"/>
                </wsdl:operation></wsdl:portType>
                <wsdl:binding name="Binding" type="tns:Port">
                    <soap:binding transport="http://schemas.xmlsoap.org/soap/http"/>
                    <wsdl:operation name="submit"><soap:operation soapAction="/inline/submit"/>
                        <wsdl:input><soap:body use="literal"/></wsdl:input>
                        <wsdl:output><soap:body use="literal"/></wsdl:output>
                    </wsdl:operation>
                </wsdl:binding>
                <wsdl:service name="InlineTypes"><wsdl:port name="Port" binding="tns:Binding">
                    <soap:address location="http://localhost:9000/inline"/>
                </wsdl:port></wsdl:service>
            </wsdl:definitions>
        """.trimIndent()
    }
}
