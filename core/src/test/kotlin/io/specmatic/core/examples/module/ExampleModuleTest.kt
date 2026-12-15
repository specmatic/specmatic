package io.specmatic.core.examples.module

import io.specmatic.conversions.OpenApiSpecification
import io.specmatic.core.HttpRequest
import io.specmatic.core.HttpResponse
import io.specmatic.core.Result
import io.specmatic.core.SpecmaticConfig
import io.specmatic.core.CONTENT_TYPE
import io.specmatic.core.config.SpecmaticConfigVersion
import io.specmatic.core.config.v3.Data
import io.specmatic.core.config.v3.RefOrValue
import io.specmatic.core.config.v3.SpecmaticConfigV3
import io.specmatic.core.config.v3.SpecmaticConfigV3Impl
import io.specmatic.core.config.v3.components.ExampleDirectories
import io.specmatic.core.config.v3.components.services.CommonServiceConfig
import io.specmatic.core.config.v3.components.services.Definition
import io.specmatic.core.config.v3.components.services.MockServiceConfig
import io.specmatic.core.config.v3.components.services.SpecificationDefinition
import io.specmatic.core.config.v3.components.services.TestServiceConfig
import io.specmatic.core.config.v3.components.sources.SourceV3
import io.specmatic.core.value.JSONObjectValue
import io.mockk.every
import io.mockk.mockk
import io.specmatic.mock.ScenarioStub
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Nested
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.util.UUID

class ExampleModuleTest {
    private val exampleModule = ExampleModule(SpecmaticConfig())

    @Test
    fun `generic matcher returns original example and excludes structural mismatch`() {
        data class Candidate(val request: HttpRequest, val response: HttpResponse)
        val feature = OpenApiSpecification.fromYAML("""
        openapi: 3.0.3
        info: { title: Sample, version: 1.0.0 }
        paths:
          /hello:
            get:
              responses:
                '200': { description: ok }
        """.trimIndent(), "api.yaml").toFeature()

        val scenario = feature.scenarios.single()
        val matching = Candidate(HttpRequest("GET", "/hello"), HttpResponse(status = 200))
        val wrongMethod = Candidate(HttpRequest("POST", "/hello"), HttpResponse(status = 200))
        val matches = exampleModule.matchExamplesForScenario(
            feature = feature,
            scenario = scenario,
            isPartial = { false },
            requestOf = { it.request },
            responseOf = { it.response },
            examples = listOf(matching, wrongMethod),
        )

        assertThat(matches).hasSize(1)
        assertThat(matches.single().example).isSameAs(matching)
        assertThat(matches.single().result).isInstanceOf(Result.Success::class.java)
    }

    @Test
    fun `get existing examples returns structural result without external validation errors`() {
        val feature = OpenApiSpecification.fromYAML("""
        openapi: 3.0.3
        info: { title: Sample, version: 1.0.0 }
        paths:
          /hello:
            get:
              responses:
                '200':
                  description: ok
                  content:
                    application/json:
                      schema:
                        type: object
                        required: [message]
                        properties:
                          message: { type: string }
        """.trimIndent(), "api.yaml").toFeature()

        val example = ScenarioStub(
            strictMode = false,
            response = HttpResponse(status = 200),
            request = HttpRequest("GET", "/hello"),
            validationErrors = Result.Failure("validation error"),
        )

        val scenario = feature.scenarios.single()
        val structuralResult = exampleModule.matchExamplesForScenario(
            feature = feature,
            scenario = scenario,
            examples = listOf(example),
            requestOf = { it.request },
            responseOf = { it.response },
            isPartial = { it.isPartial() },
        ).single().result

        val result = exampleModule.getExistingExampleFiles(feature, scenario, listOf(example)).single().second
        assertThat(result).isEqualTo(structuralResult)
    }

