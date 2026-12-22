package io.specmatic.core.config.v3

import io.specmatic.core.SpecmaticConfig
import io.specmatic.core.config.ConfigPathMapper
import io.specmatic.core.config.KeyStoreConfiguration
import io.specmatic.core.config.validation.ConfigValidationResult
import io.specmatic.core.config.validation.SpecmaticConfigValidator
import io.specmatic.core.loadSpecmaticConfig
import io.specmatic.core.toKeyData
import io.specmatic.reporter.model.SpecType
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.security.KeyStore

class FixturesConfigTest {
    private val validator = SpecmaticConfigValidator()

    @Test
    fun `rejects root level fixtures keyword in v3 config`() {
        val yaml = """
            version: 3
            fixtures:
              http:
                certificates:
                  - baseUrl: "https://secure.example.com"
                    clientCert:
                      keyStore:
                        file: "./certs/client.p12"
        """.trimIndent()

        val result = validator.validate(yaml)

        assertThat(result).isInstanceOf(ConfigValidationResult.Invalid::class.java)
    }

    @Test
    fun `validates fixtures under test and mock runOptions for all supported spec types`() {
        val yaml = """
            version: 3
            systemUnderTest:
              service:
                definitions: []
                runOptions:
                  openapi:
                    fixtures:
                      http:
                        certificates:
                          - baseUrl: "https://secure.example.com"
                            clientCert:
                              ${'$'}ref: "#/components/certificates/clientCert"
                  asyncapi:
                    fixtures:
                      http:
                        certificates:
                          - baseUrl: "*"
                            clientCert:
                              keyStore:
                                file: "./certs/async.p12"
                  graphqlsdl:
                    fixtures:
                      http:
                        certificates:
                          - baseUrl: "https://gql.example.com"
                            clientCert:
                              ${'$'}ref: "#/components/certificates/clientCert"
                  protobuf:
                    host: "localhost"
                    port: 9090
                    fixtures:
                      http:
                        certificates:
                          - baseUrl: "https://grpc.example.com"
                            clientCert:
                              ${'$'}ref: "#/components/certificates/clientCert"
            dependencies:
              services:
                - service:
                    definitions: []
                    runOptions:
                      openapi:
                        fixtures:
                          http:
                            certificates:
                              - baseUrl: "https://mock-openapi.example.com"
                                clientCert:
                                  ${'$'}ref: "#/components/certificates/clientCert"
                      asyncapi:
                        fixtures:
                          http:
                            certificates:
                              - baseUrl: "https://mock-async.example.com"
                                clientCert:
                                  ${'$'}ref: "#/components/certificates/clientCert"
                      graphqlsdl:
                        fixtures:
                          http:
                            certificates:
                              - baseUrl: "https://mock-gql.example.com"
                                clientCert:
                                  ${'$'}ref: "#/components/certificates/clientCert"
                      protobuf:
                        fixtures:
                          http:
                            certificates:
                              - baseUrl: "https://mock-grpc.example.com"
                                clientCert:
                                  ${'$'}ref: "#/components/certificates/clientCert"
            components:
              certificates:
                clientCert:
                  keyStore:
                    file: "./certs/client.p12"
                    password: "secret"
                  keyStorePassword: "secret"
        """.trimIndent()

        val result = validator.validate(yaml)

        assertThat(result).isInstanceOf(ConfigValidationResult.Valid::class.java)
    }

    @Test
    fun `rejects invalid baseUrl unresolved ref and duplicate entries under runOptions fixtures`() {
        val yaml = """
            version: 3
            systemUnderTest:
              service:
                definitions: []
                runOptions:
                  openapi:
                    fixtures:
                      http:
                        certificates:
                          - baseUrl: "   "
                            clientCert:
                              keyStore:
                                file: "./certs/a.p12"
                          - baseUrl: "http://example.com"
                            clientCert:
                              keyStore:
                                file: "./certs/b.p12"
                          - baseUrl: "https://secure.example.com/a"
                            clientCert:
                              ${'$'}ref: "#/components/certificates/missing"
                          - baseUrl: "https://SECURE.EXAMPLE.COM/b"
                            clientCert:
                              keyStore:
                                file: "./certs/c.p12"
                          - baseUrl: "*"
                            clientCert:
                              keyStore:
                                file: "./certs/d.p12"
                          - baseUrl: "*"
                            clientCert:
                              keyStore:
                                file: "./certs/e.p12"
        """.trimIndent()

        val result = validator.validate(yaml)

        assertThat(result).isInstanceOf(ConfigValidationResult.Invalid::class.java)
        val invalid = result as ConfigValidationResult.Invalid
        assertThat(invalid.output.map { it.instanceLocation })
            .contains(
                "/systemUnderTest/service/runOptions/openapi/fixtures/http/certificates/0/baseUrl",
                "/systemUnderTest/service/runOptions/openapi/fixtures/http/certificates/1/baseUrl",
                "/systemUnderTest/service/runOptions/openapi/fixtures/http/certificates/2/clientCert",
                "/systemUnderTest/service/runOptions/openapi/fixtures/http/certificates/3/baseUrl",
                "/systemUnderTest/service/runOptions/openapi/fixtures/http/certificates/5/baseUrl",
            )
    }

