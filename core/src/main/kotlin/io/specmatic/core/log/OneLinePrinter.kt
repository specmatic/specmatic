package io.specmatic.core.log

import java.io.PrintWriter

object OneLinePrinter: LogPrinter {
    override fun print(msg: LogMessage, indentation: String) {
        println(msg.toOneLineString().prependIndent(indentation))
    }

    override fun printError(msg: LogMessage, err: PrintWriter, indentation: String) {
        err.println(msg.toOneLineString().prependIndent(indentation))
        err.flush()
    }
}