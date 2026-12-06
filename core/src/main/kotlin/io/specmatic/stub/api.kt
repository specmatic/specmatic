@file:JvmName("API")

package io.specmatic.stub

import io.specmatic.core.CONTRACT_EXTENSION
import io.specmatic.core.CONTRACT_EXTENSIONS
import io.specmatic.core.CommandHook
import io.specmatic.core.examples.server.ExampleMismatchMessages
import io.specmatic.core.DATA_DIR_SUFFIX
import io.specmatic.core.Feature
import io.specmatic.core.HookName
import io.specmatic.core.HttpRequest
import io.specmatic.core.MISSING_CONFIG_FILE_MESSAGE
import io.specmatic.core.OPENAPI_FILE_EXTENSIONS
import io.specmatic.core.SpecmaticConfig
import io.specmatic.core.WorkingDirectory
import io.specmatic.core.getConfigFilePath
import io.specmatic.core.git.SystemGit
import io.specmatic.core.isContractFile
import io.specmatic.core.loadSpecmaticConfigIfAvailableElseDefault
import io.specmatic.core.loadSpecmaticConfigOrDefault
import io.specmatic.core.log.StringLog
import io.specmatic.core.log.Verbose
import io.specmatic.core.log.consoleDebug
import io.specmatic.core.log.consoleLog
import io.specmatic.core.log.logger
import io.specmatic.core.log.setLoggerUsing
import io.specmatic.core.parseContractFileToFeature
import io.specmatic.core.parseGherkinStringToFeature
import io.specmatic.core.pattern.ContractException
import io.specmatic.core.utilities.ContractPathData
import io.specmatic.core.utilities.ContractPathData.Companion.specToBaseUrlMap
import io.specmatic.core.utilities.contractStubPaths
import io.specmatic.core.utilities.examplesDirFor
import io.specmatic.core.utilities.exceptionCauseMessage
import io.specmatic.core.utilities.exitWithMessage
import io.specmatic.core.utilities.runWithTimeout
import io.specmatic.mock.NoMatchingScenario
import io.specmatic.mock.ScenarioStub
import io.specmatic.reporter.model.SpecType
import io.specmatic.reporter.parsing.jacksonYamlMapper
import java.io.File

const val HTTP_STUB_SHUTDOWN_TIMEOUT = 2000L
const val STUB_START_TIMEOUT = 20_000L
private const val INDENT = "  "

// Used by stub client code
fun createStubFromContractAndData(
    contractGherkin: String,
    dataDirectory: String,
    host: String = "localhost",
    port: Int = 9000,
): ContractStub {
    setLoggerUsing(loadSpecmaticConfigIfAvailableElseDefault().getLogConfigurationOrDefault())
    val contractBehaviour = parseGherkinStringToFeature(contractGherkin)

    val mocks =
        (File(dataDirectory).listFiles()?.filter { it.name.endsWith(".json") } ?: emptyList()).map { file ->
            consoleLog(StringLog("Loading data from ${file.name}"))

            ScenarioStub
                .readFromFile(file)
                .also {
                    contractBehaviour.matchingStub(it, ExampleMismatchMessages)
                }
        }

    return HttpStub(
        contractBehaviour,
        mocks,
        host,
        port,
        ::consoleLog,
        specToStubBaseUrlMap =
            mapOf(
                contractBehaviour.specification.orEmpty() to
                    endPointFromHostAndPort(
                        host,
                        port,
                        null,
                    ),
            ),
    )
}

// Used by stub client code
fun allContractsFromDirectory(dirContainingContracts: String): List<String> =
    File(dirContainingContracts).listFiles()?.filter { it.extension == CONTRACT_EXTENSION }?.map { it.absolutePath }
        ?: emptyList()

fun createStub(
    host: String = "localhost",
    port: Int = 9000,
): ContractStub = createStub(host, port, false)

fun createStub(
    host: String = "localhost",
    port: Int = 9000,
    strict: Boolean = false,
): ContractStub = createStub(host, port, timeoutMillis = HTTP_STUB_SHUTDOWN_TIMEOUT, strict)

// Used by stub client code
fun createStub(
    dataDirPaths: List<String>,
    host: String = "localhost",
    port: Int = 9000,
): ContractStub = createStub(dataDirPaths, host, port, false)

fun createStub(
    dataDirPaths: List<String>,
    host: String = "localhost",
    port: Int = 9000,
    strict: Boolean = false,
): ContractStub = createStub(dataDirPaths, host, port, timeoutMillis = HTTP_STUB_SHUTDOWN_TIMEOUT, strict = strict)

internal fun createStubFromContracts(
    contractPaths: List<String>,
    dataDirPaths: List<String>,
    host: String = "localhost",
    port: Int = 9000,
): ContractStub =
    createStubFromContracts(
        contractPaths,
        dataDirPaths,
        host,
        port,
        timeoutMillis = HTTP_STUB_SHUTDOWN_TIMEOUT,
    )

// Used by stub client code
fun createStubFromContracts(
    contractPaths: List<String>,
    host: String = "localhost",
    port: Int = 9000,
): ContractStub =
    createStubFromContracts(
        contractPaths,
        host,
        port,
        timeoutMillis = HTTP_STUB_SHUTDOWN_TIMEOUT,
    )

internal fun createStub(
    dataDirPaths: List<String>,
    host: String = "localhost",
    port: Int = 9000,
    timeoutMillis: Long,
    strict: Boolean = false,
): ContractStub = createStub(host, port, timeoutMillis, strict, null, dataDirPaths)

