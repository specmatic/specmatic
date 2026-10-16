package io.specmatic.test

import io.specmatic.core.HttpResponse
import io.specmatic.core.NoBodyValue
import io.specmatic.core.Result
import io.specmatic.core.ResiliencyTestSuite
import io.specmatic.core.Scenario
import io.specmatic.core.SPECMATIC_STUB_DICTIONARY
import io.specmatic.core.SpecmaticConfigV1V2Common
import io.specmatic.core.config.SpecmaticConfigVersion
import io.specmatic.core.config.v3.RefOrValue
import io.specmatic.core.config.v3.SpecmaticConfigV3
import io.specmatic.core.config.v3.components.runOptions.OpenApiTestConfig
import io.specmatic.core.config.v3.components.runOptions.TestRunOptions
import io.specmatic.core.config.v3.components.services.CommonServiceConfig
import io.specmatic.core.config.v3.components.services.TestServiceConfig
import io.specmatic.core.config.v3.components.settings.TestSettings
import io.specmatic.core.config.v2.ContractConfig
import io.specmatic.core.config.v2.SpecExecutionConfig
import io.specmatic.core.config.v2.SpecmaticConfigV2
import io.specmatic.core.config.v3.Data
import io.specmatic.core.config.v3.components.Dictionary
import io.specmatic.core.config.v3.components.services.Definition
import io.specmatic.core.config.v3.components.services.SpecificationDefinition
import io.specmatic.core.config.v3.components.sources.SourceV3
import io.specmatic.core.filters.ScenarioMetadataFilter
import io.specmatic.core.log.AgentConsoleLogger
import io.specmatic.core.log.httpDumpLog
import io.specmatic.core.log.logger
import io.specmatic.core.utilities.yamlMapper
import io.specmatic.core.pattern.ContractException
import io.specmatic.core.utilities.Decision
import io.specmatic.core.utilities.Flags
import io.specmatic.license.core.SpecmaticProtocol
import io.specmatic.reporter.ctrf.model.CtrfOperationMetrics
import io.specmatic.reporter.model.OpenAPIOperation
import io.specmatic.reporter.model.SpecType
import io.specmatic.reporter.model.TestResult
import io.specmatic.test.SpecmaticJUnitSupport.Companion.HOST
import io.specmatic.test.SpecmaticJUnitSupport.Companion.PORT
import io.specmatic.test.SpecmaticJUnitSupport.Companion.PROTOCOL
import io.specmatic.test.SpecmaticJUnitSupport.Companion.TEST_BASE_URL
import io.specmatic.test.SpecmaticJUnitSupport.Companion.httpClientLog
import io.specmatic.test.listeners.ContractExecutionListener
import io.specmatic.test.reports.TestReportListener
import io.specmatic.test.reports.coverage.Endpoint
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatCode
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Nested
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertDoesNotThrow
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.Arguments
import org.junit.jupiter.params.provider.MethodSource
import org.junit.jupiter.params.provider.ValueSource
import org.junit.platform.launcher.TestExecutionListener
import org.opentest4j.TestAbortedException
import io.specmatic.core.pattern.parsedJsonValue
import io.specmatic.test.utils.MockHttpServer
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.PrintStream
import java.net.ServerSocket
import java.util.*

class SpecmaticJunitSupportTest {
    companion object {
        val initialPropertyKeys = System.getProperties().mapKeys { it.key.toString() }.keys

        @JvmStatic
        fun missingSpecConfigTemplates(): List<String> =
            listOf(
                """
                version: 3
                systemUnderTest:
                  service:
                    definitions:
                      - definition:
                          source:
                            filesystem:
                              directory: %s
                          specs:
                            - missing.yaml
                """.trimIndent(),
                """
                version: 2
                contracts:
                  - filesystem:
                      directory: %s
                    provides:
                      - missing.yaml
                """.trimIndent()
            )

        @JvmStatic
        fun gitSpecCases(): List<Arguments> =
            listOf(
                Arguments.of("missing.yaml", false, true),
                Arguments.of("existing.yaml", true, false)
            )

        @JvmStatic
        fun swaggerUiFallbackBaseUrlCases(): List<Arguments> =
            listOf(
                Arguments.of("http://override.example", "http://config.example", "http://spec.example", "http://override.example"),
                Arguments.of(null, "http://config.example", "http://spec.example", "http://config.example"),
                Arguments.of(null, null, "http://spec.example", "http://spec.example")
            )

    }

    @Test
    fun `httpClientLog uses httpDumpLog`() {
        assertThat(httpClientLog()).isSameAs(httpDumpLog)
    }

    @Test
    fun `agentMode suppresses HttpClient traffic dumps when running contract tests`(@TempDir tempDir: File) {
        MockHttpServer().use { server ->
            server.on("/orders", "GET") {
                respond(HttpResponse(status = 200, body = NoBodyValue))
            }
            server.serveSwagger("/orders")

            val specFile = writeOpenApiSpec(tempDir, "orders.yaml")
            SpecmaticJUnitSupport.settingsStaging.set(
                ContractTestSettings(
                    contractPaths = specFile.canonicalPath,
                    testBaseURL = server.baseUrl,
                    agentMode = true,
                )
            )

            try {
                val originalOut = System.out
                val outputStream = ByteArrayOutputStream()
                System.setOut(PrintStream(outputStream))
                try {
                    SpecmaticJUnitSupport().contractTest().forEach { dynamicTest ->
                        runCatching { dynamicTest.executable.execute() }
                    }
                } finally {
                    System.out.flush()
                    System.setOut(originalOut)
                }

                val output = outputStream.toString()
                assertThat(output).doesNotContain("Request to ${server.baseUrl}")
                assertThat(output).doesNotContain("Request to http://")
            } finally {
                SpecmaticJUnitSupport.settingsStaging.remove()
                unwrapAgentConsoleLogger()
            }
        }
    }