    @Test
    fun `get existing examples should be able to pick mutated and partial examples properly`(@TempDir tempDir: File) {
        val openApiSpec = """
          openapi: 3.0.3
          info:
            title: Sample API
            version: 1.0.0
          paths:
            /persons/{id}:
              patch:
                summary: Create an item in a category
                parameters:
                  - name: id
                    in: path
                    required: true
                    schema:
                      type: integer
                requestBody:
                  required: true
                  content:
                    application/json:
                      schema:
                        ${"$"}ref: '#/components/schemas/PersonBase'
                responses:
                  '200':
                    description: Created item
                    content:
                      application/json:
                        schema:
                          ${"$"}ref: '#/components/schemas/Person'
                  '400':
                    description: Invalid request
                    content:
                      application/json:
                        schema:
                          ${"$"}ref: '#/components/schemas/Error'
          components:
            schemas:
              PersonBase:
                type: object
                required:
                  - name
                  - age
                properties:
                  name:
                    type: string
                  age:
                    type: integer
              Person:
                allOf:
                  - ${"$"}ref: '#/components/schemas/PersonBase'
                  - type: object
                    required:
                      - id
                    properties:
                      id:
                        type: integer
              Error:
                type: object
                required:
                  - message
                properties:
                  message:
                    type: string
          """.trimIndent()
        val feature = OpenApiSpecification.fromYAML(openApiSpec, "api.yaml").toFeature()

        val examplesDir = File(tempDir, "api_examples").apply { mkdirs() }
        val successExamples = listOf(
            ScenarioStub(
                request = HttpRequest("PATCH", "/persons/123"),
                response = HttpResponse(status = 200)
            ),
            ScenarioStub(
                request = HttpRequest("PATCH", "/persons/abc"),
                response = HttpResponse(status = 200)
            )
        ).flatMap { it.toExamples(examplesDir) }
        val badRequestExamples = listOf(
            ScenarioStub(
                request = HttpRequest("PATCH", "/persons/123"),
                response = HttpResponse(status = 400)
            ),
            ScenarioStub(
                request = HttpRequest("PATCH", "/persons/abc"),
                response = HttpResponse(status = 400)
            )
        ).flatMap { it.toExamples(examplesDir) }

        val allExamples = exampleModule.getExamplesFromDir(examplesDir)
        val successScenarioExamples = exampleModule.getExistingExampleFiles(
            feature, feature.scenarios.first { it.status == 200 }, allExamples
        )
        val badRequestScenarioExamples = exampleModule.getExistingExampleFiles(
            feature, feature.scenarios.first { it.status == 400 }, allExamples
        )

        assertThat(successScenarioExamples).hasSize(4)
        assertThat(successScenarioExamples.map { File(it.first.filePath.orEmpty()) }).containsExactlyInAnyOrderElementsOf(successExamples)

        assertThat(badRequestScenarioExamples).hasSize(4)
        assertThat(badRequestScenarioExamples.map { File(it.first.filePath.orEmpty()) }).containsExactlyInAnyOrderElementsOf(badRequestExamples)
    }