fun createStub(
    host: String = "localhost",
    port: Int = 9000,
    timeoutMillis: Long,
    strict: Boolean = false,
    givenConfigFileName: String? = null,
    dataDirPaths: List<String> = emptyList(),
): ContractStub {
    val configFileName = givenConfigFileName ?: getConfigFilePath()
    val specmaticConfig = loadSpecmaticConfigOrDefault(configFileName)
    val useCurrentBranchForCentralRepo =
        specmaticConfig.getMatchBranchEnabled()
    val effectiveStrictMode = if (strict) true else (specmaticConfig.getStubStrictMode(null) ?: false)

    val timeoutMessage =
        "FATAL: Specmatic stub failed to start within ${specmaticConfig.getStubStartTimeoutInMilliseconds()} milliseconds. You can configure the stub start timeout from Specmatic configuration. The default timeout is 20 seconds."

    val stubValues =
        runWithTimeout(specmaticConfig.getStubStartTimeoutInMilliseconds(), timeoutMessage) {
            val workingDirectory = WorkingDirectory()
            if (File(configFileName).exists().not()) exitWithMessage(MISSING_CONFIG_FILE_MESSAGE)

            val contractStubPaths = contractStubPaths(configFileName, useCurrentBranchForCentralRepo)

            val stubs =
                loadContractStubsFromFiles(
                    contractStubPaths,
                    dataDirPaths,
                    specmaticConfig,
                    effectiveStrictMode,
                    withImplicitStubs = true,
                )

            val features = stubs.map { it.first }
            val expectations = contractInfoToHttpExpectations(stubs)

            object {
                val workingDirectory = workingDirectory
                val features = features
                val expectations = expectations
                val contractStubPaths = contractStubPaths
            }
        }

    setLoggerUsing(specmaticConfig.getLogConfigurationOrDefault())
    return HttpStub(
        stubValues.features,
        stubValues.expectations,
        host,
        port,
        log = ::consoleLog,
        workingDirectory = stubValues.workingDirectory,
        specmaticConfigSource = SpecmaticConfigSource.fromConfigFile(File(configFileName).canonicalPath),
        timeoutMillis = timeoutMillis,
        strictMode = effectiveStrictMode,
        specToStubBaseUrlMap = stubValues.contractStubPaths.specToBaseUrlMap(),
    )
}

internal fun createStubFromContracts(
    contractPaths: List<String>,
    dataDirPaths: List<String>,
    host: String = "localhost",
    port: Int = 9000,
    timeoutMillis: Long,
    specmaticConfigPath: String? = null,
): HttpStub =
    createStubFromContracts(
        contractPaths,
        dataDirPaths,
        host,
        port,
        timeoutMillis,
        loadSpecmaticConfigOrDefault(specmaticConfigPath),
    )

internal fun createStubFromContracts(
    contractPaths: List<String>,
    dataDirPaths: List<String>,
    host: String = "localhost",
    port: Int = 9000,
    timeoutMillis: Long,
    specmaticConfig: SpecmaticConfig,
): HttpStub {
    val contractPathData = contractPaths.map { ContractPathData("", it) }
    val strictMode = specmaticConfig.getStubStrictMode(null) ?: false
    val contractInfo = loadContractStubsFromFiles(contractPathData, dataDirPaths, specmaticConfig, strictMode)
    val features = contractInfo.map { it.first }
    val httpExpectations = contractInfoToHttpExpectations(contractInfo)

    setLoggerUsing(specmaticConfig.getLogConfigurationOrDefault())
    return HttpStub(
        features,
        httpExpectations,
        host,
        port,
        ::consoleLog,
        specmaticConfigSource = SpecmaticConfigSource.fromConfigFile(File(getConfigFilePath()).canonicalPath),
        timeoutMillis = timeoutMillis,
        specToStubBaseUrlMap = contractPathData.specToBaseUrlMap(),
        strictMode = strictMode,
    )
}

internal fun createStubFromContracts(
    contractPaths: List<String>,
    host: String = "localhost",
    port: Int = 9000,
    timeoutMillis: Long,
): ContractStub {
    val defaultImplicitDirs: List<String> = implicitContractDataDirs(contractPaths)
    val implicitStubBase = customImplicitStubBase()

    val completeList =
        if (implicitStubBase != null) {
            defaultImplicitDirs.plus(implicitContractDataDirs(contractPaths, implicitStubBase))
        } else {
            defaultImplicitDirs
        }

    return createStubFromContracts(contractPaths, completeList, host, port, timeoutMillis)
}