    @Nested
    inner class SupportingInterfaces {
        @Test
        fun `contractTest runs OpenAPI scenarios only from non supporting interfaces`(@TempDir tempDir: File) {
            val regularSpec = tempDir.resolve("regular.yaml").apply {
                writeText(openApiSpec("Regular API", "/regular", "regular"))
            }

            tempDir.resolve("supporting.yaml").writeText(openApiSpec("Supporting API", "/supporting", "supporting"))
            val configFile = writeConfig(
                tempDir,
                SpecificationDefinition.Specification(path = regularSpec.name),
                SpecificationDefinition.Specification(path = "supporting.yaml", supportingInterface = true),
            )

            MockHttpServer().use { server ->
                var regularRequests = 0
                server.on("/regular", "GET") {
                    regularRequests++
                    respond(HttpResponse(status = 200, body = parsedJsonValue("""{"value":"regular"}""")))
                }

                val settings = ContractTestSettings(generative = false, testBaseURL = server.baseUrl, configFile = configFile.canonicalPath)
                withContractTestSettings(settings) {
                    val tests = SpecmaticJUnitSupport().contractTest().toList()
                    assertThat(tests.map { it.displayName })
                        .hasSize(1)
                        .allSatisfy { assertThat(it).contains("GET /regular").doesNotContain("/supporting") }

                    tests.single().executable.execute()
                    assertThat(regularRequests).isEqualTo(1)
                }
            }
        }

        @Test
        fun `contractTest reports supporting interfaces when no runnable OpenAPI contracts exist`(@TempDir tempDir: File) {
            tempDir.resolve("supporting.yaml").writeText(openApiSpec("Supporting API", "/supporting", "supporting"))
            val configFile = writeConfig(
                tempDir,
                SpecificationDefinition.Specification(path = "supporting.yaml", supportingInterface = true),
            )

            withContractTestSettings(ContractTestSettings(configFile = configFile.canonicalPath)) {
                val tests = SpecmaticJUnitSupport().contractTest().toList()
                assertThat(tests).hasSize(1)

                val error = assertThrows<AssertionError> { tests.single().executable.execute() }
                assertThat(error.message).isEqualTo(
                    """
                    No runnable contracts were found.
                    Every configured openapi contract has supportingInterface set to true.
                    Set supportingInterface to false for at least one contract to run it as a standalone test.
                    Supporting contracts:
                      - ${tempDir.resolve("supporting.yaml").canonicalPath}
                    """.trimIndent()
                )
            }
        }

        @Test
        fun `contractTest runs a directly selected supporting interface`(@TempDir tempDir: File) {
            val supportingSpec = tempDir.resolve("supporting.yaml").apply {
                writeText(openApiSpec("Supporting API", "/supporting", "supporting"))
            }

            val configFile = writeConfig(
                tempDir,
                SpecificationDefinition.Specification(path = supportingSpec.name, supportingInterface = true),
            )

            MockHttpServer().use { server ->
                var supportingRequests = 0
                server.on("/supporting", "GET") {
                    supportingRequests++
                    respond(HttpResponse(status = 200, body = parsedJsonValue("""{"value":"supporting"}""")))
                }

                withContractTestSettings(
                    ContractTestSettings(
                        generative = false,
                        testBaseURL = server.baseUrl,
                        configFile = configFile.canonicalPath,
                        contractPaths = supportingSpec.canonicalPath,
                    )
                ) {
                    val tests = SpecmaticJUnitSupport().contractTest().toList()
                    assertThat(tests.map { it.displayName })
                        .hasSize(1)
                        .allSatisfy { assertThat(it).contains("GET /supporting") }

                    tests.single().executable.execute()
                    assertThat(supportingRequests).isEqualTo(1)
                }
            }
        }

        private fun writeConfig(tempDir: File, vararg specs: SpecificationDefinition.Specification): File {
            val source = SourceV3(
                git = null,
                web = null,
                fileSystem = SourceV3.FileSystem(directory = tempDir.canonicalPath),
            )

            val definition = Definition(
                Definition.Value(
                    source = RefOrValue.Value(source),
                    specs = specs.map(SpecificationDefinition::ObjectValue),
                )
            )

            val service = CommonServiceConfig<TestRunOptions, TestSettings>(definitions = listOf(definition))
            val config = SpecmaticConfigV3(
                version = SpecmaticConfigVersion.VERSION_3,
                systemUnderTest = TestServiceConfig(RefOrValue.Value(service)),
            )

            return tempDir.resolve("specmatic.yaml").apply {
                writeText(yamlMapper.writeValueAsString(config))
            }
        }

        private fun withContractTestSettings(settings: ContractTestSettings, block: () -> Unit) {
            SpecmaticJUnitSupport.settingsStaging.set(settings)
            try {
                block()
            } finally {
                SpecmaticJUnitSupport.settingsStaging.remove()
            }
        }
    }

    private fun openApiSpec(title: String, path: String, value: String) =
    """
    openapi: 3.0.3
    info:
      title: $title
      version: 1.0.0
    paths:
      $path:
        get:
          responses:
            '200':
              description: OK
              content:
                application/json:
                  schema:
                    type: object
                    properties:
                      value:
                        type: string
                    required:
                      - value
                  examples:
                    example:
                      value:
                        value: $value
    """.trimIndent()

    @Test
    fun `without agentMode HttpClient traffic dumps still appear`(@TempDir tempDir: File) {
        unwrapAgentConsoleLogger()
        MockHttpServer().use { server ->
            server.on("/orders", "GET") {
                respond(HttpResponse(status = 200, body = NoBodyValue))
            }
            server.serveSwagger("/orders")

            val specFile = writeOpenApiSpec(tempDir, "orders.yaml")
            SpecmaticJUnitSupport.settingsStaging.set(
                ContractTestSettings(
                    contractPaths = specFile.canonicalPath,
                    testBaseURL = server.baseUrl,
                    agentMode = false,
                )
            )

            try {
                val originalOut = System.out
                val outputStream = ByteArrayOutputStream()
                System.setOut(PrintStream(outputStream))
                try {
                    SpecmaticJUnitSupport().contractTest().forEach { dynamicTest ->
                        runCatching { dynamicTest.executable.execute() }
                    }
                } finally {
                    System.out.flush()
                    System.setOut(originalOut)
                }

                assertThat(outputStream.toString()).contains("Request to ${server.baseUrl}")
            } finally {
                SpecmaticJUnitSupport.settingsStaging.remove()
            }
        }
    }

    @Test
    fun `should retain open api path parameter convention for parameterized endpoints`() {
        val result = SpecmaticJUnitSupport().loadTestScenarios(
            "./src/test/resources/spec_with_parameterized_paths.yaml",
            filterName = null,
            filterNotName = null,
            filter = ScenarioMetadataFilter.from("")
        )
        val specEndpoints = result.allEndpoints
        assertThat(specEndpoints.count()).isEqualTo(2)
        assertThat(specEndpoints.all { it.path == "/sayHello/{name}" })
    }

    @ParameterizedTest
    @ValueSource(strings = ["http://test.com", "https://my-json-server.typicode.com/specmatic/specmatic-documentation"])
    fun `should pick up and use valid testBaseURL system property when set`(validURL: String) {
        System.setProperty(TEST_BASE_URL, validURL)
        lateinit var url: String
        assertThatCode {
            url = SpecmaticJUnitSupport().constructTestBaseURL()
        }.doesNotThrowAnyException()
        assertThat(url).isEqualTo(validURL)
    }

    @ParameterizedTest
    @MethodSource("swaggerUiFallbackBaseUrlCases")
    fun `swagger UI fallback base URL keeps main precedence`(
        testBaseUrlOverride: String?,
        configuredTestBaseUrl: String?,
        resolvedSpecBaseUrl: String,
        expected: String,
    ) {
        assertThat(
            selectSwaggerUiFallbackBaseUrl(
                testBaseUrlOverride = testBaseUrlOverride,
                configuredTestBaseUrl = configuredTestBaseUrl,
                resolvedSpecBaseUrl = resolvedSpecBaseUrl
            )
        ).isEqualTo(expected)
    }

    @Test
    fun `should query swagger UI fallback source before executing dynamic tests`(@TempDir tempDir: File) {
        MockHttpServer().use { testBaseUrlServer ->
            testBaseUrlServer.serveSwagger("/from-swagger-ui-fallback")

            val specFile = writeOpenApiSpec(tempDir, "orders.yaml")
            SpecmaticJUnitSupport.settingsStaging.set(
                ContractTestSettings(contractPaths = specFile.canonicalPath, testBaseURL = testBaseUrlServer.baseUrl)
            )

            try {
                val support = SpecmaticJUnitSupport()
                support.contractTest().toList()

                assertThat(support.openApiCoverage.getApplicationAPIs()).contains(API("GET", "/from-swagger-ui-fallback"))
            } finally {
                SpecmaticJUnitSupport.settingsStaging.remove()
            }
        }
    }

    @Test
    fun `should pick up host and port when testBaseURL system property is not set`() {
        val domain = "test.com"
        val port = "8080"
        System.setProperty(HOST, domain)
        System.setProperty(PORT, port)
        lateinit var url: String
        assertThatCode {
            url = SpecmaticJUnitSupport().constructTestBaseURL()
        }.doesNotThrowAnyException()
        assertThat(url).isEqualTo("http://$domain:$port")
    }

    @Test
    fun `should take the domain from the host system property when it is an URI`() {
        val domainName = "test.com"
        val domain = "http://$domainName"
        val port = "8080"
        System.setProperty(HOST, domain)
        System.setProperty(PORT, port)
        lateinit var url: String
        assertThatCode {
            url = SpecmaticJUnitSupport().constructTestBaseURL()
        }.doesNotThrowAnyException()
        assertThat(url).isEqualTo("http://$domainName:$port")
    }

