package application

import io.specmatic.core.log.logger
import picocli.CommandLine

private object SpecmaticExecutionExceptionHandler : CommandLine.IExecutionExceptionHandler {
    override fun handleExecutionException(
        ex: Exception,
        commandLine: CommandLine,
        parseResult: CommandLine.ParseResult,
    ): Int {
        val error = ex.cause.takeIf { ex is CommandLine.ExecutionException } ?: ex
        logger.logError(error, commandLine.err)
        return commandLine.commandSpec.exitCodeOnExecutionException()
    }
}

fun specmaticCommandLine(command: Any): CommandLine =
    CommandLine(command).setExecutionExceptionHandler(SpecmaticExecutionExceptionHandler)
