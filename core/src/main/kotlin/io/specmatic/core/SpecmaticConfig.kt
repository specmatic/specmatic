package io.specmatic.core

import com.fasterxml.jackson.annotation.JsonIgnore
import io.specmatic.core.azure.AzureAPI
import io.specmatic.core.config.BackwardCompatibilityConfig
import io.specmatic.core.config.LoggingConfiguration
import io.specmatic.core.config.McpConfiguration
import io.specmatic.core.config.MockMode
import io.specmatic.core.config.SpecmaticConfigVersion
import io.specmatic.core.config.SpecmaticGlobalSettings
import io.specmatic.core.config.SpecmaticSpecConfig
import io.specmatic.core.config.Switch
import io.specmatic.core.config.v3.components.services.SpecificationDefinition
import io.specmatic.core.utilities.ContractSource
import io.specmatic.core.utilities.ContractSourceEntry
import io.specmatic.core.utilities.FileAssociation
import io.specmatic.core.value.Value
import io.specmatic.reporter.ctrf.model.CtrfSpecConfig
import io.specmatic.reporter.model.SpecType
import io.specmatic.stub.isSameBaseIgnoringHost
import java.io.File
import java.net.URI
import java.nio.file.Path

data class SpecificationSource(
    val type: SourceProvider,
    val repository: String?,
    val directory: String?,
    val branch: String?,
    val matchBranch: Boolean?,
    val test: List<SpecificationSourceEntry> = emptyList(),
    val mock: List<SpecificationSourceEntry> = emptyList(),
)

data class SpecificationSourceEntry(
    val specFile: File,
    val specPathInConfig: String,
    val host: String?,
    val port: Int?,
    val baseUrl: String?,
    val webSourceUrl: String? = null,
    val resiliencyTestSuite: ResiliencyTestSuite?,
    val type: SourceProvider,
    val repository: String?,
    val directory: String?,
    val branch: String?,
    val matchBranch: Boolean?,
    val exampleDirs: List<String>?,
    val supportingInterface: Boolean = false,
) {
    fun toContractSourceEntry(): ContractSourceEntry {
        return ContractSourceEntry(specPathInConfig, baseUrl, resiliencyTestSuite, exampleDirs, supportingInterface)
    }

    constructor(source: Source, specFile: File, specPathInConfig: String, baseUrl: String?, host: String?, port: Int?, resiliencyTestSuite: ResiliencyTestSuite?) : this(
        specFile = specFile,
        specPathInConfig = specPathInConfig,
        host = host,
        port = port,
        baseUrl = baseUrl,
        webSourceUrl = source.webBaseUrl,
        resiliencyTestSuite = resiliencyTestSuite,
        type = source.provider,
        repository = source.repository,
        directory = source.directory,
        branch = source.branch,
        matchBranch = source.matchBranch,
        exampleDirs = null,
    )
}

internal fun SpecmaticConfig.mostSpecificMatchingBaseUrl(requestUrl: URI, candidates: Collection<URI>): URI? {
    return candidates.filter { candidate ->
        isSameBaseIgnoringHost(requestUrl, candidate)
    }.maxByOrNull { candidate ->
        candidate.path.length
    }
}

interface SpecmaticConfig {
    @JsonIgnore
    fun getMockMode(specFile: File): MockMode = MockMode.MOCK

    @JsonIgnore
    fun getLogConfigurationOrDefault(): LoggingConfiguration

    @JsonIgnore
    fun getSpecificationSources(): List<SpecificationSource>

    @JsonIgnore
    fun getFirstMockSourceMatching(predicate: (SpecificationSourceEntry) -> Boolean): SpecificationSourceEntry?

    @JsonIgnore
    fun getFirstTestSourceMatching(predicate: (SpecificationSourceEntry) -> Boolean): SpecificationSourceEntry?

    @JsonIgnore
    fun isTelemetryDisabled(): Boolean

    @JsonIgnore
    fun testConfigFor(specPath: String, specType: String): SpecmaticSpecConfig?

