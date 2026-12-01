package io.specmatic.test

import io.ktor.network.tls.certificates.generateCertificate
import io.specmatic.core.IncomingMtlsRegistry
import io.specmatic.core.KeyDataRegistry
import io.specmatic.core.pattern.ContractException
import io.specmatic.core.HttpRequest
import io.specmatic.core.HttpResponse
import io.specmatic.core.KeyData
import io.specmatic.core.parseGherkinStringToFeature
import io.specmatic.proxy.Proxy
import io.specmatic.proxy.ProxyTlsSource
import io.specmatic.proxy.RealFileWriter
import io.specmatic.proxy.resolveProxyTls
import io.specmatic.stub.HttpStub
import io.specmatic.stub.HttpStubResponse
import io.specmatic.stub.RequestHandler
import io.specmatic.stub.SpecmaticConfigSource
import io.specmatic.testPort
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import java.io.File
import java.io.IOException
import java.security.KeyStore

class SpecmaticProxyMtlsTest {
    @TempDir
    lateinit var tempDir: File

    @ParameterizedTest
    @CsvSource(
        "false,false,false,jks", "true,false,false,jks", "false,true,false,jks", "true,true,false,jks",
        "false,false,true,jks", "true,false,true,jks", "false,true,true,jks", "true,true,true,jks",
        "false,true,false,p12", "true,true,false,p12",
        "false,true,false,pfx", "true,true,false,pfx",
    )
    fun `records over independent incoming and outgoing TLS connections`(
        incomingMtls: Boolean,
        outgoingMtls: Boolean,
        explicitTls: Boolean,
        extension: String,
    ) {
        val targetPort = testPort()
        val recorderPort = testPort(1)
        val target = "https://localhost:$targetPort"
        val scheme = if (!explicitTls || incomingMtls) "https" else "http"
        val recorder = "$scheme://localhost:$recorderPort"
        identity("recorder", extension)
        val caller = if (incomingMtls) identity("caller") else null
        val clientCert = if (outgoingMtls) {
            identity("upstream-client", extension)
            clientCertConfig("upstream-client", extension)
        } else if (explicitTls) {
            clientCertConfig("unused-yaml-alias")
        } else {
            ""
        }
        val configSource = config("""
            proxies:
              - proxy:
                  target: $target/ignored-path
                  cert:
                    mtlsEnabled: $incomingMtls
                    keyStorePassword: fixture-password
                    keyStore:
                      file: recorder.$extension
                      alias: recorder
                      password: fixture-password
        """.trimIndent() + clientCert)

        targetStub(targetPort, outgoingMtls).use {
            val proxy = if (explicitTls) {
                val tlsConfig = configSource.load().config.resolveProxyTls(target)
                Proxy(
                    host = "localhost",
                    port = recorderPort,
                    baseURL = target,
                    outputDirectory = RealFileWriter(tempDir.resolve("recordings").path),
                    tls = ProxyTlsSource.Explicit(
                        tlsConfig.copy(
                            cert = tlsConfig.cert.takeIf { incomingMtls },
                            clientCert = tlsConfig.clientCert.takeIf { outgoingMtls },
                        ),
                    ),
                    specmaticConfigSource = configSource,
                )
            } else {
                startProxy(recorderPort, target, configSource)
            }
            proxy.use {
                if (incomingMtls) {
                    HttpClient(recorder).use { client ->
                        assertThrows<IOException> { client.execute(HttpRequest("GET", "/hello")) }
                    }
                }
                HttpClient(recorder, keyData = caller).use { client ->
                    assertThat(client.execute(HttpRequest("GET", "/hello")).status).isEqualTo(200)
                }
            }
        }

        val specification = tempDir.resolve("recordings/proxy_generated.yaml").readText()
        assertThat(specification).contains("openapi:", "/hello:")
    }

    @ParameterizedTest
    @CsvSource("false", "true")
    fun `v2 presents a client certificate only for the configured origin`(overrideTarget: Boolean) {
        val targetPort = testPort()
        val recorderPort = testPort(1)
        val configuredPort = if (overrideTarget) testPort(2) else targetPort
        identity("upstream-client")
        val configSource = config("""
            proxy:
              targetUrl: https://localhost:$configuredPort/configured
              clientCert:
                keyStore:
                  file: upstream-client.jks
                  alias: upstream-client
                  password: fixture-password
                keyStorePassword: fixture-password
        """.trimIndent(), version = 2)

        targetStub(targetPort, mtls = true).use {
            startProxy(recorderPort, "https://localhost:$targetPort", configSource).use {
                HttpClient("http://localhost:$recorderPort").use { client ->
                    val status = client.execute(HttpRequest("GET", "/hello")).status
                    assertThat(status).isEqualTo(if (overrideTarget) 500 else 200)
                }
            }
        }
    }

    @Test
    fun `a target override cannot use an identity configured for a different port`() {
        val targetPort = testPort()
        val recorderPort = testPort(1)
        val target = "https://localhost:$targetPort"
        val recorder = "http://localhost:$recorderPort"
        identity("upstream-client")
        val configSource = config("""
            proxies:
              - proxy:
                  target: https://localhost:${testPort(2)}
        """.trimIndent() + clientCertConfig("upstream-client"))

        targetStub(targetPort, mtls = true).use {
            startProxy(recorderPort, target, configSource = configSource).use {
                HttpClient(recorder).use { client ->
                    assertThat(client.execute(HttpRequest("GET", "/hello")).status).isEqualTo(500)
                }
            }
        }
        assertThat(tempDir.resolve("recordings/proxy_generated.yaml")).doesNotExist()
    }

