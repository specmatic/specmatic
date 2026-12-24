package application

import io.specmatic.core.log.CompositePrinter
import io.specmatic.core.log.ConsolePrinter
import io.specmatic.core.log.JSONConsoleLogPrinter
import io.specmatic.core.log.LogMessage
import io.specmatic.core.log.LogPrinter
import io.specmatic.core.log.LogTail
import io.specmatic.core.log.NonVerbose
import io.specmatic.core.log.OneLinePrinter
import io.specmatic.core.log.Verbose
import io.specmatic.core.log.withLogger
import io.specmatic.core.pattern.ContractException
import io.specmatic.mock.NoLogPrinter
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import picocli.CommandLine
import picocli.CommandLine.Command
import picocli.CommandLine.Option
import java.io.IOException
import java.io.PrintWriter
import java.io.StringWriter
import java.util.concurrent.Callable

class SpecmaticExecutionExceptionHandlerTest {
    @BeforeEach
    fun clearLogTail() {
        LogTail.clear()
    }

    @Test
    fun `logs concise cause message to stderr without stack trace in NonVerbose mode`() {
        val fileMessages = mutableListOf<LogMessage>()
        val printer = CompositePrinter(
            listOf(
                ConsolePrinter,
                recordingPrinter(fileMessages),
            )
        )
        val systemOutBuffer = java.io.ByteArrayOutputStream()
        val originalOut = System.out
        val stdout = StringWriter()
        val stderr = StringWriter()
        val commandLine = specmaticCommandLine(
            FailingCommand { throw IllegalStateException("Failed to load config.", IOException("Connection refused.")) }
        ).apply {
            out = PrintWriter(stdout, true)
            err = PrintWriter(stderr, true)
        }

        val exitCode = try {
            System.setOut(java.io.PrintStream(systemOutBuffer, true, Charsets.UTF_8))
            withLogger(NonVerbose(printer)) {
                commandLine.execute()
            }
        } finally {
            System.setOut(originalOut)
        }

        assertThat(exitCode).isEqualTo(1)
        assertThat(stderr.toString().trim()).isEqualTo("ERROR: Failed to load config; Connection refused")
        assertThat(stderr.toString()).doesNotContain("\tat ")
        assertThat(stdout.toString()).isEmpty()
        assertThat(systemOutBuffer.toString(Charsets.UTF_8)).isEmpty()
        assertThat(LogTail.getString()).contains("ERROR: Failed to load config; Connection refused")
        assertThat(fileMessages.map { it.toLogString() }).containsExactly("ERROR: Failed to load config; Connection refused")
    }

    @Test
    fun `writes JSON error to stderr when JSONConsoleLogPrinter is configured`() {
        val stderr = StringWriter()
        val commandLine = specmaticCommandLine(FailingCommand { throw IllegalStateException("JSON failure") }).apply {
            err = PrintWriter(stderr, true)
        }

        val exitCode = withLogger(NonVerbose(CompositePrinter(listOf(JSONConsoleLogPrinter)))) {
            commandLine.execute()
        }

        assertThat(exitCode).isEqualTo(1)
        assertThat(stderr.toString()).contains("JSON failure")
        assertThat(stderr.toString()).contains("java.lang.IllegalStateException")
    }

    @Test
    fun `writes one-line error to stderr when OneLinePrinter is configured`() {
        val stderr = StringWriter()
        val commandLine = specmaticCommandLine(FailingCommand { throw IllegalStateException("One line failure") }).apply {
            err = PrintWriter(stderr, true)
        }

        val exitCode = withLogger(NonVerbose(CompositePrinter(listOf(OneLinePrinter)))) {
            commandLine.execute()
        }

        assertThat(exitCode).isEqualTo(1)
        assertThat(stderr.toString().trim()).isEqualTo("ERROR: One line failure")
    }