    @JsonIgnore
    fun testConfigFor(file: File, specType: SpecType): SpecmaticSpecConfig?

    @JsonIgnore
    fun stubConfigFor(file: File, specType: SpecType): SpecmaticSpecConfig?

    @JsonIgnore
    fun stubConfigFor(specPath: String, specType: String): SpecmaticSpecConfig?

    @JsonIgnore
    fun mockSpecDefinitionFor(file: File): SpecificationDefinition? = null

    @JsonIgnore
    fun getCtrfSpecConfig(
        specFile: File,
        testType: String,
        protocol: String,
        specType: String
    ): CtrfSpecConfig

    @JsonIgnore
    fun getHotReload(): Switch?

    @JsonIgnore
    fun dropExcludedEndpointsAfterVersion1(latestVersion: SpecmaticConfigVersion): SpecmaticConfig

    @JsonIgnore
    fun getReport(): ReportConfiguration?

    @JsonIgnore
    fun getWorkflowDetails(): WorkflowDetails?

    @JsonIgnore
    fun getAttributeSelectionPattern(): AttributeSelectionPatternDetails

    @JsonIgnore
    fun getGlobalSettingsOrDefault(): SpecmaticGlobalSettings

    @JsonIgnore
    fun stubBaseUrls(defaultBaseUrl: String): List<String>

    @JsonIgnore
    fun stubToBaseUrlList(defaultBaseUrl: String): List<Pair<String, String>>

    @JsonIgnore
    fun stubBaseUrlPathAssociatedTo(url: String, defaultBaseUrl: String): String {
        val parsedUrl = URI(url)
        return this.mostSpecificMatchingBaseUrl(parsedUrl, stubBaseUrls(defaultBaseUrl).map(::URI))?.path.orEmpty()
    }

    @JsonIgnore
    fun getStubStartTimeoutInMilliseconds(): Long
    fun logDependencyProjects(azure: AzureAPI)

    @JsonIgnore
    fun getProxyIgnoreHeaders(): List<String>

    @JsonIgnore
    fun isProxyRecordEnabled(): Boolean?

    @JsonIgnore
    fun loadSources(useCurrentBranchForCentralRepo: Boolean = false): List<ContractSource>

    @JsonIgnore
    fun attributeSelectionQueryParamKey(): String

    @JsonIgnore
    fun isExtensibleSchemaEnabled(): Boolean

    @JsonIgnore
    fun isResiliencyTestingEnabled(): Boolean {
        return (getResiliencyTestsEnabled() != ResiliencyTestSuite.none)
    }

    @JsonIgnore
    fun isOnlyPositiveTestingEnabled(): Boolean {
        return (getResiliencyTestsEnabled() == ResiliencyTestSuite.positiveOnly)
    }

    @JsonIgnore
    fun parsedDefaultPatternValues(): Map<String, Value>

    @JsonIgnore
    fun getResiliencyTestsEnabled(): ResiliencyTestSuite

    @JsonIgnore
    fun getTestTimeoutInMilliseconds(): Long?

    @JsonIgnore
    fun getMaxTestRequestCombinations(): Int?

    @JsonIgnore
    fun getTestStrictMode(): Boolean?

    @JsonIgnore
    fun getTestLenientMode(): Boolean?

    @JsonIgnore
    fun getStubLenientMode(file: File): Boolean?

    @JsonIgnore
    fun getTestParallelism(): String?

    @JsonIgnore
    fun getTestsDirectory(): String?

    @JsonIgnore
    fun getMaxTestCount(): Int?

    @JsonIgnore
    fun getTestFilter(): String?

    @JsonIgnore
    fun getTestFilterName(): String?

    @JsonIgnore
    fun getTestFilterNotName(): String?

    @JsonIgnore
    fun getTestOverlayFilePath(specFile: File, specType: SpecType): String?

    @JsonIgnore
    fun getStubOverlayFilePath(specFile: File, specType: SpecType): String?

