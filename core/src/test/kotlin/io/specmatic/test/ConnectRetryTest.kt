package io.specmatic.test

import io.ktor.client.network.sockets.ConnectTimeoutException
import io.ktor.client.plugins.HttpRequestTimeoutException
import io.specmatic.core.HttpRequest
import kotlinx.coroutines.runBlocking
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.concurrent.thread

class ConnectRetryTest {
    private var attempts = 0

    @Test
    fun `tries again when the connection was never established`() {
        val response = send { if (attempts < 3) throw ConnectTimeoutException("no reply") else "ok" }

        assertThat(response).isEqualTo("ok")
        assertThat(attempts).isEqualTo(3)
    }

    @Test
    fun `gives up after the last attempt`() {
        assertThatThrownBy { send { throw ConnectTimeoutException("no reply") } }
            .isInstanceOf(ConnectTimeoutException::class.java)
        assertThat(attempts).isEqualTo(MAX_CONNECT_ATTEMPTS)
    }

    @Test
    fun `never repeats a request that the server may have received`() {
        assertThatThrownBy { send { throw HttpRequestTimeoutException("http://localhost", 10) } }
            .isInstanceOf(HttpRequestTimeoutException::class.java)
        assertThat(attempts).isEqualTo(1)
    }

    @Test
    fun `connects only once to a server that accepts the connection but never answers`() {
        val connections = CopyOnWriteArrayList<Socket>()
        ServerSocket(0).use { server ->
            thread(isDaemon = true) { runCatching { while (true) connections.add(server.accept()) } }

            HttpClient("http://localhost:${server.localPort}", timeoutInMilliseconds = 300, log = {}).use { client ->
                assertThatThrownBy { client.execute(HttpRequest("POST", "/")) }
                    .isInstanceOf(HttpRequestTimeoutException::class.java)
            }
        }

        assertThat(connections).hasSize(1)
        connections.forEach(Socket::close)
    }

    private fun send(attempt: () -> String): String = runBlocking {
        retryUntilConnected("http://localhost") {
            attempts++
            attempt()
        }
    }
}