    @Test
    fun `should pick use protocol when system property is set`() {
        val protocol = "https"
        val domain = "test.com"
        val port = "8080"
        System.setProperty(HOST, domain)
        System.setProperty(PORT, port)
        System.setProperty(PROTOCOL, protocol)
        lateinit var url: String
        assertThatCode {
            url = SpecmaticJUnitSupport().constructTestBaseURL()
        }.doesNotThrowAnyException()
        assertThat(url).isEqualTo("$protocol://$domain:$port")
    }

    @Test
    fun `should prefer explicit staged testBaseURL over config base url`(@TempDir tempDir: File) {
        val configFile = writeSpecmaticConfig(tempDir, baseUrl = "http://config.example:9000")
        SpecmaticJUnitSupport.settingsStaging.set(ContractTestSettings(configFile = configFile.absolutePath, testBaseURL = "http://override.example:8080"))
        try {
            val url = SpecmaticJUnitSupport().constructTestBaseURL()
            assertThat(url).isEqualTo("http://override.example:8080")
        } finally {
            SpecmaticJUnitSupport.settingsStaging.remove()
        }
    }

    @Test
    fun `should prefer staged host and port over config base url`(@TempDir tempDir: File) {
        val configFile = writeSpecmaticConfig(tempDir, baseUrl = "http://config.example:9000")
        SpecmaticJUnitSupport.settingsStaging.set(
            ContractTestSettings(
                configFile = configFile.absolutePath,
                otherArguments = DeprecatedArguments(host = "override.example", port = "8081", isHostOrPortExplicitlySpecified = true)
            )
        )

        try {
            val url = SpecmaticJUnitSupport().constructTestBaseURL()
            assertThat(url).isEqualTo("http://override.example:8081")
        } finally {
            SpecmaticJUnitSupport.settingsStaging.remove()
        }
    }

    @Test
    fun `should prefer config base url when staged host and port are not explicitly specified`(@TempDir tempDir: File) {
        val configFile = writeSpecmaticConfig(tempDir, baseUrl = "http://config.example:9000")
        SpecmaticJUnitSupport.settingsStaging.set(
            ContractTestSettings(
                configFile = configFile.absolutePath,
                otherArguments = DeprecatedArguments(host = "localhost", port = "9000", isHostOrPortExplicitlySpecified = false)
            )
        )

        try {
            val url = SpecmaticJUnitSupport().constructTestBaseURL()
            assertThat(url).isEqualTo("http://config.example:9000")
        } finally {
            SpecmaticJUnitSupport.settingsStaging.remove()
        }
    }

    @Test
    fun `should use config base url when no staged base url or host port are provided`(@TempDir tempDir: File) {
        val configFile = writeSpecmaticConfig(tempDir, baseUrl = "http://config.example:9000")
        SpecmaticJUnitSupport.settingsStaging.set(ContractTestSettings(configFile = configFile.absolutePath))
        try {
            val url = SpecmaticJUnitSupport().constructTestBaseURL()
            assertThat(url).isEqualTo("http://config.example:9000")
        } finally {
            SpecmaticJUnitSupport.settingsStaging.remove()
        }
    }

    @Test
    fun `should validate config base url when used as fallback`(@TempDir tempDir: File) {
        val configFile = writeSpecmaticConfig(tempDir, baseUrl = "http://invalid url.com")
        SpecmaticJUnitSupport.settingsStaging.set(ContractTestSettings(configFile = configFile.absolutePath))
        try {
            val ex = assertThrows<TestAbortedException> { SpecmaticJUnitSupport().constructTestBaseURL() }
            assertThat(ex.message).isEqualTo("Please specify a valid URL in 'scheme://host[:port][path]' format in config file")
        } finally {
            SpecmaticJUnitSupport.settingsStaging.remove()
        }
    }

    @ParameterizedTest
    @ValueSource(strings = ["http://invalid url.com", "http://localhost:abcd/", "http://localhost:80 80/", "http://localhost:a123/test"])
    fun `testBaseURL system property should be valid URI`(invalidURL: String) {
        System.setProperty(TEST_BASE_URL, invalidURL)
        val ex = assertThrows<TestAbortedException> {
                SpecmaticJUnitSupport().constructTestBaseURL()
            }
        assertThat(ex.message).isEqualTo("Please specify a valid URL in 'scheme://host[:port][path]' format in testBaseURL environment variable")
    }

    @Test
    fun `host system property should be valid`() {
        SpecmaticJUnitSupport.settingsStaging.set(
            ContractTestSettings(
                otherArguments = DeprecatedArguments(
                    host = "invalid domain",
                    port = "8080",
                    protocol = "https",
                    isHostOrPortExplicitlySpecified = true
                )
            )
        )
        val ex = assertThrows<TestAbortedException> {
            SpecmaticJUnitSupport().constructTestBaseURL()
        }
        assertThat(ex.message).isEqualTo("Please specify a valid $PROTOCOL, $HOST and $PORT environment variables")
    }

    @Test
    fun `protocol system property should be valid`() {
        SpecmaticJUnitSupport.settingsStaging.set(
            ContractTestSettings(
                otherArguments = DeprecatedArguments(
                    host = "test.com",
                    port = "8080",
                    protocol = "invalid",
                    isHostOrPortExplicitlySpecified = true
                )
            )
        )
        val ex = assertThrows<TestAbortedException> {
            SpecmaticJUnitSupport().constructTestBaseURL()
        }
        assertThat(ex.message).isEqualTo("Please specify a valid $PROTOCOL, $HOST and $PORT environment variables")
    }

    @Test
    fun `port system property should be valid`() {
        SpecmaticJUnitSupport.settingsStaging.set(
            ContractTestSettings(
                otherArguments = DeprecatedArguments(
                    host = "test.com",
                    port = "invalid_port",
                    protocol = "https",
                    isHostOrPortExplicitlySpecified = true
                )
            )
        )
        val ex = assertThrows<TestAbortedException> {
            SpecmaticJUnitSupport().constructTestBaseURL()
        }
        assertThat(ex.message).isEqualTo("Please specify a number value for $PORT environment variable")
    }

    @Test
    fun `defaults to http localhost 9000 when testBaseURL not set`() {
        val url = SpecmaticJUnitSupport().constructTestBaseURL()
        assertThat(url).isEqualTo("http://localhost:9000")
    }

    @Test
    fun `ContractExecutionListener should be registered`() {
        val registeredListeners = ServiceLoader.load(TestExecutionListener::class.java)
            .map { it.javaClass.name }
            .toMutableList()

        assertThat(registeredListeners).contains(ContractExecutionListener::class.java.name)
    }

    @Test
    fun `should fetch application apis from swagger urls configured per spec`(@TempDir tempDir: File) {
        val specDir = tempDir.resolve("specs").apply { mkdirs() }
        specDir.resolve("orders.yaml").writeText(openApiSpec("orders", "/orders", "/cart"))
        specDir.resolve("customers.yaml").writeText(openApiSpec("customers", "/customers"))

        MockHttpServer().use { orderSwagger ->
            MockHttpServer().use { customerSwagger ->
                orderSwagger.on("/", "GET") {
                    respond(HttpResponse(status = 200, body = parsedJsonValue(openApiJson("orders-app", "/orders", "/findAvailableProducts/{date_time}"))))
                }
                customerSwagger.on("/", "GET") {
                    respond(HttpResponse(status = 200, body = parsedJsonValue(openApiJson("customers-app", "/customers", "/customers/internal"))))
                }

                val configFile = tempDir.resolve("specmatic.yaml").apply {
                    writeText(
                        """
                        version: 3
                        systemUnderTest:
                          service:
                            definitions:
                              - definition:
                                  source:
                                    filesystem:
                                      directory: ${specDir.canonicalPath}
                                  specs:
                                    - spec:
                                        id: orders
                                        path: orders.yaml
                                    - spec:
                                        id: customers
                                        path: customers.yaml
                            runOptions:
                              openapi:
                                specs:
                                  - spec:
                                      id: orders
                                      swaggerUrl: ${orderSwagger.baseUrl}
                                  - spec:
                                      id: customers
                                      swaggerUrl: ${customerSwagger.baseUrl}
                        """.trimIndent()
                    )
                }

                SpecmaticJUnitSupport.settingsStaging.set(ContractTestSettings(configFile = configFile.canonicalPath))
                try {
                    val support = SpecmaticJUnitSupport()
                    support.contractTest().toList()

                    assertThat(support.openApiCoverage.getApplicationAPIs()).contains(
                        API("GET", "/findAvailableProducts/{date_time}"),
                        API("GET", "/customers/internal"),
                    )
                } finally {
                    SpecmaticJUnitSupport.settingsStaging.remove()
                }
            }
        }
    }

