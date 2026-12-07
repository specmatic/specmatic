package io.specmatic.test

import io.specmatic.core.HttpRequest
import io.specmatic.core.HttpResponse
import io.specmatic.core.Scenario
import io.specmatic.core.value.Value
import java.net.URI

interface TestExecutor {
    fun requestUri(request: HttpRequest): URI? = null

    fun execute(request: HttpRequest): HttpResponse

    @Deprecated("Server state is no longer supported")
    fun setServerState(serverState: Map<String, Value>) {}

    fun preExecuteScenario(scenario: Scenario, request: HttpRequest) {
    }

    fun postExecuteScenario(scenario: Scenario) {
    }
}
