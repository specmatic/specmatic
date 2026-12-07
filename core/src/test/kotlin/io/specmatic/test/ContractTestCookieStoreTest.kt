package io.specmatic.test

import io.specmatic.core.HttpResponse
import io.specmatic.core.value.EmptyString
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import java.net.URI
import java.util.concurrent.Callable
import java.util.concurrent.Executors

class ContractTestCookieStoreTest {
    @Test
    fun `replays eligible cookies for the request URL`() {
        val store = ContractTestCookieStore()
        store.record(
            URI("https://api.example.org/accounts/login"),
            responseWithCookies(
                "host=local",
                "domain=shared; Domain=example.org; Path=/",
                "secure=encrypted; Secure; Path=/",
                "scoped=accounts; Path=/accounts",
                "unrelated=rejected; Domain=unrelated.org",
                "expired=old; Expires=Sun, 06 Nov 1994 08:49:37 GMT",
            ),
        )

        assertThat(store.eligibleFor(URI("https://api.example.org/accounts/details")))
            .containsExactlyInAnyOrder("host=local", "domain=shared", "secure=encrypted", "scoped=accounts")
        assertThat(store.eligibleFor(URI("https://api.example.org/accountsomewhere")))
            .containsExactlyInAnyOrder("domain=shared", "secure=encrypted")
        assertThat(store.eligibleFor(URI("http://api.example.org/accounts/details")))
            .containsExactlyInAnyOrder("host=local", "domain=shared", "scoped=accounts")
        assertThat(store.eligibleFor(URI("https://other.example.org/accounts/details"))).containsExactly("domain=shared")
        assertThat(store.eligibleFor(URI("https://unrelated.org/accounts/details"))).isEmpty()
    }

    @Test
    fun `expires an existing cookie when the server clears it`() {
        val store = ContractTestCookieStore()
        val url = URI("https://api.example.org")
        store.record(url, responseWithCookies("session=issued; Path=/"))
        store.record(url, responseWithCookies("session=cleared; Path=/; Max-Age=0"))

        assertThat(store.eligibleFor(url)).isEmpty()
    }

    @Test
    fun `supports concurrent cookie reads and writes`() {
        val store = ContractTestCookieStore()
        val url = URI("https://api.example.org")
        val executor = Executors.newFixedThreadPool(4)
        try {
            val operations = (1..20).map { index ->
                Callable {
                    val pair = "cookie$index=value"
                    store.record(url, responseWithCookies(pair))
                    assertThat(store.eligibleFor(url)).contains(pair)
                }
            }
            executor.invokeAll(operations).forEach { it.get() }
            assertThat(store.eligibleFor(url)).hasSize(operations.size)
        } finally {
            executor.shutdownNow()
        }
    }

    private fun responseWithCookies(vararg values: String): HttpResponse =
        HttpResponse(status = 200, body = EmptyString, headers = mapOf("Set-Cookie" to values.joinToString(SET_COOKIE_SEPARATOR)))
}