    @Test
    fun `should fetch application apis from swagger UI base urls configured per spec`(@TempDir tempDir: File) {
        val specDir = tempDir.resolve("specs").apply { mkdirs() }
        specDir.resolve("orders.yaml").writeText(openApiSpec("orders", "/orders", "/cart"))
        specDir.resolve("customers.yaml").writeText(openApiSpec("customers", "/customers"))

        MockHttpServer().use { orderSwaggerUi ->
            MockHttpServer().use { customerSwaggerUi ->
                orderSwaggerUi.serveSwagger("/findAvailableProducts/{date_time}")
                customerSwaggerUi.serveSwagger("/customers/internal")

                val configFile = tempDir.resolve("specmatic.yaml").apply {
                    writeText(
                        """
                        version: 3
                        systemUnderTest:
                          service:
                            definitions:
                              - definition:
                                  source:
                                    filesystem:
                                      directory: ${specDir.canonicalPath}
                                  specs:
                                    - spec:
                                        id: orders
                                        path: orders.yaml
                                    - spec:
                                        id: customers
                                        path: customers.yaml
                            runOptions:
                              openapi:
                                specs:
                                  - spec:
                                      id: orders
                                      swaggerUiBaseUrl: ${orderSwaggerUi.baseUrl}
                                  - spec:
                                      id: customers
                                      swaggerUiBaseUrl: ${customerSwaggerUi.baseUrl}
                        """.trimIndent()
                    )
                }

                SpecmaticJUnitSupport.settingsStaging.set(ContractTestSettings(configFile = configFile.canonicalPath))
                try {
                    val support = SpecmaticJUnitSupport()
                    support.contractTest().toList()

                    assertThat(support.openApiCoverage.getApplicationAPIs()).contains(
                        API("GET", "/findAvailableProducts/{date_time}"),
                        API("GET", "/customers/internal"),
                    )
                } finally {
                    SpecmaticJUnitSupport.settingsStaging.remove()
                }
            }
        }
    }

    @Test
    fun `strict mode only runs tests for APIs with external examples`(@TempDir tempDir: File) {
        // Create OpenAPI spec with 2 endpoints
        val openApiSpec = """
openapi: 3.0.0
info:
  title: Test API
  version: 1.0.0
paths:
  /users/{id}:
    get:
      parameters:
        - name: id
          in: path
          required: true
          schema:
            type: integer
      responses:
        '200':
          description: Success
          content:
            application/json:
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
  /users:
    post:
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
        '201':
          description: Created
          content:
            application/json:
              schema:
                type: object
                required:
                  - id
                properties:
                  id:
                    type: integer
        """.trimIndent()

        try {
            val specFile = tempDir.resolve("api.yaml")
            specFile.writeText(openApiSpec)

            val examplesDir = tempDir.resolve("api_examples")
            examplesDir.mkdirs()

            // Create example only for GET /users/{id}
            val exampleFile = examplesDir.resolve("get_user_example.json")
            exampleFile.writeText("""
{
  "http-request": {
    "method": "GET",
    "path": "/users/1"
  },
  "http-response": {
    "status": 200,
    "body": {
      "id": 1,
      "name": "John Doe"
    }
  }
}
            """.trimIndent())

            // Test with strictMode = true
            SpecmaticJUnitSupport.settingsStaging.set(
                ContractTestSettings(
                    testBaseURL = "http://localhost:8080",
                    contractPaths = specFile.absolutePath,
                    filter = "",
                    configFile = "",
                    generative = false,
                    reportBaseDirectory = null,
                    coverageHooks = emptyList(),
                    strictMode = true
                )
            )

            val specmaticJunitSupportWithStrictMode = SpecmaticJUnitSupport()
            val (testsWithStrictMode, _) = specmaticJunitSupportWithStrictMode.loadTestScenarios(
                specFile.absolutePath,
                filterName = null,
                filterNotName = null,
                filter = ScenarioMetadataFilter.from("")
            )

            // Verify the test name contains the correct endpoint and size
            val testsWithStrictModeList = testsWithStrictMode.toList()
            val testDescriptionsWithStrictMode = testsWithStrictModeList.executedTestDescriptions()
            assertThat(testDescriptionsWithStrictMode.size).isEqualTo(1)
            assertThat(testDescriptionsWithStrictMode).allMatch {
                it.contains("GET /users/(id:number) -> 200")
            }
            assertThat(testDescriptionsWithStrictMode).noneMatch {
                it.contains("POST")
            }

            // Test with strictMode = false
            SpecmaticJUnitSupport.settingsStaging.set(
                ContractTestSettings(
                    testBaseURL = "http://localhost:8080",
                    contractPaths = specFile.absolutePath,
                    filter = "",
                    configFile = "",
                    generative = false,
                    reportBaseDirectory = null,
                    coverageHooks = emptyList(),
                    strictMode = false
                )
            )

            val specmaticJunitSupportWithoutStrictMode = SpecmaticJUnitSupport()
            val (testsWithoutStrictMode, _) = specmaticJunitSupportWithoutStrictMode.loadTestScenarios(
                specFile.absolutePath,
                filterName = null,
                filterNotName = null,
                filter = ScenarioMetadataFilter.from("")
            )

            // Verify test names include both endpoints and size
            val testsWithoutStrictModeList = testsWithoutStrictMode.toList()
            val testDescriptionsWithoutStrictMode = testsWithoutStrictModeList.executedTestDescriptions()
            assertThat(testDescriptionsWithoutStrictMode.size).isGreaterThan(1)
            assertThat(testDescriptionsWithoutStrictMode).anyMatch {
                it.contains("GET /users/(id:number) -> 200")
            }
            assertThat(testDescriptionsWithoutStrictMode).anyMatch {
                it.contains("POST /users -> 201")
            }
        } finally {
            SpecmaticJUnitSupport.settingsStaging.remove()
        }
    }

    @Test
    fun `filtered endpoints should not appear in the return value of loadTestScenarios`() {
        val specFile = File("src/test/resources/filter_test/product_search_bff_v4.yaml")
        val testData = SpecmaticJUnitSupport().loadTestScenarios(
            path = specFile.canonicalPath,
            filterName = "", filterNotName = "",
            filter = ScenarioMetadataFilter.from("!(PATH='/products' && METHOD='POST' && STATUS='201')")
        )

        assertThat(testData.scenarios.executedTestDescriptions()).doesNotContain(" Scenario: POST /products -> 201 with the request from the example 'SUCCESS'")
        assertThat(testData.allEndpoints).contains(
            Endpoint(
                path = "/products",
                method = "POST",
                responseStatus = 201,
                requestContentType = "application/json",
                responseContentType = "application/json",
                protocol = SpecmaticProtocol.HTTP, specType = SpecType.OPENAPI
            )
        )
        assertThat(testData.filteredEndpoints).doesNotContain(
            Endpoint(
                path = "/products",
                method = "POST",
                responseStatus = 201,
                requestContentType = "application/json",
                responseContentType = "application/json",
                protocol = SpecmaticProtocol.HTTP, specType = SpecType.OPENAPI
            )
        )
    }

