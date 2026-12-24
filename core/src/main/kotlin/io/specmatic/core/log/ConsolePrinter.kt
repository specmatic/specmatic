package io.specmatic.core.log

import java.io.PrintWriter

object ConsolePrinter: LogPrinter {
    override fun print(msg: LogMessage, indentation: String) {
        println(msg.toLogString().prependIndent(indentation))
    }

    override fun printError(msg: LogMessage, err: PrintWriter, indentation: String) {
        err.println(msg.toLogString().prependIndent(indentation))
        err.flush()
    }
}