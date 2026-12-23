package io.specmatic.test

import io.specmatic.conversions.convertPathParameterStyle
import io.specmatic.conversions.diagnostics.SpecificationDiagnosticHandler
import io.specmatic.core.*
import io.specmatic.core.filters.ScenarioMetadataFilter
import io.specmatic.core.filters.ScenarioMetadataFilter.Companion.filterUsingDecisions
import io.specmatic.core.log.LogMessage
import io.specmatic.core.log.consoleLog
import io.specmatic.core.log.httpDumpLog
import io.specmatic.core.log.logger
import io.specmatic.core.log.setLoggerUsing
import io.specmatic.core.log.AgentConsoleLogger
import io.specmatic.core.pattern.ContractException
import io.specmatic.core.report.ReportGenerator
import io.specmatic.core.lifecycle.SpecmaticLifecycle
import io.specmatic.reporter.RawReportType
import io.specmatic.core.utilities.*
import io.specmatic.license.core.*
import io.specmatic.reporter.internal.dto.coverage.CoverageStatus
import io.specmatic.reporter.model.SpecType
import io.specmatic.stub.hasOpenApiFileExtension
import io.specmatic.stub.isOpenAPI
import io.specmatic.stub.isSupportedAPISpecification
import io.specmatic.test.interceptor.ContractTestInterceptorContext
import io.specmatic.test.interceptor.ContractTestInterceptorProvider
import io.specmatic.test.reports.OpenApiCoverageReportProcessor
import io.specmatic.test.reports.coverage.Endpoint
import io.specmatic.test.reports.coverage.OpenApiCoverage
import kotlinx.serialization.Serializable
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.DynamicTest
import org.junit.jupiter.api.TestFactory
import org.junit.jupiter.api.TestInstance
import org.junit.jupiter.api.extension.ExtendWith
import org.junit.jupiter.api.extension.ExtensionContext
import org.junit.jupiter.api.extension.InvocationInterceptor
import org.junit.jupiter.api.extension.ParameterContext
import org.junit.jupiter.api.extension.ParameterResolver
import org.junit.jupiter.api.extension.ReflectiveInvocationContext
import org.junit.jupiter.api.parallel.Execution
import org.junit.jupiter.api.parallel.ExecutionMode
import org.opentest4j.TestAbortedException
import java.io.File
import java.lang.reflect.Method
import java.net.HttpURLConnection
import java.net.URI
import java.time.Instant
import java.util.*
import java.util.concurrent.ConcurrentLinkedDeque
import java.util.concurrent.atomic.AtomicReference
import java.util.stream.Stream
import kotlin.streams.asStream
import java.security.SecureRandom
import java.security.cert.X509Certificate
import javax.net.ssl.HostnameVerifier
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.TrustManager
import javax.net.ssl.X509TrustManager

@Serializable
data class API(
    val method: String,
    val path: String,
)

@Execution(ExecutionMode.CONCURRENT)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
open class SpecmaticJUnitSupport {
    private var startTime: Instant? = null
    private var settings = ContractTestSettings(settingsStaging)

    private val specmaticConfig: SpecmaticConfig = settings.getSpecmaticConfig()
    private val keyDataRegistry: KeyDataRegistry = specmaticConfig.getTestHttpsConfiguration().toTestKeyDataRegistry()
    private val httpInteractionsLog: HttpInteractionsLog = HttpInteractionsLog()
    private val testFilter = ScenarioMetadataFilter.from(specmaticConfig.getTestFilter().orEmpty())
    private val prettyPrint = specmaticConfig.getPrettyPrint()

    init {
        SpecmaticLifecycle.initialize(Executor.PROGRAMMATIC, specmaticConfig)
        setLoggerUsing(specmaticConfig.getLogConfigurationOrDefault())
        when {
            settings.agentMode && logger !is AgentConsoleLogger -> {
                logger = AgentConsoleLogger(logger)
            }
            !settings.agentMode && logger is AgentConsoleLogger -> {
                logger = (logger as AgentConsoleLogger).delegate
            }
        }
    }