    @Test
    fun `contractTest should mark scenarios as EXCLUDED when filter excludes them`() {
        val specFile = File("src/test/resources/openapi/alpha_beta_spec.yaml")
        createAlphaBetaServer().use { server ->
            try {
                SpecmaticJUnitSupport.settingsStaging.set(
                    ContractTestSettings(
                        testBaseURL = server.baseUrl,
                        contractPaths = specFile.canonicalPath,
                        configFile = "",
                        generative = false,
                        filter = "PATH='/alpha'",
                    )
                )

                val output = captureStdout {
                    val tests = SpecmaticJUnitSupport().contractTest().toList()
                    assertThat(tests).hasSize(1)
                }

                assertThat(output).containsSubsequence(
                    "Skipping Scenario: GET /beta -> 200 (responseContentType application/json)", "Excluded by Filter",
                    "This operation was skipped because it did not match the specified filter"
                )
            } finally {
                SpecmaticJUnitSupport.settingsStaging.remove()
            }
        }
    }

    @Test
    fun `contractTest should use expression filter in no tests found message and mark scenarios as EXCLUDED`() {
        val specFile = File("src/test/resources/openapi/alpha_beta_spec.yaml")
        createAlphaBetaServer().use { server ->
            try {
                SpecmaticJUnitSupport.settingsStaging.set(
                    ContractTestSettings(
                        testBaseURL = server.baseUrl,
                        contractPaths = specFile.canonicalPath,
                        configFile = "",
                        generative = false,
                        filter = "METHOD='PATCH'"
                    )
                )

                val tests = SpecmaticJUnitSupport().contractTest().toList()
                val error = assertThrows<AssertionError> { tests.single().executable.execute() }
                assertThat(error.message).contains("No tests found to run.")
                assertThat(error.message).contains("expression filter: \"METHOD='PATCH'\"")
            } finally {
                SpecmaticJUnitSupport.settingsStaging.remove()
            }
        }
    }

    @Test
    fun `contractTest should skip scenarios beyond maxTestCount`(@TempDir tempDir: File) {
        val specFile = File("src/test/resources/openapi/alpha_beta_spec.yaml")
        val configFile = writeSpecmaticConfig(tempDir, baseUrl = null, maxTestCount = 1)
        createAlphaBetaServer().use { server ->
            try {
                SpecmaticJUnitSupport.settingsStaging.set(
                    ContractTestSettings(
                        testBaseURL = server.baseUrl,
                        contractPaths = specFile.canonicalPath,
                        configFile = configFile.canonicalPath,
                        generative = false,
                        filter = ""
                    )
                )

                val output = captureStdout {
                    val tests = SpecmaticJUnitSupport().contractTest()
                    assertDoesNotThrow { tests.forEach { it.executable.execute() } }
                }

                assertThat(output).containsSubsequence(
                    "Skipping Scenario: GET /beta -> 200 (responseContentType application/json) with the request from the example 'ok'",
                    "Maximum Test Count Exceeded",
                    "This operation was skipped because it exceeded the maximum test count"
                )
            } finally {
                SpecmaticJUnitSupport.settingsStaging.remove()
            }
        }
    }

    @Test
    fun `should load only example of scenarios which have been filtered`() {
        val specFile = File("src/test/resources/invalid_example/openapi.yaml")
        assertDoesNotThrow {
            SpecmaticJUnitSupport().loadTestScenarios(
                path = specFile.canonicalPath,
                filterName = null, filterNotName = null,
                filter = ScenarioMetadataFilter.from("PATH='/test' && METHOD='post'")
            )
        }
    }

    @Test
    fun `loadTestScenarios should pass filter to external example loading`() {
        val specFile = File("src/test/resources/openapi/has_irrelevant_externalized_test.yaml")
        val strictModeConfig = SpecmaticConfigV1V2Common().withTestModes(strictMode = true, lenientMode = null)
        val loaded = assertDoesNotThrow {
            SpecmaticJUnitSupport().loadTestScenarios(
                path = specFile.canonicalPath,
                filterName = null,
                filterNotName = null,
                specmaticConfig = strictModeConfig,
                filter = ScenarioMetadataFilter.from("METHOD='GET'")
            )
        }

        assertThat(loaded.scenarios.executedTestDescriptions()).allMatch { it.contains("GET /order_action_figure") }
    }

    @Test
    fun `loadTestScenarios should load externalized examples before filtering scenarios by tags`() {
        val specFile = File("src/test/resources/openapi/filter_by_tags_externalized_examples.yaml")
        val strictModeConfig = SpecmaticConfigV1V2Common().withTestModes(strictMode = true, lenientMode = null)
        val loaded = assertDoesNotThrow {
            SpecmaticJUnitSupport().loadTestScenarios(
                path = specFile.canonicalPath,
                filterName = null,
                filterNotName = null,
                specmaticConfig = strictModeConfig,
                filter = ScenarioMetadataFilter.from("TAGS='WIP'")
            )
        }

        assertThat(loaded.scenarios.executedTestDescriptions())
            .anyMatch { it.contains("GET /orders -> 200") }
    }

    @Test
    fun `loadTestScenarios should generate 4xx negative scenarios from externalized 2xx examples`() {
        val specFile = File("src/test/resources/openapi/filter_by_tags_externalized_examples.yaml")
        val strictModeConfig = SpecmaticConfigV1V2Common().withTestModes(strictMode = true, lenientMode = null)
        val loaded = assertDoesNotThrow {
            SpecmaticJUnitSupport().loadTestScenarios(
                path = specFile.canonicalPath,
                filterName = null,
                filterNotName = null,
                specmaticConfig = strictModeConfig,
                generative = ResiliencyTestSuite.all,
                filter = ScenarioMetadataFilter.from("")
            )
        }

        val executedTestDescriptions = loaded.scenarios.executedTestDescriptions()
        assertThat(executedTestDescriptions).anyMatch {
            it.contains("-ve") &&
                it.contains("GET /orders -> 4xx") &&
                it.contains("with the request from the example 'INLINE_GET_ORDERS'")
        }

        assertThat(executedTestDescriptions).anyMatch {
            it.contains("-ve") &&
                it.contains("GET /orders -> 4xx") &&
                it.contains("with the request from the example 'Get Orders'")
        }
    }

    @Test
    fun `loadTestScenarios should filter invalid examples in lenient mode and return validation result`() {
        val specFile = File("src/test/resources/invalid_example/openapi.yaml")
        val specmaticConfig = SpecmaticConfigV1V2Common().withTestModes(strictMode = null, lenientMode = true)
        val loaded = SpecmaticJUnitSupport().loadTestScenarios(
            path = specFile.canonicalPath,
            filterName = null,
            filterNotName = null,
            specmaticConfig = specmaticConfig,
            filter = ScenarioMetadataFilter.from("")
        )

        val testDescriptions = loaded.scenarios.executedTestDescriptions()
        assertThat(loaded.exampleValidationResult).isInstanceOf(Result.Failure::class.java)
        assertThat(loaded.exampleValidationResult.reportString()).contains("invalid_test_GET_200.json").contains("Error loading example")
        assertThat(testDescriptions).anyMatch { it.contains("POST /test -> 201") }
        assertThat(testDescriptions).noneMatch { it.contains("invalid_test_GET_200") }
        assertThat(testDescriptions).anyMatch { it.contains("GET /test -> 200") }
    }