fun loadContractStubsFromImplicitPathsAsResults(
    contractPathDataList: List<ContractPathData>,
    specmaticConfig: SpecmaticConfig = SpecmaticConfig(),
    externalDataDirPaths: List<String>,
    cachedFeatures: List<Feature> = emptyList(),
    processedInvalidSpecs: List<String> = emptyList(),
): List<FeatureStubsResult> =
    contractPathDataList
        .filter {
            it.path !in processedInvalidSpecs
        }.map { Pair(File(it.path), it) }
        .flatMap { (specFile, contractSource) ->
            when {
                specFile.isFile -> {
                    val cachedFeature = cachedFeatures.firstOrNull { it.path == specFile.path }
                    if (cachedFeature == null) {
                        logger.newLine()
                        consoleLog(StringLog("Loading the spec file: $specFile${System.lineSeparator()}"))
                    }

                    val feature = try {
                        cachedFeature ?: loadIfSupportedAPISpecification(contractSource, specmaticConfig)?.second ?: return@flatMap emptyList()
                    } catch (e: Throwable) {
                        logger.log("Could not load ${specFile.canonicalPath}")
                        logger.log(e)
                        return@flatMap listOf(FeatureStubsResult.Failure(stubFile = specFile.path, errorMessage = exceptionCauseMessage(e)))
                    }

                    try {
                        val implicitDataDirs = implicitDirsForSpecifications(specFile, specmaticConfig)
                        val externalDataDirs = dataDirFiles(externalDataDirPaths)

                        val dataFiles = implicitDataDirs.flatMap { filesInDir(it).orEmpty() }
                        if (dataFiles.isEmpty()) {
                            debugLogNonExistentDataFiles(implicitDataDirs.map { it.path }.relativePaths())
                        } else {
                            consoleLog(
                                dataFilesLogForStubScan(
                                    dataFiles,
                                    implicitDataDirs.map { it.path }.relativePaths(),
                                ),
                            )
                            logger.boundary()
                        }
                        val stubData =
                            when {
                                implicitDataDirs.any { it.isDirectory } -> {
                                    implicitDataDirs.filter { it.isDirectory }.flatMap { implicitDataDir ->

                                        val stubDataFiles =
                                            filesInDir(implicitDataDir)
                                                ?.toList()
                                                ?.sorted()
                                                ?.filter { it.extension == "json" }
                                                .orEmpty()
                                        logIgnoredFiles(implicitDataDir)

                                        stubDataFiles.mapNotNull {
                                            try {
                                                Pair(it.path, ScenarioStub.readFromFile(it))
                                            } catch (e: Throwable) {
                                                logger.withIndentation(count = 2) {
                                                    logger.log("Could not load stub file ${it.canonicalPath}")
                                                    logger.log(e)
                                                    logger.boundary()
                                                }
                                                null
                                            }
                                        }
                                    }
                                }

                                else -> emptyList()
                            }

                        val implicitExampleDirs = stubData.map { File(it.first) }
                        consoleDebug(featuresLogForStubScan(listOf(Pair(specFile.path, feature))))
                        logStubScanForDebugging(
                            listOf(Pair(specFile.path, feature)),
                            implicitExampleDirs,
                            implicitDataDirs.map { it.path }.relativePaths(),
                        )
                        loadContractStubsAsResults(
                            features =
                                listOf(
                                    Pair(
                                        specFile.path,
                                        feature.overrideInlineExamples(
                                            (implicitExampleDirs + externalDataDirs)
                                                .map {
                                                    it.nameWithoutExtension
                                                }.toSet(),
                                        ),
                                    ),
                                ),
                            stubData = stubData,
                            logIgnoredFiles = true,
                        )
                    } catch (e: Throwable) {
                        logger.log("Could not load ${specFile.canonicalPath}")
                        logger.log(e)
                        emptyList()
                    }
                }

                specFile.isDirectory -> {
                    loadContractStubsFromImplicitPathsAsResults(
                        contractPathDataList =
                            specFile.listFiles()?.toList()?.map {
                                ContractPathData("", it.absolutePath)
                            } ?: emptyList(),
                        specmaticConfig = specmaticConfig,
                        externalDataDirPaths = externalDataDirPaths,
                        cachedFeatures = cachedFeatures,
                        processedInvalidSpecs = processedInvalidSpecs,
                    )
                }

                else -> emptyList()
            }
        }

// kept for b/w compatibility
fun loadContractStubsFromImplicitPaths(
    contractPathDataList: List<ContractPathData>,
    specmaticConfig: SpecmaticConfig = SpecmaticConfig(),
    externalDataDirPaths: List<String>,
    cachedFeatures: List<Feature> = emptyList(),
    processedInvalidSpecs: List<String> = emptyList(),
): List<Pair<Feature, List<ScenarioStub>>> =
    loadContractStubsFromImplicitPathsAsResults(
        contractPathDataList,
        specmaticConfig,
        externalDataDirPaths,
        cachedFeatures,
        processedInvalidSpecs,
    ).filterIsInstance<FeatureStubsResult.Success>().map { Pair(it.feature, it.scenarioStubs) }

fun implicitDirsForSpecifications(contractPath: File, specmaticConfig: SpecmaticConfig): List<File> {
    val customImplicitStubBase = customImplicitStubBase(specmaticConfig)
    return listOfNotNull(
        implicitContractDataDir(contractPath.path),
        customImplicitStubBase?.let { implicitContractDataDir(contractPath.path, it) }
    ).sorted()
}

fun hasOpenApiFileExtension(contractPath: String): Boolean = OPENAPI_FILE_EXTENSIONS.any { contractPath.trim().endsWith(".$it") }

private fun logIgnoredFiles(implicitDataDir: File) {
    val ignoredFiles =
        implicitDataDir
            .listFiles()
            ?.toList()
            ?.filter { it.extension != "json" }
            ?.filter { it.isFile } ?: emptyList()
    if (ignoredFiles.isNotEmpty()) {
        consoleLog(StringLog("Ignoring the following files:".prependIndent(INDENT)))
        for (file in ignoredFiles) {
            consoleLog(StringLog(file.absolutePath.prependIndent("    ")))
        }
    }
}

