package io.specmatic.core.log

import java.io.PrintWriter

open class CompositePrinter(private var printers: List<LogPrinter> = listOf(ConsolePrinter)) : LogPrinter {
    override fun print(msg: LogMessage, indentation: String) {
        printers.forEach { printer ->
            printer.print(msg, indentation)
        }
    }

    override fun printError(msg: LogMessage, err: PrintWriter, indentation: String) {
        printers.forEach { printer ->
            printer.printError(msg, err, indentation)
        }
    }
}