    @Test
    fun `loadTestScenarios should skip invalid inline examples in lenient mode`(@TempDir tempDir: File) {
        val specFile = writeInvalidInlineExampleSpec(tempDir)
        val specmaticConfig = SpecmaticConfigV1V2Common().withTestModes(strictMode = null, lenientMode = true)

        val loaded = SpecmaticJUnitSupport().loadTestScenarios(
            path = specFile.canonicalPath,
            filterName = null,
            filterNotName = null,
            specmaticConfig = specmaticConfig,
            filter = ScenarioMetadataFilter.from("")
        )

        val testDescriptions = loaded.scenarios.executedTestDescriptions()
        assertThat(loaded.exampleValidationResult).isInstanceOf(Result.Success::class.java)
        assertThat(testDescriptions).anyMatch { it.contains("valid-inline") }
        assertThat(testDescriptions).noneMatch { it.contains("invalid-inline") }
    }

    @Test
    fun `loadTestScenarios should preserve invalid inline example behavior in non lenient mode`(@TempDir tempDir: File) {
        val specFile = writeInvalidInlineExampleSpec(tempDir)
        val specmaticConfig = SpecmaticConfigV1V2Common().withTestModes(strictMode = null, lenientMode = false)

        val exception = assertThrows<ContractException> {
            SpecmaticJUnitSupport().loadTestScenarios(
                path = specFile.canonicalPath,
                filterName = null,
                filterNotName = null,
                specmaticConfig = specmaticConfig,
                filter = ScenarioMetadataFilter.from("")
            )
        }

        assertThat(exception.report()).contains("invalid-inline")
    }

    @Test
    fun `loadTestScenarios should throw when invalid examples exist in non lenient mode`() {
        val specFile = File("src/test/resources/invalid_example/openapi.yaml")
        val specmaticConfig = SpecmaticConfigV1V2Common().withTestModes(strictMode = null, lenientMode = false)
        val exception = assertThrows<ContractException> {
            SpecmaticJUnitSupport().loadTestScenarios(
                path = specFile.canonicalPath,
                filterName = null,
                filterNotName = null,
                specmaticConfig = specmaticConfig,
                filter = ScenarioMetadataFilter.from("")
            )
        }

        assertThat(exception.report()).contains("invalid_test_GET_200.json")
    }

    @Test
    fun `contractTest should send example validation errors to coverage hooks`() {
        val specFile = File("src/test/resources/invalid_example/openapi.yaml")
        val listener = RecordingExampleErrorsListener()
        SpecmaticJUnitSupport.settingsStaging.set(
            ContractTestSettings(
                testBaseURL = "http://localhost:1",
                contractPaths = specFile.canonicalPath,
                filter = "",
                configFile = "",
                generative = false,
                reportBaseDirectory = null,
                coverageHooks = listOf<TestReportListener>(listener),
                strictMode = false,
                lenientMode = true
            )
        )

        try {
            SpecmaticJUnitSupport().contractTest().toList()
            assertThat(listener.exampleErrorsCalls).hasSize(1)
            val resultsBySpec = listener.exampleErrorsCalls.single()
            assertThat(resultsBySpec).containsKey(specFile.canonicalPath)
            val result = resultsBySpec.getValue(specFile.canonicalPath)
            assertThat(result).isInstanceOf(Result.Failure::class.java)
            assertThat(result.reportString()).contains("invalid_test_GET_200.json").contains("Error loading example")
        } finally {
            SpecmaticJUnitSupport.settingsStaging.remove()
        }
    }

    @Test
    fun `contractTest should send test decisions to coverage hooks via OpenApiCoverageReportInput`() {
        val listener = RecordingExampleErrorsListener()
        val specFile = File("src/test/resources/openapi/alpha_beta_spec.yaml")
        createAlphaBetaServer().use { server ->
            try {
                SpecmaticJUnitSupport.settingsStaging.set(ContractTestSettings(testBaseURL = server.baseUrl, contractPaths = specFile.canonicalPath, coverageHooks = listOf(listener)))
                SpecmaticJUnitSupport().contractTest().toList()
                assertThat(listener.decisions).isNotEmpty.allSatisfy { assertThat(it).isInstanceOf(Decision.Execute::class.java) }
            } finally {
                SpecmaticJUnitSupport.settingsStaging.remove()
            }
        }
    }

    @Test
    fun `contractTest should abort remaining scenarios after first connectivity failure during execution`(@TempDir tempDir: File) {
        val specFile = tempDir.resolve("api.yaml").apply {
            writeText(
                """
                openapi: 3.0.0
                info:
                  title: Connectivity Abort Test
                  version: 1.0.0
                paths:
                  /hello:
                    get:
                      parameters:
                        - name: example
                          in: query
                          schema:
                            type: string
                          examples:
                            FIRST:
                              value: first
                            SECOND:
                              value: second
                      responses:
                        '200':
                          description: OK
                          content:
                            text/plain:
                              schema:
                                type: string
                              examples:
                                FIRST:
                                  value: hello
                                SECOND:
                                  value: world
                """.trimIndent()
            )
        }
        val unusedPort = ServerSocket(0).use { it.localPort }
        val baseUrl = "http://localhost:$unusedPort"

        SpecmaticJUnitSupport.settingsStaging.set(
            ContractTestSettings(
                testBaseURL = baseUrl,
                contractPaths = specFile.absolutePath,
                filter = "",
                configFile = "",
                generative = false,
                reportBaseDirectory = null,
                coverageHooks = emptyList()
            )
        )

        try {
            val tests = SpecmaticJUnitSupport().contractTest().toList()

            assertThat(tests).hasSize(2)

            val failure = assertThrows<ContractException> {
                tests[0].executable.execute()
            }
            assertThat(failure.message).contains("Cannot connect to server at: $baseUrl")

            val aborted = assertThrows<TestAbortedException> {
                tests[1].executable.execute()
            }
            assertThat(aborted.message).contains("Cannot connect to server at: $baseUrl")
        } finally {
            SpecmaticJUnitSupport.settingsStaging.remove()
        }
    }

    @Test
    fun `report should calculate coverage once for coverage hooks`() {
        val listener = RecordingExampleErrorsListener()
        SpecmaticJUnitSupport.settingsStaging.set(ContractTestSettings(reportBaseDirectory = ".", coverageHooks = listOf(listener)))

        try {
            SpecmaticJUnitSupport().report()
            assertThat(listener.onCoverageCalculatedCalls).isEqualTo(1)
            assertThat(listener.onTestsCompleteCalls).isEqualTo(1)
            assertThat(listener.onEndCalls).isEqualTo(1)
        } finally {
            SpecmaticJUnitSupport.settingsStaging.remove()
        }
    }

    @Test
    fun `should load soapAction from scenarios into Endpoints if specification is WSDL`() {
        val specFile = File("src/test/resources/simple.wsdl")
        val specmaticJUnitSupport = SpecmaticJUnitSupport()
        val loadedScenarios = specmaticJUnitSupport.loadTestScenarios(
            path = specFile.canonicalPath,
            filterName = null, filterNotName = null,
            filter = ScenarioMetadataFilter.from("")
        )

        assertThat(loadedScenarios.allEndpoints).containsExactlyInAnyOrder(
            Endpoint(
                path = "/ws",
                method = "POST",
                responseStatus = 200,
                soapAction = "getInventory",
                requestContentType = "text/xml",
                responseContentType = "text/xml",
                specification = specFile.canonicalPath,
                protocol = SpecmaticProtocol.SOAP,
                specType = SpecType.WSDL
            ),
            Endpoint(
                path = "/ws",
                method = "POST",
                responseStatus = 200,
                soapAction = "addInventory",
                requestContentType = "text/xml",
                responseContentType = "text/xml",
                specification = specFile.canonicalPath,
                protocol = SpecmaticProtocol.SOAP,
                specType = SpecType.WSDL
            )
        )
    }