    companion object {
        val settingsStaging = ThreadLocal<ContractTestSettings?>()

        const val HOST = "host"
        const val PORT = "port"
        const val PROTOCOL = "protocol"
        const val TEST_BASE_URL = "testBaseURL"
        const val FILTER = "filter"
        const val LOG_SEPARATOR = "--------------------"
        const val LOG_INDENT = "  "

        internal fun httpClientLog(): (LogMessage) -> Unit = httpDumpLog

        val partialSuccesses: ConcurrentLinkedDeque<Result.Success> = ConcurrentLinkedDeque()
    }

    internal val openApiCoverage: OpenApiCoverage = OpenApiCoverage(
        configFilePath = getConfigFileWithAbsolutePath(),
        filterExpression = settings.getReportFilter().orEmpty(),
        coverageHooks = settings.coverageHooks,
        previousRunCoverageMetrics = settings.previousRunCoverageMetrics,
        httpInteractionsLog = httpInteractionsLog
    )

    private val applicationApiDiscovery = ApplicationApiDiscovery(
        HttpApplicationApiSourceClient(
            prettyPrint = prettyPrint,
            keyDataProvider = ApplicationApiSourceKeyDataProvider(::keyDataFor),
        )
    )

    private val threads: Vector<String> = Vector<String>()

    private fun getReportConfiguration(): ReportConfiguration {
        val reportConfiguration = specmaticConfig.getReport()

        if (reportConfiguration == null) {
            logger.log("Could not load report configuration, coverage will be calculated but no coverage threshold will be enforced")
            return ReportConfiguration.default
        }
        return reportConfiguration
    }

    private fun applicationApiSourceFor(contractPath: String, resolvedBaseURL: String): ApplicationApiSource? {
        if (!hasOpenApiFileExtension(contractPath)) return null
        return specmaticConfig.getTestApplicationApiSource(
            File(contractPath),
            SpecType.OPENAPI,
            swaggerUiFallbackBaseUrlFor(resolvedBaseURL)
        )
    }

    private fun swaggerUiFallbackBaseUrlFor(resolvedBaseURL: String): String {
        return selectSwaggerUiFallbackBaseUrl(
            testBaseUrlOverride = settings.baseUrlFromArgOrSysProp(),
            configuredTestBaseUrl = settings.baseUrlFromConfig(),
            resolvedSpecBaseUrl = resolvedBaseURL,
        )
    }

    private fun getConfigFileWithAbsolutePath() = File(settings.configFile.orEmpty()).canonicalPath

    fun generateCtrfReport() {
        val start = startTime?.toEpochMilli() ?: 0L
        val reportDirPath = specmaticConfig.getReportDirPath()
        val end = startTime?.let { Instant.now().toEpochMilli() } ?: 0L
        val coverageReport = openApiCoverage.generateWithoutHooks()

        consoleLog("Generating CTRF report using coverage report specifications...")
        ReportGenerator.generateReport(
            endTime = end,
            startTime = start,
            reportDir = File("$reportDirPath/test"),
            coverageReportSpecifications = coverageReport.coverageReportSpecifications(),
            coverage = coverageReport.totalCoveragePercentage,
            actuatorEnabled = coverageReport.actuatorEnabled,
            absoluteCoverage = coverageReport.absoluteCoveragePercentage,
            reportType = RawReportType.TEST,
            insightsReportOptions = settings.insightsReportOptions,
        )
    }

    @AfterAll
    fun report() {
        settings.coverageHooks.forEach { it.onTestsComplete() }
        val reportConfiguration = getReportConfiguration()
        val excludedOpenAPIEndpoints = reportConfiguration.excludedOpenAPIEndpoints() + excludedEndpointsFromEnv()
        openApiCoverage.addExcludedAPIs(excludedOpenAPIEndpoints)
        val report = openApiCoverage.generate()

        try {
            val reportProcessors = listOf(OpenApiCoverageReportProcessor(report))
            val config = specmaticConfig.updateReportConfiguration(reportConfiguration)
            reportProcessors.forEach { it.process(config) }
        } finally {
            report.onProcessingComplete()
            this.generateCtrfReport()
            threads.distinct().let {
                if (it.size > 1) {
                    logger.newLine()
                    logger.log("Executed tests in ${it.size} threads")
                }
            }
        }
    }

    private fun excludedEndpointsFromEnv() = System.getenv("SPECMATIC_EXCLUDED_ENDPOINTS")?.let { excludedEndpoints ->
        excludedEndpoints.split(",").map { it.trim() }
    } ?: emptyList()