    @Test
    fun `maps relative keystore paths inside test and mock runOptions fixtures`(@TempDir tempDir: File) {
        val configFile = tempDir.resolve("specmatic.yaml")
        configFile.writeText(
            """
                version: 3
                systemUnderTest:
                  service:
                    definitions: []
                    runOptions:
                      openapi:
                        fixtures:
                          http:
                            certificates:
                              - baseUrl: "https://secure.example.com"
                                clientCert:
                                  keyStore:
                                    file: "./certs/test.p12"
                dependencies:
                  services:
                    - service:
                        definitions: []
                        runOptions:
                          asyncapi:
                            fixtures:
                              http:
                                certificates:
                                  - baseUrl: "https://mock.example.com"
                                    clientCert:
                                      keyStore:
                                        directory: "./certs/mock"
            """.trimIndent()
        )

        val loaded = loadSpecmaticConfig(configFile.path) as SpecmaticConfigV3Impl
        val visited = mutableMapOf<String, String>()
        fun recordingMapper(location: String): ConfigPathMapper = object : ConfigPathMapper {
            override fun child(index: Int): ConfigPathMapper = recordingMapper("$location[$index]")
            override fun child(segment: String): ConfigPathMapper =
                recordingMapper(if (location.isEmpty()) segment else "$location.$segment")
            override fun map(path: String, baseDirectory: File): String {
                visited[location] = path
                return "mapped:$path"
            }
        }

        val mapped = loaded.specmaticConfig.mapPaths(recordingMapper(""), tempDir)
        val testCert = (mapped.systemUnderTest?.service as RefOrValue.Value).value.runOptions
            ?.let { (it as RefOrValue.Value).value.openapi?.fixtures?.http?.certificates?.single()?.clientCert as RefOrValue.Value }
            ?.value?.keyStore
        val mockCert = (mapped.dependencies?.services?.single()?.service as RefOrValue.Value).value.runOptions
            ?.let { (it as RefOrValue.Value).value.asyncapi?.fixtures?.http?.certificates?.single()?.clientCert as RefOrValue.Value }
            ?.value?.keyStore

        assertThat(testCert).isEqualTo(KeyStoreConfiguration.FileBasedConfig(file = "mapped:./certs/test.p12"))
        assertThat(mockCert).isEqualTo(KeyStoreConfiguration.DirectoryBasedConfig(directory = "mapped:./certs/mock"))
        assertThat(visited).containsKeys(
            "systemUnderTest.service.runOptions.openapi.fixtures.http.certificates[0].clientCert.keyStore.file",
            "dependencies.services[0].service.runOptions.asyncapi.fixtures.http.certificates[0].clientCert.keyStore.directory",
        )
    }

    @Test
    fun `isolates test and mock fixture certs by specType and mode`(@TempDir tempDir: File) {
        val certsDir = tempDir.resolve("certs").apply { mkdirs() }
        val openApiTestStore = createEmptyKeyStore(certsDir.resolve("oa-test.p12"), "PKCS12", "secret")
        val asyncTestStore = createEmptyKeyStore(certsDir.resolve("async-test.p12"), "PKCS12", "secret")
        val openApiMockStore = createEmptyKeyStore(certsDir.resolve("oa-mock.p12"), "PKCS12", "secret")

        val configFile = tempDir.resolve("specmatic.yaml")
        configFile.writeText(
            """
                version: 3
                systemUnderTest:
                  service:
                    definitions: []
                    runOptions:
                      openapi:
                        fixtures:
                          http:
                            certificates:
                              - baseUrl: "*"
                                clientCert:
                                  ${'$'}ref: "#/components/certificates/openApiTest"
                      asyncapi:
                        fixtures:
                          http:
                            certificates:
                              - baseUrl: "*"
                                clientCert:
                                  ${'$'}ref: "#/components/certificates/asyncTest"
                dependencies:
                  services:
                    - service:
                        definitions: []
                        runOptions:
                          openapi:
                            fixtures:
                              http:
                                certificates:
                                  - baseUrl: "*"
                                    clientCert:
                                      ${'$'}ref: "#/components/certificates/openApiMock"
                components:
                  certificates:
                    openApiTest:
                      keyStore:
                        file: "./certs/${openApiTestStore.name}"
                        password: "secret"
                        alias: "oa-test"
                      keyStorePassword: "secret"
                    asyncTest:
                      keyStore:
                        file: "./certs/${asyncTestStore.name}"
                        password: "secret"
                        alias: "async-test"
                      keyStorePassword: "secret"
                    openApiMock:
                      keyStore:
                        file: "./certs/${openApiMockStore.name}"
                        password: "secret"
                        alias: "oa-mock"
                      keyStorePassword: "secret"
            """.trimIndent()
        )

        val config: SpecmaticConfig = loadSpecmaticConfig(configFile.path)

        val openApiTest = config.getTestFixturesHttpsConfiguration(SpecType.OPENAPI).toKeyDataRegistry { it.toKeyData("fixture") }
        val asyncTest = config.getTestFixturesHttpsConfiguration(SpecType.ASYNCAPI).toKeyDataRegistry { it.toKeyData("fixture") }
        val openApiMock = config.getMockFixturesHttpsConfiguration(SpecType.OPENAPI).toKeyDataRegistry { it.toKeyData("fixture") }
        val asyncMock = config.getMockFixturesHttpsConfiguration(SpecType.ASYNCAPI).toKeyDataRegistry { it.toKeyData("fixture") }

        assertThat(openApiTest.get("any.example.com", -1)?.keyAlias).isEqualTo("oa-test")
        assertThat(asyncTest.get("any.example.com", -1)?.keyAlias).isEqualTo("async-test")
        assertThat(openApiMock.get("any.example.com", -1)?.keyAlias).isEqualTo("oa-mock")
        assertThat(asyncMock.hasAny()).isFalse()
    }