    @Test
    fun `does not write errors to stderr when NoLogPrinter is configured`() {
        val stderr = StringWriter()
        val commandLine = specmaticCommandLine(FailingCommand { throw IllegalStateException("Silent failure") }).apply {
            err = PrintWriter(stderr, true)
        }

        val exitCode = withLogger(NonVerbose(NoLogPrinter())) {
            commandLine.execute()
        }

        assertThat(exitCode).isEqualTo(1)
        assertThat(stderr.toString()).isEmpty()
    }

    @Test
    fun `formats ContractException using report without stack trace in NonVerbose mode`() {
        val stderr = StringWriter()
        val error = ContractException(errorMessage = "Missing spec file", breadCrumb = "specs.openapi")
        val commandLine = specmaticCommandLine(FailingCommand { throw error }).apply {
            err = PrintWriter(stderr, true)
        }

        val exitCode = withLogger(NonVerbose(CompositePrinter(listOf(ConsolePrinter)))) {
            commandLine.execute()
        }

        assertThat(exitCode).isEqualTo(1)
        assertThat(stderr.toString().trim()).isEqualTo("ERROR: ${error.report().trim()}")
        assertThat(stderr.toString()).doesNotContain("\tat ")
        assertThat(LogTail.getString()).contains("Missing spec file")
    }

    @Test
    fun `includes stack trace on stderr in Verbose mode`() {
        val stderr = StringWriter()
        val commandLine = specmaticCommandLine(FailingCommand { throw IllegalArgumentException("Bad argument") }).apply {
            err = PrintWriter(stderr, true)
        }

        val exitCode = withLogger(Verbose(CompositePrinter(listOf(ConsolePrinter)))) {
            commandLine.execute()
        }

        assertThat(exitCode).isEqualTo(1)
        assertThat(stderr.toString()).contains("Bad argument")
        assertThat(stderr.toString()).contains("java.lang.IllegalArgumentException: Bad argument")
        assertThat(stderr.toString()).contains("\tat ")
    }

    @Test
    fun `unwraps CommandLine ExecutionException before logging`() {
        val stderr = StringWriter()
        val inner = ContractException(errorMessage = "Invalid contract", breadCrumb = "contract")
        val commandLine = specmaticCommandLine(FailingCommand { 0 }).apply {
            err = PrintWriter(stderr, true)
        }
        val wrapped = CommandLine.ExecutionException(commandLine, "Error while calling command", inner)
        val parseResult = commandLine.parseArgs()

        val exitCode = withLogger(NonVerbose(CompositePrinter(listOf(ConsolePrinter)))) {
            commandLine.executionExceptionHandler.handleExecutionException(wrapped, commandLine, parseResult)
        }

        assertThat(exitCode).isEqualTo(1)
        assertThat(stderr.toString().trim()).isEqualTo("ERROR: ${inner.report().trim()}")
        assertThat(stderr.toString()).doesNotContain("Error while calling command")
    }

    @Test
    fun `keeps parameter exceptions free of stack traces`() {
        val stderr = StringWriter()
        val commandLine = specmaticCommandLine(CommandWithOption()).apply {
            err = PrintWriter(stderr, true)
        }

        val exitCode = withLogger(NonVerbose(CompositePrinter(emptyList()))) {
            commandLine.execute("--unknown")
        }

        assertThat(exitCode).isEqualTo(CommandLine.ExitCode.USAGE)
        assertThat(stderr.toString()).contains("Unknown option: '--unknown'")
        assertThat(stderr.toString()).doesNotContain("\tat ")
    }

    private fun recordingPrinter(target: MutableList<LogMessage>): LogPrinter = object : LogPrinter {
        override fun print(msg: LogMessage, indentation: String) {
            target.add(msg)
        }
    }

    @Command(name = "failing")
    private class FailingCommand(private val action: () -> Int) : Callable<Int> {
        override fun call(): Int = action()
    }

    @Command(name = "with-option")
    private class CommandWithOption : Callable<Int> {
        @Option(names = ["--known"])
        var known: String? = null

        override fun call(): Int = 0
    }
}
