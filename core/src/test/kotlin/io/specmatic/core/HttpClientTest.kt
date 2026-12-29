package io.specmatic.core

import io.specmatic.testPort
import io.ktor.client.request.get
import io.ktor.http.HttpHeaders
import io.ktor.server.application.*
import io.ktor.server.engine.*
import io.ktor.server.netty.*
import io.ktor.server.response.*
import io.ktor.server.routing.*
import io.specmatic.core.log.HttpLogMessage
import io.specmatic.core.value.StringValue
import io.specmatic.license.core.SpecmaticProtocol
import io.specmatic.reporter.model.SpecType
import io.specmatic.stub.HttpStub
import io.specmatic.stub.ktorHttpRequestToHttpRequest
import io.specmatic.stub.respondToKtorHttpResponse
import io.specmatic.test.HttpClient
import io.specmatic.test.HttpInteractionsLog
import io.specmatic.test.LegacyHttpClient
import io.specmatic.test.SET_COOKIE_SEPARATOR
import io.specmatic.test.internalHeadersToKtorHeaders
import io.specmatic.test.ktorHeadersToInternalHeaders
import io.specmatic.test.targetServer
import kotlinx.coroutines.runBlocking
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.json.JSONObject
import org.junit.jupiter.api.Assertions
import org.junit.jupiter.api.Test
import java.net.ServerSocket
import java.util.concurrent.atomic.AtomicBoolean
import com.sun.net.httpserver.HttpServer
import java.net.InetSocketAddress