    @Test
    fun `should merge previous test runs into the generated coverage report`() {
        val previousOperation = OpenAPIOperation(
            path = "/previous",
            method = "POST",
            protocol = SpecmaticProtocol.HTTP,
            responseCode = 201,
            contentType = null,
            responseContentType = null,
        )
        val previousMetric = CtrfOperationMetrics(
            attempts = 1,
            matches = 1,
        )

        SpecmaticJUnitSupport.settingsStaging.set(
            ContractTestSettings(previousRunCoverageMetrics = mapOf(previousOperation to previousMetric))
        )
        try {
            val support = SpecmaticJUnitSupport()
            support.openApiCoverage.addEndpoints(
                allEndpoints = listOf(
                    Endpoint(path = "/previous", method = "POST", responseStatus = 201, specification = "", protocol = SpecmaticProtocol.HTTP, specType = SpecType.OPENAPI),
                    Endpoint(path = "/current", method = "GET", responseStatus = 200, specification = "", protocol = SpecmaticProtocol.HTTP, specType = SpecType.OPENAPI)
                )
            )

            val currentRecord = TestResultRecord(
                path = "/current",
                method = "GET",
                responseStatus = 200,
                request = null,
                response = null,
                result = TestResult.Success,
                specType = SpecType.OPENAPI
            )

            support.openApiCoverage.addTestReportRecords(currentRecord)
            val report = support.openApiCoverage.generate().toConsoleReport()

            assertThat(report.testResultRecords).containsExactly(currentRecord)
            assertThat(report.coverageRows).anyMatch { it.path == "/previous" }
            assertThat(report.coverageRows).anyMatch { it.path == "/current" }
        } finally {
            SpecmaticJUnitSupport.settingsStaging.remove()
        }
    }

    @ParameterizedTest
    @MethodSource("missingSpecConfigTemplates")
    fun `should warn when a config-driven filesystem specification path does not exist`(
        configTemplate: String,
        @TempDir tempDir: File
    ) {
        val configFile = tempDir.resolve("specmatic.yaml")
        configFile.writeText(configTemplate.format(tempDir.canonicalPath))

        val output = runContractTestWithConfig(configFile.canonicalPath)

        assertThat(output).contains("WARNING").contains("missing.yaml")
    }

    @Test
    fun `should report load error when explicit contract path does not exist`() {
        val missingSpecPath = File("missing-contract.yaml").absolutePath

        SpecmaticJUnitSupport.settingsStaging.set(
            ContractTestSettings(
                contractPaths = missingSpecPath
            )
        )

        val tests = SpecmaticJUnitSupport().contractTest().toList()

        assertThat(tests).hasSize(1)
        assertThat(tests.single().displayName).isEqualTo("Specmatic Test Suite")
    }

    @ParameterizedTest
    @MethodSource("gitSpecCases")
    fun `should handle missing-spec warning for git source based on spec existence`(
        specificationPath: String,
        createSpecFile: Boolean,
        expectWarning: Boolean,
        @TempDir tempDir: File
    ) {
        val gitRepoName = "contracts-${UUID.randomUUID()}"
        val gitRepoDir = tempDir.resolve(gitRepoName)
        val originalUserDir = System.getProperty("user.dir")
        val projectWorkingDirRepoDir = originalUserDir?.let { File(it).resolve(".specmatic/repos/$gitRepoName") }

        try {
            gitRepoDir.mkdirs()
            runCommand(gitRepoDir, "git", "init")
            runCommand(gitRepoDir, "git", "config", "user.email", "specmatic@test.local")
            runCommand(gitRepoDir, "git", "config", "user.name", "Specmatic Test")
            if (createSpecFile) {
                gitRepoDir.resolve(specificationPath).writeText(
                    """
                    openapi: 3.0.0
                    info:
                      title: Sample
                      version: 1.0.0
                    paths:
                      /health:
                        get:
                          responses:
                            '200':
                              description: OK
                    """.trimIndent()
                )
            } else {
                gitRepoDir.resolve("README.md").writeText("contracts")
            }
            runCommand(gitRepoDir, "git", "add", ".")
            runCommand(gitRepoDir, "git", "commit", "-m", "initial commit")
            System.setProperty("user.dir", tempDir.canonicalPath)

            val configFile = tempDir.resolve("specmatic.yaml")
            configFile.writeText(
                """
                version: 3
                systemUnderTest:
                  service:
                    definitions:
                      - definition:
                          source:
                            git:
                              url: ${gitRepoDir.canonicalPath}
                          specs:
                            - $specificationPath
                """.trimIndent()
            )

            val output = runContractTestWithConfig(configFile.canonicalPath)
            if (expectWarning) {
                assertThat(output).contains("WARNING: Specification '$specificationPath'").contains("could not be found at")
            } else {
                assertThat(output).doesNotContain("WARNING: Specification '$specificationPath'")
            }
        } finally {
            if (originalUserDir != null) {
                System.setProperty("user.dir", originalUserDir)
            }
            projectWorkingDirRepoDir?.deleteRecursively()
        }
    }

    @Test
    fun `should complain when dictionary file provided in config does not exist for V2`(@TempDir tempDir: File) {
        val specFile = tempDir.resolve("api.yaml")
        val dictionaryFile = tempDir.resolve("dictionary.yaml")
        val configFile = tempDir.resolve("specmatic.yaml")

        specFile.writeText(
        """
        openapi: 3.0.0
        info:
          title: Sample
          version: 1.0.0
        paths:
          /health:
            get:
              responses:
                '200':
                  description: OK
        """.trimIndent())

        configFile.writeText(
            yamlMapper.writeValueAsString(
                SpecmaticConfigV2(
                    version = SpecmaticConfigVersion.VERSION_2,
                    contracts = listOf(
                        ContractConfig(
                            filesystem = ContractConfig.FileSystemContractSource(tempDir.canonicalPath),
                            provides = listOf(SpecExecutionConfig.StringValue(specFile.name))
                        )
                    )
                )
            )
        )

        Flags.using(SPECMATIC_STUB_DICTIONARY to dictionaryFile.canonicalPath) {
            assertThatCode { loadTestScenariosWithConfig(configFile.canonicalPath, specFile.canonicalPath) }
                .hasMessageContaining("Expected dictionary file at")
                .hasMessageContaining(dictionaryFile.canonicalPath)
                .hasMessageContaining("but it does not exist")
        }
    }

    @Test
    fun `should complain when dictionary file provided in config does not exist for V3`(@TempDir tempDir: File) {
        val specFile = tempDir.resolve("api.yaml")
        val dictionaryFile = tempDir.resolve("dictionary.yaml")
        val configFile = tempDir.resolve("specmatic-v3.yaml")

        specFile.writeText(
        """
        openapi: 3.0.0
        info:
          title: Sample
          version: 1.0.0
        paths:
          /health:
            get:
              responses:
                '200':
                  description: OK
        """.trimIndent())

        configFile.writeText(
            yamlMapper.writeValueAsString(
                SpecmaticConfigV3(
                    version = SpecmaticConfigVersion.VERSION_3,
                    systemUnderTest = TestServiceConfig(
                        service = RefOrValue.Value(
                            CommonServiceConfig(
                                data = Data(dictionary = RefOrValue.Value(Dictionary(path = dictionaryFile.canonicalPath))),
                                definitions = listOf(
                                    Definition(
                                        Definition.Value(
                                            source = RefOrValue.Value(SourceV3.create(filesystem = SourceV3.FileSystem(tempDir.canonicalPath))),
                                            specs = listOf(SpecificationDefinition.StringValue(specFile.name))
                                        )
                                    )
                                ),
                            )
                        )
                    )
                )
            )
        )

        assertThatCode { loadTestScenariosWithConfig(configFile.canonicalPath, specFile.canonicalPath) }
            .hasMessageContaining("Expected dictionary file at")
            .hasMessageContaining(dictionaryFile.canonicalPath)
            .hasMessageContaining("but it does not exist")
    }