private data class SpecLoadResult(val feature: Pair<String, Feature>?, val failure: FeatureStubsResult.Failure? = null)
fun loadContractStubsFromFilesAsResults(
    contractPathDataList: List<ContractPathData>,
    dataDirPaths: List<String>,
    specmaticConfig: SpecmaticConfig,
    strictMode: Boolean = false,
    withImplicitStubs: Boolean = false,
): List<FeatureStubsResult> {
    val contactPathsString =
        contractPathDataList.joinToString(System.lineSeparator()) { "- ${it.path}".prependIndent(INDENT) }
    logger.newLine()
    consoleLog(StringLog("Loading the following spec files:${System.lineSeparator()}$contactPathsString${System.lineSeparator()}"))

    throwExceptionIfInvalidContractPathWhileInStrictMode(contractPathDataList, strictMode)
    val specLoadResults = contractPathDataList.map { contractPathData ->
        try {
            SpecLoadResult(feature = loadIfSupportedAPISpecification(contractPathData, specmaticConfig))
        } catch (e: Throwable) {
            logger.log("Could not load ${contractPathData.path}")
            logger.log(e)
            SpecLoadResult(feature = null, failure = FeatureStubsResult.Failure(stubFile = contractPathData.path, errorMessage = exceptionCauseMessage(e)))
        }
    }

    val specLoadFailures = specLoadResults.mapNotNull { it.failure }
    val failedSpecPaths = specLoadFailures.map { it.stubFile }.toSet()
    val features = specLoadResults.mapNotNull { it.feature }.overrideInlineExamplesWithSameNameFrom(dataDirFiles(dataDirPaths))
    val exampleDirPathsFromFeatures = features.flatMap { it.second.exampleDirPaths }

    dataDirPaths.plus(exampleDirPathsFromFeatures).distinct().forEach { dataDirPath ->
        val dataFiles = dataDirFiles(listOf(dataDirPath))
        logger.boundary()
        if (dataFiles.isEmpty()) {
            debugLogNonExistentDataFiles(listOf(dataDirPath))
        } else {
            consoleLog(dataFilesLogForStubScan(dataFiles, listOf(dataDirPath).relativePaths(), logger is Verbose))
            logger.boundary()
        }
    }

    val explicitStubs =
        loadImplicitExpectationsFromDataDirsForFeatureAsResults(
            features,
            dataDirPaths,
            specmaticConfig,
            strictMode,
            contractPathDataList,
        ).ifEmpty {
            logger.debug(featuresLogForStubScan(features))
            loadExpectationsForFeaturesAsResults(
                features,
                dataDirPaths,
                strictMode,
            )
        }
    if (withImplicitStubs.not()) return specLoadFailures.plus(explicitStubs)

    val implicitStubs =
        loadContractStubsFromImplicitPathsAsResults(
            contractPathDataList = contractPathDataList,
            specmaticConfig = specmaticConfig,
            externalDataDirPaths = dataDirPaths,
            cachedFeatures = features.map { it.second },
            processedInvalidSpecs = contractPathDataList.excludeUnsupportedSpecifications().map { it.path } + failedSpecPaths,
        )

    val explicitStubsWithImplicitOverrides =
        explicitStubsWithOverriddenImplicitExamplesInFeatures(implicitStubs, explicitStubs)

    return specLoadFailures
        .plus(explicitStubsWithImplicitOverrides)
        .plus(implicitStubs.withoutDuplicateEmptyFeatureStubs(explicitStubsWithImplicitOverrides))
}

private fun List<FeatureStubsResult>.withoutDuplicateEmptyFeatureStubs(
    existingStubs: List<FeatureStubsResult>
): List<FeatureStubsResult> {
    val existingFeaturePaths = existingStubs
        .filterIsInstance<FeatureStubsResult.Success>()
        .map { it.feature.path }
        .toSet()

    return filterNot { stubResult ->
        stubResult is FeatureStubsResult.Success &&
            stubResult.scenarioStubs.isEmpty() &&
            stubResult.feature.path in existingFeaturePaths
    }
}

private fun explicitStubsWithOverriddenImplicitExamplesInFeatures(
    implicitStubs: List<FeatureStubsResult>,
    explicitStubs: List<FeatureStubsResult>
): List<FeatureStubsResult> {
    val implicitExternalExampleNames =
        implicitStubs
            .filterIsInstance<FeatureStubsResult.Success>()
            .flatMap { it.scenarioStubs }
            .mapNotNull { it.nameOrFileName }
            .toSet()

    val explicitStubsWithImplicitOverrides =
        if (implicitExternalExampleNames.isEmpty()) {
            explicitStubs
        } else {
            explicitStubs.map { stubResult ->
                when (stubResult) {
                    is FeatureStubsResult.Success ->
                        stubResult.copy(feature = stubResult.feature.overrideInlineExamples(implicitExternalExampleNames))

                    is FeatureStubsResult.Failure -> stubResult
                }
            }
        }
    return explicitStubsWithImplicitOverrides
}

// kept for b/w compatibility
fun loadContractStubsFromFiles(
    contractPathDataList: List<ContractPathData>,
    dataDirPaths: List<String>,
    specmaticConfig: SpecmaticConfig,
    strictMode: Boolean = false,
    withImplicitStubs: Boolean = false,
): List<Pair<Feature, List<ScenarioStub>>> =
    loadContractStubsFromFilesAsResults(
        contractPathDataList,
        dataDirPaths,
        specmaticConfig,
        strictMode,
        withImplicitStubs,
    ).filterIsInstance<FeatureStubsResult.Success>().map { Pair(it.feature, it.scenarioStubs) }

private fun throwExceptionIfInvalidContractPathWhileInStrictMode(
    contractPathDataList: List<ContractPathData>,
    strictMode: Boolean,
) {
    val invalidContractPaths = contractPathDataList.filter { File(it.path).exists().not() }.map { it.path }
    if (invalidContractPaths.isNotEmpty() && strictMode) {
        val exitMessage = "Error loading the following contracts since they do not exist:${System.lineSeparator()}${
            invalidContractPaths.joinToString(System.lineSeparator())
        }"
        throw Exception(exitMessage)
    }
}