    @Nested
    inner class GetExistingExampleFilesDisambiguationTest {
        @Test
        fun `get existing examples should treat response content type as scenario-disambiguating`(@TempDir tempDir: File) {
            val openApiSpec = """
            openapi: 3.0.3
            info:
              title: Sample API
              version: 1.0.0
            paths:
              /hello:
                get:
                  responses:
                    '200':
                      description: ok
                      content:
                        application/json:
                          schema:
                            type: object
                            required:
                              - message
                            properties:
                              message:
                                type: string
                        text/plain:
                          schema:
                            type: string
            """.trimIndent()
            val feature = OpenApiSpecification.fromYAML(openApiSpec, "api.yaml").toFeature()
            val examplesDir = File(tempDir, "api_examples").apply { mkdirs() }

            val jsonExampleFile = examplesDir.resolve("json-response.json").apply {
                writeText(
                    ScenarioStub(
                        request = HttpRequest("GET", "/hello"),
                        response = HttpResponse(status = 200, headers = mapOf(CONTENT_TYPE to "application/json"))
                    ).toJSON().toStringLiteral()
                )
            }

            val textExampleFile = examplesDir.resolve("text-response.json").apply {
                writeText(
                    ScenarioStub(
                        request = HttpRequest("GET", "/hello"),
                        response = HttpResponse(status = 200, headers = mapOf(CONTENT_TYPE to "text/plain"))
                    ).toJSON().toStringLiteral()
                )
            }

            val allExamples = exampleModule.getExamplesFromDir(examplesDir)
            val jsonScenario = feature.scenarios.first { it.status == 200 && it.responseContentType == "application/json" }
            val jsonScenarioExamples = exampleModule.getExistingExampleFiles(feature, jsonScenario, allExamples)
            assertThat(jsonScenarioExamples.map { File(it.first.filePath.orEmpty()) }).containsExactly(jsonExampleFile)

            val textScenario = feature.scenarios.first { it.status == 200 && it.responseContentType == "text/plain" }
            val textScenarioExamples = exampleModule.getExistingExampleFiles(feature, textScenario, allExamples)
            assertThat(textScenarioExamples.map { File(it.first.filePath.orEmpty()) }).containsExactly(textExampleFile)
        }

        @Test
        fun `get existing examples should treat request content type as scenario-disambiguating`(@TempDir tempDir: File) {
            val openApiSpec = """
            openapi: 3.0.3
            info:
              title: Sample API
              version: 1.0.0
            paths:
              /hello:
                post:
                  requestBody:
                    required: true
                    content:
                      application/json:
                        schema:
                          type: object
                      text/plain:
                        schema:
                          type: string
                  responses:
                    '200':
                      description: ok
                      content:
                        text/plain:
                          schema:
                            type: string
            """.trimIndent()
            val feature = OpenApiSpecification.fromYAML(openApiSpec, "api.yaml").toFeature()
            val examplesDir = File(tempDir, "api_examples").apply { mkdirs() }

            val jsonExampleFile = examplesDir.resolve("json-request.json").apply {
                writeText(
                    ScenarioStub(
                        request = HttpRequest("POST", "/hello", headers = mapOf(CONTENT_TYPE to "application/json")),
                        response = HttpResponse(status = 200, headers = mapOf(CONTENT_TYPE to "text/plain"))
                    ).toJSON().toStringLiteral()
                )
            }

            val textExampleFile = examplesDir.resolve("text-request.json").apply {
                writeText(
                    ScenarioStub(
                        request = HttpRequest("POST", "/hello", headers = mapOf(CONTENT_TYPE to "text/plain")),
                        response = HttpResponse(status = 200, headers = mapOf(CONTENT_TYPE to "text/plain"))
                    ).toJSON().toStringLiteral()
                )
            }

            val allExamples = exampleModule.getExamplesFromDir(examplesDir)
            val jsonScenario = feature.scenarios.first { it.method == "POST" && it.path == "/hello" && it.requestContentType == "application/json" }
            val jsonScenarioExamples = exampleModule.getExistingExampleFiles(feature, jsonScenario, allExamples)
            assertThat(jsonScenarioExamples.map { File(it.first.filePath.orEmpty()) }).containsExactly(jsonExampleFile)

            val textScenario = feature.scenarios.first { it.method == "POST" && it.path == "/hello" && it.requestContentType == "text/plain" }
            val textScenarioExamples = exampleModule.getExistingExampleFiles(feature, textScenario, allExamples)
            assertThat(textScenarioExamples.map { File(it.first.filePath.orEmpty()) }).containsExactly(textExampleFile)
        }

        @Test
        fun `get existing examples should treat method as scenario-disambiguating`(@TempDir tempDir: File) {
            val openApiSpec = """
            openapi: 3.0.3
            info:
              title: Sample API
              version: 1.0.0
            paths:
              /hello:
                get:
                  responses:
                    '200':
                      description: ok
                      content:
                        text/plain:
                          schema:
                            type: string
                post:
                  responses:
                    '200':
                      description: ok
                      content:
                        text/plain:
                          schema:
                            type: string
            """.trimIndent()
            val feature = OpenApiSpecification.fromYAML(openApiSpec, "api.yaml").toFeature()
            val examplesDir = File(tempDir, "api_examples").apply { mkdirs() }

            val getExampleFile = examplesDir.resolve("get-example.json").apply {
                writeText(
                    ScenarioStub(
                        request = HttpRequest("GET", "/hello"),
                        response = HttpResponse(status = 200, headers = mapOf(CONTENT_TYPE to "text/plain"))
                    ).toJSON().toStringLiteral()
                )
            }

            val postExampleFile = examplesDir.resolve("post-example.json").apply {
                writeText(
                    ScenarioStub(
                        request = HttpRequest("POST", "/hello"),
                        response = HttpResponse(status = 200, headers = mapOf(CONTENT_TYPE to "text/plain"))
                    ).toJSON().toStringLiteral()
                )
            }

            val allExamples = exampleModule.getExamplesFromDir(examplesDir)
            val getScenario = feature.scenarios.first { it.method == "GET" && it.path == "/hello" && it.status == 200 }
            val getScenarioExamples = exampleModule.getExistingExampleFiles(feature, getScenario, allExamples)
            assertThat(getScenarioExamples.map { File(it.first.filePath.orEmpty()) }).containsExactly(getExampleFile)

            val postScenario = feature.scenarios.first { it.method == "POST" && it.path == "/hello" && it.status == 200 }
            val postScenarioExamples = exampleModule.getExistingExampleFiles(feature, postScenario, allExamples)
            assertThat(postScenarioExamples.map { File(it.first.filePath.orEmpty()) }).containsExactly(postExampleFile)
        }

        @Test
        fun `get existing examples should treat path as scenario-disambiguating`(@TempDir tempDir: File) {
            val openApiSpec = """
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
                      content:
                        text/plain:
                          schema:
                            type: string
              /customers:
                get:
                  responses:
                    '200':
                      description: ok
                      content:
                        text/plain:
                          schema:
                            type: string
            """.trimIndent()
            val feature = OpenApiSpecification.fromYAML(openApiSpec, "api.yaml").toFeature()
            val examplesDir = File(tempDir, "api_examples").apply { mkdirs() }

            val ordersExampleFile = examplesDir.resolve("orders-example.json").apply {
                writeText(
                    ScenarioStub(
                        request = HttpRequest("GET", "/orders"),
                        response = HttpResponse(status = 200, headers = mapOf(CONTENT_TYPE to "text/plain"))
                    ).toJSON().toStringLiteral()
                )
            }

            val customersExampleFile = examplesDir.resolve("customers-example.json").apply {
                writeText(
                    ScenarioStub(
                        request = HttpRequest("GET", "/customers"),
                        response = HttpResponse(status = 200, headers = mapOf(CONTENT_TYPE to "text/plain"))
                    ).toJSON().toStringLiteral()
                )
            }

            val allExamples = exampleModule.getExamplesFromDir(examplesDir)
            val ordersScenario = feature.scenarios.first { it.method == "GET" && it.path == "/orders" && it.status == 200 }
            val ordersScenarioExamples = exampleModule.getExistingExampleFiles(feature, ordersScenario, allExamples)
            assertThat(ordersScenarioExamples.map { File(it.first.filePath.orEmpty()) }).containsExactly(ordersExampleFile)

            val customersScenario = feature.scenarios.first { it.method == "GET" && it.path == "/customers" && it.status == 200 }
            val customersScenarioExamples = exampleModule.getExistingExampleFiles(feature, customersScenario, allExamples)
            assertThat(customersScenarioExamples.map { File(it.first.filePath.orEmpty()) }).containsExactly(customersExampleFile)
        }

        @Test
        fun `get existing examples should treat status as scenario-disambiguating`(@TempDir tempDir: File) {
            val openApiSpec = """
            openapi: 3.0.3
            info:
              title: Sample API
              version: 1.0.0
            paths:
              /hello:
                get:
                  responses:
                    '200':
                      description: ok
                      content:
                        text/plain:
                          schema:
                            type: string
                    '400':
                      description: bad request
                      content:
                        text/plain:
                          schema:
                            type: string
            """.trimIndent()
            val feature = OpenApiSpecification.fromYAML(openApiSpec, "api.yaml").toFeature()
            val examplesDir = File(tempDir, "api_examples").apply { mkdirs() }

            val okExampleFile = examplesDir.resolve("ok-example.json").apply {
                writeText(
                    ScenarioStub(
                        request = HttpRequest("GET", "/hello"),
                        response = HttpResponse(status = 200, headers = mapOf(CONTENT_TYPE to "text/plain"))
                    ).toJSON().toStringLiteral()
                )
            }

            val badRequestExampleFile = examplesDir.resolve("bad-request-example.json").apply {
                writeText(
                    ScenarioStub(
                        request = HttpRequest("GET", "/hello"),
                        response = HttpResponse(status = 400, headers = mapOf(CONTENT_TYPE to "text/plain"))
                    ).toJSON().toStringLiteral()
                )
            }

            val allExamples = exampleModule.getExamplesFromDir(examplesDir)
            val okScenario = feature.scenarios.first { it.method == "GET" && it.path == "/hello" && it.status == 200 }
            val okScenarioExamples = exampleModule.getExistingExampleFiles(feature, okScenario, allExamples)
            assertThat(okScenarioExamples.map { File(it.first.filePath.orEmpty()) }).containsExactly(okExampleFile)

            val badRequestScenario = feature.scenarios.first { it.method == "GET" && it.path == "/hello" && it.status == 400 }
            val badRequestScenarioExamples = exampleModule.getExistingExampleFiles(feature, badRequestScenario, allExamples)
            assertThat(badRequestScenarioExamples.map { File(it.first.filePath.orEmpty()) }).containsExactly(badRequestExampleFile)
        }

        @Test
        fun `get existing examples should retain url path param mismatch when structure matches`(@TempDir tempDir: File) {
            val openApiSpec = """
            openapi: 3.0.3
            info:
              title: Sample API
              version: 1.0.0
            paths:
              /orders/{id}:
                get:
                  parameters:
                    - name: id
                      in: path
                      required: true
                      schema:
                        type: integer
                  responses:
                    '200':
                      description: ok
                      content:
                        text/plain:
                          schema:
                            type: string
            """.trimIndent()
            val feature = OpenApiSpecification.fromYAML(openApiSpec, "api.yaml").toFeature()
            val scenario = feature.scenarios.first { it.method == "GET" && it.status == 200 }
            val examplesDir = File(tempDir, "api_examples").apply { mkdirs() }
            val mismatchedExampleFile = examplesDir.resolve("path-param-type-mismatch.json").apply {
                writeText(
                    ScenarioStub(
                        request = HttpRequest("GET", "/orders/abc"),
                        response = HttpResponse(status = 200, headers = mapOf(CONTENT_TYPE to "text/plain"))
                    ).toJSON().toStringLiteral()
                )
            }

            val allExamples = exampleModule.getExamplesFromDir(examplesDir)
            val matchedExamples = exampleModule.getExistingExampleFiles(feature, scenario, allExamples)
            assertThat(matchedExamples.map { File(it.first.filePath.orEmpty()) }).containsExactly(mismatchedExampleFile)
        }

        @Test
        fun `get existing examples should attach 405 undeclared request variant failures to the owning scenario`(@TempDir tempDir: File) {
            val openApiSpec = """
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
            """.trimIndent()
            val feature = OpenApiSpecification.fromYAML(openApiSpec, "api.yaml").toFeature()
            val examplesDir = File(tempDir, "api_examples").apply { mkdirs() }
            val exampleFile = examplesDir.resolve("declared-method-405.json").apply {
                writeText(
                    ScenarioStub(
                        request = HttpRequest("PUT", "/orders", headers = mapOf(CONTENT_TYPE to "application/json")),
                        response = HttpResponse(status = 405, headers = mapOf(CONTENT_TYPE to "application/json"))
                    ).toJSON().toStringLiteral()
                )
            }

            val allExamples = exampleModule.getExamplesFromDir(examplesDir)
            val scenario = feature.scenarios.single { it.method == "PUT" && it.path == "/orders" && it.status == 405 }
            val matchedExamples = exampleModule.getExistingExampleFiles(feature, scenario, allExamples)

            assertThat(matchedExamples.map { File(it.first.filePath.orEmpty()) }).containsExactly(exampleFile)
            assertThat(matchedExamples.single().second.reportString())
                .contains("Expected method not to be one of GET, PUT")
        }

        @Test
        fun `get existing examples should attach 415 undeclared request variant failures to the owning scenario`(@TempDir tempDir: File) {
            val openApiSpec = """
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
            """.trimIndent()
            val feature = OpenApiSpecification.fromYAML(openApiSpec, "api.yaml").toFeature()
            val examplesDir = File(tempDir, "api_examples").apply { mkdirs() }
            val exampleFile = examplesDir.resolve("supported-content-type-415.json").apply {
                writeText(
                    ScenarioStub(
                        request = HttpRequest("POST", "/orders", headers = mapOf(CONTENT_TYPE to "application/json")),
                        response = HttpResponse(status = 415, headers = mapOf(CONTENT_TYPE to "application/json"))
                    ).toJSON().toStringLiteral()
                )
            }

            val allExamples = exampleModule.getExamplesFromDir(examplesDir)
            val scenario = feature.scenarios.single { it.method == "POST" && it.path == "/orders" && it.status == 415 }
            val matchedExamples = exampleModule.getExistingExampleFiles(feature, scenario, allExamples)

            assertThat(matchedExamples.map { File(it.first.filePath.orEmpty()) }).containsExactly(exampleFile)
            assertThat(matchedExamples.single().second.reportString())
                .contains("Request Content-Type \"application/json\" is supported by the specification")
        }
    }

