package io.specmatic.core

const val ACCEPT = "Accept"

fun isAcceptHeaderCompatibleWithResponse(requestHeaders: Map<String, String>, responseContentType: String?): Boolean {
    val acceptHeader = requestHeaders.getCaseInsensitive(ACCEPT)?.value?.trim().orEmpty()
    if (acceptHeader.isBlank()) return true

    val responseType = responseContentType?.trim().orEmpty()
    if (responseType.isBlank()) return true

    return runCatching { isResponseContentTypeAccepted(acceptHeader, responseType) }.getOrDefault(true)
}

// TODO: Respect media-range specificity when applying q=0 exclusions across Accept consumers.
fun isResponseContentTypeAccepted(acceptHeader: String, responseContentType: String): Boolean {
    val parsedResponseType = parseMediaTypeToken(responseContentType.substringBefore(";")) ?: return true

    val acceptedMediaTypes = acceptTokensByPriority(acceptHeader).toList()

    if (acceptedMediaTypes.isEmpty()) return false

    return acceptedMediaTypes.any { token ->
        val mediaType = token.mediaType
        (mediaType.type == "*" && mediaType.subType == "*") ||
                (mediaType.type == parsedResponseType.type && (mediaType.subType == "*" || mediaType.subType == parsedResponseType.subType))
    }
}

fun acceptHeaderMismatchMessage(acceptHeader: String, responseContentType: String): String {
    return "Accept header \"$acceptHeader\" does not allow response Content-Type \"$responseContentType\""
}

private data class MediaTypeToken(val type: String, val subType: String)
private data class ParsedAcceptToken(val mediaType: MediaTypeToken, val qValue: Double)
private data class IndexedParsedAcceptToken(val token: ParsedAcceptToken, val index: Int)

fun acceptMediaTypesByPriority(acceptHeader: String): List<String> {
    return acceptTokensByPriority(acceptHeader).map { parsed ->
        "${parsed.mediaType.type}/${parsed.mediaType.subType}"
    }
}

fun isAcceptHeaderParseable(acceptHeader: String): Boolean {
    val rawTokens = acceptHeader.split(",").map(String::trim).filter(String::isNotBlank)
    if (rawTokens.isEmpty()) return true

    return rawTokens.any { parseAcceptToken(it) != null }
}

private fun acceptTokensByPriority(acceptHeader: String): List<ParsedAcceptToken> {
    return acceptHeader.split(",")
        .asSequence()
        .map(String::trim)
        .filter(String::isNotBlank)
        .mapIndexed { index, token -> parseAcceptToken(token)?.let { IndexedParsedAcceptToken(it, index) } }
        .filterNotNull()
        .filter { it.token.qValue > 0.0 }
        .sortedWith(compareByDescending<IndexedParsedAcceptToken> { it.token.qValue }.thenBy { it.index })
        .map { it.token }
        .toList()
}

private fun parseAcceptToken(token: String): ParsedAcceptToken? {
    val parts = token.split(";").map { it.trim() }
    val mediaType = parseMediaTypeToken(parts.firstOrNull().orEmpty()) ?: return null

    // TODO: Retain media type parameters so matching can distinguish values such as profile=v1 and profile=v2.
    // TODO: Define how to handle invalid tokens and quality values, invalid q currently defaults to 1.
    val qValue = parts.drop(1)
        .firstOrNull { it.startsWith("q=", ignoreCase = true) }
        ?.substringAfter("=")
        ?.trim()
        ?.toDoubleOrNull()
        ?: 1.0

    return ParsedAcceptToken(mediaType = mediaType, qValue = qValue)
}

private fun parseMediaTypeToken(token: String): MediaTypeToken? {
    val raw = token.trim().lowercase()
    if (raw.isBlank()) return null

    val parts = raw.split("/", limit = 2)
    if (parts.size != 2) return null

    val type = parts[0].trim()
    val subType = parts[1].trim()
    if (type.isBlank() || subType.isBlank()) return null

    return MediaTypeToken(type = type, subType = subType)
}