    @JsonIgnore
    fun getTestBaseUrl(specType: SpecType): String?

    @JsonIgnore
    fun getCoverageReportBaseUrl(specType: SpecType): String?

    @JsonIgnore
    fun getTestSwaggerUrl(): String?

    @JsonIgnore
    fun getTestSwaggerUIBaseUrl(): String?

    @JsonIgnore
    fun getTestJunitReportDir(): String?

    @JsonIgnore
    fun getActuatorUrl(): String?

    @JsonIgnore
    fun getTestApplicationApiSource(
        specFile: File,
        specType: SpecType,
        fallbackSwaggerUiBaseUrl: String?,
    ): ApplicationApiSource?

    @JsonIgnore
    fun enableResiliencyTests(onlyPositive: Boolean): SpecmaticConfig

    @JsonIgnore
    fun disableResiliencyTests(): SpecmaticConfig

    @JsonIgnore
    fun getStubIncludeMandatoryAndRequestedKeysInResponse(): Boolean

    @JsonIgnore
    fun getStubGenerative(specFile: File?): Boolean

    @JsonIgnore
    fun getStubDelayInMilliseconds(specFile: File?): Long?

    @JsonIgnore
    fun getStubDictionary(specFile: File?): String?

    @JsonIgnore
    fun getTestDictionary(): String?

    @JsonIgnore
    fun getDictionary(): String?

    @JsonIgnore
    fun getStubStrictMode(specFile: File?): Boolean?

    @JsonIgnore
    fun getStubFilter(specFile: File): String?

    @JsonIgnore
    fun getStubHttpsConfiguration(): CertRegistry

    @JsonIgnore
    fun getTestHttpsConfiguration(): CertRegistry

    @JsonIgnore
    fun getTestFixturesHttpsConfiguration(specType: SpecType): CertRegistry

    @JsonIgnore
    fun getMockFixturesHttpsConfiguration(specType: SpecType): CertRegistry

    @JsonIgnore
    fun getStubGracefulRestartTimeoutInMilliseconds(): Long?

    @JsonIgnore
    fun getDefaultBaseUrl(): String

    @JsonIgnore
    fun getCustomImplicitStubBase(): String?

    @JsonIgnore
    fun getIgnoreInlineExamples(): Boolean

    @JsonIgnore
    fun getIgnoreInlineExampleWarnings(): Boolean

    @JsonIgnore
    fun getAllPatternsMandatory(): Boolean

    @JsonIgnore
    fun getSchemaExampleDefault(): Boolean

    @JsonIgnore
    fun getFuzzyMatchingEnabled(): Boolean

    @JsonIgnore
    fun getExtensibleQueryParams(): Boolean

    @JsonIgnore
    fun getEscapeSoapAction(): Boolean

    @JsonIgnore
    fun getPrettyPrint(): Boolean

    /**
     * How long, in seconds, a contract repository fetched from git counts as up to date.
     * Within this time, Specmatic skips fetching that repository again. 0 (the default) means always fetch.
     */
    @JsonIgnore
    fun getGitFetchCacheSeconds(): Long

    @JsonIgnore
    fun getAdditionalExampleParamsFilePath(): String?

    @JsonIgnore
    fun getHooks(): Map<String, String>

    @JsonIgnore
    fun getStubHooks(): List<FileAssociation<Map<String, String>>>

    @JsonIgnore
    fun getProxyConfig(): ProxyConfig?

    @JsonIgnore
    fun getDefaultPatternValues(): Map<String, Any>
    fun getVersion(): SpecmaticConfigVersion

    @JsonIgnore
    fun getMatchBranchEnabled(): Boolean

    @JsonIgnore
    fun getAuth(repositoryUrl: String): Auth?

    @JsonIgnore
    fun getAuthBearerFile(repositoryUrl: String): String?

    @JsonIgnore
    fun getAuthBearerEnvironmentVariable(repositoryUrl: String): String?

    @JsonIgnore
    fun getAuthPersonalAccessToken(repositoryUrl: String): String?