    private fun ScenarioStub.toExamples(examplesDir: File): List<File> {
        val nonPartialExample = this.toJSON()
        val partialExample = JSONObjectValue(mapOf("partial" to nonPartialExample))
        val nonPartial = examplesDir.resolve("${UUID.randomUUID()}.json").apply { writeText(nonPartialExample.toStringLiteral()) }
        val partial = examplesDir.resolve("${UUID.randomUUID()}_partial.json").apply { writeText(partialExample.toStringLiteral()) }
        return listOf(nonPartial, partial)
    }

    @Test
    fun `get examples dir paths should include test mock and implicit dirs with de-duplication`(@TempDir tempDir: File) {
        val contractFile = tempDir.resolve("contracts").apply { mkdirs() }.resolve("api.yaml")
        val absoluteExamplesDir = tempDir.resolve("absolute_examples").apply { mkdirs() }
        val specmaticConfig = mockk<SpecmaticConfig>(relaxed = true).apply {
            every { getTestExampleDirs(contractFile) } returns listOf("shared_examples", absoluteExamplesDir.path)
            every { getStubExampleDirs(contractFile) } returns listOf("shared_examples", "mock_examples")
        }

        val module = ExampleModule(specmaticConfig)
        val dirPaths = module.getExamplesDirPaths(contractFile).map { it.canonicalFile.path }
        assertThat(dirPaths).containsExactlyInAnyOrder(
            absoluteExamplesDir.canonicalFile.path,
            File(".").resolve("shared_examples").canonicalFile.path,
            File(".").resolve("mock_examples").canonicalFile.path,
            contractFile.parentFile.resolve("api_examples").canonicalFile.path
        )
    }