class HttpClientTest {
    @Test
    fun `client preserves encoded target explicit headers and request body bytes`() {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        var rawPath: String? = null
        var rawQuery: String? = null
        var receivedHeader: String? = null
        var receivedBody: ByteArray? = null

        server.createContext("/") { exchange ->
            rawPath = exchange.requestURI.rawPath
            rawQuery = exchange.requestURI.rawQuery
            receivedHeader = exchange.requestHeaders.getFirst("X-Explicit")
            receivedBody = exchange.requestBody.use { it.readBytes() }

            val response = "ok".toByteArray()
            exchange.sendResponseHeaders(200, response.size.toLong())
            exchange.responseBody.use { it.write(response) }
        }

        server.start()
        try {
            val request = HttpRequest(
                method = "POST",
                body = StringValue("héllo"),
                path = "/encoded/a%2Fb+ c/é/%25",
                headers = mapOf("X-Explicit" to "kept"),
                queryParams = QueryParameters(listOf("empty" to "", "repeat" to "one", "repeat" to "two", "plus" to "a+b", "space" to "a b", "unicode" to "é")),
            )

            val response = HttpClient("http://127.0.0.1:${server.address.port}").use { it.execute(request) }
            assertThat(response.status).isEqualTo(200)
            assertThat(receivedHeader).isEqualTo("kept")
            assertThat(rawPath).isEqualTo("/encoded/a%252Fb%2B%20c/%C3%A9/%2525")
            assertThat(receivedBody).isEqualTo("héllo".toByteArray(Charsets.UTF_8))
            assertThat(rawQuery).isEqualTo("empty=&repeat=one&repeat=two&plus=a%2Bb&space=a+b&unicode=%C3%A9")
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun `should append mTLS marker to target server when mtls was negotiated`() {
        val target = targetServer("https://localhost:9443", mtlsNegotiated = true)

        assertThat(target).isEqualTo("https://localhost:9443 (mTLS)")
    }

    @Test
    fun `should not append mTLS marker to target server when mtls was not negotiated`() {
        val target = targetServer("https://localhost:9443", mtlsNegotiated = false)

        assertThat(target).isEqualTo("https://localhost:9443")
    }

    @Test
    fun `should not append mTLS marker to target server when base URL is HTTP`() {
        val target = targetServer("http://localhost:9000", mtlsNegotiated = true)

        assertThat(target).isEqualTo("http://localhost:9000")
    }


    @Test
    fun clientShouldNotRedirect() {
        val server = embeddedServer(Netty, port = testPort(2)) {
            routing {
                get("/some/redirect") {
                    call.respondRedirect("/newUrl")
                }

                get("/newUrl") {
                    call.respond("")
                }
            }
        }

        try {
            server.start(wait = false)

            val request = HttpRequest().updateMethod("GET").updatePath("/some/redirect")
            val response = LegacyHttpClient("http://localhost:${testPort(2)}").execute(request)
            Assertions.assertEquals(302, response.status)
            Assertions.assertEquals("/newUrl", response.headers["Location"])
        } finally {
            server.stop()
        }
    }

    @Test
    fun clientShouldGenerateRequestAndParseResponse() {
        val request = HttpRequest().updateMethod("POST").updatePath("/balance").updateQueryParam("account-id", "10")
            .updateBody("{name: \"Sherlock\", address: \"221 Baker Street\"}")
        val contractGherkin = "" +
                "Feature: Unit test\n\n" +
                "  Scenario: Unit test\n" +
                "    Given POST /balance?account-id=(number)\n" +
                "    When request-body {name: \"(string)\", address: \"(string)\"}\n" +
                "    Then status 200\n" +
                "    And response-body {location-id: 10}"
        val host = "localhost"
        val port = testPort()
        val url = "http://localhost:$port"
        val client = LegacyHttpClient(url)
        HttpStub(contractGherkin, emptyList(), host, port).use {
            val response = client.execute(request)
            Assertions.assertNotNull(response)
            Assertions.assertEquals(200, response.status)
            val jsonResponseBody = JSONObject(response.body.toStringLiteral())
            Assertions.assertEquals(10, jsonResponseBody.getInt("location-id"))
        }
    }

    @Test
    fun `should handle Set-Cookie header case insensitively`() {
        val headers = mapOf("set-cookie" to listOf("a=1", "b=2"))
        val internal = ktorHeadersToInternalHeaders(headers)
        assertThat(internal["set-cookie"]).isEqualTo("a=1${SET_COOKIE_SEPARATOR}b=2")
    }

    @Test
    fun `should join multiple Set-Cookie headers using null separator`() {
        val ktorHeaders = mapOf(
            HttpHeaders.SetCookie to listOf("a=1; Path=/", "b=2; HttpOnly"),
            HttpHeaders.ContentType to listOf("application/json")
        )

        val internal = ktorHeadersToInternalHeaders(ktorHeaders)
        assertThat(internal[HttpHeaders.SetCookie]).isEqualTo("a=1; Path=/${SET_COOKIE_SEPARATOR}b=2; HttpOnly")
        assertThat(internal[HttpHeaders.ContentType]).isEqualTo("application/json")
    }

    @Test
    fun `should split internal Set-Cookie header back into multiple values`() {
        val internalHeaders = mapOf(
            HttpHeaders.SetCookie to "a=1; Path=/${SET_COOKIE_SEPARATOR}b=2; HttpOnly",
            HttpHeaders.ContentType to "application/json"
        )

        val ktorHeaders = internalHeadersToKtorHeaders(internalHeaders)
        assertThat(ktorHeaders[HttpHeaders.SetCookie]).containsExactly("a=1; Path=/", "b=2; HttpOnly")
        assertThat(ktorHeaders[HttpHeaders.ContentType]).containsExactly("application/json")
    }

    @Test
    fun `response mapping preserves absent and empty bodies and suppresses bodies for HEAD 204 and 304`() {
        val port = ServerSocket(0).use { it.localPort }
        val server = embeddedServer(Netty, port = port, host = "127.0.0.1") {
            routing {
                get("/absent") { respondToKtorHttpResponse(call, HttpResponse(status = 200, body = NoBodyValue)) }
                get("/empty") { respondToKtorHttpResponse(call, HttpResponse(status = 200, body = StringValue(""))) }
                head("/head") { respondToKtorHttpResponse(call, HttpResponse(status = 200, body = StringValue("payload"))) }
                get("/204") { respondToKtorHttpResponse(call, HttpResponse(status = 204, body = StringValue("payload"))) }
                get("/304") { respondToKtorHttpResponse(call, HttpResponse(status = 304, body = StringValue("payload"))) }
            }
        }

        try {
            server.start(wait = false)
            val client = HttpClient("http://127.0.0.1:$port")

            val absent = client.execute(HttpRequest("GET", "/absent"))
            assertThat(absent.status).isEqualTo(200)
            assertThat(absent.body.toStringLiteral()).isEmpty()

            val empty = client.execute(HttpRequest("GET", "/empty"))
            assertThat(empty.status).isEqualTo(200)
            assertThat(empty.body.toStringLiteral()).isEmpty()

            val head = client.execute(HttpRequest("HEAD", "/head"))
            assertThat(head.status).isEqualTo(200)
            assertThat(head.body.toStringLiteral()).isEmpty()

            val noContent = client.execute(HttpRequest("GET", "/204"))
            assertThat(noContent.status).isEqualTo(204)
            assertThat(noContent.body.toStringLiteral()).isEmpty()

            val notModified = client.execute(HttpRequest("GET", "/304"))
            assertThat(notModified.status).isEqualTo(304)
            assertThat(notModified.body.toStringLiteral()).isEmpty()

            client.close()
        } finally {
            server.stop()
        }
    }

    @Test
    fun `client rejects a response that ends before its declared content length`() {
        val server = ServerSocket(0)
        val responseSent = AtomicBoolean(false)
        val fixture = Thread {
            server.accept().use { socket ->
                val reader = socket.getInputStream().bufferedReader(Charsets.ISO_8859_1)
                while (reader.readLine()?.isNotEmpty() == true) { /* read request headers */ }
                socket.getOutputStream().apply {
                    write("HTTP/1.1 200 OK\r\nContent-Length: 12\r\nConnection: close\r\n\r\nshort".toByteArray())
                    flush()
                }
                responseSent.set(true)
            }
        }.apply { isDaemon = true; start() }

        try {
            assertThatThrownBy {
                HttpClient("http://127.0.0.1:${server.localPort}", timeoutInMilliseconds = 3000)
                    .use { it.execute(HttpRequest("GET", "/incomplete")) }
            }.hasMessageContaining("expected: 12").hasMessageContaining("received: 5")

            fixture.join(1000)
            assertThat(fixture.isAlive).isFalse()
            assertThat(responseSent).isTrue()
        } finally {
            server.close()
            fixture.join(1000)
        }
    }

    @Test
    fun setCookieHeadersShouldBeMultipleOnWire() {
        val server = embeddedServer(Netty, port = testPort(2)) {
            routing {
                get("/cookies") {
                    val internalResponse = HttpResponse(status = 200, headers = mapOf(HttpHeaders.SetCookie to "a=1; Path=/${SET_COOKIE_SEPARATOR}b=2; HttpOnly"))
                    respondToKtorHttpResponse(call, internalResponse)
                }
            }
        }

        try {
            server.start(wait = false)
            val rawResponse = runBlocking { io.ktor.client.HttpClient().use { client -> client.get("http://localhost:${testPort(2)}/cookies") } }
            assertThat(rawResponse.headers.getAll(HttpHeaders.SetCookie)).containsExactly("a=1; Path=/", "b=2; HttpOnly")
        } finally {
            server.stop()
        }
    }

    @Test
    fun `ensure that httpLogMessage is not overwritten when executing a request`() {
        val port = ServerSocket(0).use { it.localPort }

        val server = embeddedServer(Netty, port = port) {
            routing {
                get("/data") {
                    val internalResponse = HttpResponse(status = 200)
                    respondToKtorHttpResponse(call, internalResponse)
                }
            }
        }

        try {
            server.start(wait = false)

            val httpLogMessage = HttpLogMessage()
            val httpInteractionsLog = HttpInteractionsLog()

            val client = HttpClient(
                "http://localhost:$port",
                httpLogMessage = httpLogMessage,
                httpInteractionsLog = httpInteractionsLog
            )

            val request = HttpRequest().updateMethod("GET").updatePath("/data")

            client.execute(request)

            assertThat(httpLogMessage.response).isNotNull
        } finally {
            server.stop()
        }
    }

    @Test
    fun `ensure that httpLogMessage is not overwritten when preExecuteScenario is called`() {
        val port = ServerSocket(0).use { it.localPort }

        val server = embeddedServer(Netty, port = port) {
            routing {
                get("/data") {
                    val internalResponse = HttpResponse(status = 200)
                    respondToKtorHttpResponse(call, internalResponse)
                }
            }
        }

        try {
            server.start(wait = false)

            val httpLogMessage = HttpLogMessage()
            val httpInteractionsLog = HttpInteractionsLog()

            val client = HttpClient(
                "http://localhost:$port",
                httpLogMessage = httpLogMessage,
                httpInteractionsLog = httpInteractionsLog
            )

            val request = HttpRequest().updateMethod("GET").updatePath("/data")
            val dummyScenario = Scenario(ScenarioInfo(protocol = SpecmaticProtocol.HTTP, specType = SpecType.OPENAPI))
            client.preExecuteScenario(dummyScenario, request)

            client.execute(request)

            assertThat(httpInteractionsLog.testHttpLogMessages.first().response).isNotNull
        } finally {
            server.stop()
        }
    }
}