    private fun loadExceptionAsTestError(e: Throwable): Stream<DynamicTest> {
        return sequenceOf(DynamicTest.dynamicTest("Specmatic Test Suite") {
            ResultAssert.assertThat(Result.Failure(exceptionCauseMessage(e))).isSuccess()
        }).asStream()
    }

    private fun noTestsFoundError(reason: String): Sequence<DynamicTest> {
        return sequenceOf(DynamicTest.dynamicTest("Specmatic Test Suite") {
            ResultAssert.assertThat(Result.Failure("No tests found to run. $reason")).isSuccess()
        })
    }

    @TestFactory
    @ExtendWith(ContractTestExecutionContextResolver::class)
    fun contractTest(context: ExtensionContext? = null): Stream<DynamicTest> {
        settings = ContractTestSettings(settings, specmaticConfig)
        partialSuccesses.clear()

        val filterName: String? = settings.filterName
        val filterNotName: String? = settings.filterNotName
        val useCurrentBranchForCentralRepo = specmaticConfig.getMatchBranchEnabled()
        val timeoutInMilliseconds = try {
            specmaticConfig.getTestTimeoutInMilliseconds()
        } catch (_: NumberFormatException) {
            throw ContractException("The test timeout should be a value of type long")
        } ?: DEFAULT_TIMEOUT_IN_MILLISECONDS

        val parallelExecutionEnabled = if (context == null) {
            System.getProperty(PARALLEL_EXECUTION_ENABLED).toBoolean()
        } else {
            context.getConfigurationParameter(PARALLEL_EXECUTION_ENABLED).orElse("false").toBoolean() &&
            context.executionMode == ExecutionMode.CONCURRENT
        }

        val workingDirectory = WorkingDirectory(DEFAULT_WORKING_DIRECTORY)
        val testBuildResult = try {
            when {
                settings.contractPaths != null -> {
                    // Default base URL is mandatory for this mode
                    val defaultBaseURL = constructTestBaseURL()
                    val contractPaths = settings.contractPaths.orEmpty().split(",").filter { File(it).extension in CONTRACT_EXTENSIONS }
                    val loadedContracts = contractPaths.map { contractPath ->
                        val overlayFilePath: String? = settings.overlayFilePath?.canonicalPath ?: specmaticConfig.getTestOverlayFilePath(File(contractPath), SpecType.OPENAPI)
                        val overlayContent = if (overlayFilePath.isNullOrBlank()) "" else readOverlay(overlayFilePath)
                        val loadedTestScenarios = loadTestScenarios(
                            contractPath,
                            specificationPath = contractPath,
                            filterName = filterName,
                            filterNotName = filterNotName,
                            specmaticConfig = specmaticConfig,
                            overlayContent = overlayContent,
                            filter = testFilter,
                            parallelExecutionEnabled = parallelExecutionEnabled
                        )

                        LoadedContractScenarios(
                            contractPath = contractPath,
                            loadedTestScenarios = loadedTestScenarios,
                            resolvedBaseURL = defaultBaseURL,
                            applicationApiSource = applicationApiSourceFor(contractPath, defaultBaseURL)
                        )
                    }

                    TestData.from(loadedContracts)
                }

                else -> {
                    if (File(settings.configFile.orEmpty()).exists().not()) exitWithMessage(MISSING_CONFIG_FILE_MESSAGE)

                    val contractFilePaths = contractTestPathsFrom(
                        settings.configFile.orEmpty(),
                        workingDirectory.path,
                        useCurrentBranchForCentralRepo
                    ).filter {
                        isSupportedAPISpecification(it.path)
                    }

                    exitIfAnyDoNotExist("The following specifications do not exist", contractFilePaths.map { it.path })
                    val runnableContracts = contractFilePaths.runnableContractsOrThrowIfAllSupporting(SpecType.OPENAPI)

                    // Compute default base URL only if any spec lacks a provides baseUrl
                    val defaultBaseURL = constructTestBaseURL()
                    val loadedContracts = runnableContracts.filter {
                        File(it.path).extension in CONTRACT_EXTENSIONS
                    }.map { contractPathData ->
                        val overlayFilePath: String? = settings.overlayFilePath?.canonicalPath ?: specmaticConfig.getTestOverlayFilePath(File(contractPathData.path), SpecType.OPENAPI)
                        val overlayContent = if (overlayFilePath.isNullOrBlank()) "" else readOverlay(overlayFilePath)
                        val loadedTestScenarios = loadTestScenarios(
                            contractPathData.path,
                            contractPathData.provider,
                            contractPathData.repository,
                            contractPathData.branch,
                            contractPathData.specificationPath,
                            specmaticConfig.getSecurityConfiguration(File(contractPathData.path)),
                            filterName,
                            filterNotName,
                            specmaticConfig = specmaticConfig,
                            generative = contractPathData.generative,
                            overlayContent = overlayContent,
                            filter = testFilter,
                            exampleDirPaths = contractPathData.exampleDirPaths.orEmpty(),
                            parallelExecutionEnabled = parallelExecutionEnabled
                        )

                        val resolvedBaseURL = contractPathData.baseUrl ?: defaultBaseURL
                        LoadedContractScenarios(
                            contractPath = contractPathData.path,
                            loadedTestScenarios = loadedTestScenarios,
                            resolvedBaseURL = resolvedBaseURL,
                            applicationApiSource = applicationApiSourceFor(contractPathData.path, resolvedBaseURL)
                        )
                    }

                    TestData.from(loadedContracts)
                }
            }
        } catch (e: ContractException) {
            return loadExceptionAsTestError(e)
        } catch (e: Throwable) {
            return loadExceptionAsTestError(e)
        }

        settings.coverageHooks.forEach { it.onExampleErrors(testBuildResult.exampleValidationResults) }
        openApiCoverage.addEndpoints(testBuildResult.allEndpoints, testBuildResult.filteredEndpoints)
        val testScenariosWithUrls = try {
            val filteredPairsBasedOnName = selectTestsToRunWithDecision(
                testScenarios = testBuildResult.scenarios,
                filterName = filterName,
                filterNotName = filterNotName,
                getTestDescription = { it.first.testDescription() },
                getSkipContext = { it.first.scenario }
            )

            filteredPairsBasedOnName.map { decision ->
                if (decision !is Decision.Execute) return@map decision
                if (testFilter.isSatisfiedBy(decision.value.first.toScenarioMetadata())) return@map decision
                Decision.Skip(decision.value.first.scenario, Reasoning(TestSkipReason.EXCLUDED))
            }
        } catch (e: ContractException) {
            return loadExceptionAsTestError(e)
        } catch (e: Throwable) {
            return loadExceptionAsTestError(e)
        }

        return try {
            dynamicTestStream(
                firstNScenarios(testScenariosWithUrls),
                testBuildResult.applicationApiSources,
                timeoutInMilliseconds
            )
        } catch (e: Throwable) {
            logger.logError(e)
            loadExceptionAsTestError(e)
        }
    }

