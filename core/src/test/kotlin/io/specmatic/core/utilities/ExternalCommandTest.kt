package io.specmatic.core.utilities

import io.specmatic.core.git.NonZeroExitError
import io.specmatic.core.pattern.ContractException
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.DisabledOnOs
import org.junit.jupiter.api.condition.OS
import io.mockk.every
import io.mockk.mockk
import io.mockk.verifyOrder
import java.util.concurrent.CompletableFuture
import java.util.function.Consumer

internal class ExternalCommandTest {
    @Test
    fun `should throw contract exception when external command does not exist`() {
        val exception = assertThrows(ContractException::class.java) {
            ExternalCommand(arrayOf("missing_command"), ".").executeAsSeparateProcess()
        }
        assertThat(exception.report()).startsWith(
            """Error running missing_command: Cannot run program "missing_command" (in directory ".")"""
        )
    }

    @Test
    @DisabledOnOs(OS.WINDOWS)
    fun `should throw contract exception when external command returns non zero exit code`() {
        val exception = assertThrows(NonZeroExitError::class.java) {
            ExternalCommand(arrayOf("cat", "missing_file"), ".").executeAsSeparateProcess()
        }
        assertThat(exception.message?.trim() ?: "").satisfies(
            Consumer {
                assertThat(it).contains("Error executing cat missing_file")
            },
            Consumer {
                assertThat(it).contains("missing_file: No such file or directory")
            }
        )
    }

    @Test
    @DisabledOnOs(OS.WINDOWS)
    fun `should return command output`() {
        val commandOutput =
            ExternalCommand(arrayOf("echo", "hello"), ".").executeAsSeparateProcess()
        assertThat(commandOutput).isEqualTo("hello\n")
    }
    
    @Test
    @DisabledOnOs(OS.WINDOWS)
    fun `should inherit parent process env`() {
        val commandOutput =
            ExternalCommand("/usr/bin/env", ".", mapOf("myVar1" to "myVal")).executeAsSeparateProcess()
        assertThat(commandOutput).contains("myVar1=myVal")

        val parentProcessEnv = System.getenv()
        parentProcessEnv.forEach { (key, value) ->
            if(valueMayChangeInChildProcess(key)) {
                assertThat(commandOutput).contains("$key=")
            } else {
                assertThat(commandOutput).contains("$key=$value")
            }
        }
    }

    @Test
    fun `interruption is propagated only after the process exits`() {
        val process = mockk<Process>()
        val interruption = InterruptedException()
        val completion = mockk<CompletableFuture<Process>>()

        every { completion.join() } returns process
        every { process.onExit() } returns completion
        every { process.waitFor() } throws interruption

        try {
            val failure = assertThrows(InterruptedException::class.java) {
                process.waitForCompletion()
            }

            verifyOrder {
                process.waitFor()
                process.onExit()
                completion.join()
            }

            assertThat(failure).isSameAs(interruption)
            assertThat(Thread.currentThread().isInterrupted).isTrue()
        } finally {
            Thread.interrupted()
        }
    }

    private fun valueMayChangeInChildProcess(key: String): Boolean {
        return key.startsWith("CODEQL_")
    }
}