private fun debugLogNonExistentDataFiles(dataDirPaths: List<String>) {
    consoleDebug(StringLog("Skipped the non-existent example directories:${System.lineSeparator()}${dataDirPaths.withAbsolutePaths()}"))
}

fun loadExpectationsForFeaturesAsResults(
    features: List<Pair<String, Feature>>,
    dataDirPaths: List<String>,
    strictMode: Boolean = false,
    dirsToBeSkipped: Set<String> = emptySet(),
): List<FeatureStubsResult> {
    val exampleDirPathsFromFeatures = features.flatMap { it.second.exampleDirPaths }
    val combinedDataDirs = dataDirPaths.plus(exampleDirPathsFromFeatures)
    val dataFiles = dataDirFiles(combinedDataDirs, dirsToBeSkipped)

    val mockData =
        dataFiles.mapNotNull {
            try {
                Pair(it.path, ScenarioStub.readFromFile(it))
            } catch (e: Throwable) {
                logger.withIndentation(count = 2) {
                    logger.log("Could not load stub file ${it.canonicalPath}")
                    logger.log(e)
                    logger.boundary()
                }
                null
            }
        }

    logStubScanForDebugging(features, mockData.map { File(it.first) }, combinedDataDirs.relativePaths())
    return loadContractStubsAsResults(features, mockData, strictMode)
}

// kept for b/w compatibility
fun loadExpectationsForFeatures(
    features: List<Pair<String, Feature>>,
    dataDirPaths: List<String>,
    strictMode: Boolean = false,
    dirsToBeSkipped: Set<String> = emptySet(),
): List<Pair<Feature, List<ScenarioStub>>> =
    loadExpectationsForFeaturesAsResults(
        features,
        dataDirPaths,
        strictMode,
        dirsToBeSkipped,
    ).filterIsInstance<FeatureStubsResult.Success>().map { Pair(it.feature, it.scenarioStubs) }

private fun List<String>.withAbsolutePaths(): String =
    this.joinToString(System.lineSeparator()) {
        "- $it (absolute path ${File(it).canonicalPath})".prependIndent(
            INDENT,
        )
    }

private fun List<String>.relativePaths(): List<String> {
    val currentWorkingDirectory = File(".").canonicalFile
    return this.map(::File).map {
        val resolved = runCatching {
            it.canonicalFile.relativeTo(currentWorkingDirectory)
        }.getOrElse { e ->
            logger.debug(e, "Failed to relativize ${it.canonicalPath} against ${currentWorkingDirectory.canonicalPath}")
            it
        }

        if (resolved.isAbsolute) return@map resolved.path
        File(".", resolved.path).path
    }
}

private fun List<Pair<String, Feature>>.overrideInlineExamplesWithSameNameFrom(dataFiles: List<File>): List<Pair<String, Feature>> {
    val externalExampleNames = dataFiles.map { it.nameWithoutExtension }.toSet()
    return this.map {
        val (_, feature) = it
        it.copy(
            second = feature.overrideInlineExamples(externalExampleNames),
        )
    }
}

private fun dataDirFiles(
    dataDirPaths: List<String>,
    dirsToBeSkipped: Set<String> = emptySet(),
): List<File> =
    allDirsInTree(dataDirPaths)
        .filter {
            it.path !in dirsToBeSkipped
        }.flatMap {
            logIgnoredFiles(it)
            it.listFiles()?.toList()?.sorted() ?: emptyList<File>()
        }.filter { it.extension == "json" }

fun loadImplicitExpectationsFromDataDirsForFeatureAsResults(
    features: List<Pair<String, Feature>>,
    dataDirPaths: List<String>,
    specmaticConfig: SpecmaticConfig,
    strictMode: Boolean = false,
    contractPathDataList: List<ContractPathData> = emptyList(),
): List<FeatureStubsResult> {
    return specPathToImplicitDataDirPaths(
        specmaticConfig,
        dataDirPaths,
        contractPathDataList,
    ).flatMap { (specPath, implicitOriginalDataDirPairList) ->
        val associatedFeature =
            features.firstOrNull { (specPathAssociatedToFeature, _) ->
                File(specPathAssociatedToFeature).canonicalPath == File(specPath).canonicalPath
            }

        if (associatedFeature == null) {
            logger.debug("Skipping the loading of examples for '$specPath' as it is not a OpenAPI specification")
            return@flatMap emptyList()
        }
        logger.debug(featuresLogForStubScan(listOf(associatedFeature)))

        val exampleDirPathsFromFeature = associatedFeature.second.exampleDirPaths
        implicitOriginalDataDirPairList.flatMap { (implicitDataDir, originalDataDir) ->
            val implicitStubs =
                loadExpectationsForFeaturesAsResults(
                    features = listOf(associatedFeature),
                    dataDirPaths = listOf(implicitDataDir).plus(exampleDirPathsFromFeature),
                    strictMode = strictMode,
                )
            if (implicitStubs.filterIsInstance<FeatureStubsResult.Success>().all { (_, stubs) ->
                    stubs.isEmpty()
                }
            ) {
                loadExpectationsForFeaturesAsResults(
                    features = listOf(associatedFeature),
                    dataDirPaths = listOf(originalDataDir).plus(exampleDirPathsFromFeature),
                    strictMode = strictMode,
                    dirsToBeSkipped = setOf(implicitDataDir),
                )
            } else {
                implicitStubs
            }
        }
    }
}