    @Test
    fun `get examples dir paths should include implicit dir when config has no examples`(@TempDir tempDir: File) {
        val contractFile = tempDir.resolve("service.yaml")
        val specmaticConfig = mockk<SpecmaticConfig>(relaxed = true).apply {
            every { getTestExampleDirs(contractFile) } returns emptyList()
            every { getStubExampleDirs(contractFile) } returns emptyList()
        }

        val module = ExampleModule(specmaticConfig)
        val dirPaths = module.getExamplesDirPaths(contractFile)
        assertThat(dirPaths).containsExactly(contractFile.parentFile.resolve("service_examples"))
    }

    @Test
    fun `get examples dir paths should keep implicit dirs before configured dirs`(@TempDir tempDir: File) {
        val contractFile = tempDir.resolve("contracts").apply { mkdirs() }.resolve("api.yaml")
        val specmaticConfig = mockk<SpecmaticConfig>(relaxed = true).apply {
            every { getTestExampleDirs(contractFile) } returns listOf("test_examples")
            every { getStubExampleDirs(contractFile) } returns listOf("stub_examples")
        }

        val module = ExampleModule(specmaticConfig)
        val dirPaths = module.getExamplesDirPaths(contractFile).map { it.canonicalFile.path }
        val defaultExternal = contractFile.parentFile.resolve("api_examples").canonicalFile.path

        assertThat(dirPaths.first()).isEqualTo(defaultExternal)
        assertThat(dirPaths).containsExactly(
            defaultExternal,
            File(".").resolve("test_examples").canonicalFile.path,
            File(".").resolve("stub_examples").canonicalFile.path
        )
    }