    @Test
    fun `returns a cross-origin redirect without forwarding the outgoing identity`() {
        val targetPort = testPort()
        val recorderPort = testPort(1)
        val target = "https://localhost:$targetPort"
        val redirectLocation = "https://localhost:${testPort(2)}/hello"
        identity("upstream-client")
        val configSource = config("""
            proxies:
              - proxy:
                  target: $target
        """.trimIndent() + clientCertConfig("upstream-client"))

        targetStub(testPort(2), mtls = true).use {
            targetStub(targetPort, mtls = true).use { provider ->
                provider.registerHandler(object : RequestHandler {
                    override val name = "Redirect to another origin"

                    override fun handleRequest(httpRequest: HttpRequest, baseUrl: String): HttpStubResponse =
                        HttpStubResponse(HttpResponse(302, "redirect", mapOf("Location" to redirectLocation)))
                })
                startProxy(recorderPort, target, configSource = configSource).use {
                    HttpClient("http://localhost:$recorderPort").use { client ->
                        val response = client.execute(HttpRequest("GET", "/hello"))
                        assertThat(response.status).isEqualTo(302)
                        assertThat(response.headers.entries.single { it.key.equals("Location", ignoreCase = true) }.value)
                            .isEqualTo(redirectLocation)
                    }
                }
            }
        }
    }

    @Test
    fun `rejects an unavailable explicit outgoing alias before starting recording`() {
        val target = "https://localhost:${testPort()}"
        identity("upstream-client")
        val configSource = config("""
            proxies:
              - proxy:
                  target: $target
        """.trimIndent() + clientCertConfig("missing"))
        val error = assertThrows<ContractException> {
            startProxy(testPort(1), target, configSource = configSource)
        }
        assertThat(error.message).contains("clientCert", "missing", "unavailable")
    }

    @Test
    fun `requires HTTPS server key material when incoming mTLS is enabled`() {
        val target = "https://localhost:${testPort()}"
        val configSource = config("""
            proxies:
              - proxy:
                  target: $target
                  cert:
                    mtlsEnabled: true
        """.trimIndent())
        val error = assertThrows<ContractException> {
            startProxy(testPort(1), target, configSource = configSource)
        }
        assertThat(error.message).contains("Incoming proxy mTLS", "server key material")
    }

    @Test
    fun `rejects multiple entries for the same origin regardless of path or default port spelling`() {
        val configSource = config("""
            proxies:
              - proxy:
                  target: https://test.example/first
              - proxy:
                  target: https://test.example:443/second
        """.trimIndent())

        val error = assertThrows<ContractException> {
            configSource.load().config.resolveProxyTls("HTTPS://TEST.EXAMPLE/other")
        }
        assertThat(error.message).contains("Multiple proxy entries", "https://test.example:443")
    }

    private fun targetStub(port: Int, mtls: Boolean): HttpStub =
        HttpStub(
            features = listOf(feature()),
            port = port,
            keyDataRegistry = KeyDataRegistry.empty().plusWildCard(identity("target-$port")),
            incomingMtlsRegistry = IncomingMtlsRegistry.empty().plusWildCard(mtls),
        )

    private fun startProxy(
        port: Int,
        target: String,
        configSource: SpecmaticConfigSource,
    ) = Proxy(
        host = "localhost",
        port = port,
        baseURL = target,
        outputDirectory = RealFileWriter(tempDir.resolve("recordings").path),
        timeoutInMilliseconds = 6000,
        filter = "",
        specmaticConfigSource = configSource,
    )

    private fun clientCertConfig(alias: String, extension: String = "jks"): String = "\n" + """
        clientCert:
          keyStore:
            file: upstream-client.$extension
            alias: $alias
            password: fixture-password
          keyStorePassword: fixture-password
    """.trimIndent().prependIndent("      ")

    private fun config(yaml: String, version: Int = 3): SpecmaticConfigSource {
        val configFile = tempDir.resolve("specmatic.yaml").apply { writeText("version: $version\n$yaml\n") }
        return SpecmaticConfigSource.fromConfigFile(configFile.path)
    }

    private fun identity(name: String, extension: String = "jks"): KeyData {
        val password = "fixture-password"
        val store = generateCertificate(tempDir.resolve("$name.jks"), jksPassword = password, keyAlias = name, keyPassword = password)
        if (extension != "jks") {
            val passwordChars = password.toCharArray()
            val pkcs12 = KeyStore.getInstance("PKCS12").apply {
                load(null, null)
                setKeyEntry(name, store.getKey(name, passwordChars), passwordChars, store.getCertificateChain(name))
            }
            tempDir.resolve("$name.$extension").outputStream().use { pkcs12.store(it, passwordChars) }
        }
        return KeyData(store, password, name, password)
    }

    private fun feature() = parseGherkinStringToFeature(
        """
        Feature: Recording
          Scenario: Hello
            When GET /hello
            Then status 200
            And response-body (string)
        """.trimIndent()
    )
}