    private fun firstNScenarios(testScenarios: Sequence<Decision<Pair<ContractTest, String>, Scenario>>): Sequence<Decision<Pair<ContractTest, String>, Scenario>> {
        var taken = 0
        val maxTestCount = specmaticConfig.getMaxTestCount() ?: return testScenarios
        return testScenarios.map { decision ->
            if (decision !is Decision.Execute) return@map decision
            if (taken++ < maxTestCount) return@map decision
            Decision.Skip(decision.value.first.scenario, Reasoning(TestSkipReason.MAX_TEST_COUNT_EXCEEDED))
        }
    }

    private fun dynamicTestStream(
        testScenarios: Sequence<Decision<Pair<ContractTest, String>, Scenario>>,
        applicationApiSources: List<ApplicationApiSource>,
        timeoutInMilliseconds: Long,
    ): Stream<DynamicTest>
    {
        val suiteAbortMessage = AtomicReference<String?>(null)

        try {
            applicationApiDiscovery.discover(applicationApiSources, openApiCoverage)
        } catch (exception: Throwable) {
            openApiCoverage.setEndpointsAPIFlag(false)
            logger.debug(exception, "Failed to query application API source with error")
        }

        logger.newLine()

        startTime = Instant.now()
        return testScenarios.mapNotNull { contractTestDecision ->
            openApiCoverage.onContractTestDecision(contractTestDecision)
            if (contractTestDecision !is Decision.Execute) {
                logger.boundary()
                logger.log(LOG_SEPARATOR)
                logger.log(buildString {
                    this.appendLine("Skipping ${contractTestDecision.context.fullApiTestDescription()}")
                    this.appendLine(contractTestDecision.reasoning.toRuleViolationText())
                }.prependIndent(LOG_INDENT))
                return@mapNotNull null
            }

            val (contractTest, baseURL) = contractTestDecision.value
            DynamicTest.dynamicTest(contractTest.testDescription()) {
                suiteAbortMessage.get()?.let { message ->
                    throw TestAbortedException(message)
                }

                LicenseResolver.utilize(
                    product = LicensedProduct.OPEN_SOURCE,
                    feature = SpecmaticFeature.TEST,
                    protocol = listOfNotNull(contractTest.protocol),
                )

                threads.add(Thread.currentThread().name)

                var testResult: ContractTestExecutionResult? = null

                try {
                    val httpClient =
                        HttpClient(
                            baseURL,
                            log = httpClientLog(),
                            timeoutInMilliseconds = timeoutInMilliseconds,
                            prettyPrint = prettyPrint,
                            keyData = keyDataFor(baseURL),
                            httpInteractionsLog = httpInteractionsLog,
                        )

                    testResult =
                        httpClient.use {
                            contractTest.runTest(it)
                        }
                    val (result) = testResult

                    if (result is Result.Failure && result.failureReason == FailureReason.ConnectivityFailure) {
                        val message = connectivityFailureMessage(baseURL, result.message)
                        suiteAbortMessage.compareAndSet(null, message)
                        throw ContractException(message)
                    }

                    if (result is Result.Success && result.isPartialSuccess()) {
                        partialSuccesses.add(result)
                    }

                    when {
                        result.scenario?.ignoreFailure == true -> {
                            val message =
                                "Ignoring since the scenario is tagged @WIP${System.lineSeparator()}${
                                    result.toReport().toText().prependIndent("  ")
                                }"
                            throw TestAbortedException(message, Exception(CoverageStatus.WIP.value))
                        }

                        else -> ResultAssert.assertThat(result).isSuccess()
                    }

                } catch (e: Throwable) {
                    throw e
                } finally {
                    if (testResult != null) {
                        contractTest.testResultRecord(testResult)?.let { testResultRecord ->
                            openApiCoverage.addTestReportRecords(testResultRecord)
                        }
                    }
                }
            }
        }.ifEmpty { noTestsFoundError(noTestsFoundErrorMessage()) }.asStream()
    }

    private fun noTestsFoundErrorMessage(): String {
        val filterDetails = buildString {
            if (!settings.filterName.isNullOrBlank()) append("name filter: '${settings.filterName}'")
            if (!settings.filterNotName.isNullOrBlank()) {
                if (isNotEmpty()) append(", ")
                append("exclude filter: '${settings.filterNotName}'")
            }
            if (testFilter.expression != null) {
                if (isNotEmpty()) append(", ")
                append("expression filter: \"${specmaticConfig.getTestFilter()}\"")
            }
        }

        val reason = if (filterDetails.isNotEmpty()) {
            "Applied filters ($filterDetails) matched no test scenarios."
        } else {
            "No test scenarios found."
        }

        return reason
    }

    private fun connectivityFailureMessage(baseURL: String, reason: String): String {
        return """
            Cannot connect to server at: $baseURL
            Reason: $reason
            Please check:
            - Is the server running?
            - Is the testBaseURL correct?
        """.trimIndent()
    }

    fun constructTestBaseURL(): String {
        return testBaseUrlFromSettings()
            ?: hostAndPortFromSettings()
            ?: testBaseUrlFromConfig()
            ?: "http://localhost:9000"
    }

    private fun testBaseUrlFromSettings(): String? {
        val baseUrlFromArgOrSysProp = settings.baseUrlFromArgOrSysProp() ?: return null
        return validateBaseUrlOrAbort(baseUrlFromArgOrSysProp, "$TEST_BASE_URL environment variable")
    }

    private fun hostAndPortFromSettings(): String? {
        if (!settings.isHostOrPortExplicitlySpecified) return null

        val hostFromSettings = settings.host
        val portFromSettings = settings.port
        if (hostFromSettings.isNullOrBlank() || portFromSettings.isNullOrBlank()) return null

        val host = if (hostFromSettings.startsWith("http")) {
            URI(hostFromSettings).host
        } else {
            hostFromSettings
        }

        if (!isNumeric(portFromSettings)) {
            throw TestAbortedException("Please specify a number value for $PORT environment variable")
        }

        val protocol = settings.protocol ?: "http"
        val urlConstructedFromProtocolHostAndPort = "$protocol://$host:$portFromSettings"
        return when (validateTestOrStubUri(urlConstructedFromProtocolHostAndPort)) {
            URIValidationResult.Success -> urlConstructedFromProtocolHostAndPort
            else -> throw TestAbortedException("Please specify a valid $PROTOCOL, $HOST and $PORT environment variables")
        }
    }

    private fun testBaseUrlFromConfig(): String? {
        val baseUrl = settings.baseUrlFromConfig() ?: return null
        return validateBaseUrlOrAbort(baseUrl, "config file")
    }

    private fun validateBaseUrlOrAbort(baseUrl: String, source: String): String {
        return when (val validationResult = validateTestOrStubUri(baseUrl)) {
            URIValidationResult.Success -> baseUrl
            else -> throw TestAbortedException("${validationResult.message} in $source")
        }
    }

    private fun isNumeric(port: String?): Boolean {
        return port?.toIntOrNull() != null
    }

    fun loadTestScenarios(
        path: String,
        sourceProvider: String? = null,
        sourceRepository: String? = null,
        sourceRepositoryBranch: String? = null,
        specificationPath: String? = null,
        securityConfiguration: SecurityConfiguration? = null,
        filterName: String?,
        filterNotName: String?,
        specmaticConfig: SpecmaticConfig = settings.getSpecmaticConfig(),
        generative: ResiliencyTestSuite? = null,
        overlayContent: String = "",
        filter: ScenarioMetadataFilter,
        exampleDirPaths: List<String> = emptyList(),
        parallelExecutionEnabled: Boolean = false,
    ): LoadedTestScenarios {
        if (hasOpenApiFileExtension(path) && !isOpenAPI(path)) {
            return LoadedTestScenarios(emptySequence(), emptyList(), emptyList())
        }

        val contractFile = File(path)
        val strictMode = specmaticConfig.getTestStrictMode() ?: false
        val effectiveSpecmaticConfig =
            when (generative) {
                ResiliencyTestSuite.positiveOnly -> specmaticConfig.enableResiliencyTests(onlyPositive = true)
                ResiliencyTestSuite.all -> specmaticConfig.enableResiliencyTests(onlyPositive = false)
                ResiliencyTestSuite.none, null -> specmaticConfig
            }

        val testDictionary = specmaticConfig.getTestDictionary()
        val feature =
            parseContractFileToFeature(
                contractFile.path,
                CommandHook(HookName.test_load_contract, contractFile),
                sourceProvider,
                sourceRepository,
                sourceRepositoryBranch,
                specificationPath,
                securityConfiguration,
                specmaticConfig = effectiveSpecmaticConfig,
                overlayContent = overlayContent,
                strictMode = strictMode,
                lenientMode = specmaticConfig.getTestLenientMode() ?: false,
                exampleDirPaths = exampleDirPaths
            ).useDictionary(testDictionary)

        val allEndpoints = feature.scenarios.map { scenario ->
            Endpoint(
                convertPathParameterStyle(scenario.path),
                scenario.method,
                scenario.httpResponsePattern.status,
                scenario.soapActionUnescaped,
                scenario.sourceProvider,
                scenario.sourceRepository,
                scenario.sourceRepositoryBranch,
                scenario.specification,
                scenario.requestContentType,
                scenario.responseContentType,
                scenario.protocol,
                scenario.specType
            )
        }

        val featureWithExternalizedExamples = feature.loadExternalisedExamples()
        val filteredScenarioDecisionsBasedOnName = selectTestsToRun(
            featureWithExternalizedExamples.scenarios.asSequence(),
            filterName,
            filterNotName
        ) {
            it.testDescription()
        }

        val filteredScenarioDecisions = filterUsingDecisions(
            items = filteredScenarioDecisionsBasedOnName,
            scenarioMetadataFilter = filter,
            getSkipContext = { it }
        )

        val filteredEndpoints = filteredScenarioDecisions.mapNotNull { decision ->
            if (decision !is Decision.Execute) return@mapNotNull null
            val scenario = decision.value
            Endpoint(
                convertPathParameterStyle(scenario.path),
                scenario.method,
                scenario.httpResponsePattern.status,
                scenario.soapActionUnescaped,
                scenario.sourceProvider,
                scenario.sourceRepository,
                scenario.sourceRepositoryBranch,
                scenario.specification,
                scenario.requestContentType,
                scenario.responseContentType,
                scenario.protocol,
                scenario.specType
            )
        }.toList()

        val (validatedScenarioDecisions, result) = featureWithExternalizedExamples.validateAndFilterExamples(filteredScenarioDecisions)
        SpecificationDiagnosticHandler.handle(result, specmaticConfig.getTestLenientMode() != false, logger)

        val validatedScenarios = validatedScenarioDecisions.mapNotNull { (it as? Decision.Execute)?.value }.toList()
        val validExampleFeature = featureWithExternalizedExamples.copy(scenarios = validatedScenarios)
        validExampleFeature.validateExamplesOrException()

        val interceptors = ContractTestInterceptorProvider.interceptorsFor(
            context = ContractTestInterceptorContext(
                selectedScenarios = validatedScenarios,
                feature = featureWithExternalizedExamples,
                parallelExecutionEnabled = parallelExecutionEnabled,
            )
        )

        val tests = validExampleFeature.also {
            if (it.scenarios.isEmpty()) {
                logger.log("All scenarios were filtered out.")
            } else if (it.scenarios.size < feature.scenarios.size) {
                logger.debug("Selected scenarios:")
                it.scenarios.forEach { scenario -> logger.debug(scenario.testDescription().prependIndent("  ")) }
            }
        }.generateContractTestsWithDecision(feature.scenarios, validatedScenarioDecisions, interceptors)

        return LoadedTestScenarios(tests, allEndpoints, filteredEndpoints, result)
    }

    private fun readOverlay(path: String): String {
        if (File(path).exists().not()) {
            throw ContractException("The overlay file $path does not exist. Please provide a valid overlay file")
        }
        if (File(path).extension != YAML && File(path).extension != JSON && File(path).extension != YML) {
            throw ContractException("The overlay file does not have a valid extension.")
        }
        val content = File(path).readText()
        if (content.isNotBlank()) logger.log("Applying the overlay file specified at: $path")
        return content
    }

    private fun keyDataFor(url: String): KeyData? {
        val uri = URI(url)
        val host = uri.host ?: return null
        val port = if (uri.port != -1) uri.port else when (uri.scheme?.lowercase()) {
            "https" -> 443
            "http" -> 80
            else -> return null
        }

        return keyDataRegistry.get(host, port)
    }
}

