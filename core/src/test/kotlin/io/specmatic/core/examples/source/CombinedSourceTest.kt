package io.specmatic.core.examples.source

import io.specmatic.core.SpecmaticConfigV1V2Common
import io.specmatic.core.pattern.ContractException
import io.specmatic.mock.ScenarioStub
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File

class CombinedSourceTest {
    @Test
    fun `should merge same operation from multiple preloaded sources`(@TempDir tempDir: File) {
        val firstExample = tempDir.resolve("first.json").apply { writeText(exampleFile("first")) }
        val secondExample = tempDir.resolve("second.json").apply { writeText(exampleFile("second")) }
        val firstStub = ScenarioStub.readFromFile(firstExample)
        val secondStub = ScenarioStub.readFromFile(secondExample)
        val combinedSource = CombinedSource(
            sources = listOf(
                PreLoadedExampleObjects(listOf(firstStub), SpecmaticConfigV1V2Common()),
                PreLoadedExampleObjects(listOf(secondStub), SpecmaticConfigV1V2Common())
            )
        )

        val examples = combinedSource.examples
        val rows = examples.values.single()
        assertThat(examples).hasSize(1)
        assertThat(rows).hasSize(2)
        assertThat(rows.map { it.fileSource }).containsExactlyInAnyOrder(
            firstExample.canonicalPath,
            secondExample.canonicalPath
        )
        assertThat(rows.map { it.scenarioStub }).containsExactlyInAnyOrder(firstStub, secondStub)
    }

    @Test
    fun `directory source applies strictness to row conversion failures`(@TempDir tempDir: File) {
        tempDir.resolve("non-finite-query.json").writeText(
            """{"http-request":{"method":"GET","path":"/items?n=NaN","query":{"n":"1"}},"http-response":{"status":200}}"""
        )

        val lenientSource = DirectoryExampleSource(listOf(tempDir.path), strictMode = false, specmaticConfig = SpecmaticConfigV1V2Common())
        assertThat(lenientSource.examples).isEmpty()

        val strictSource = DirectoryExampleSource(listOf(tempDir.path), strictMode = true, specmaticConfig = SpecmaticConfigV1V2Common())
        assertThatThrownBy { strictSource.examples }
            .isInstanceOf(ContractException::class.java)
    }

    @Test
    fun `preloaded source propagates row conversion failures`() {
        val stub = ScenarioStub.parse(
            """{"http-request":{"method":"GET","path":"/items?n=NaN","query":{"n":"1"}},"http-response":{"status":200}}"""
        )

        assertThatThrownBy {
            PreLoadedExampleObjects(listOf(stub), SpecmaticConfigV1V2Common())
        }.isInstanceOf(IllegalArgumentException::class.java)
    }

    private fun exampleFile(source: String): String = """{
      "name": "$source",
      "http-request": {
        "path": "/test",
        "method": "GET",
        "body": { "source": "$source" }
      },
      "http-response": { "status": 200 }
    }""".trimIndent()
}