    @Test
    fun `merges mock fixtures across dependency services and fails on conflicting certs`(@TempDir tempDir: File) {
        val certsDir = tempDir.resolve("certs").apply { mkdirs() }
        val firstStore = createEmptyKeyStore(certsDir.resolve("first.p12"), "PKCS12", "secret")
        val secondStore = createEmptyKeyStore(certsDir.resolve("second.p12"), "PKCS12", "secret")

        val mergedFile = tempDir.resolve("merged.yaml")
        mergedFile.writeText(
            """
                version: 3
                dependencies:
                  services:
                    - service:
                        definitions: []
                        runOptions:
                          openapi:
                            fixtures:
                              http:
                                certificates:
                                  - baseUrl: "https://a.example.com"
                                    clientCert:
                                      keyStore:
                                        file: "./certs/${firstStore.name}"
                                        password: "secret"
                                        alias: "first"
                                      keyStorePassword: "secret"
                    - service:
                        definitions: []
                        runOptions:
                          openapi:
                            fixtures:
                              http:
                                certificates:
                                  - baseUrl: "https://b.example.com"
                                    clientCert:
                                      keyStore:
                                        file: "./certs/${secondStore.name}"
                                        password: "secret"
                                        alias: "second"
                                      keyStorePassword: "secret"
            """.trimIndent()
        )
        val mergedRegistry = loadSpecmaticConfig(mergedFile.path)
            .getMockFixturesHttpsConfiguration(SpecType.OPENAPI)
            .toKeyDataRegistry { it.toKeyData("fixture") }

        assertThat(mergedRegistry.get("a.example.com", -1)?.keyAlias).isEqualTo("first")
        assertThat(mergedRegistry.get("b.example.com", -1)?.keyAlias).isEqualTo("second")

        val conflictFile = tempDir.resolve("conflict.yaml")
        conflictFile.writeText(
            """
                version: 3
                dependencies:
                  services:
                    - service:
                        definitions: []
                        runOptions:
                          openapi:
                            fixtures:
                              http:
                                certificates:
                                  - baseUrl: "https://a.example.com"
                                    clientCert:
                                      keyStore:
                                        file: "./certs/${firstStore.name}"
                                        password: "secret"
                                        alias: "first"
                                      keyStorePassword: "secret"
                    - service:
                        definitions: []
                        runOptions:
                          openapi:
                            fixtures:
                              http:
                                certificates:
                                  - baseUrl: "https://a.example.com"
                                    clientCert:
                                      keyStore:
                                        file: "./certs/${secondStore.name}"
                                        password: "secret"
                                        alias: "second"
                                      keyStorePassword: "secret"
            """.trimIndent()
        )
        val conflictRegistry = loadSpecmaticConfig(conflictFile.path)
            .getMockFixturesHttpsConfiguration(SpecType.OPENAPI)

        assertThatThrownBy { conflictRegistry.toKeyDataRegistry { it.toKeyData("fixture") } }
            .isInstanceOf(IllegalArgumentException::class.java)
            .hasMessageContaining("Multiple certificates found")
    }

    @Test
    fun `v2 config returns empty test and mock fixtures https configurations`(@TempDir tempDir: File) {
        val certsDir = tempDir.resolve("certs").apply { mkdirs() }
        createEmptyKeyStore(certsDir.resolve("test.p12"), "PKCS12", "secret")

        val configFile = tempDir.resolve("specmatic.yaml")
        configFile.writeText(
            """
                version: 2
                test:
                  https:
                    keyStore:
                      file: "./certs/test.p12"
                    keyStorePassword: "secret"
            """.trimIndent()
        )

        val config = loadSpecmaticConfig(configFile.path)

        assertThat(config.getTestFixturesHttpsConfiguration(SpecType.OPENAPI).toKeyDataRegistry { it.toKeyData("fixture") }.hasAny()).isFalse()
        assertThat(config.getMockFixturesHttpsConfiguration(SpecType.OPENAPI).toKeyDataRegistry { it.toKeyData("fixture") }.hasAny()).isFalse()
    }

    private fun createEmptyKeyStore(file: File, type: String, password: String): File {
        val keyStore = KeyStore.getInstance(type)
        keyStore.load(null, password.toCharArray())
        file.outputStream().use { out -> keyStore.store(out, password.toCharArray()) }
        return file
    }
}