data class LoadedTestScenarios(
    val scenarios: Sequence<Decision<ContractTest, Scenario>>,
    val allEndpoints: List<Endpoint>,
    val filteredEndpoints: List<Endpoint>,
    val exampleValidationResult: Result = Result.Success()
)

private data class LoadedContractScenarios(
    val contractPath: String,
    val loadedTestScenarios: LoadedTestScenarios,
    val resolvedBaseURL: String,
    val applicationApiSource: ApplicationApiSource?,
)

private data class TestData(
    val scenarios: Sequence<Decision<Pair<ContractTest, String>, Scenario>>,
    val allEndpoints: List<Endpoint>,
    val filteredEndpoints: List<Endpoint>,
    val exampleValidationResults: Map<String, Result>,
    val applicationApiSources: List<ApplicationApiSource>,
) {
    companion object {
        fun from(contracts: List<LoadedContractScenarios>): TestData {
            return TestData(
                scenarios = contracts.asSequence().flatMap { contract ->
                    contract.loadedTestScenarios.scenarios.mapSequence { Pair(it, contract.resolvedBaseURL) }
                },
                allEndpoints = contracts.flatMap { it.loadedTestScenarios.allEndpoints },
                filteredEndpoints = contracts.flatMap { it.loadedTestScenarios.filteredEndpoints },
                exampleValidationResults = contracts.associate { it.contractPath to it.loadedTestScenarios.exampleValidationResult },
                applicationApiSources = contracts.mapNotNull { it.applicationApiSource }.distinct(),
            )
        }
    }
}