    private fun runContractTestWithConfig(configFilePath: String): String {
        SpecmaticJUnitSupport.settingsStaging.set(
            ContractTestSettings(
                configFile = configFilePath
            )
        )
        return try {
            val originalOut = System.out
            val outputStream = ByteArrayOutputStream()
            System.setOut(PrintStream(outputStream))
            try {
                SpecmaticJUnitSupport().contractTest()
            } finally {
                System.out.flush()
                System.setOut(originalOut)
            }
            outputStream.toString()
        } finally {
            SpecmaticJUnitSupport.settingsStaging.remove()
        }
    }

    private fun loadTestScenariosWithConfig(configFilePath: String, specFilePath: String) {
        SpecmaticJUnitSupport.settingsStaging.set(ContractTestSettings(configFile = configFilePath))
        try {
            SpecmaticJUnitSupport().loadTestScenarios(
                path = specFilePath,
                filterName = null,
                filterNotName = null,
                filter = ScenarioMetadataFilter.from("")
            )
        } finally {
            SpecmaticJUnitSupport.settingsStaging.remove()
        }
    }

    private fun runCommand(workingDirectory: File, vararg command: String) {
        val process = ProcessBuilder(*command)
            .directory(workingDirectory)
            .redirectErrorStream(true)
            .start()
        val output = process.inputStream.bufferedReader().readText()
        val exitCode = process.waitFor()
        assertThat(exitCode)
            .withFailMessage("Command failed: ${command.joinToString(" ")}\n$output")
            .isEqualTo(0)
    }

    private fun MockHttpServer.serveSwagger(path: String) {
        val swagger = parsedJsonValue(openApiJson("swagger-fallback", path))
        on("/", "GET") {
            respond(HttpResponse(status = 200, body = swagger))
        }
        on("/swagger/v1/swagger.yaml", "GET") {
            respond(HttpResponse(status = 200, body = swagger))
        }
    }

    private fun writeOpenApiSpec(tempDir: File, name: String): File {
        return tempDir.resolve(name).apply {
            writeText(openApiSpec("orders", "/orders"))
        }
    }

    private fun writeInvalidInlineExampleSpec(tempDir: File): File = File(tempDir, "inline-examples.yaml").apply {
        writeText(
            """
            openapi: 3.0.0
            info:
              title: Inline examples
              version: 1.0.0
            paths:
              /test:
                post:
                  requestBody:
                    required: true
                    content:
                      application/json:
                        schema:
                          ${'$'}ref: '#/components/schemas/Body'
                        examples:
                          valid-inline:
                            value: { id: 1 }
                          invalid-inline:
                            value: { id: 2 }
                  responses:
                    '201':
                      description: Created
                      content:
                        application/json:
                          schema:
                            ${'$'}ref: '#/components/schemas/Body'
                          examples:
                            valid-inline:
                              value: { id: 10 }
                            invalid-inline:
                              value: { id: not-a-number }
            components:
              schemas:
                Body:
                  type: object
                  required: [id]
                  properties:
                    id:
                      type: number
            """.trimIndent()
        )
    }

    private fun writeSpecmaticConfig(
        tempDir: File,
        baseUrl: String? = null,
        maxTestCount: Int? = null,
    ): File {
        val configFile = tempDir.resolve("specmatic.yaml")
        val config = SpecmaticConfigV3(
            version = SpecmaticConfigVersion.VERSION_3,
            systemUnderTest = TestServiceConfig(
                service = RefOrValue.Value(
                    CommonServiceConfig(
                        definitions = emptyList(),
                        runOptions = RefOrValue.Value(TestRunOptions(openapi = OpenApiTestConfig(baseUrl = baseUrl))),
                        settings = RefOrValue.Value(TestSettings(maxTestCount = maxTestCount))
                    )
                )
            )
        )
        configFile.writeText(yamlMapper.writeValueAsString(config))
        return configFile
    }

    private fun createAlphaBetaServer(): MockHttpServer {
        val server = MockHttpServer()
        server.on("/alpha", "GET") {
            respond(HttpResponse(status = 200, body = parsedJsonValue("""{"value":"alpha"}""")))
        }

        server.on("/beta", "GET") {
            respond(HttpResponse(status = 200, body = parsedJsonValue("""{"value":"beta"}""")))
        }

        return server
    }

    private fun captureStdout(block: () -> Unit): String {
        val originalOut = System.out
        val outputStream = ByteArrayOutputStream()
        System.setOut(PrintStream(outputStream))
        return try {
            block()
            outputStream.toString()
        } finally {
            System.out.flush()
            System.setOut(originalOut)
        }
    }

    private fun openApiSpec(title: String, vararg paths: String): String {
        return buildString {
            appendLine("openapi: 3.0.0")
            appendLine("info:")
            appendLine("  title: $title")
            appendLine("  version: 1.0.0")
            appendLine("paths:")
            paths.forEach { path ->
                appendLine("  $path:")
                appendLine("    get:")
                appendLine("      responses:")
                appendLine("        '200':")
                appendLine("          description: OK")
            }
        }
    }

    private fun openApiJson(title: String, vararg paths: String): String {
        val pathsJson = paths.joinToString(",") { path ->
            val parameters = if (path.contains("{date_time}")) {
                """"parameters":[{"name":"date_time","in":"path","required":true,"schema":{"type":"string","format":"date-time"}}],"""
            } else {
                ""
            }
            """"$path":{"get":{$parameters"responses":{"200":{"description":"OK"}}}}"""
        }
        return """{"openapi":"3.0.0","info":{"title":"$title","version":"1.0.0"},"paths":{$pathsJson}}"""
    }

    private class RecordingExampleErrorsListener : TestReportListener {
        val exampleErrorsCalls = mutableListOf<Map<String, Result>>()
        override fun onExampleErrors(resultsBySpecFile: Map<String, Result>) {
            exampleErrorsCalls.add(resultsBySpecFile)
        }

        val decisions = mutableListOf<Decision<ContractTest, Scenario>>()
        override fun onTestDecision(decision: Decision<ContractTest, Scenario>) {
            decisions.add(decision)
        }

        var onCoverageCalculatedCalls: Int = 0
        override fun onCoverageCalculated(coverage: Int, absoluteCoverage: Int) {
            onCoverageCalculatedCalls++
        }

        var onTestsCompleteCalls: Int = 0
        override fun onTestsComplete() {
            onTestsCompleteCalls++
        }

        var onEndCalls: Int = 0
        override fun onEnd() {
            onEndCalls++
        }

        override fun onActuator(enabled: Boolean) = Unit
        override fun onActuatorApis(apisNotExcluded: List<API>, apisExcluded: List<API>) = Unit
        override fun onEndpointApis(endpointsNotExcluded: List<Endpoint>, endpointsExcluded: List<Endpoint>) = Unit
        override fun onTestResult(result: io.specmatic.test.reports.TestExecutionResult) = Unit
        override fun onPathCoverageCalculated(path: String, pathCoverage: Int) = Unit
        override fun onGovernance(result: Result) = Unit
    }

    @AfterEach
    fun tearDown() {
        SpecmaticJUnitSupport.settingsStaging.remove()
        unwrapAgentConsoleLogger()
        System.getProperties().keys.minus(initialPropertyKeys).forEach { println("Clearing $it"); System.clearProperty(it.toString()) }
    }
}

private fun unwrapAgentConsoleLogger() {
    while (logger is AgentConsoleLogger) {
        logger = (logger as AgentConsoleLogger).delegate
    }
}

private fun Iterable<Decision<ContractTest, *>>.executedTestDescriptions(): List<String> {
    return this.mapNotNull { decision ->
        if (decision is Decision.Execute) decision.value.testDescription()
        else null
    }
}

private fun Sequence<Decision<ContractTest, *>>.executedTestDescriptions(): List<String> {
    return this.mapNotNull { decision ->
        if (decision is Decision.Execute) decision.value.testDescription()
        else null
    }.toList()
}
