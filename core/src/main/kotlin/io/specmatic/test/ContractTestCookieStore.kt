package io.specmatic.test

import io.specmatic.core.HttpResponse
import org.apache.http.cookie.CookieOrigin
import org.apache.http.cookie.MalformedCookieException
import org.apache.http.impl.client.BasicCookieStore
import org.apache.http.conn.util.PublicSuffixMatcherLoader
import org.apache.http.impl.cookie.RFC6265CookieSpecProvider
import org.apache.http.message.BasicHeader
import java.net.URI
import java.util.Date

class ContractTestCookieStore internal constructor() {
    private val cookies = BasicCookieStore()
    private val cookieSpec = RFC6265CookieSpecProvider(
        RFC6265CookieSpecProvider.CompatibilityLevel.RELAXED,
        PublicSuffixMatcherLoader.getDefault(),
    ).create(null)

    @Synchronized
    internal fun record(uri: URI, response: HttpResponse) {
        val origin = cookieOrigin(uri) ?: return
        internalHeadersToKtorHeaders(response.headers)
            .filterKeys { it.equals("Set-Cookie", ignoreCase = true) }
            .values.flatten()
            .forEach { value ->
                try {
                    cookieSpec.parse(BasicHeader("Set-Cookie", value), origin).forEach { cookie ->
                        cookieSpec.validate(cookie, origin)
                        if (!cookie.isSecure || origin.isSecure) cookies.addCookie(cookie)
                    }
                } catch (_: MalformedCookieException) {
                    // A malformed Set-Cookie field does not affect the other response cookies.
                }
            }
    }

    @Synchronized
    internal fun eligibleFor(uri: URI?): List<String> {
        val origin = uri?.let(::cookieOrigin) ?: return emptyList()
        cookies.clearExpired(Date())
        return cookies.cookies.filter { cookieSpec.match(it, origin) }
            .sortedByDescending { it.path.orEmpty().length }
            .map { "${it.name}=${it.value}" }
    }

    private fun cookieOrigin(uri: URI): CookieOrigin? {
        val host = uri.host ?: return null
        val secure = uri.scheme.equals("https", ignoreCase = true)
        if (!secure && !uri.scheme.equals("http", ignoreCase = true)) return null
        val port = uri.port.takeIf { it >= 0 } ?: if (secure) 443 else 80
        return CookieOrigin(host, port, uri.rawPath.ifEmpty { "/" }, secure)
    }
}