internal fun selectSwaggerUiFallbackBaseUrl(
    testBaseUrlOverride: String?,
    configuredTestBaseUrl: String?,
    resolvedSpecBaseUrl: String,
): String {
    return testBaseUrlOverride ?: configuredTestBaseUrl ?: resolvedSpecBaseUrl
}

fun <T> selectTestsToRun(
    testScenarios: Sequence<T>,
    filterName: String? = null,
    filterNotName: String? = null,
    getTestDescription: (T) -> String
): Sequence<Decision<T, T>> {
    val decisionSequence = testScenarios.map { Decision.execute(it) }
    return selectTestsToRunWithDecision(decisionSequence, filterName, filterNotName, getTestDescription, getSkipContext = { it })
}

fun <T, U> selectTestsToRunWithDecision(
    testScenarios: Sequence<Decision<T, U>>,
    filterName: String? = null,
    filterNotName: String? = null,
    getTestDescription: (T) -> String,
    getSkipContext: (T) -> U
): Sequence<Decision<T, U>> {
    val filteredByName = if (!filterName.isNullOrBlank()) {
        val filterNames = filterName.split(",").map { it.trim() }
        testScenarios.map { test ->
            if (test !is Decision.Execute) return@map test
            if (filterNames.any { getTestDescription(test.value).contains(it) }) return@map test
            Decision.Skip(getSkipContext(test.value), Reasoning(TestSkipReason.EXCLUDED))
        }
    } else
        testScenarios

    val filteredByNotName = if (!filterNotName.isNullOrBlank()) {
        val filterNotNames = filterNotName.split(",").map { it.trim() }
        filteredByName.map { test ->
            if (test !is Decision.Execute) return@map test
            if (!filterNotNames.any { getTestDescription(test.value).contains(it) }) return@map test
            Decision.Skip(getSkipContext(test.value), Reasoning(TestSkipReason.EXCLUDED))
        }
    } else
        filteredByName

    return filteredByNotName
}


