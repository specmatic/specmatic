package io.specmatic.test.fixtures

import io.specmatic.core.HttpResponse
import io.specmatic.core.Substitution
import io.specmatic.core.value.JSONObjectValue
import io.specmatic.core.value.Value
import io.specmatic.test.FixtureExecutionDetails
import java.net.URI

interface OpenAPIFixtureExecutor {
    fun execute(
        id: String,
        fixtures: List<Value>,
        fixtureDiscriminatorKey: String,
        executionMetadata: FixtureExecutionMetadata,
        substitution: Substitution,
        data: JSONObjectValue
    ): FixtureExecutionDetails

    fun executeWithHttpResponseObserver(
        id: String,
        fixtures: List<Value>,
        fixtureDiscriminatorKey: String,
        executionMetadata: FixtureExecutionMetadata,
        substitution: Substitution,
        data: JSONObjectValue,
        onHttpResponse: (URI, HttpResponse) -> Unit,
    ): FixtureExecutionDetails = execute(id, fixtures, fixtureDiscriminatorKey, executionMetadata, substitution, data)
}
