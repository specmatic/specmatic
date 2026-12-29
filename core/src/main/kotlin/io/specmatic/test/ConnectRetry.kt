package io.specmatic.test

import io.ktor.client.network.sockets.ConnectTimeoutException
import io.specmatic.core.log.logger

internal const val MAX_CONNECT_ATTEMPTS = 6

/**
 * Tries again only when no connection was established. The server can't have received such a request, so repeating it is
 * safe for any method.
 *
 * This works around a Docker Desktop bug. After the host closes a connection, a new one from the same source port gets no
 * reply for 60 seconds. Waiting longer doesn't help, but a new attempt normally uses another port.
 * Remove this once Docker Desktop ships the fix: https://github.com/docker/desktop-feedback/issues/916
 */
internal suspend fun <T> retryUntilConnected(baseURL: String, sendRequest: suspend () -> T): T {
    repeat(MAX_CONNECT_ATTEMPTS - 1) { failedAttempts ->
        try {
            return sendRequest()
        } catch (e: ConnectTimeoutException) {
            logger.log("No reply when connecting to $baseURL. Trying again (attempt ${failedAttempts + 2} of $MAX_CONNECT_ATTEMPTS).")
        }
    }
    return sendRequest()
}