fun isBaseURLReachable(baseUrl: String, timeOutMs: Int = 3000, keyData: KeyData? = null): Boolean {
    return try {
        val url = if (baseUrl.endsWith("/")) baseUrl else "$baseUrl/"
        val connection = URI(url).toURL().openConnection() as HttpURLConnection

        if (connection is HttpsURLConnection) {
            val trustAllCerts = arrayOf<TrustManager>(
                object : X509TrustManager {
                    override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
                    override fun checkClientTrusted(chain: Array<X509Certificate>, authType: String) = Unit
                    override fun checkServerTrusted(chain: Array<X509Certificate>, authType: String) = Unit
                }
            )

            val keyManagers = keyData?.let {
                KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm()).apply {
                    init(it.keyStore, it.keyPassword.toCharArray())
                }.keyManagers
            }

            val sslContext = SSLContext.getInstance("TLS").apply {
                init(keyManagers, trustAllCerts, SecureRandom())
            }
            connection.sslSocketFactory = sslContext.socketFactory
            connection.hostnameVerifier = HostnameVerifier { _, _ -> true }
        }

        connection.requestMethod = "HEAD"
        connection.connectTimeout = timeOutMs
        connection.readTimeout = timeOutMs
        connection.instanceFollowRedirects = true
        connection.connect()

        val code = connection.responseCode
        code in 200..499
    } catch (e: Exception) {
        false
    }
}

private const val PARALLEL_EXECUTION_ENABLED = "junit.jupiter.execution.parallel.enabled"
class ContractTestExecutionContextResolver : ParameterResolver, InvocationInterceptor {
    override fun supportsParameter(parameterContext: ParameterContext, extensionContext: ExtensionContext): Boolean {
        return parameterContext.parameter.type == ExtensionContext::class.java
    }

    override fun resolveParameter(parameterContext: ParameterContext, extensionContext: ExtensionContext): ExtensionContext {
        return extensionContext
    }

    override fun <T> interceptTestFactoryMethod(
        invocation: InvocationInterceptor.Invocation<T>,
        invocationContext: ReflectiveInvocationContext<Method>,
        extensionContext: ExtensionContext,
    ): T {
        val previous = current.get()
        current.set(extensionContext)
        return try {
            invocation.proceed()
        } finally {
            if (previous == null) current.remove() else current.set(previous)
        }
    }

    companion object {
        val current = ThreadLocal<ExtensionContext>()
    }
}
