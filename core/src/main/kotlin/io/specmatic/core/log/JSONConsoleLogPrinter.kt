package io.specmatic.core.log

import java.io.PrintWriter

object JSONConsoleLogPrinter: LogPrinter {
    override fun print(msg: LogMessage, indentation: String) {
        println(msg.toJSONObject().toStringLiteral())
    }

    override fun printError(msg: LogMessage, err: PrintWriter, indentation: String) {
        err.println(msg.toJSONObject().toStringLiteral())
        err.flush()
    }
}