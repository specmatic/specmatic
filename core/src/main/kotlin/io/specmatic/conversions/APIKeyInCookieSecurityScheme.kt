package io.specmatic.conversions

import io.specmatic.core.BreadCrumb
import io.specmatic.core.COOKIE_HEADER
import io.specmatic.core.HttpRequest
import io.specmatic.core.HttpRequestPattern
import io.specmatic.core.Resolver
import io.specmatic.core.Result
import io.specmatic.core.StandardRuleViolation
import io.specmatic.core.pattern.Row
import io.specmatic.core.pattern.StringPattern

data class APIKeyInCookieSecurityScheme(
    val name: String,
    private val apiKey: String?,
    override val schemeName: String? = null,
) : OpenAPISecurityScheme {
    override val includesCookieSecurity: Boolean get() = true
    override val cookieSecurityNames: Set<String> get() = setOf(name)

    override fun failIfInRequest(httpRequest: HttpRequest, resolver: Resolver): Result {
        if (!isInRequest(httpRequest, complete = true)) return Result.Success()
        return Result.Failure(
            breadCrumb = BreadCrumb.HEADER.plus(COOKIE_HEADER).with(name),
            message = resolver.mismatchMessages.unexpectedKey("cookie", name)
        )
    }

    override fun matches(httpRequest: HttpRequest, resolver: Resolver): Result {
        if (isInRequest(httpRequest, complete = true) || resolver.mockMode) return Result.Success()
        return Result.Failure(
            breadCrumb = BreadCrumb.HEADER.plus(COOKIE_HEADER).with(name),
            message = resolver.mismatchMessages.expectedKeyWasMissing("cookie", name),
            ruleViolation = StandardRuleViolation.REQUIRED_PROPERTY_MISSING
        )
    }

    override fun removeParam(httpRequest: HttpRequest): HttpRequest = httpRequest.withoutCookies(setOf(name))

    override fun addTo(httpRequest: HttpRequest, resolver: Resolver): HttpRequest {
        val cookieResolver = resolver.updateLookupForParam(BreadCrumb.HEADER.value).updateLookupForParam(COOKIE_HEADER)
        val value = apiKey?.takeIf(String::isNotEmpty) ?: cookieResolver.generate(null, name, StringPattern()).toStringLiteral()
        return httpRequest.withSecurityCookie(name, value)
    }

    override fun addTo(requestPattern: HttpRequestPattern, row: Row): HttpRequestPattern {
        if (!isInRow(row)) return requestPattern
        return requestPattern.copy(securitySchemes = requestPattern.securitySchemes + this)
    }

    override fun copyFromTo(originalRequest: HttpRequest, newHttpRequest: HttpRequest): HttpRequest {
        val cookie = originalRequest.cookieValue(name) ?: return newHttpRequest
        return newHttpRequest.withSecurityCookie(name, cookie, generated = name in originalRequest.metadata.securityCookieNames)
    }

    override fun isInRow(row: Row): Boolean = cookieFromRow(row) != null

    override fun isInRequest(request: HttpRequest, complete: Boolean): Boolean = request.cookieValue(name) != null

    private fun cookieFromRow(row: Row): String? {
        val example = row.requestExample
        if (example != null) return example.cookieValue(name)

        val header = row.columnNames.firstOrNull { it.equals(COOKIE_HEADER, ignoreCase = true) } ?: return null
        return HttpRequest(headers = mapOf(header to row.getField(header))).cookieValue(name)
    }
}