    @Test
    fun `get examples for should load from existing configured and implicit dirs and skip missing dirs`(@TempDir tempDir: File) {
        val contractFile = tempDir.resolve("api.yaml")
        val configuredDir = tempDir.resolve("configured_examples").apply { mkdirs() }
        val implicitDir = tempDir.resolve("api_examples").apply { mkdirs() }
        val nestedConfiguredDir = configuredDir.resolve("nested").apply { mkdirs() }

        val configuredExample = ScenarioStub(request = HttpRequest("GET", "/orders/10"),response = HttpResponse(status = 200)).toJSON().toStringLiteral()
        configuredDir.resolve("configured.json").writeText(configuredExample)
        nestedConfiguredDir.resolve("nested-configured.json").writeText(configuredExample)

        val implicitExample = ScenarioStub(request = HttpRequest("POST", "/orders"),response = HttpResponse(status = 201)).toJSON().toStringLiteral()
        implicitDir.resolve("implicit.json").writeText(implicitExample)

        val specmaticConfig = mockk<SpecmaticConfig>(relaxed = true).apply {
            every { getTestExampleDirs(contractFile) } returns listOf(configuredDir.absolutePath, "missing_examples")
            every { getStubExampleDirs(contractFile) } returns emptyList()
        }

        val module = ExampleModule(specmaticConfig)
        val loadedExamples = module.getExamplesFor(contractFile).map { File(it.filePath.orEmpty()).name }

        assertThat(loadedExamples).containsExactlyInAnyOrder("configured.json", "nested-configured.json", "implicit.json")
    }

    @Test
    fun `get schema examples for should accumulate examples across configured and implicit dirs`(@TempDir tempDir: File) {
        val contractFile = tempDir.resolve("api.yaml")
        val configuredDir = tempDir.resolve("configured_examples").apply { mkdirs() }
        val implicitDir = tempDir.resolve("api_examples").apply { mkdirs() }
        val nestedConfiguredDir = configuredDir.resolve("nested").apply { mkdirs() }

        configuredDir.resolve("resource.order.example.json").writeText("""{"id": 10}""")
        nestedConfiguredDir.resolve("resource.nested.example.json").writeText("""{"id": 30}""")
        implicitDir.resolve("resource.customer.example.json").writeText("""{"id": 20}""")

        val specmaticConfig = mockk<SpecmaticConfig>(relaxed = true).apply {
            every { getTestExampleDirs(contractFile) } returns listOf(configuredDir.absolutePath)
            every { getStubExampleDirs(contractFile) } returns emptyList()
        }

        val module = ExampleModule(specmaticConfig)
        val schemaExamples = module.getSchemaExamplesFor(contractFile)

        assertThat(schemaExamples.map { it.file.name })
            .containsExactlyInAnyOrder("resource.order.example.json", "resource.nested.example.json", "resource.customer.example.json")
    }

