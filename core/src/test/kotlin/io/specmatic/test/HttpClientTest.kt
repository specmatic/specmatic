package io.specmatic.test

import io.specmatic.conversions.OpenApiSpecification
import io.specmatic.core.FailureReason
import io.specmatic.core.Result
import io.specmatic.license.core.SpecmaticProtocol
import io.specmatic.reporter.model.SpecType
import io.ktor.utils.io.charsets.*
import org.assertj.core.api.Assertions
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import java.io.ByteArrayOutputStream
import java.net.ServerSocket
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import java.util.zip.GZIPOutputStream
import kotlin.text.Charsets

internal class HttpClientTest {
    @Test
    fun `request timeout is classified as a connectivity failure`() {
        val server = ServerSocket(0)
        val requestReceived = CountDownLatch(1)
        val fixture = thread(name = "delayed-http-response", isDaemon = true) {
            runCatching {
                server.accept().use { socket ->
                    val reader = socket.getInputStream().bufferedReader(Charsets.ISO_8859_1)
                    while (reader.readLine()?.isNotEmpty() == true) { /* read request headers */ }
                    requestReceived.countDown()
                    Thread.sleep(600)
                    socket.getOutputStream().apply {
                        write("HTTP/1.1 200 OK\r\nContent-Length: 2\r\nConnection: close\r\n\r\nok".toByteArray())
                        flush()
                    }
                }
            }
        }

        try {
            val feature = OpenApiSpecification.fromYAML("""
            openapi: 3.0.3
            info:
              title: HTTP timeout classification
              version: '1'
            paths:
              /slow:
                get:
                  responses:
                    '200':
                      description: OK
            """.trimIndent(), "").toFeature()

            val scenario = feature.scenarios.single()
            val result = ScenarioAsTest(
                feature = feature,
                scenario = scenario,
                specType = SpecType.OPENAPI,
                originalScenario = scenario,
                flagsBased = feature.flagsBased,
                protocol = SpecmaticProtocol.HTTP,
            ).runTest("http://127.0.0.1:${server.localPort}", 100).result

            assertThat(requestReceived.await(3, TimeUnit.SECONDS)).isTrue()
            assertThat(result).isInstanceOf(Result.Failure::class.java)
            val failure = result as Result.Failure
            assertThat(failure.failureReason).isEqualTo(FailureReason.ConnectivityFailure)
            assertThat(failure.causes.joinToString(" ") { it.message }).containsIgnoringCase("timeout")
        } finally {
            server.close()
            fixture.join(1000)
        }
    }

    @Test
    fun `should unzip a file successfully`() {
        val bytes = gzipEncode()

        Assertions.assertThat(unzip(bytes, Charsets.UTF_8)).isEqualTo("hello world")
    }

    @Test
    fun `should unzip a file successfully, assuming UTF-8 if the charset is not supplied`() {
        val bytes = gzipEncode()

        Assertions.assertThat(unzip(bytes, null)).isEqualTo("hello world")
    }

    private fun gzipEncode(): ByteArray {
        val byteArrayOutputStream = ByteArrayOutputStream()
        GZIPOutputStream(byteArrayOutputStream).writer(Charsets.UTF_8).use { it.write("hello world") }

        byteArrayOutputStream.flush()
        return byteArrayOutputStream.toByteArray()
    }

    @Test
    fun `Content-Encoding header should be removed when decoding a response body`() {
        val bytes = gzipEncode()
        val (headers, body) = decodeBody(bytes, "gzip", Charset.forName("UTF-8"), mapOf("Content-Encoding" to "gzip"))

        Assertions.assertThat(headers).isEmpty()
        Assertions.assertThat(body).isEqualTo("hello world")
    }
}
