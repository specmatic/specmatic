package io.specmatic.test

import io.specmatic.conversions.convertPathParameterStyle
import io.specmatic.core.*
import io.specmatic.core.log.LogMessage
import io.specmatic.core.log.logger
import io.specmatic.core.matchers.MatcherEngine
import io.specmatic.core.utilities.Reasoning
import io.specmatic.core.utilities.exceptionCauseMessage
import io.specmatic.core.value.Value
import io.specmatic.license.core.SpecmaticProtocol
import io.specmatic.reporter.model.SpecType
import io.specmatic.stub.SPECMATIC_RESPONSE_CODE_HEADER
import io.specmatic.test.fixtures.OpenAPIFixtureExecutor
import io.specmatic.test.handlers.ResponseHandler
import io.specmatic.test.handlers.ResponseHandlerRegistry
import io.specmatic.test.handlers.ResponseHandlingResult
import io.ktor.client.plugins.HttpRequestTimeoutException
import io.specmatic.core.pattern.HasValue
import io.specmatic.core.pattern.ReturnFailure
import io.specmatic.core.pattern.ReturnValue
import io.specmatic.core.substitution.SubstitutionImpl
import io.specmatic.core.value.JSONObjectValue
import io.specmatic.core.value.NullValue
import io.specmatic.core.value.StringValue
import io.specmatic.test.ContractTest.Companion.updateBasedOnResponseIfNegativeGeneration
import io.specmatic.core.config.v3.components.runOptions.RunOptionType
import io.specmatic.test.fixtures.FixtureExecutionMetadata
import io.specmatic.test.interceptor.ContractTestInterceptor
import io.specmatic.test.interceptor.InterceptResult
import java.net.ConnectException
import java.net.NoRouteToHostException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.time.Instant
import java.util.ServiceLoader
import javax.net.ssl.SSLException
import kotlin.jvm.java

private const val BEFORE_FIXTURE_DISCRIMINATOR_KEY = "before"
private const val AFTER_FIXTURE_DISCRIMINATOR_KEY = "after"

private data class ResponsesAfterHandling(
    val responseForTestResult: HttpResponse,
    val terminalResponse: HttpResponse,
)