// kept for b/w compatibility
fun loadImplicitExpectationsFromDataDirsForFeature(
    features: List<Pair<String, Feature>>,
    dataDirPaths: List<String>,
    specmaticConfig: SpecmaticConfig,
    strictMode: Boolean = false,
    contractPathDataList: List<ContractPathData> = emptyList(),
): List<Pair<Feature, List<ScenarioStub>>> =
    loadImplicitExpectationsFromDataDirsForFeatureAsResults(
        features,
        dataDirPaths,
        specmaticConfig,
        strictMode,
        contractPathDataList,
    ).filterIsInstance<FeatureStubsResult.Success>().map { Pair(it.feature, it.scenarioStubs) }

private fun specPathToImplicitDataDirPaths(
    specmaticConfig: SpecmaticConfig,
    dataDirPaths: List<String>,
    contractPathDataList: List<ContractPathData>,
): List<Pair<String, List<ImplicitOriginalDataDirPair>>> {
    val useCurrentBranchForCentralRepo = specmaticConfig.getMatchBranchEnabled()
    return specmaticConfig
        .loadSources(useCurrentBranchForCentralRepo)
        .flatMap { contractSource ->
            contractSource.stubDirectoryToContractPath(contractPathDataList)
        }.mapNotNull { (stubDirectory, stubContractPath) ->
            if (stubContractPath.isContractFile().not()) {
                return@mapNotNull null
            }

            val implicitExamplesPath = stubContractPath.substringBeforeLast(".").plus("_examples")
            val stubContractFile = when {
                File(stubContractPath).isAbsolute -> File(stubContractPath)
                stubDirectory.isNotBlank() -> File(stubDirectory, stubContractPath)
                else -> File(stubContractPath)
            }

            stubContractFile.path to dataDirPaths.map { dataDirPath ->
                val implicitDirFile = when {
                    File(implicitExamplesPath).isAbsolute -> File(implicitExamplesPath)
                    else -> File(dataDirPath, implicitExamplesPath)
                }
                ImplicitOriginalDataDirPair(implicitDataDir = implicitDirFile.path, dataDir = dataDirPath)
            }
        }
}

data class ImplicitOriginalDataDirPair(
    val implicitDataDir: String,
    val dataDir: String,
)

private fun logStubScanForDebugging(
    features: List<Pair<String, *>>,
    dataFiles: List<File>,
    dataDirPaths: List<String>,
) {
    if (dataFiles.isNotEmpty()) {
        consoleDebug(dataFilesLogForStubScan(dataFiles, dataDirPaths.relativePaths(), true))
    } else {
        val existingDataFiles = dataFiles.groupBy { it.exists() }
        if (existingDataFiles.isNotEmpty()) {
            logger.debug(featuresLogForStubScan(features))
            logger.debug(System.lineSeparator())
            logger.debug(
                "${
                    "Skipped example loading since no example directories/files found within:".prependIndent(
                        INDENT,
                    )
                }${System.lineSeparator()}${dataFiles.map { it.canonicalPath }.withAbsolutePaths()}",
            )
        }

        val nonExistentDataFiles = dataFiles.groupBy { it.exists().not() }
        if (nonExistentDataFiles.isNotEmpty()) {
            logger.debug(featuresLogForStubScan(features))
            logger.debug(System.lineSeparator())
            logger.debug(
                "${"Skipped example loading since the example directories do not exist:".prependIndent(INDENT)}${System.lineSeparator()}${
                    dataFiles.map { it.canonicalPath }.withAbsolutePaths()
                }",
            )
        }
    }
}

private fun featuresLogForStubScan(features: List<Pair<String, *>>): String {
    if (features.size == 1) {
        val feature = features.single()
        return buildString {
            append(System.lineSeparator())
            append("Scanning for stub expectations for '${feature.first}'".prependIndent(" "))
        }
    }
    return buildString {
        append(System.lineSeparator())
        append("Scanning for stub expectations for specs:".prependIndent(" "))
        append(System.lineSeparator())
        append(features.joinToString(System.lineSeparator()) { "- ${it.first}".prependIndent(INDENT) })
    }
}

private fun dataFilesLogForStubScan(
    dataFiles: List<File>,
    dataDirPaths: List<String>,
    debugMode: Boolean = false,
): StringLog {
    if (dataFiles.isEmpty()) {
        return StringLog("")
    }

    return if (debugMode) {
        val dataFilesString =
            dataFiles.joinToString(System.lineSeparator()) { file ->
                "- ${file.canonicalPath}".prependIndent(INDENT)
            }

        StringLog(
            buildString {
                append("Scanning example files from '${dataDirPaths.joinToString(", ")}'".prependIndent(" "))
                append(System.lineSeparator())
                append(dataFilesString)
            },
        )
    } else {
        StringLog(" ${dataFiles.size} examples(s) found in ${dataDirPaths.joinToString(", ")}".prependIndent(" "))
    }
}

class StubMatchExceptionReport(
    val request: HttpRequest,
    val e: NoMatchingScenario,
) {
    fun withoutFluff(fluffLevel: Int): StubMatchExceptionReport = StubMatchExceptionReport(request, e.withoutFluff(fluffLevel))

    fun hasErrors(): Boolean = e.results.hasResults()

    val message: String
        get() = e.report(request)
}

data class StubMatchErrorReport(
    val exceptionReport: StubMatchExceptionReport,
    val contractFilePath: String,
) {
    fun withoutFluff(fluffLevel: Int): StubMatchErrorReport = this.copy(exceptionReport = exceptionReport.withoutFluff(fluffLevel))

    fun hasErrors(): Boolean = exceptionReport.hasErrors()
}

data class StubMatchResults(
    val feature: Feature?,
    val errorReport: StubMatchErrorReport?,
)

