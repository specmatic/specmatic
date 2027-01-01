package test

import com.fasterxml.jackson.core.type.TypeReference
import com.fasterxml.jackson.databind.ObjectMapper
import io.specmatic.conversions.OpenApiSpecification
import io.specmatic.core.pattern.JSONObjectPattern
import io.specmatic.mcp.test.McpAutoTest
import io.specmatic.mcp.test.client.McpStreamableHttpTestClient
import kotlinx.coroutines.runBlocking
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Disabled
import org.junit.jupiter.api.Test
import java.io.File
import com.sun.net.httpserver.HttpServer
import java.net.InetSocketAddress
import java.util.concurrent.CopyOnWriteArrayList

class McpAutoTestTest {

    @Test
    fun `streamable HTTP client handles finite JSON and SSE responses from a local server`() {
        val requests = CopyOnWriteArrayList<Pair<String, String?>>()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)

        server.createContext("/mcp") { exchange ->
            val requestBody = exchange.requestBody.bufferedReader().use { it.readText() }
            requests += requestBody to exchange.requestHeaders.getFirst("mcp-session-id")

            val request = ObjectMapper().readTree(requestBody)
            val method = request.path("method").asText()
            val requestId = request.path("id").asInt()
            val isToolsRequest = method == "tools/list"
            val response = when (method) {
                "notifications/initialized" -> {
                    ""
                }
                "tools/list" -> {
                    """event: message
                    |data: {"jsonrpc":"2.0","id":$requestId,"result":{"tools":[{"name":"echo","description":"Returns the supplied text","inputSchema":{"type":"object","properties":{"text":{"type":"string"}},"required":["text"]}}]}}
                    |
                    |""".trimMargin()
                }
                "tools/call" -> {
                    """{"jsonrpc":"2.0","id":$requestId,"result":{"content":[{"type":"text","text":"echo: hello"}],"isError":false}}"""
                }
                else -> {
                    """{"jsonrpc":"2.0","id":$requestId,"result":{"protocolVersion":"2024-11-05","capabilities":{},"serverInfo":{"name":"fixture","version":"1"}}}"""
                }
            }.toByteArray()

            if (method == "initialize") exchange.responseHeaders.add("mcp-session-id", "test-session")
            exchange.responseHeaders.add("Content-Type", if (isToolsRequest) "text/event-stream" else "application/json")
            exchange.sendResponseHeaders(200, response.size.toLong())
            exchange.responseBody.use { it.write(response) }
        }

        server.start()
        val client = McpStreamableHttpTestClient("http://127.0.0.1:${server.address.port}/mcp")
        try {
            runBlocking {
                client.connect()
                val tools = client.tools()
                val call = client.toolCall("echo", mapOf("text" to "hello"))
                assertThat(tools).hasSize(1)
                assertThat(tools.single().name).isEqualTo("echo")
                assertThat(call.id).isEqualTo(3)
                assertThat(call.result?.path("content")?.get(0)?.path("text")?.asText()).isEqualTo("echo: hello")
            }

            assertThat(requests).hasSize(4)
            assertThat(requests.first().first).contains("initialize")
            assertThat(requests[2].first).contains("tools/list")
            assertThat(requests.drop(1).map { it.second }).containsOnly("test-session")
        } finally {
            client.close()
            server.stop(0)
        }
    }

    @Test
    @Disabled("This is a utility test")
    fun `should run the auto test`() {
        val autoTest = McpAutoTest(
            client = McpStreamableHttpTestClient("https://huggingface.co/mcp"),
            enableResiliency = true,
            dictionaryFile = File("src/test/resources/hugging_face_dicts/simple_dict.json")
        )
        runBlocking {
            autoTest.run()
        }
    }

    @Test
    fun `should return patterns from a schema containing $defs`() {
        val schema = ObjectMapper().readValue(
            File("src/test/resources/schema/schema_with_defs.json"),
            object : TypeReference<Map<String, Any>>() {}
        )
        val patterns = OpenApiSpecification.patternsFrom(schema, "Schema")
        assertThat(patterns.keys).containsExactlyInAnyOrder("(Product)", "(Schema)")
        assertThat(patterns["(Product)"]).isInstanceOf(JSONObjectPattern::class.java)
    }
}
