package io.specmatic.conversions

import io.specmatic.core.HttpRequest
import io.specmatic.core.HttpRequestPattern
import io.specmatic.core.Resolver
import io.specmatic.core.Result
import io.specmatic.core.pattern.*
import io.specmatic.core.value.StringValue

interface OpenAPISecurityScheme {
    val schemeName: String? get() = null
    val includesCookieSecurity: Boolean get() = false

    fun matches(httpRequest: HttpRequest, resolver: Resolver): Result
    fun removeParam(httpRequest: HttpRequest): HttpRequest
    fun addTo(httpRequest: HttpRequest, resolver: Resolver = Resolver()): HttpRequest
    fun addTo(requestPattern: HttpRequestPattern, row: Row): HttpRequestPattern
    fun copyFromTo(originalRequest: HttpRequest, newHttpRequest: HttpRequest): HttpRequest
    fun isInRow(row: Row): Boolean
    fun isInRequest(request: HttpRequest, complete: Boolean): Boolean
    fun getHeaderKey(): String? = null
    fun failIfInRequest(httpRequest: HttpRequest, resolver: Resolver): Result
    fun fixValue(httpRequest: HttpRequest, resolver: Resolver): HttpRequest {
        return if (matches(httpRequest, resolver).isSuccess()) {
            httpRequest
        } else {
            addTo(removeParam(httpRequest), resolver)
        }
    }
}

fun addToHeaderType(
    headerName: String,
    row: Row,
    requestPattern: HttpRequestPattern
): HttpRequestPattern {
    val headerValueType = row.getField(headerName).let {
        if (isPatternToken(it))
            parsedPattern(it)
        else
            ExactValuePattern(StringValue(string = it))
    }

    return requestPattern.copy(
        headersPattern = requestPattern.headersPattern.copy(
            pattern = requestPattern.headersPattern.pattern.plus(headerName to headerValueType)
        )
    )
}

internal fun OpenAPISecurityScheme.withoutCookieSecurity(): OpenAPISecurityScheme? = when (this) {
    is APIKeyInCookieSecurityScheme -> null
    is CompositeSecurityScheme -> copy(schemes = schemes.mapNotNull { it.withoutCookieSecurity() })
    else -> this
}