fun stubMatchErrorMessage(
    matchResults: List<StubMatchResults>,
    stubFile: String,
    specs: List<String> = emptyList(),
): String {
    val errorReports = stubMatchErrorReports(matchResults)

    if (errorReports.isEmpty() || matchResults.isEmpty()) {
        return stubMatchErrorMessageForEmpty(matchResults, stubFile, specs)
    }

    return stubMatchErrorMessageForNonEmpty(errorReports, stubFile)
}

private fun stubMatchErrorMessageForEmpty(
    matchResults: List<StubMatchResults>,
    stubFile: String,
    specs: List<String>,
): String =
    "$stubFile didn't match any of the contracts from ${specs.joinToString(", ")}\n${
        matchResults.firstOrNull()?.errorReport?.exceptionReport?.request?.requestNotRecognized()?.prependIndent(INDENT)
    }".trim()

private fun stubMatchErrorMessageForNonEmpty(
    errorReports: List<StubMatchErrorReport>,
    stubFile: String,
): String =
    errorReports.joinToString("${System.lineSeparator()}${System.lineSeparator()}") { (exceptionReport, contractFilePath) ->
        "$stubFile didn't match $contractFilePath${System.lineSeparator()}${
            exceptionReport.message.prependIndent(
                "  ",
            )
        }"
    }

private fun stubMatchErrorReports(matchResults: List<StubMatchResults>): List<StubMatchErrorReport> {
    val matchResultsWithErrorReports = matchResults.mapNotNull { it.errorReport }

    val errorReports: List<StubMatchErrorReport> =
        matchResultsWithErrorReports
            .map {
                it.withoutFluff(0)
            }.filter {
                it.hasErrors()
            }.ifEmpty {
                matchResultsWithErrorReports
                    .map {
                        it.withoutFluff(1)
                    }.filter {
                        it.hasErrors()
                    }
            }
    return errorReports
}

fun loadContractStubsAsResults(
    features: List<Pair<String, Feature>>,
    stubData: List<Pair<String, ScenarioStub>>,
    strictMode: Boolean = false,
    logIgnoredFiles: Boolean = false,
): List<FeatureStubsResult> {
    val allFeatureStubs: List<FeatureStubsResult> =
        stubData.flatMap { (stubFile, stub) ->
            val matchResults =
                features.map { (specFile, feature) ->
                    try {
                        feature.matchingStub(stub, ExampleMismatchMessages)
                        StubMatchResults(feature, null)
                    } catch (e: NoMatchingScenario) {
                        StubMatchResults(
                            null,
                            StubMatchErrorReport(StubMatchExceptionReport(stub.partial?.request ?: stub.request, e), specFile),
                        )
                    }
                }

            if (matchResults.all { it.feature == null }) {
                val specs = features.map { it.first }
                val errorReports = stubMatchErrorReports(matchResults)

                if (strictMode) {
                    throw Exception(stubMatchErrorMessage(matchResults, stubFile, specs))
                } else {
                    if (logIgnoredFiles) {
                        val errorMessage = stubMatchErrorMessage(matchResults, stubFile, specs)
                        val message =
                            ">> Error loading stub expectation file '$stubFile':${System.lineSeparator()} $errorMessage"
                        logger.newLine()
                        logger.log(message.prependIndent(INDENT))
                        logger.newLine()

                        return@flatMap listOf(FeatureStubsResult.Failure(stubFile, errorMessage))
                    } else {
                        logPartialErrorMessages(errorReports, stubFile, matchResults, specs)
                    }
                }
                return@flatMap emptyList()
            }

            matchResults.mapNotNull { matchResult ->
                if (matchResult.feature == null) {
                    null
                } else {
                    if (logger is Verbose) {
                        logger.debug(
                            "Successfully loaded the stub expectation from '${stub.filePath.orEmpty()}".prependIndent(
                                " ",
                            ),
                        )
                    }
                    FeatureStubsResult.Success(matchResult.feature, listOf(stub))
                }
            }
        }
    val featureStubsWithErrors = allFeatureStubs.filterIsInstance<FeatureStubsResult.Failure>()
    val featureStubsWithoutErrors =
        allFeatureStubs
            .filterIsInstance<FeatureStubsResult.Success>()
            .groupBy {
                it.feature
            }.mapValues { (_, value) ->
                value.flatMap { it.scenarioStubs }
            }.entries
            .map { (feature, stubs) ->
                FeatureStubsResult.Success(feature, stubs)
            }
    val featureStubs = featureStubsWithErrors.plus(featureStubsWithoutErrors)

    val stubbedFeatures = featureStubsWithoutErrors.map { it.feature }
    val missingFeatures = features.map { it.second }.filter { it !in stubbedFeatures }

    return featureStubs.plus(missingFeatures.map { FeatureStubsResult.Success(it, emptyList()) })
}

// kept for b/w compatibility
fun loadContractStubs(
    features: List<Pair<String, Feature>>,
    stubData: List<Pair<String, ScenarioStub>>,
    strictMode: Boolean = false,
    logIgnoredFiles: Boolean = false,
): List<Pair<Feature, List<ScenarioStub>>> =
    loadContractStubsAsResults(
        features,
        stubData,
        strictMode,
        logIgnoredFiles,
    ).filterIsInstance<FeatureStubsResult.Success>().map { Pair(it.feature, it.scenarioStubs) }