    @JsonIgnore
    fun getTestExampleDirs(specFile: File): List<String>

    @JsonIgnore
    fun getStubExampleDirs(specFile: File): List<String>

    @JsonIgnore
    fun getExamples(): List<String>

    @JsonIgnore
    fun getRepositoryProvider(): String?

    @JsonIgnore
    fun getRepositoryCollectionName(): String?

    @JsonIgnore
    fun getBackwardCompatibilityConfig(): BackwardCompatibilityConfig?

    @JsonIgnore
    fun getMcpConfiguration(): McpConfiguration?

    @JsonIgnore
    fun getPipelineProvider(): PipelineProvider?

    @JsonIgnore
    fun getPipelineDefinitionId(): Int?

    @JsonIgnore
    fun getPipelineOrganization(): String?

    @JsonIgnore
    fun getPipelineProject(): String?

    @JsonIgnore
    fun getOpenAPISecurityConfigurationScheme(specFile: File, scheme: String): SecuritySchemeConfiguration?

    @JsonIgnore
    fun getBasicAuthSecurityToken(
        schemeName: String,
        securitySchemeConfiguration: SecuritySchemeConfiguration?
    ): String?

    @JsonIgnore
    fun getBearerSecurityToken(
        schemeName: String,
        securitySchemeConfiguration: SecuritySchemeConfiguration?
    ): String?

    @JsonIgnore
    fun getApiKeySecurityToken(
        schemeName: String,
        securitySchemeConfiguration: SecuritySchemeConfiguration?
    ): String?

    @JsonIgnore
    fun getVirtualServiceHost(): String?

    @JsonIgnore
    fun getVirtualServicePort(): Int?

    @JsonIgnore
    fun getVirtualServiceSpecs(): List<String>?

    @JsonIgnore
    fun getVirtualServiceSpecsDirPath(): String?

    @JsonIgnore
    fun getVirtualServiceLogsDirPath(): String?

    @JsonIgnore
    fun getVirtualServiceLogMode(): VirtualServiceConfiguration.VSLogMode?

    @JsonIgnore
    fun getVirtualServiceNonPatchableKeys(): Set<String>

    @JsonIgnore
    fun stubContracts(relativeTo: File = File(".")): List<String>
    fun updateReportConfiguration(reportConfiguration: ReportConfiguration): SpecmaticConfig
    fun enableResiliencyTests(): SpecmaticConfig
    fun withTestBaseURL(testBaseURL: String): SpecmaticConfig
    fun withTestModes(strictMode: Boolean?, lenientMode: Boolean?): SpecmaticConfig
    fun withTestFilter(filter: String? = null): SpecmaticConfig
    fun withTestTimeout(timeoutInMilliseconds: Long? = null): SpecmaticConfig
    fun withStubModes(strictMode: Boolean? = null): SpecmaticConfig
    fun withStubFilter(filter: String? = null): SpecmaticConfig
    fun withGlobalMockDelay(delayInMilliseconds: Long): SpecmaticConfig
    fun withMatchBranch(matchBranch: Boolean): SpecmaticConfig
    fun withCanonicalizedDefinitionFilesystemSources(workingDirectory: File): SpecmaticConfig
    fun toYaml(): String

    @JsonIgnore
    fun testSpecPathFromConfigFor(specFile: File): String?

    @JsonIgnore
    fun stubSpecPathFromConfigFor(specFile: File): String?

    @JsonIgnore
    fun getLicensePath(): Path?

    @JsonIgnore
    fun getReportDirPath(suffix: String? = null): Path
    fun plusExamples(exampleDirectories: List<String>): SpecmaticConfig

    // TODO: REVIEW
    fun getSecurityConfiguration(specFile: File): SecurityConfiguration?

    companion object {
        operator fun invoke(): SpecmaticConfig = SpecmaticConfigV1V2Common()
    }
}

fun SpecmaticConfig?.orDefault(): SpecmaticConfig = this ?: SpecmaticConfigV1V2Common()
