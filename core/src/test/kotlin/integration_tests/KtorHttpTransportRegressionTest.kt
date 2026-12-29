package integration_tests

import io.specmatic.conversions.OpenApiSpecification
import io.specmatic.core.HttpRequest
import io.specmatic.core.HttpResponse
import io.specmatic.core.MultiPartContentValue
import io.specmatic.core.pattern.parsedJSONObject
import io.specmatic.core.value.BinaryValue
import io.specmatic.core.value.JSONObjectValue
import io.specmatic.core.value.StringValue
import io.specmatic.stub.HttpStub
import io.specmatic.stub.SPECMATIC_RESPONSE_CODE_HEADER
import io.specmatic.stub.SpecmaticConfigSource
import io.specmatic.stub.listener.MockEvent
import io.specmatic.stub.listener.MockEventListener
import io.specmatic.test.HttpClient
import io.specmatic.test.TestExecutor
import io.specmatic.testPort
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit.SECONDS

class KtorHttpTransportRegressionTest {
    @Test
    fun `generated contracts cross the real HTTP mock and client`(@TempDir tempDir: Path) {
        val feature = OpenApiSpecification
            .fromFile("src/test/resources/openapi/ktor_http_transport_regression.yaml")
            .toFeature()
            .enableGenerativeTesting(onlyPositive = false)

        val port = testPort()
        var lastEvent: MockEvent? = null
        val tests = feature.generateContractTests().toList()
        val events = LinkedBlockingQueue<MockEvent>()
        val listener = object : MockEventListener {
            override fun onRespond(data: MockEvent) { events.put(data) }
        }

        HttpStub(
            port = port,
            features = listOf(feature),
            listeners = listOf(listener),
            specmaticConfigSource = SpecmaticConfigSource.fromConfigFile("src/test/resources/specmatic_config_wtih_generate_stub.yaml"),
        ).use {
            HttpClient("http://localhost:$port").use { client ->
                val executor = object : TestExecutor by client {
                    override fun execute(request: HttpRequest): HttpResponse {
                        val withoutResponseHint = request.copy(headers = request.headers - SPECMATIC_RESPONSE_CODE_HEADER)
                        val response = client.execute(withoutResponseHint)
                        lastEvent = events.poll(5, SECONDS) ?: error("Mock did not report ${withoutResponseHint.method} ${withoutResponseHint.path}")
                        return response
                    }
                }

                assertThat(tests.any { !it.scenario.isNegative }).isTrue()
                assertThat(tests.any { it.scenario.isNegative }).isTrue()

                val textFile = Files.write(tempDir.resolve("note+東京.txt"), "café & tea".toByteArray())
                val binaryFile = Files.write(tempDir.resolve("résumé+v1.bin"), byteArrayOf(1, 2, 3, -1))
                val multipart = HttpRequest(
                    method = "POST",
                    path = "/upload",
                    multiPartFormData = listOf(
                        MultiPartContentValue("note", StringValue("café & tea"), specifiedContentType = "text/plain"),
                        MultiPartContentValue("document", parsedJSONObject("""{"label":"東京"}"""), specifiedContentType = "application/json"),
                        MultiPartContentValue("binary", BinaryValue(byteArrayOf(1, 2, 3)), specifiedContentType = "application/octet-stream", contentEncoding = "binary"),
                        MultiPartContentValue("filenameText", BinaryValue(Files.readAllBytes(textFile)), specifiedContentType = "text/plain", contentEncoding = "identity", filename = textFile.toString()),
                        MultiPartContentValue("fileName", BinaryValue(Files.readAllBytes(binaryFile)), specifiedContentType = "application/octet-stream", contentEncoding = "binary", filename = binaryFile.toString()),
                    ),
                )

                executor.execute(multipart)
                val receivedParts = requireNotNull(lastEvent).request.multiPartFormData.associateBy { it.name }
                assertThat(receivedParts.getValue("fileName").contentEncoding).isEqualTo("binary")
                assertThat(receivedParts.getValue("fileName").filename).isEqualTo(binaryFile.fileName.toString())
                assertThat(receivedParts.getValue("fileName").specifiedContentType).isEqualTo("application/octet-stream")
                assertThat((receivedParts.getValue("fileName").content as BinaryValue).byteArray).containsExactly(*Files.readAllBytes(binaryFile))

                assertThat(receivedParts.getValue("filenameText").contentEncoding).isEqualTo("identity")
                assertThat(receivedParts.getValue("filenameText").specifiedContentType).isEqualTo("text/plain")
                assertThat(receivedParts.getValue("filenameText").filename).isEqualTo(textFile.fileName.toString())
                assertThat((receivedParts.getValue("filenameText").content as BinaryValue).byteArray).containsExactly(*Files.readAllBytes(textFile))

                tests.forEach { test ->
                    val result = test.runTest(executor)
                    assertThat(result.result.isSuccess())
                        .describedAs("${test.testDescription()}\n${result.result.reportString()}")
                        .isTrue()

                    if (test.scenario.isNegative) {
                        val responseBody = result.response?.body as? JSONObjectValue
                        val message = responseBody?.jsonObject?.get("message") as? StringValue

                        // Mock diagnostics use concrete array indices, while mutation breadcrumbs use [].
                        val actual = requireNotNull(message?.string).replace(Regex("""\[\d+]"""), "[]")
                        val expected = requireNotNull(test.scenario.requestChangeSummary).substringBefore(' ').replace(".[]", "[]")

                        assertThat(actual).contains(expected)
                        assertThat(lastEvent.request.headers).doesNotContainKey(SPECMATIC_RESPONSE_CODE_HEADER)
                    }
                }
            }
        }
    }
}
