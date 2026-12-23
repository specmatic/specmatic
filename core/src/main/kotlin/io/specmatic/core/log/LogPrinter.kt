package io.specmatic.core.log

import java.io.PrintWriter

interface LogPrinter {
    fun print(msg: LogMessage, indentation: String = "")
    fun printError(msg: LogMessage, err: PrintWriter, indentation: String = "") = print(msg, indentation)
}