    @Test
    fun `getFirstExampleDir should return common dir when paths match via canonicalization relative vs absolute`(@TempDir tempDir: File) {
        val contractFile = tempDir.resolve("contracts").apply { mkdirs() }.resolve("api.yaml")
        val shared = tempDir.resolve("shared_examples").apply { mkdirs() }
        val specmaticConfig = mockk<SpecmaticConfig>(relaxed = true).apply {
            every { getTestExampleDirs(contractFile) } returns listOf(shared.path)
            every { getStubExampleDirs(contractFile) } returns listOf(shared.canonicalPath)
        }

        val module = ExampleModule(specmaticConfig)
        val dir = module.getFirstExampleDir(contractFile)
        assertThat(dir.canonicalFile).isEqualTo(shared.canonicalFile)
    }

    @Test
    fun `getFirstExampleDir should treat dot-segment paths as common via canonicalization`(@TempDir tempDir: File) {
        val contractFile = tempDir.resolve("contracts").apply { mkdirs() }.resolve("api.yaml")
        val shared = tempDir.resolve("shared_examples").apply { mkdirs() }
        val testPath = shared.path // .../shared_examples
        val stubPath = shared.parentFile.resolve("./shared_examples").path // ..././shared_examples
        val specmaticConfig = mockk<SpecmaticConfig>(relaxed = true).apply {
            every { getTestExampleDirs(contractFile) } returns listOf(testPath)
            every { getStubExampleDirs(contractFile) } returns listOf(stubPath)
        }

        val module = ExampleModule(specmaticConfig)
        val dir = module.getFirstExampleDir(contractFile)
        assertThat(dir.canonicalFile).isEqualTo(shared.canonicalFile)
    }

    @Test
    fun `getFirstExampleDir should pick earliest common by test order when multiple commons exist`(@TempDir tempDir: File) {
        val contractFile = tempDir.resolve("contracts").apply { mkdirs() }.resolve("api.yaml")
        val common1 = tempDir.resolve("common_1").apply { mkdirs() }
        val common2 = tempDir.resolve("common_2").apply { mkdirs() }
        val specmaticConfig = mockk<SpecmaticConfig>(relaxed = true).apply {
            every { getTestExampleDirs(contractFile) } returns listOf(tempDir.resolve("test_only").path, common2.path, common1.path)
            every { getStubExampleDirs(contractFile) } returns listOf(common1.path, common2.path, tempDir.resolve("stub_only").path)
        }

        val module = ExampleModule(specmaticConfig)
        val dir = module.getFirstExampleDir(contractFile)
        assertThat(dir.canonicalFile).isEqualTo(common2.canonicalFile)
    }

    @Test
    fun `getFirstExampleDir should return first test examples dir when present even if stub dirs exist`(@TempDir tempDir: File) {
        val contractFile = tempDir.resolve("contracts").apply { mkdirs() }.resolve("api.yaml")
        val specmaticConfig = mockk<SpecmaticConfig>(relaxed = true).apply {
            every { getTestExampleDirs(contractFile) } returns listOf("test_examples_1", "test_examples_2")
            every { getStubExampleDirs(contractFile) } returns listOf("stub_examples_1")
        }

        val module = ExampleModule(specmaticConfig)
        val dir = module.getFirstExampleDir(contractFile)
        assertThat(dir).isEqualTo(File("test_examples_1"))
    }

    @Test
    fun `getFirstExampleDir should return first stub examples dir when no test dirs exist`(@TempDir tempDir: File) {
        val contractFile = tempDir.resolve("contracts").apply { mkdirs() }.resolve("api.yaml")
        val specmaticConfig = mockk<SpecmaticConfig>(relaxed = true).apply {
            every { getTestExampleDirs(contractFile) } returns emptyList()
            every { getStubExampleDirs(contractFile) } returns listOf("stub_examples_1", "stub_examples_2")
        }

        val module = ExampleModule(specmaticConfig)
        val dir = module.getFirstExampleDir(contractFile)
        assertThat(dir).isEqualTo(File("stub_examples_1"))
    }

