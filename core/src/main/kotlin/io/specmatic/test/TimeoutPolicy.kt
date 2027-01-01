package io.specmatic.test

import io.ktor.client.plugins.*

private const val MAX_CONNECT_TIMEOUT_IN_MILLIS = 1000L

open class TimeoutPolicy(timeoutInMilliseconds: Long) {
    val requestTimeoutInMillis: Long = timeoutInMilliseconds
    val socketTimeoutInMillis: Long = timeoutInMilliseconds + BREATHING_ROOM_FOR_REQUEST_TIMEOUT_TO_KICK_IN_FIRST
    // Shorter than the request timeout, to tell a server that can't be reached from one that is slow to respond.
    val connectTimeoutInMillis: Long = minOf(timeoutInMilliseconds, MAX_CONNECT_TIMEOUT_IN_MILLIS)

    fun configure(httpTimeoutCapabilityConfiguration: HttpTimeout.HttpTimeoutCapabilityConfiguration) {
        httpTimeoutCapabilityConfiguration.socketTimeoutMillis = socketTimeoutInMillis
        httpTimeoutCapabilityConfiguration.connectTimeoutMillis = connectTimeoutInMillis
        httpTimeoutCapabilityConfiguration.requestTimeoutMillis = requestTimeoutInMillis
    }
}