data class ScenarioAsTest(
    override val scenario: Scenario,
    private val feature: Feature,
    private val flagsBased: FlagsBased,
    private val sourceProvider: String? = null,
    private val sourceRepository: String? = null,
    private val sourceRepositoryBranch: String? = null,
    private val specification: String? = null,
    override val protocol: SpecmaticProtocol,
    override val specType: SpecType,
    private val annotations: String? = null,
    private val validators: List<ResponseValidator> = emptyList(),
    private val originalScenario: Scenario,
    private val workflow: Workflow = Workflow(),
    private val responseHandlerRegistry: ResponseHandlerRegistry = ResponseHandlerRegistry(feature, originalScenario),
    private val requestValidator: RequestValidator = DefaultRequestValidator,
    val reasoning: Reasoning = Reasoning(),
    private val substitution: Substitution = SubstitutionImpl.empty(
        data = scenario.exampleRow?.scenarioStub?.data ?: JSONObjectValue(),
        strictMode = feature.specmaticConfig.getTestStrictMode() ?: feature.strictMode
    ),
) : ContractTest {
    companion object {
        private var id: Value? = null
    }

    private var startTime: Instant? = null
    private var endTime: Instant? = null
    private val matcherEngine: MatcherEngine? by lazy { MatcherEngine.load() }
    private val interceptor: ContractTestInterceptor? by lazy { ContractTestInterceptor.load() }
    private val fixtureExecutionMetadata: FixtureExecutionMetadata = FixtureExecutionMetadata.from(
        testScenario = scenario,
        specmaticConfig = feature.specmaticConfig,
        specType = SpecType.OPENAPI,
        runOptionType = RunOptionType.TEST,
    )

    override fun toScenarioMetadata() = scenario.toScenarioMetadata()

    override fun testResultRecord(executionResult: ContractTestExecutionResult): TestResultRecord {
        val (result, request, response,beforeFixtureExecutionResult, afterFixtureExecutionResult) = executionResult
        val scenario = result.scenario as? Scenario ?: updateBasedOnResponseIfNegativeGeneration(scenario, response)
        val path = convertPathParameterStyle(scenario.path)

        return TestResultRecord(
            path = path,
            method = scenario.method,
            requestContentType = scenario.requestContentType,
            responseStatus = scenario.status,
            responseContentType = scenario.responseContentType,
            isWip = scenario.ignoreFailure,
            request = request,
            response = response,
            result = result.testResult(),
            sourceProvider = sourceProvider,
            repository = sourceRepository,
            branch = sourceRepositoryBranch,
            specification = specification,
            specType = specType,
            protocol = protocol,
            actualResponseStatus = response?.status ?: 0,
            actualResponseContentType = response.normalizedContentType(),
            scenarioResult = result,
            soapAction = scenario.soapActionUnescaped,
            isGherkin = scenario.isGherkinScenario,
            requestTime = startTime,
            responseTime = Instant.now(),
            operations = setOf(openAPIOperationFrom(scenario, path)),
            reasoning = reasoning,
            matchesResponseIdentifiers = response?.let(scenario::matchesStatusAndContentType) ?: false,
            isResponseInSpecification = response?.let {
                if (result.isSuccess() || scenario.matchesStatusAndContentType(it)) return@let true
                feature.isResponsePossible(scenario, it)
            },
            beforeFixtureExecutionResult = beforeFixtureExecutionResult,
            afterFixtureExecutionResult = afterFixtureExecutionResult
        )
    }

    override fun testDescription(): String {
        return scenario.testDescription()
    }

    override fun runTest(testBaseURL: String, timeoutInMilliseconds: Long): ContractTestExecutionResult {
        val log: (LogMessage) -> Unit = { logMessage ->
            logger.log(logMessage.withHttpLogComment(this.annotations))
        }

        val httpClient = LegacyHttpClient(testBaseURL, log = log, timeoutInMilliseconds = timeoutInMilliseconds)

        return runTest(httpClient)
    }

    override fun runTest(testExecutor: TestExecutor): ContractTestExecutionResult {
        startTime = Instant.now()
        val newExecutor = if (testExecutor is HttpClient) {
            testExecutor.withCommentOnLogs(this.annotations)
        } else {
            testExecutor
        }

        val executionResult = executeTestAndReturnResultAndResponse(scenario, newExecutor, flagsBased)
        endTime = Instant.now()

        val updatedTestScenario = updateBasedOnResponseIfNegativeGeneration(scenario, executionResult.response)
        newExecutor.postExecuteScenario(updatedTestScenario)
        return executionResult.copy(result = executionResult.result.updateScenario(updatedTestScenario))
    }

    override fun plusValidator(validator: ResponseValidator): ScenarioAsTest {
        return this.copy(
            validators = this.validators.plus(validator)
        )
    }

    override fun withRequestValidator(validator: RequestValidator): ContractTest {
        return this.copy(requestValidator = validator)
    }

    private fun updateRequestAndValidate(httpRequest: HttpRequest, substitution: Substitution): ReturnValue<HttpRequest> {
        val workflowUpdatedRequest = workflow.updateRequest(httpRequest, originalScenario)
        val interceptor = interceptor ?: return HasValue(workflowUpdatedRequest)
        val result = interceptor.updateRequest(
            testScenario = scenario,
            substitution = substitution,
            originalScenario = originalScenario,
            httpRequest = workflowUpdatedRequest,
        )

        return when (result) {
            InterceptResult.PassThrough -> HasValue(workflowUpdatedRequest)
            is InterceptResult.Processed<HttpRequest> -> {
                result.value.ifHasValue { (request) ->
                    val result = requestValidator.validate(feature, scenario, originalScenario, request)
                    result.toReturnValue(request)
                }
            }
        }
    }

    private fun updateSubstitutionWithResponse(scenario: Scenario, substitution: Substitution, httpResponse: HttpResponse): ReturnValue<Substitution> {
        val interceptor = interceptor ?: return HasValue(substitution)
        val result = interceptor.updateSubstitution(
            testScenario = scenario,
            httpResponse = httpResponse,
            substitution = substitution,
            originalScenario = originalScenario,
        )

        return when (result) {
            InterceptResult.PassThrough -> HasValue(substitution)
            is InterceptResult.Processed<Substitution> -> result.value
        }
    }

    private fun matchResponseHeadersFromExample(
        scenario: Scenario,
        generatedRequest: HttpRequest,
        actualResponse: HttpResponse,
    ): Result? {
        if (scenario.isNegative) return null

        val example = scenario.exampleRow?.scenarioStub ?: return null
        val matcherEngine = matcherEngine ?: return null
        val exampleRequest = example.requestElsePartialRequest()

        for ((headerName, exampleResponseHeaderValue) in example.response().headers) {
            val exampleRequestHeaderValue = exampleRequest.headers.getCaseInsensitive(headerName)?.value
            val responseEchoesExampleRequestHeader = exampleRequestHeaderValue == exampleResponseHeaderValue
            val expectedResponseHeaderValue = when {
                responseEchoesExampleRequestHeader -> generatedRequest.headers.getCaseInsensitive(headerName)?.value ?: continue
                else -> exampleResponseHeaderValue
            }
            val actualResponseHeaderValue = actualResponse.headers.getCaseInsensitive(headerName)
                ?.value?.let(::StringValue) ?: NullValue
            val matchResult = matcherEngine.matchResponseValue(
                StringValue(expectedResponseHeaderValue),
                actualResponseHeaderValue,
                scenario.resolver,
                example.data,
            )
            if (matchResult is Result.Failure) return matchResult.breadCrumb("RESPONSE.HEADERS.$headerName")
        }

        return null
    }

    private fun executeTestAndReturnResultAndResponse(
        testScenario: Scenario,
        testExecutor: TestExecutor,
        flagsBased: FlagsBased
    ): ContractTestExecutionResult {
        try {
            val beforeFixtureExecutionResult = fixtureExecutionResult(
                fixtureDiscriminatorKey = BEFORE_FIXTURE_DISCRIMINATOR_KEY,
                substitution = substitution
            )

            if (beforeFixtureExecutionResult.combinedResult.isSuccess().not()) {
                return ContractTestExecutionResult(
                    result = beforeFixtureExecutionResult.combinedResult.updateScenario(testScenario),
                    beforeFixtureExecutionResult = beforeFixtureExecutionResult.fixtureExecutionResults
                )
            }

            val requestSubstitution = beforeFixtureExecutionResult.updatedSubstitution
            val generatedRequest = testScenario.generateHttpRequest(flagsBased)
            val updatedRequest = updateRequestAndValidate(httpRequest = generatedRequest, substitution = requestSubstitution)

            val request = when (updatedRequest) {
                !is ReturnFailure -> {
                    updatedRequest.value
                        .adjustPayloadForContentType()
                        .addHeaderIfMissing(SPECMATIC_RESPONSE_CODE_HEADER, testScenario.status.toString())
                }
                else -> return ContractTestExecutionResult(
                    request = generatedRequest,
                    result = updatedRequest.toFailure().updateScenario(testScenario),
                    beforeFixtureExecutionResult = beforeFixtureExecutionResult.fixtureExecutionResults
                )
            }

            testExecutor.preExecuteScenario(testScenario, request)
            val immediateResponse = testExecutor.execute(request)

            val responseHandler = immediateResponse.getResponseHandlerIfExists()
            val (responseForTestResult, terminalResponse) = when (responseHandler) {
                null -> ResponsesAfterHandling(
                    responseForTestResult = immediateResponse,
                    terminalResponse = immediateResponse,
                )
                else -> {
                    val client = if (testExecutor is LegacyHttpClient) testExecutor.copy() else testExecutor
                    when (val handlerResult = responseHandler.handle(request, immediateResponse, scenario, client)) {
                        is ResponseHandlingResult.Continue -> ResponsesAfterHandling(
                            responseForTestResult = handlerResult.responseForTestResultOverride ?: immediateResponse,
                            terminalResponse = handlerResult.response,
                        )
                        is ResponseHandlingResult.Stop -> {
                            val bindingResponse = handlerResult.response ?: immediateResponse
                            return ContractTestExecutionResult(
                                result = handlerResult.result,
                                request = request,
                                response = bindingResponse,
                                beforeFixtureExecutionResult = beforeFixtureExecutionResult.fixtureExecutionResults
                            )
                        }
                    }
                }
            }

            val responseBodyFromExample = testScenario.responseBodyFromExample()

            if(testScenario.isNegative.not() && responseBodyFromExample != null) {
                matcherEngine?.let {
                    val matchesResult = it.matchResponseValue(
                        responseBodyFromExample,
                        responseForTestResult.body,
                        testScenario.resolver,
                        testScenario.exampleRow?.scenarioStub?.data ?: JSONObjectValue()
                    )
                    if(matchesResult is Result.Failure) {
                        return ContractTestExecutionResult(
                            result = matchesResult.breadCrumb("RESPONSE.BODY"),
                            request = request,
                            response = responseForTestResult,
                            beforeFixtureExecutionResult = beforeFixtureExecutionResult.fixtureExecutionResults
                        )
                    }
                }
            }

            //TODO: Review - Do we need workflow anymore
            workflow.extractDataFrom(responseForTestResult, originalScenario)
            val validatorResult = validators.asSequence().mapNotNull { it.validate(scenario, responseForTestResult) }.firstOrNull()

            if (validatorResult is Result.Failure) {
                return ContractTestExecutionResult(
                    result = validatorResult,
                    request = request,
                    response = responseForTestResult,
                    beforeFixtureExecutionResult = beforeFixtureExecutionResult.fixtureExecutionResults
                )
            }

            val testResult = validatorResult ?: testResult(request, responseForTestResult, testScenario, flagsBased)
            if (testResult is Result.Failure) {
                return ContractTestExecutionResult(
                    result = testResult,
                    request = request,
                    response = responseForTestResult,
                    beforeFixtureExecutionResult = beforeFixtureExecutionResult.fixtureExecutionResults
                )
            }

            val result = validators.asSequence().mapNotNull {
                it.postValidate(testScenario, originalScenario, request, terminalResponse)
            }.firstOrNull() ?: Result.Success()

            if(result !is Result.Failure) {
                val headerMatchFailure = matchResponseHeadersFromExample(testScenario, request, responseForTestResult)
                if (headerMatchFailure is Result.Failure) {
                    return ContractTestExecutionResult(
                        result = headerMatchFailure,
                        request = request,
                        response = responseForTestResult,
                        beforeFixtureExecutionResult = beforeFixtureExecutionResult.fixtureExecutionResults,
                    )
                }

                val updatedSubstitution = updateSubstitutionWithResponse(
                    substitution = requestSubstitution,
                    scenario = testScenario,
                    httpResponse = responseForTestResult
                )

                val substitution = when (updatedSubstitution) {
                    !is ReturnFailure -> updatedSubstitution.value
                    else -> return ContractTestExecutionResult(
                        request = request,
                        response = responseForTestResult,
                        beforeFixtureExecutionResult = beforeFixtureExecutionResult.fixtureExecutionResults,
                        result = updatedSubstitution.toFailure(),
                    )
                }

                val afterFixtureExecutionResult = fixtureExecutionResult(
                    fixtureDiscriminatorKey = AFTER_FIXTURE_DISCRIMINATOR_KEY,
                    substitution = substitution,
                )

                val contractTestResult = when {
                    afterFixtureExecutionResult.combinedResult.isSuccess().not() -> afterFixtureExecutionResult.combinedResult
                    else -> result
                }

                return ContractTestExecutionResult(
                    result = contractTestResult,
                    request = request,
                    response = responseForTestResult,
                    beforeFixtureExecutionResult = beforeFixtureExecutionResult.fixtureExecutionResults,
                    afterFixtureExecutionResult = afterFixtureExecutionResult.fixtureExecutionResults
                )
            }

            return ContractTestExecutionResult(
                result = result,
                request = request,
                response = responseForTestResult,
                beforeFixtureExecutionResult = beforeFixtureExecutionResult.fixtureExecutionResults
            )
        } catch (exception: Throwable) {
            return ContractTestExecutionResult(
                result = Result.Failure(
                    exceptionCauseMessage(exception),
                    failureReason = exception.connectivityFailureReason()
                ).updateScenario(testScenario)
            )
        }
    }

    private fun Throwable.connectivityFailureReason(): FailureReason? {
        return if (isConnectivityFailure()) FailureReason.ConnectivityFailure else null
    }

    private fun Throwable.isConnectivityFailure(): Boolean {
        return generateSequence(this) { it.cause }.any {
            it is ConnectException ||
                it is SocketTimeoutException ||
                it is HttpRequestTimeoutException ||
                it is UnknownHostException ||
                it is NoRouteToHostException ||
                it is SSLException
        }
    }

    private fun fixtureExecutionResult(fixtureDiscriminatorKey: String, substitution: Substitution): FixtureExecutionDetails {
        val row = scenario.exampleRow ?: return FixtureExecutionDetails(Result.Success(), substitution)
        val scenarioStub = row.scenarioStub ?: return FixtureExecutionDetails(Result.Success(), substitution)
        val id = scenarioStub.id.orEmpty()
        val fixtures = when (fixtureDiscriminatorKey) {
            BEFORE_FIXTURE_DISCRIMINATOR_KEY -> scenarioStub.beforeFixtures
            else -> scenarioStub.afterFixtures
        }

        return ServiceLoader.load(OpenAPIFixtureExecutor::class.java).firstOrNull()?.execute(
            id = id,
            fixtures = fixtures,
            substitution = substitution,
            executionMetadata = fixtureExecutionMetadata,
            fixtureDiscriminatorKey = fixtureDiscriminatorKey,
            data = scenarioStub.data,
        ) ?: FixtureExecutionDetails(
            combinedResult = Result.Success(),
            updatedSubstitution = substitution
        )
    }

    private fun testResult(
        request: HttpRequest,
        response: HttpResponse,
        testScenario: Scenario,
        flagsBased: FlagsBased
    ): Result {
        val result =
            testScenario.matchesResponse(
                request,
                response,
                SpecificationAndResponseMismatch,
                flagsBased.unexpectedKeyCheck ?: ValidateUnexpectedKeys,
            )

        if (result is Result.Success && result.isPartialSuccess()) {
            logger.log("    PARTIAL SUCCESS: ${result.partialSuccessMessage}")
            logger.newLine()
        }

        return result
    }

    private fun HttpResponse.getResponseHandlerIfExists(): ResponseHandler? {
        if (scenario.isNegative) return null
        return responseHandlerRegistry.getHandlerFor(this, scenario)
    }
}