    @Test
    fun `getFirstExampleDir should not pick test examples of another spec`(@TempDir tempDir: File) {
        val sutSpec = tempDir.resolve("sut-only.yaml").apply { writeText("openapi: 3.0.0") }
        val dependencySpec = tempDir.resolve("dependency-only.yaml").apply { writeText("openapi: 3.0.0") }
        val sutTestExamplesDir = tempDir.resolve("sut_test_examples").apply { mkdirs() }
        val dependencyStubExamplesDir = tempDir.resolve("dependency_stub_examples").apply { mkdirs() }
        val source = SourceV3.create(filesystem = SourceV3.FileSystem(directory = tempDir.canonicalPath))

        val sut = TestServiceConfig(
            service = RefOrValue.Value(
                CommonServiceConfig(
                    definitions = listOf(
                        Definition(
                            Definition.Value(
                                source = RefOrValue.Value(source),
                                specs = listOf(SpecificationDefinition.StringValue(sutSpec.name))
                            )
                        )
                    ),
                    data = Data(
                        examples = RefOrValue.Value(
                            listOf(RefOrValue.Value(ExampleDirectories(directories = listOf(sutTestExamplesDir.canonicalPath))))
                        )
                    )
                )
            )
        )

        val dependencies = MockServiceConfig(
            services = listOf(
                MockServiceConfig.Value(
                    service = RefOrValue.Value(
                        CommonServiceConfig(
                            definitions = listOf(
                                Definition(
                                    Definition.Value(
                                        source = RefOrValue.Value(source),
                                        specs = listOf(SpecificationDefinition.StringValue(dependencySpec.name))
                                    )
                                )
                            ),
                            data = Data(
                                examples = RefOrValue.Value(
                                    listOf(RefOrValue.Value(ExampleDirectories(directories = listOf(dependencyStubExamplesDir.canonicalPath))))
                                )
                            )
                        )
                    )
                )
            )
        )

        val specmaticConfig = SpecmaticConfigV3Impl(
            file = tempDir.resolve("specmatic.yaml"),
            specmaticConfig = SpecmaticConfigV3(version = SpecmaticConfigVersion.VERSION_3, systemUnderTest = sut, dependencies = dependencies)
        )

        val module = ExampleModule(specmaticConfig)
        val dir = module.getFirstExampleDir(dependencySpec)
        assertThat(dir.canonicalFile).isEqualTo(dependencyStubExamplesDir.canonicalFile)
    }

    @Test
    fun `getFirstExampleDir should return implicit examples dir when config has no dirs`(@TempDir tempDir: File) {
        val contractFile = tempDir.resolve("contracts").apply { mkdirs() }.resolve("service.yaml")
        val specmaticConfig = mockk<SpecmaticConfig>(relaxed = true).apply {
            every { getTestExampleDirs(contractFile) } returns emptyList()
            every { getStubExampleDirs(contractFile) } returns emptyList()
        }

        val module = ExampleModule(specmaticConfig)
        val dir = module.getFirstExampleDir(contractFile)
        val expectedImplicit = contractFile.absoluteFile.parentFile.resolve("service_examples")
        assertThat(dir.canonicalFile).isEqualTo(expectedImplicit.canonicalFile)
    }

    @Test
    fun `getFirstExampleDir should not require configured dir to exist`(@TempDir tempDir: File) {
        val contractFile = tempDir.resolve("api.yaml")
        val missingDir = tempDir.resolve("does_not_exist").path
        val specmaticConfig = mockk<SpecmaticConfig>(relaxed = true).apply {
            every { getTestExampleDirs(contractFile) } returns listOf(missingDir)
            every { getStubExampleDirs(contractFile) } returns emptyList()
        }

        val module = ExampleModule(specmaticConfig)
        val dir = module.getFirstExampleDir(contractFile)
        assertThat(dir.path).isEqualTo(File(missingDir).path)
        assertThat(dir.exists()).isFalse()
    }

    @Test
    fun `getCandidateExampleFiles should return all JSON files in example directories`(@TempDir tempDir: File) {
        val contractFile = tempDir.resolve("api.yaml")
        val testDir = tempDir.resolve("test_examples").apply { mkdirs() }
        val stubDir = tempDir.resolve("stub_examples").apply { mkdirs() }

        // Create implicit examples
        tempDir.resolve("api_examples").apply { mkdirs() }.resolve("implicit1.json").writeText("{}")
        tempDir.resolve("api_examples").apply { mkdirs() }.resolve("implicit2.json").writeText("{}")

        // Create test examples
        tempDir.resolve("test_examples").resolve("test1.json").writeText("{}")
        tempDir.resolve("test_examples").resolve("test2.json").writeText("{}")
        tempDir.resolve("test_examples").resolve("nested").apply { mkdirs() }.resolve("nested-test.json").writeText("{}")
        tempDir.resolve("test_examples").resolve("test.txt").writeText("not json")

        // Create stub examples
        tempDir.resolve("stub_examples").resolve("stub1.json").writeText("{}")
        tempDir.resolve("stub_examples").resolve("stub2.json").writeText("{}")

        val specmaticConfig = mockk<SpecmaticConfig>(relaxed = true).apply {
            every { getTestExampleDirs(contractFile) } returns listOf(testDir.path)
            every { getStubExampleDirs(contractFile) } returns listOf(stubDir.path)
        }

        val module = ExampleModule(specmaticConfig)
        val files = module.getCandidateExampleFiles(contractFile)
        assertThat(files.map { it.name }).hasSize(7).containsExactlyInAnyOrder(
            "implicit1.json",
            "implicit2.json",
            "test1.json",
            "test2.json",
            "nested-test.json",
            "stub1.json",
            "stub2.json"
        )
    }
}
