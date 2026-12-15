package io.specmatic.core.overlay

import io.specmatic.core.JSON
import io.specmatic.core.YAML
import io.specmatic.core.YML
import io.specmatic.core.log.logger
import io.specmatic.core.pattern.ContractException
import java.io.File

fun readOverlay(path: String): String {
    val file = File(path)
    if (!file.exists()) {
        throw ContractException("The overlay file $path does not exist. Please provide a valid overlay file")
    }
    if (!file.isFile || !file.canRead()) {
        throw ContractException("Cannot read overlay file $path")
    }
    if (file.extension !in setOf(YAML, JSON, YML)) {
        throw ContractException("The overlay file does not have a valid extension. Expected yaml, yml or json for $path")
    }
    val content = file.readText()
    if (content.isNotBlank()) logger.log("Applying the overlay file specified at: $path")
    return content
}