private fun logPartialErrorMessages(
    errorReports: List<StubMatchErrorReport>,
    stubFile: String,
    matchResults: List<StubMatchResults>,
    specs: List<String>,
) {
    val errorMessage = stubMatchErrorMessageForNonEmpty(errorReports, stubFile).takeIf { errorReports.isNotEmpty() }
    if (errorMessage != null) {
        val errorMessagePrefix = ">> Error loading stub expectation file '$stubFile':".prependIndent(INDENT)
        val message = "$errorMessagePrefix${System.lineSeparator()}${errorMessage.prependIndent(INDENT.plus(" "))}"
        logger.newLine()
        logger.log(message)
        logger.newLine()
    }
    if (matchResults.isEmpty() || errorReports.isEmpty()) {
        val errorMessageForDebugLog =
            "Skipped loading the stub expectation from '$stubFile' as it didn't match the spec(s) '${
                specs.joinToString(", ")
            }'".prependIndent(INDENT)
        logger.debug(errorMessageForDebugLog)
    }
}

fun allDirsInTree(dataDirPaths: List<String>): List<File> =
    dataDirPaths
        .map { File(it) }
        .filter {
            it.exists() && it.isDirectory
        }.flatMap {
            val fileList: List<File> = it.listFiles()?.toList()?.filterNotNull() ?: emptyList()
            pathToFileListRecursive(fileList).plus(it)
        }

private fun pathToFileListRecursive(dataDirFiles: List<File>): List<File> =
    dataDirFiles
        .filter {
            it.isDirectory
        }.map {
            val fileList: List<File> = it.listFiles()?.toList()?.filterNotNull() ?: emptyList()
            pathToFileListRecursive(fileList).plus(it)
        }.flatten()

private fun filesInDir(implicitDataDir: File): List<File>? {
    val files =
        implicitDataDir.listFiles()?.map {
            when {
                it.isDirectory -> {
                    filesInDir(it) ?: emptyList()
                }

                it.isFile -> {
                    listOf(it)
                }

                else -> {
                    logger.debug("Could not recognise ${it.absolutePath}, ignoring it.")
                    emptyList()
                }
            }
        }

    return files?.flatten()
}

fun implicitContractDataDirs(
    contractPaths: List<String>,
    customBase: String? = null,
) = contractPaths.map { implicitContractDataDir(it, customBase).absolutePath }

fun customImplicitStubBase(specmaticConfig: SpecmaticConfig = SpecmaticConfig()): String? =
    specmaticConfig.getCustomImplicitStubBase()

fun implicitContractDataDir(
    contractPath: String,
    customBase: String? = null,
): File {
    val contractFile = File(contractPath)

    return if (customBase == null) {
        examplesDirFor("${contractFile.absoluteFile.parent}/${contractFile.name}", DATA_DIR_SUFFIX)
    } else {
        val gitRoot: String = File(SystemGit().inGitRootOf(contractPath).workingDirectory).canonicalPath
        val fullContractPath = File(contractPath).canonicalPath

        val relativeContractPath = File(fullContractPath).relativeTo(File(gitRoot))
        File(gitRoot).resolve(customBase).resolve(relativeContractPath).let {
            examplesDirFor("${it.parent}/${it.name}", DATA_DIR_SUFFIX)
        }
    }
}

fun loadIfSupportedAPISpecification(
    contractPathData: ContractPathData,
    specmaticConfig: SpecmaticConfig,
): Pair<String, Feature>? {
    if (!File(contractPathData.path).exists()) {
        logger.log("Skipping the file '${contractPathData.path}' as it does not exist")
        return null
    }

    if (!isSupportedAPISpecification(contractPathData.path)) {
        logger.log("Skipping the file '${contractPathData.path}' as it is not a supported API specification")
        return null
    }

    val overlayFromConfig = specmaticConfig.getStubOverlayFilePath(File(contractPathData.path), SpecType.OPENAPI)?.let(::File)
    val overlayContent = overlayFromConfig?.let {
        if (!it.exists()) throw ContractException("Specified Overlay file does not exist ${it.canonicalPath}")
        val content = it.readText()
        if (content.isNotBlank()) logger.log("Applying the overlay file specified at: ${it.path}")
        content
    }.orEmpty()

    val specFile = File(contractPathData.path)
    val stubDictionary = specmaticConfig.getStubDictionary(specFile = specFile)
    return Pair(
        contractPathData.path,
        parseContractFileToFeature(
            specFile,
            CommandHook(HookName.stub_load_contract, specFile),
            contractPathData.provider,
            contractPathData.repository,
            contractPathData.branch,
            contractPathData.specificationPath,
            overlayContent = overlayContent,
            specmaticConfig = specmaticConfig,
            strictMode = specmaticConfig.getStubStrictMode(null) ?: false,
            lenientMode = contractPathData.lenientMode ?: specmaticConfig.getStubLenientMode(specFile) ?: false,
            exampleDirPaths = contractPathData.exampleDirPaths.orEmpty(),
            forMockServing = true
        ).copy(specmaticConfig = specmaticConfig).useDictionary(stubDictionary),
    )
}

private fun List<ContractPathData>.excludeUnsupportedSpecifications(): List<ContractPathData> {
    return this.filterNot { isSupportedAPISpecification(it.path) }
}

fun isOpenAPI(path: String, logFailure: Boolean = true): Boolean =
    try {
        File(path).reader().use { reader ->
            jacksonYamlMapper().readTree(reader)?.let { it.isObject && it.has("openapi") } == true
        }
    } catch (e: Throwable) {
        if (logFailure) logger.log(e, "Could not parse $path")
        false
    }

fun isSupportedAPISpecification(path: String): Boolean {
    val specFile = File(path)
    if (!specFile.isFile) return false
    val specFileExtension = specFile.extension.lowercase()
    if (specFileExtension !in CONTRACT_EXTENSIONS) return false
    return when (specFileExtension)
    {
        in OPENAPI_FILE_EXTENSIONS -> isOpenAPI(path)
        "wsdl", "spec" -> true
        else -> false
    }
}
